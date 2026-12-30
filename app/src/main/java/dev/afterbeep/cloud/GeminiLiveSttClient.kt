package dev.afterbeep.cloud

import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import dev.afterbeep.screening.IndicTransliterator
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Phase 4 · Part B: Streaming WebSocket STT client for `gemini-transcribe-live-1`.
 *
 * - Batches caller 16 kHz PCM into 100 ms (3,200 B) frames (5x less WS overhead).
 * - 2.5 s setupComplete watchdog triggers seamless fallback to local LiveTranscriber.
 * - Reuses [IndicTransliterator] for romanized-only Indic captions.
 */
class GeminiLiveSttClient(
    private val apiKey: String,
    private val romanizeEnabled: Boolean,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onFirstSpeech: () -> Unit,
    private val onFallback: (String) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val setupTimeout = Runnable {
        if (!ready.get() && !closed.get()) triggerFallback("setup timeout")
    }

    @Volatile private var ws: WebSocket? = null
    private val ready = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val fallbackFired = AtomicBoolean(false)
    private val speechSeen = AtomicBoolean(false)
    private val pendingTranscript = StringBuilder()
    private val pcmBuf = ByteArrayOutputStream(BATCH_BYTES)
    private val pcmLock = Any()

    fun start() {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            triggerFallback("empty API key")
            return
        }
        mainHandler.postDelayed(setupTimeout, SETUP_TIMEOUT_MS)
        val req = Request.Builder()
            .url(WS_ENDPOINT)
            .header("x-goog-api-key", cleanKey)
            .build()

        ws = sharedClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed.get()) {
                    webSocket.close(1000, "closed")
                    return
                }
                logCloud("LiveSTT connected HTTP ${response.code}")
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

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (closed.get()) return
                handleServerMessage(bytes.utf8())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                response?.close()
                logCloud("LiveSTT failure code=$code err=${t.javaClass.simpleName}: ${t.message?.take(80)}")
                if (!closed.get()) triggerFallback("HTTP $code ${t.javaClass.simpleName}")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                logCloud("LiveSTT closed code=$code reason=${reason.take(60)}")
                if (!closed.get() && code != 1000) {
                    triggerFallback("closed $code")
                }
            }
        })
    }

    fun feedPcm(pcm16k: ByteArray) {
        if (closed.get() || !ready.get() || pcm16k.isEmpty()) return
        val batch: ByteArray = synchronized(pcmLock) {
            pcmBuf.write(pcm16k)
            if (pcmBuf.size() < BATCH_BYTES) return
            val out = pcmBuf.toByteArray()
            pcmBuf.reset()
            out
        }
        val socket = ws ?: return
        val b64 = Base64.encodeToString(batch, Base64.NO_WRAP)
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", "audio/pcm;rate=16000")
                    .put("data", b64)
            )
        )
        socket.send(msg.toString())
    }

    fun stop() {
        if (!closed.compareAndSet(false, true)) return
        mainHandler.removeCallbacks(setupTimeout)
        ready.set(false)
        synchronized(pcmLock) { pcmBuf.reset() }
        val socket = ws
        ws = null
        runCatching { if (socket != null && !socket.close(1000, "call ended")) socket.cancel() }
    }

    private fun handleServerMessage(raw: String) {
        runCatching {
            val root = JSONObject(raw)
            if (root.has("setupComplete")) {
                mainHandler.removeCallbacks(setupTimeout)
                ready.set(true)
                logCloud("LiveSTT setupComplete")
                return
            }
            if (root.has("error") || root.has("goAway")) {
                triggerFallback(if (root.has("error")) "server error" else "goAway")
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
        logCloud("LiveSTT fallback: $reason")
        stop()
        onFallback(reason)
    }

    companion object {
        private const val TAG = "Triage"
        private const val MODEL = "models/gemini-transcribe-live-1"
        private const val WS_ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private const val BATCH_BYTES = 3200 // 100 ms @ 16 kHz mono PCM16
        private const val SETUP_TIMEOUT_MS = 5000L

        /** Key-free, transcript-free diagnostic ring file so ColorOS logcat eviction never hides WS errors. */
        internal fun logCloud(msg: String) {
            Log.i(TAG, msg)
            runCatching {
                val dir = dev.afterbeep.TriageApp.instance.repository.dataDir
                val f = java.io.File(dir, "cloud.log")
                if (f.length() > 64_000) f.delete()
                val ts = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
                f.appendText("$ts  $msg\n")
            }
        }

        internal val sharedClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
