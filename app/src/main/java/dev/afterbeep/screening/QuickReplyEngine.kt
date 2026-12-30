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
    private val leadPadMsProvider: () -> Int = { 100 },
    private val comfortNoiseLsbProvider: () -> Int = { 4 },
    private val onUplink16k: ((ByteArray) -> Unit)? = null,
    private val onUplinkFlush: (() -> Unit)? = null,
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
    private val liveQueue = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
    private var liveDrainJob: Job? = null
    @Volatile private var liveEpoch: Int = 0
    @Volatile private var livePrevSample: Int = 0
    val isLiveQueueDraining: Boolean get() = liveDrainJob?.isActive == true || liveQueue.isNotEmpty()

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
        liveDrainJob?.cancel()
        liveDrainJob = null
        liveQueue.clear()
        livePrevSample = 0
        streaming.set(false)
        pendingSynth.values.forEach { it.complete(false) }
        pendingSynth.clear()
        runCatching { tts?.stop() }
        onUplinkFlush?.invoke()
        return bridge.flushUplinkBargeIn()
    }

    /**
     * Stateless continuous 2x linear upsampler (24 kHz -> 48 kHz) for live streaming audio.
     * Avoids per-chunk biquad resets, RMS pumping, and fade-in/out clicks.
     */
    fun enqueueLiveAudio24k(pcm24k: ByteArray, epoch: Int = bridge.currentEpoch) {
        val frames = pcm24k.size / 2
        if (frames <= 0) return
        if (epoch != liveEpoch) {
            liveQueue.clear()
            livePrevSample = 0
            liveEpoch = epoch
        }
        val out = ByteArray(frames * 4)
        var prev = livePrevSample
        var oi = 0
        for (i in 0 until frames) {
            val s = ((pcm24k[2 * i].toInt() and 0xff) or (pcm24k[2 * i + 1].toInt() shl 8)).toShort().toInt()
            val mid = (prev + s) / 2
            out[oi++] = (mid and 0xff).toByte()
            out[oi++] = ((mid ushr 8) and 0xff).toByte()
            out[oi++] = (s and 0xff).toByte()
            out[oi++] = ((s ushr 8) and 0xff).toByte()
            prev = s
        }
        livePrevSample = prev
        liveQueue.add(out)
        if (liveDrainJob?.isActive != true) {
            liveDrainJob = scope.launch {
                val frame = BridgeProtocol.UPLINK_FRAME_BYTES_20MS
                val ctx = currentCoroutineContext()
                try {
                    while (ctx.isActive) {
                        val next = liveQueue.poll() ?: break
                        val startNs = System.nanoTime()
                        var off = 0
                        var frameIdx = 0L
                        while (off < next.size && ctx.isActive) {
                            val end = min(off + frame, next.size)
                            val chunk = next.copyOfRange(off, end)
                            bridge.sendUplinkPcm(chunk, liveEpoch)
                            onUplink16k?.let { cb ->
                                val down = StereoWaveRecorder.downsample48kTo16k(chunk)
                                if (down.isNotEmpty()) cb(down)
                            }
                            off = end
                            frameIdx++
                            val targetNs = startNs + (frameIdx - 2).coerceAtLeast(0) * 20_000_000L
                            val sleepMs = (targetNs - System.nanoTime()) / 1_000_000L
                            if (sleepMs > 0) delay(sleepMs)
                        }
                    }
                } finally {
                    livePrevSample = 0
                }
            }
        }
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

    private suspend fun streamPcmPaced(pcm48k: ByteArray, epoch: Int) {
        val frame = BridgeProtocol.UPLINK_FRAME_BYTES_20MS
        val ctx = currentCoroutineContext()
        var off = 0
        val startNs = System.nanoTime()
        var frameIdx = 0L
        streaming.set(true)
        Log.i(TAG, "streamPcmPaced start bytes=${pcm48k.size} sr=${BridgeProtocol.UPLINK_SAMPLE_RATE} epoch=$epoch")
        try {
            while (off < pcm48k.size && ctx.isActive) {
                val end = min(off + frame, pcm48k.size)
                val chunk = pcm48k.copyOfRange(off, end)
                bridge.sendUplinkPcm(chunk, epoch)
                onUplink16k?.let { cb ->
                    val down = StereoWaveRecorder.downsample48kTo16k(chunk)
                    if (down.isNotEmpty()) cb(down)
                }
                off = end
                frameIdx++
                // Pace strictly to wall clock (20 ms per frame, 80 ms initial prefill to absorb TCP jitter)
                val targetNs = startNs + (frameIdx - 4).coerceAtLeast(0) * 20_000_000L
                val sleepMs = (targetNs - System.nanoTime()) / 1_000_000L
                if (sleepMs > 0) delay(sleepMs)
            }
        } finally {
            streaming.set(false)
            Log.i(TAG, "streamPcmPaced done sent=$off/${pcm48k.size} frames=$frameIdx epoch=$epoch")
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
        return normalizeToUplink48kMono(raw, srcRate, srcCh, audioFormat, bitsPerSample)
    }

    private fun normalizeToUplink48kMono(
        pcmBytes: ByteArray,
        srcRate: Int,
        srcCh: Int,
        audioFormat: Int = 1,
        bitsPerSample: Int = 16,
        includeLeadPad: Boolean = true,
    ): ByteArray {
        val targetRate = BridgeProtocol.UPLINK_SAMPLE_RATE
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

        val filtered = if (srcRate > targetRate) {
            lowPassHann(mono, srcRate, cutoffHz = targetRate * 0.45)
        } else {
            mono
        }

        val resampled = if (srcRate == targetRate) {
            filtered
        } else {
            // Catmull-Rom cubic interpolation (preserves high-frequency crispness on 24k -> 48k / 22.05k -> 48k)
            val outLen = ((filtered.size.toLong() * targetRate) / srcRate).toInt().coerceAtLeast(1)
            val arr = ShortArray(outLen)
            val ratio = srcRate.toDouble() / targetRate.toDouble()
            val last = filtered.lastIndex
            for (i in 0 until outLen) {
                val pos = i * ratio
                val idx = pos.toInt()
                val t = pos - idx
                val p0 = filtered[(idx - 1).coerceIn(0, last)].toDouble()
                val p1 = filtered[idx.coerceIn(0, last)].toDouble()
                val p2 = filtered[(idx + 1).coerceIn(0, last)].toDouble()
                val p3 = filtered[(idx + 2).coerceIn(0, last)].toDouble()
                val t2 = t * t
                val t3 = t2 * t
                val v = 0.5 * (
                    (2.0 * p1) +
                        (-p0 + p2) * t +
                        (2.0 * p0 - 5.0 * p1 + 4.0 * p2 - p3) * t2 +
                        (-p0 + 3.0 * p1 - 3.0 * p2 + p3) * t3
                    )
                arr[i] = v.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            arr
        }

        val mastered = masterVoiceForTelephony(resampled, targetRate, includeLeadPad)
        val out = ByteArray(mastered.size * 2)
        for (i in mastered.indices) {
            val s = mastered[i].toInt()
            out[2 * i] = (s and 0xff).toByte()
            out[2 * i + 1] = ((s ushr 8) and 0xff).toByte()
        }
        return out
    }

    /**
     * Broadcast/telephony voice mastering chain for AMR-WB / EVS vocoders:
     *  1) 100 Hz 2nd-order Butterworth high-pass filter (removes sub-bass rumble that wastes bits & triggers AGC pumping)
     *  2) Gentle +2.0 dB peaking EQ at 3.2 kHz (Q=1.0) for consonant clarity
     *  3) Light RMS normalization toward -14 dBFS with soft-knee tanh limiting at -1.5 dBFS
     */
    private fun masterVoiceForTelephony(samples: ShortArray, sampleRate: Int, includeLeadPad: Boolean = true): ShortArray {
        if (samples.isEmpty()) return samples

        // 1) Audio EQ Cookbook 2nd-order Butterworth high-pass: f0=100 Hz, Q=0.7071
        val hpW0 = 2.0 * Math.PI * 100.0 / sampleRate.toDouble()
        val hpCos = kotlin.math.cos(hpW0)
        val hpAlpha = kotlin.math.sin(hpW0) / (2.0 * 0.70710678)
        val hpA0 = 1.0 + hpAlpha
        val hpB0 = ((1.0 + hpCos) / 2.0) / hpA0
        val hpB1 = (-(1.0 + hpCos)) / hpA0
        val hpB2 = ((1.0 + hpCos) / 2.0) / hpA0
        val hpA1 = (-2.0 * hpCos) / hpA0
        val hpA2 = (1.0 - hpAlpha) / hpA0
        var hx1 = 0.0
        var hx2 = 0.0
        var hy1 = 0.0
        var hy2 = 0.0

        // 2) Audio EQ Cookbook peaking bell: f0=3200 Hz, Q=1.0, gain=+2.0 dB
        val w0 = 2.0 * Math.PI * 3200.0 / sampleRate.toDouble()
        val aLin = Math.pow(10.0, 2.0 / 40.0)
        val alphaEq = kotlin.math.sin(w0) / (2.0 * 1.0)
        val cosW0 = kotlin.math.cos(w0)
        val a0 = 1.0 + alphaEq / aLin
        val b0 = (1.0 + alphaEq * aLin) / a0
        val b1 = (-2.0 * cosW0) / a0
        val b2 = (1.0 - alphaEq * aLin) / a0
        val a1 = (-2.0 * cosW0) / a0
        val a2 = (1.0 - alphaEq / aLin) / a0
        var x1 = 0.0
        var x2 = 0.0
        var y1 = 0.0
        var y2 = 0.0

        val proc = DoubleArray(samples.size)
        var sumSq = 0.0
        for (i in samples.indices) {
            val x = samples[i].toDouble()
            val hp = hpB0 * x + hpB1 * hx1 + hpB2 * hx2 - hpA1 * hy1 - hpA2 * hy2
            hx2 = hx1
            hx1 = x
            hy2 = hy1
            hy1 = hp

            val eq = b0 * hp + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = hp
            y2 = y1
            y1 = eq

            proc[i] = eq
            sumSq += eq * eq
        }

        // 3) RMS normalize toward -14 dBFS with soft-knee tanh ceiling at ~-1.5 dBFS
        //    plus 100 ms leading silence pad (wakes modem DTX/AGC gate before the first consonant)
        //    and gentle 5 ms fade-in / 10 ms fade-out to prevent edge pops.
        val rms = kotlin.math.sqrt(sumSq / proc.size)
        val targetRms = 6500.0 // ~-14 dBFS
        val gain = if (rms < 200.0) 1.0 else (targetRms / rms).coerceIn(0.8, 3.0)
        val ceiling = 27500.0 // ~-1.5 dBFS
        val knee = 23000.0
        val headroom = ceiling - knee

        val padMs = if (includeLeadPad) leadPadMsProvider().coerceIn(0, 300) else 0
        val noiseAmp = comfortNoiseLsbProvider().coerceIn(0, 64)
        val leadPad = (sampleRate * padMs) / 1000
        val fadeIn = (sampleRate * 5) / 1000   // 5 ms fade-in
        val fadeOut = (sampleRate * 10) / 1000 // 10 ms fade-out

        val out = ShortArray(leadPad + proc.size)
        // Soft low-passed VAD wake-up ramp inside the pre-speech lead pad (~-46 dBFS peak, ramping smoothly
        // into the first consonant) so cellular/WebRTC DTX opens 1–2 frames early without raising idle hiss.
        // Uses comfortNoiseLsb as a multiplier floor if set above default (keeps 0 = pure digital silence).
        if (noiseAmp > 0 && leadPad > 0) {
            var ditherSeed = 0x13579BDF
            var lp = 0.0
            // 1-pole LP (0.85/0.15) attenuates uniform white-noise RMS by ~0.1645x,
            // so wakePeak = 800.0 lands right at ~-48 dBFS RMS at the end of the ramp.
            val wakePeak = kotlin.math.max(noiseAmp.toDouble() * 6.0, 800.0)
            for (i in 0 until leadPad) {
                ditherSeed = ditherSeed * 1664525 + 1013904223
                val white = (((ditherSeed ushr 16) and 0x7FFF) / 16384.0) - 1.0 // -1..+1
                lp = lp * 0.85 + white * 0.15 // gentle low-pass ("pinkish", soft & non-harsh)
                val t = i.toDouble() / leadPad.toDouble()
                val env = t * t // smooth quadratic fade-in from 0 -> wakePeak
                out[i] = (lp * wakePeak * env).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }
        for (i in proc.indices) {
            var v = proc[i] * gain
            if (i < fadeIn) v *= (i.toDouble() / fadeIn)
            else if (i >= proc.size - fadeOut) v *= ((proc.size - 1 - i).toDouble() / fadeOut).coerceAtLeast(0.0)
            val absV = kotlin.math.abs(v)
            val limited = if (absV <= knee) {
                v
            } else {
                val sign = if (v >= 0.0) 1.0 else -1.0
                sign * (knee + headroom * kotlin.math.tanh((absV - knee) / headroom))
            }
            out[leadPad + i] = limited.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    /** Gentle low-pass FIR filter (used only if source exceeds 48 kHz). */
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
