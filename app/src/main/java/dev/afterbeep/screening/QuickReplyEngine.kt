package dev.afterbeep.screening

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import dev.afterbeep.engine.bridge.BridgeClient
import dev.afterbeep.engine.bridge.BridgeProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * Streams either pre-recorded 16 kHz WAV clips (0 ms latency) or live en-IN neural TTS
 * PCM chunks straight into BridgeClient's uplink AudioTrack, with epoch-based barge-in cancel.
 */
class QuickReplyEngine(
    private val ctx: Context,
    private val bridge: BridgeClient,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = CompletableDeferred<Boolean>()
    private var streamJob: Job? = null

    fun warmUpTts() {
        if (tts != null) return
        val deferred = CompletableDeferred<Boolean>()
        ttsReady = deferred
        tts = TextToSpeech(ctx) { status ->
            val ok = status == TextToSpeech.SUCCESS
            if (ok) {
                tts?.let { engine ->
                    val enIn = Locale("en", "IN")
                    engine.language = enIn
                    // Prefer local offline neural en-IN voice when installed
                    runCatching {
                        engine.voices
                            ?.filter { it.locale.language == "en" && it.locale.country.equals("IN", true) && !it.isNetworkConnectionRequired }
                            ?.maxByOrNull { it.quality }
                            ?.let { engine.voice = it }
                    }
                    engine.setSpeechRate(0.98f)
                }
            }
            deferred.complete(ok)
        }
    }

    /** Immediately stops current playback/TTS and flushes the shell daemon's AudioTrack buffer. */
    fun cancelAndFlush(): Int {
        streamJob?.cancel()
        streamJob = null
        runCatching { tts?.stop() }
        return bridge.flushUplinkBargeIn()
    }

    /** Streams a WAV file (auto-resampling to 16 kHz mono PCM16 if needed) into the call uplink. */
    fun playWavFile(file: File, onDone: () -> Unit = {}) {
        val epoch = cancelAndFlush()
        if (!file.exists()) {
            onDone()
            return
        }
        streamJob = scope.launch {
            try {
                val wav = FileInputStream(file).use { it.readBytes() }
                if (wav.size <= 44) return@launch
                val srcRate = le32(wav, 24).coerceAtLeast(8000)
                val srcCh = le16(wav, 22).coerceAtLeast(1)
                val dataOff = findDataChunk(wav)
                val raw = wav.copyOfRange(dataOff, wav.size)
                val pcm16k = normalizeTo16kMono(raw, srcRate, srcCh)
                streamPcmPaced(pcm16k, epoch)
            } catch (t: Throwable) {
                Log.w(TAG, "playWavFile failed: ${t.message}")
            } finally {
                onDone()
            }
        }
    }

    /** Synthesizes [text] via on-device en-IN TTS and streams PCM chunks directly to the caller. */
    fun speakText(text: String, onDone: () -> Unit = {}) {
        val epoch = cancelAndFlush()
        if (text.isBlank()) {
            onDone()
            return
        }
        warmUpTts()
        streamJob = scope.launch {
            val ok = withTimeoutOrNull(4_000) { ttsReady.await() } ?: false
            val engine = tts
            if (!ok || engine == null) {
                onDone()
                return@launch
            }

            val utteranceId = UUID.randomUUID().toString()
            val finished = CompletableDeferred<Unit>()
            val ttsRate = AtomicInteger(22_050)
            val ttsCh = AtomicInteger(1)

            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onBeginSynthesis(id: String?, sampleRateInHz: Int, audioFormat: Int, channelCount: Int) {
                    if (id == utteranceId) {
                        ttsRate.set(sampleRateInHz.coerceAtLeast(8000))
                        ttsCh.set(channelCount.coerceAtLeast(1))
                    }
                }
                override fun onAudioAvailable(id: String?, audio: ByteArray?) {
                    if (id != utteranceId || audio == null || audio.isEmpty()) return
                    val pcm16k = normalizeTo16kMono(audio, ttsRate.get(), ttsCh.get())
                    var off = 0
                    while (off < pcm16k.size) {
                        val end = min(off + BridgeProtocol.FRAME_BYTES_20MS, pcm16k.size)
                        bridge.sendUplinkPcm(pcm16k.copyOfRange(off, end), epoch)
                        off = end
                    }
                }
                override fun onDone(id: String?) { if (id == utteranceId) finished.complete(Unit) }
                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) { if (id == utteranceId) finished.complete(Unit) }
            })

            // synthesizeToFile with a temp null-sink triggers onAudioAvailable() without playing on local speaker
            val sink = File(ctx.cacheDir, "tts_stream.tmp")
            engine.synthesizeToFile(text, Bundle(), sink, utteranceId)
            withTimeoutOrNull(15_000) { finished.await() }
            runCatching { sink.delete() }
            onDone()
        }
    }

    fun release() {
        streamJob?.cancel()
        streamJob = null
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
    }

    private suspend fun streamPcmPaced(pcm16k: ByteArray, epoch: Int) {
        val frame = BridgeProtocol.FRAME_BYTES_20MS
        var off = 0
        while (off < pcm16k.size && scope.isActive) {
            val end = min(off + frame, pcm16k.size)
            bridge.sendUplinkPcm(pcm16k.copyOfRange(off, end), epoch)
            off = end
            delay(18) // pace slightly faster than 20ms real-time to avoid underrun without overfilling queue
        }
    }

    private fun normalizeTo16kMono(pcmBytes: ByteArray, srcRate: Int, srcCh: Int): ByteArray {
        if (srcRate == BridgeProtocol.SAMPLE_RATE && srcCh == 1) return pcmBytes
        val frames = (pcmBytes.size / 2) / srcCh
        if (frames <= 0) return ByteArray(0)
        val mono = ShortArray(frames)
        val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            var sum = 0
            for (c in 0 until srcCh) sum += bb.short.toInt()
            mono[i] = (sum / srcCh).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        val outLen = ((frames.toLong() * BridgeProtocol.SAMPLE_RATE) / srcRate).toInt().coerceAtLeast(1)
        val out = ByteArray(outLen * 2)
        val ratio = srcRate.toDouble() / BridgeProtocol.SAMPLE_RATE.toDouble()
        for (i in 0 until outLen) {
            val pos = i * ratio
            val idx = pos.toInt()
            val frac = pos - idx
            val s0 = mono[min(idx, mono.lastIndex)].toDouble()
            val s1 = mono[min(idx + 1, mono.lastIndex)].toDouble()
            val sample = (s0 + (s1 - s0) * frac).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[2 * i] = (sample and 0xff).toByte()
            out[2 * i + 1] = ((sample ushr 8) and 0xff).toByte()
        }
        return out
    }

    private fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
    private fun le32(b: ByteArray, o: Int) = le16(b, o) or (le16(b, o + 2) shl 16)
    private fun findDataChunk(w: ByteArray): Int {
        var i = 12
        while (i < w.size - 8) {
            val sz = le32(w, i + 4)
            if (w[i] == 'd'.code.toByte() && w[i + 1] == 'a'.code.toByte() &&
                w[i + 2] == 't'.code.toByte() && w[i + 3] == 'a'.code.toByte()
            ) return i + 8
            i += 8 + sz + (sz and 1)
        }
        return 44
    }

    companion object {
        private const val TAG = "QuickReplyEngine"
    }
}
