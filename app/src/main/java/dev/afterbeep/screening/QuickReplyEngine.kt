package dev.afterbeep.screening

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import kotlinx.coroutines.currentCoroutineContext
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * Streams either pre-recorded 16 kHz WAV clips (0 ms latency) or live en-IN neural TTS
 * WAV output straight into BridgeClient's uplink AudioTrack at paced 20 ms intervals,
 * with epoch-based barge-in cancel.
 */
class QuickReplyEngine(
    private val ctx: Context,
    private val bridge: BridgeClient,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ttsLock = Any()
    private val ttsGeneration = AtomicInteger(0)
    private val activeOpId = AtomicInteger(0)
    private val streaming = AtomicBoolean(false)
    val isStreaming: Boolean get() = streaming.get()
    private val ttsCacheDir: File get() = File(ctx.cacheDir, "tts_cache").also { it.mkdirs() }
    @Volatile private var initRunnable: Runnable? = null
    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ttsInitializing = false
    @Volatile private var ttsReady = CompletableDeferred<Boolean>()
    private val pendingSynth = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private var streamJob: Job? = null

    fun warmUpTts() {
        val deferred: CompletableDeferred<Boolean>
        val gen: Int
        val createOnMain: Runnable
        synchronized(ttsLock) {
            if (tts != null || ttsInitializing) return
            deferred = CompletableDeferred()
            ttsReady = deferred
            ttsInitializing = true
            gen = ttsGeneration.incrementAndGet()
            createOnMain = Runnable {
                synchronized(ttsLock) {
                    initRunnable = null
                    if (gen != ttsGeneration.get()) {
                        deferred.complete(false)
                        return@Runnable
                    }
                    if (tts != null) {
                        ttsInitializing = false
                        return@Runnable
                    }
                }
                Log.i(TAG, "warmUpTts: creating TextToSpeech on main thread (gen=$gen)")
                var instance: TextToSpeech? = null
                instance = TextToSpeech(ctx) { status ->
                    val ok = status == TextToSpeech.SUCCESS
                    val rawEngine = instance
                    Log.i(TAG, "onInit: status=$status ok=$ok gen=$gen")
                    val engine: TextToSpeech = synchronized(ttsLock) {
                        if (gen != ttsGeneration.get()) {
                            runCatching { rawEngine?.shutdown() }
                            deferred.complete(false)
                            return@TextToSpeech
                        }
                        ttsInitializing = false
                        if (!ok || rawEngine == null) {
                            runCatching { rawEngine?.shutdown() }
                            tts = null
                            deferred.complete(false)
                            return@TextToSpeech
                        }
                        rawEngine
                    }
                    val enIn = Locale.forLanguageTag("en-IN")
                    val langRes = engine.setLanguage(enIn)
                    if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                        Log.w(TAG, "onInit: en-IN not ready (langRes=$langRes), keeping default language")
                    }
                    runCatching {
                        engine.voices
                            ?.filter { it.locale.language == "en" && it.locale.country.equals("IN", true) && !it.isNetworkConnectionRequired }
                            ?.maxByOrNull { it.quality }
                            ?.let { engine.voice = it }
                    }
                    engine.setSpeechRate(0.96f)
                    Log.i(TAG, "onInit: langRes=$langRes voice=${engine.voice?.name}")
                    engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(id: String?) {
                            Log.i(TAG, "TTS onStart id=$id")
                        }
                        override fun onDone(id: String?) {
                            Log.i(TAG, "TTS onDone id=$id")
                            if (id != null) pendingSynth.remove(id)?.complete(true)
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(id: String?) {
                            Log.w(TAG, "TTS onError (legacy) id=$id")
                            if (id != null) pendingSynth.remove(id)?.complete(false)
                        }
                        override fun onError(id: String?, errorCode: Int) {
                            Log.w(TAG, "TTS synth error=$errorCode (id=$id)")
                            if (id != null) pendingSynth.remove(id)?.complete(false)
                        }
                    })
                    deferred.complete(true)
                }
                synchronized(ttsLock) {
                    if (gen != ttsGeneration.get()) {
                        runCatching { instance.shutdown() }
                    } else {
                        tts = instance
                    }
                }
            }
            initRunnable = createOnMain
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            createOnMain.run()
        } else {
            mainHandler.post(createOnMain)
        }
    }

    /** Immediately stops current playback/TTS and flushes the shell daemon's AudioTrack buffer. */
    fun cancelAndFlush(): Int {
        streamJob?.cancel()
        streamJob = null
        pendingSynth.values.forEach { it.complete(false) }
        pendingSynth.clear()
        runCatching { tts?.stop() }
        return bridge.flushUplinkBargeIn()
    }

    /** Streams a WAV file (auto-resampling to 16 kHz mono PCM16 if needed) into the call uplink. */
    fun playWavFile(file: File, onDone: () -> Unit = {}) {
        val epoch = cancelAndFlush()
        val opId = activeOpId.incrementAndGet()
        if (!file.exists()) {
            onDone()
            return
        }
        streamJob = scope.launch {
            try {
                val pcm16k = decodeWavTo16kMono(file)
                if (pcm16k.isNotEmpty()) {
                    streamPcmPaced(pcm16k, epoch)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "playWavFile failed: ${t.message}")
            } finally {
                if (opId == activeOpId.get()) onDone()
            }
        }
    }

    /**
     * Synthesizes [text] via on-device en-IN TTS to a unique temp WAV, resamples smoothly
     * in one continuous pass to 16 kHz mono PCM16 (avoiding chunk-boundary clicks and
     * queue-overflow drops), and streams at real-time 20 ms pacing to the caller.
     */
    fun speakText(text: String, onDone: () -> Unit = {}) {
        val epoch = cancelAndFlush()
        val opId = activeOpId.incrementAndGet()
        if (text.isBlank()) {
            onDone()
            return
        }
        val cacheKey = text.trim().hashCode().toUInt().toString(16)
        val cachedWav = File(ttsCacheDir, "tts_$cacheKey.wav")
        if (cachedWav.exists() && cachedWav.length() > 44) {
            Log.i(TAG, "speakText cache hit key=$cacheKey len=${cachedWav.length()}")
            streamJob = scope.launch {
                try {
                    val pcm16k = decodeWavTo16kMono(cachedWav)
                    if (pcm16k.isNotEmpty()) {
                        streamPcmPaced(pcm16k, epoch)
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "speakText cached playback failed: ${t.message}")
                } finally {
                    if (opId == activeOpId.get()) onDone()
                }
            }
            return
        }
        warmUpTts()
        streamJob = scope.launch {
            val utteranceId = UUID.randomUUID().toString()
            val wavFile = File(ctx.cacheDir, "tts_$utteranceId.wav")
            val synthDone = CompletableDeferred<Boolean>()
            pendingSynth[utteranceId] = synthDone
            try {
                val ok = withTimeoutOrNull(4_000) { ttsReady.await() } ?: false
                val engine = tts
                if (!ok || engine == null) return@launch

                val res = engine.synthesizeToFile(text, Bundle(), wavFile, utteranceId)
                Log.i(TAG, "synthesizeToFile res=$res id=$utteranceId chars=${text.length}")
                if (res != TextToSpeech.SUCCESS) {
                    Log.w(TAG, "synthesizeToFile returned $res")
                    return@launch
                }
                val synthOk = withTimeoutOrNull(10_000) { synthDone.await() } ?: false
                if (!synthOk || !wavFile.exists() || wavFile.length() <= 44) {
                    Log.w(TAG, "TTS wav missing/empty (ok=$synthOk, len=${wavFile.length()})")
                    return@launch
                }
                runCatching { wavFile.copyTo(cachedWav, overwrite = true) }

                val pcm16k = decodeWavTo16kMono(wavFile)
                if (pcm16k.isNotEmpty()) {
                    streamPcmPaced(pcm16k, epoch)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "speakText failed: ${t.message}")
            } finally {
                pendingSynth.remove(utteranceId)
                runCatching { wavFile.delete() }
                if (opId == activeOpId.get()) onDone()
            }
        }
    }

    fun release() {
        activeOpId.incrementAndGet()
        streamJob?.cancel()
        streamJob = null
        val oldTts: TextToSpeech?
        val oldReady: CompletableDeferred<Boolean>
        val queuedInit: Runnable?
        synchronized(ttsLock) {
            ttsGeneration.incrementAndGet()
            queuedInit = initRunnable
            initRunnable = null
            ttsInitializing = false
            oldTts = tts
            tts = null
            oldReady = ttsReady
        }
        queuedInit?.let { mainHandler.removeCallbacks(it) }
        oldReady.complete(false)
        pendingSynth.values.forEach { it.complete(false) }
        pendingSynth.clear()
        runCatching { oldTts?.stop(); oldTts?.shutdown() }
    }

    private suspend fun streamPcmPaced(pcm16k: ByteArray, epoch: Int) {
        val frame = BridgeProtocol.FRAME_BYTES_20MS
        val ctx = currentCoroutineContext()
        var off = 0
        val startNs = System.nanoTime()
        var frameIdx = 0L
        streaming.set(true)
        Log.i(TAG, "streamPcmPaced start bytes=${pcm16k.size} epoch=$epoch")
        try {
            while (off < pcm16k.size && ctx.isActive) {
                val end = min(off + frame, pcm16k.size)
                bridge.sendUplinkPcm(pcm16k.copyOfRange(off, end), epoch)
                off = end
                frameIdx++
                // Pace strictly to wall clock (20 ms per frame, 40 ms initial prefill)
                val targetNs = startNs + (frameIdx - 2).coerceAtLeast(0) * 20_000_000L
                val sleepMs = (targetNs - System.nanoTime()) / 1_000_000L
                if (sleepMs > 0) delay(sleepMs)
            }
        } finally {
            streaming.set(false)
            Log.i(TAG, "streamPcmPaced done sent=$off/${pcm16k.size} frames=$frameIdx epoch=$epoch")
        }
    }

    private fun decodeWavTo16kMono(file: File): ByteArray {
        val wav = FileInputStream(file).use { it.readBytes() }
        if (wav.size <= 44) return ByteArray(0)
        val (fmtOff, fmtLen) = findChunk(wav, "fmt ")
        val base = if (fmtOff >= 0 && fmtLen >= 16) fmtOff else 20
        val audioFormat = le16(wav, base) // 1 = PCM int, 3 = IEEE float
        val srcCh = le16(wav, base + 2).coerceAtLeast(1)
        val srcRate = le32(wav, base + 4).coerceAtLeast(8000)
        val bitsPerSample = le16(wav, base + 14).coerceAtLeast(8)
        val (dataOff, dataLen) = findChunk(wav, "data")
        val safeOff = if (dataOff >= 0) dataOff else 44
        val safeEnd = if (dataOff >= 0) min(safeOff + dataLen, wav.size) else wav.size
        if (safeEnd <= safeOff) return ByteArray(0)
        val raw = wav.copyOfRange(safeOff, safeEnd)
        return normalizeTo16kMono(raw, srcRate, srcCh, audioFormat, bitsPerSample)
    }

    private fun normalizeTo16kMono(
        pcmBytes: ByteArray,
        srcRate: Int,
        srcCh: Int,
        audioFormat: Int = 1,
        bitsPerSample: Int = 16,
    ): ByteArray {
        if (srcRate == BridgeProtocol.SAMPLE_RATE && srcCh == 1 && audioFormat == 1 && bitsPerSample == 16) {
            return pcmBytes
        }
        val bytesPerSample = (bitsPerSample / 8).coerceAtLeast(1)
        val frames = (pcmBytes.size / bytesPerSample) / srcCh
        if (frames <= 0) return ByteArray(0)

        val mono = ShortArray(frames)
        val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            var sum = 0.0
            for (c in 0 until srcCh) {
                val sample = when {
                    audioFormat == 3 && bitsPerSample == 32 ->
                        (bb.float.coerceIn(-1f, 1f) * 32767.0)
                    bitsPerSample == 8 ->
                        (((bb.get().toInt() and 0xff) - 128) * 256).toDouble()
                    bitsPerSample == 16 ->
                        bb.short.toDouble()
                    bitsPerSample == 32 ->
                        (bb.int / 65536.0)
                    else ->
                        bb.short.toDouble()
                }
                sum += sample
            }
            mono[i] = (sum / srcCh).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }

        val filtered = if (srcRate > BridgeProtocol.SAMPLE_RATE) {
            lowPassHann(mono, srcRate, cutoffHz = 7400.0)
        } else {
            mono
        }

        val resampled = if (srcRate == BridgeProtocol.SAMPLE_RATE) {
            filtered
        } else {
            val outLen = ((filtered.size.toLong() * BridgeProtocol.SAMPLE_RATE) / srcRate).toInt().coerceAtLeast(1)
            val arr = ShortArray(outLen)
            val ratio = srcRate.toDouble() / BridgeProtocol.SAMPLE_RATE.toDouble()
            for (i in 0 until outLen) {
                val pos = i * ratio
                val idx = pos.toInt()
                val frac = pos - idx
                val s0 = filtered[min(idx, filtered.lastIndex)].toDouble()
                val s1 = filtered[min(idx + 1, filtered.lastIndex)].toDouble()
                arr[i] = (s0 + (s1 - s0) * frac).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            arr
        }

        val normalized = normalizeRms(resampled)
        val out = ByteArray(normalized.size * 2)
        for (i in normalized.indices) {
            val s = normalized[i].toInt()
            out[2 * i] = (s and 0xff).toByte()
            out[2 * i + 1] = ((s ushr 8) and 0xff).toByte()
        }
        return out
    }

    /** Windowed-sinc low-pass FIR filter to prevent aliasing when downsampling 22.05/24/48 kHz TTS to 16 kHz. */
    private fun lowPassHann(samples: ShortArray, sampleRate: Int, cutoffHz: Double): ShortArray {
        val halfTaps = 8
        val fc = cutoffHz / sampleRate.toDouble()
        val taps = DoubleArray(halfTaps * 2 + 1)
        var sum = 0.0
        for (n in -halfTaps..halfTaps) {
            val sinc = if (n == 0) 2.0 * fc else kotlin.math.sin(2.0 * Math.PI * fc * n) / (Math.PI * n)
            val w = 0.5 * (1.0 + kotlin.math.cos(Math.PI * n / halfTaps))
            val v = sinc * w
            taps[n + halfTaps] = v
            sum += v
        }
        for (i in taps.indices) taps[i] /= sum
        val out = ShortArray(samples.size)
        for (i in samples.indices) {
            var acc = 0.0
            for (k in -halfTaps..halfTaps) {
                val idx = (i + k).coerceIn(0, samples.lastIndex)
                acc += samples[idx].toDouble() * taps[k + halfTaps]
            }
            out[i] = acc.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    /** Gentle RMS normalization toward -14 dBFS with peak cap at -1 dBFS (matches greeting.wav loudness). */
    private fun normalizeRms(samples: ShortArray): ShortArray {
        if (samples.isEmpty()) return samples
        var sumSq = 0.0
        var peak = 1
        for (s in samples) {
            val v = s.toInt()
            sumSq += v.toDouble() * v.toDouble()
            val a = kotlin.math.abs(v)
            if (a > peak) peak = a
        }
        val rms = kotlin.math.sqrt(sumSq / samples.size)
        if (rms < 200.0) return samples // leave near-silence alone
        val targetRms = 6500.0 // ~-14 dBFS
        val maxPeak = 29200.0  // ~-1 dBFS
        val gain = min(targetRms / rms, maxPeak / peak.toDouble()).coerceIn(0.8, 3.0)
        if (kotlin.math.abs(gain - 1.0) < 0.05) return samples
        return ShortArray(samples.size) { i ->
            (samples[i] * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    private fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
    private fun le32(b: ByteArray, o: Int) = le16(b, o) or (le16(b, o + 2) shl 16)

    private fun findChunk(w: ByteArray, id: String): Pair<Int, Int> {
        var i = 12
        val b0 = id[0].code.toByte()
        val b1 = id[1].code.toByte()
        val b2 = id[2].code.toByte()
        val b3 = id[3].code.toByte()
        while (i < w.size - 8) {
            val sz = le32(w, i + 4)
            if (w[i] == b0 && w[i + 1] == b1 && w[i + 2] == b2 && w[i + 3] == b3) {
                return (i + 8) to sz.coerceAtLeast(0)
            }
            i += 8 + sz.coerceAtLeast(0) + (sz and 1)
        }
        return -1 to 0
    }

    companion object {
        private const val TAG = "QuickReplyEngine"
    }
}
