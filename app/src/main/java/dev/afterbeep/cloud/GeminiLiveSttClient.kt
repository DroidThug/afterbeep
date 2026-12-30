package dev.afterbeep.cloud

import android.util.Base64
import android.util.Log
import dev.afterbeep.screening.IndicTransliterator
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Phase 4 · Part B: Streaming WebSocket STT client for `gemini-transcribe-live-1`.
 *
 * Streams 16 kHz mono PCM16 frames from BridgeClient.downlinkPcm over OkHttp WebSocket,
 * reuses [IndicTransliterator] for romanized-only Indic captions, and triggers [onFallback]
 * once on any connect/quota/close error so ScreeningCoordinator seamlessly drops back to
 * local LiveTranscriber.
 */
class GeminiLiveSttClient(
    private val apiKey: String,
    private val romanizeEnabled: Boolean,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onFirstSpeech: () -> Unit,
    private val onFallback: (String) -> Unit,
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var ws: WebSocket? = null
    private val ready = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val fallbackFired = AtomicBoolean(false)
    private val speechSeen = AtomicBoolean(false)
    private val pendingTranscript = StringBuilder()

    fun start() {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            triggerFallback("empty API key")
            return
        }
        val req = Request.Builder()
            .url(WS_ENDPOINT)
            .header("x-goog-api-key", cleanKey)
            .build()

        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed.get()) {
                    webSocket.close(1000, "closed")
                    return
                }
                Log.i(TAG, "LiveSTT connected (HTTP ${response.code})")
                val setup = JSONObject().put(
                    "setup",
                    JSONObject()
                        .put("model", MODEL)
                        .put(
                            "generationConfig",
                            JSONObject().put("responseModalities", JSONArray().put("TEXT"))
                        )
                        .put("inputAudioTranscription", JSONObject())
                )
                webSocket.send(setup.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (closed.get()) return
                handleServerMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                Log.w(TAG, "LiveSTT failure code=$code err=${t.javaClass.simpleName}")
                if (!closed.get()) triggerFallback("HTTP $code ${t.javaClass.simpleName}")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "LiveSTT closed code=$code")
                if (!closed.get() && code != 1000) {
                    triggerFallback("closed $code")
                }
            }
        })
    }

    fun feedPcm(pcm16k: ByteArray) {
        if (closed.get() || !ready.get() || pcm16k.isEmpty()) return
        val socket = ws ?: return
        val b64 = Base64.encodeToString(pcm16k, Base64.NO_WRAP)
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "mediaChunks",
                JSONArray().put(
                    JSONObject()
                        .put("mimeType", "audio/pcm;rate=16000")
                        .put("data", b64)
                )
            )
        )
        socket.send(msg.toString())
    }

    fun stop() {
        if (!closed.compareAndSet(false, true)) return
        ready.set(false)
        runCatching { ws?.close(1000, "call ended") }
        runCatching { ws?.cancel() }
        ws = null
        client.dispatcher.executorService.shutdown()
    }

    private fun handleServerMessage(raw: String) {
        runCatching {
            val root = JSONObject(raw)
            if (root.has("setupComplete")) {
                ready.set(true)
                Log.i(TAG, "LiveSTT setupComplete")
                return
            }
            val sc = root.optJSONObject("serverContent") ?: return
            val inTr = sc.optJSONObject("inputTranscription")?.optString("text")?.trim().orEmpty()
            val turnText = buildString {
                val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        val p = parts.optJSONObject(i) ?: continue
                        if (p.optBoolean("thought", false)) continue
                        append(p.optString("text"))
                    }
                }
            }.trim()

            val piece = if (inTr.isNotEmpty()) inTr else turnText
            if (piece.isNotEmpty()) {
                val display = if (romanizeEnabled) IndicTransliterator.romanizeIfIndic(piece) else piece
                if (display.length >= 2 && speechSeen.compareAndSet(false, true)) onFirstSpeech()
                if (pendingTranscript.isNotEmpty()) pendingTranscript.append(' ')
                pendingTranscript.append(display)
                onPartial(pendingTranscript.toString().trim())
            }
            if (sc.optBoolean("turnComplete", false)) {
                val finalized = pendingTranscript.toString().trim()
                pendingTranscript.clear()
                if (finalized.isNotEmpty()) onFinal(finalized)
                onPartial("")
            }
        }.onFailure {
            Log.w(TAG, "LiveSTT parse error: ${it.message}")
        }
    }

    private fun triggerFallback(reason: String) {
        if (closed.get() || !fallbackFired.compareAndSet(false, true)) return
        stop()
        onFallback(reason)
    }

    companion object {
        private const val TAG = "Triage"
        private const val MODEL = "models/gemini-transcribe-live-1"
        private const val WS_ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    }
}
