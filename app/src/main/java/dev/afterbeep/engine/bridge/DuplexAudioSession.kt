package dev.afterbeep.engine.bridge

import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import java.io.DataOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * Full-duplex audio session running inside the shell-uid daemon for a single screened call.
 *
 * Keeps AudioRecord (VOICE_DOWNLINK) open for the whole call, and lazily opens/releases the
 * Qualcomm in_call_music AudioTrack (TYPE_TELEPHONY) per utterance (and recreates automatically
 * on ERROR_DEAD_OBJECT / -6) so pause/flush or idle starvation never kills the HAL session.
 */
class DuplexAudioSession(
    private val router: AudioRouter,
    @Volatile private var socketOut: DataOutputStream,
    private val isInCall: () -> Boolean,
    private val onEnded: (String) -> Unit,
    private val log: (String) -> Unit,
) {
    private val active = AtomicBoolean(false)
    private val ended = AtomicBoolean(false)
    private val validEpoch = AtomicInteger(0)
    private val flushRequested = AtomicBoolean(false)
    private val routeLost = AtomicBoolean(false)
    private val trackLock = Any()

    private data class UplinkChunk(val epoch: Int, val pcm: ByteArray)
    private val uplinkQueue = ArrayBlockingQueue<UplinkChunk>(256)

    @Volatile private var savedAudio: SavedAudioState? = null
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var routingListener: AudioRouting.OnRoutingChangedListener? = null
    @Volatile private var awaitingRouteGate = false
    @Volatile private var totalWrittenFrames = 0L
    @Volatile private var writtenSpeechFrames = 0L
    @Volatile private var lastSpeechEndFrame = 0L
    @Volatile private var lastSpeechEpoch = 0
    @Volatile private var speechPendingEmit = false
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null

    val isActive: Boolean get() = active.get()

    fun updateSocketOut(newOut: DataOutputStream) {
        socketOut = newOut
    }

    fun start(silenceLocal: Boolean) {
        if (!active.compareAndSet(false, true)) return
        savedAudio = router.enterScreeningMode(silenceLocal)

        captureThread = Thread(::captureLoop, "bridge-rx").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        playbackThread = Thread(::playbackLoop, "bridge-tx").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun enqueueUplink(epoch: Int, pcm: ByteArray) {
        if (!active.get() || epoch < validEpoch.get()) return
        while (!uplinkQueue.offer(UplinkChunk(epoch, pcm))) {
            uplinkQueue.poll()
        }
    }

    /** Instant barge-in cancellation: drops stale frames and signals playbackLoop to clear safely without pause/flush. */
    fun flushUplink(newEpoch: Int) {
        validEpoch.updateAndGet { max(it, newEpoch) }
        uplinkQueue.clear()
        flushRequested.set(true)
        if (speechPendingEmit) {
            val rem = pendingSpeechMs()
            speechPendingEmit = false
            emitUplinkDrained(lastSpeechEpoch, rem)
        }
    }

    private fun emitUplinkDrained(epoch: Int, remainingMs: Long) {
        log("OP_UPLINK_DRAINED epoch=$epoch pendingMs=$remainingMs")
        runCatching {
            BridgeProtocol.writeFrame(socketOut, BridgeProtocol.OP_UPLINK_DRAINED, epoch)
        }
    }

    fun pendingSpeechMs(): Long {
        val t = audioTrack ?: return 0L
        if (!speechPendingEmit) return 0L
        val head = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        return max(0L, (lastSpeechEndFrame - head) * 1000L / BridgeProtocol.UPLINK_SAMPLE_RATE)
    }

    fun setLocalRxMuted(muted: Boolean) {
        savedAudio?.let { router.setLocalRxMuted(muted, it) }
    }

    fun setMicMuted(muted: Boolean) {
        router.setMicMuted(muted)
    }

    fun setSyntheticRingMode(enabled: Boolean) {
        savedAudio?.let { router.setSyntheticRingMode(enabled, it) }
    }

    fun stopForTakeover() {
        if (!ended.compareAndSet(false, true)) return
        stopStreams()
        val saved = savedAudio
        savedAudio = null
        saved?.let { router.takeoverToLiveCall(it) }
        onEnded("takeover")
    }

    fun stopAfterHangup(reason: String = "hangup_cmd") {
        if (!ended.compareAndSet(false, true)) return
        stopStreams()
        val saved = savedAudio
        savedAudio = null
        router.restoreAfterHangup(saved)
        onEnded(reason)
    }

    private fun stopStreams() {
        if (!active.compareAndSet(true, false)) return
        uplinkQueue.clear()
        val me = Thread.currentThread()
        captureThread?.let { if (it !== me) { it.interrupt(); runCatching { it.join(500) } } }
        playbackThread?.let { if (it !== me) { it.interrupt(); runCatching { it.join(500) } } }
        releaseTrack()
    }

    private fun openUplinkTrack(): AudioTrack? {
        synchronized(trackLock) {
            audioTrack?.let { return it }
            if (!active.get()) return null
            // incall_music_uplink on OnePlus 11 (SM8550 kalama) natively runs at 48 kHz CHANNEL_OUT_STEREO (0x0003)
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(BridgeProtocol.UPLINK_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            val minBuf = AudioTrack.getMinBufferSize(
                BridgeProtocol.UPLINK_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                log("AudioTrack.getMinBufferSize invalid: $minBuf")
                return null
            }
            // ~160 ms at 48 kHz stereo (3840 bytes = 20 ms) — snappy barge-in without underruns
            val bufSize = max(minBuf * 2, BridgeProtocol.UPLINK_FRAME_BYTES_20MS * 2 * 8)
            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(fmt)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(bufSize)
                    .build()
            } catch (t: Throwable) {
                log("openUplinkTrack build failed: $t")
                return null
            }
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                log("openUplinkTrack not initialized (state=${track.state})")
                runCatching { track.release() }
                return null
            }
            val tx = router.findTelephonyTxDevice()
            val pref = tx != null && track.setPreferredDevice(tx)
            track.play()
            val listener = AudioRouting.OnRoutingChangedListener { routing ->
                val devType = routing?.routedDevice?.type
                if (active.get() && !awaitingRouteGate && devType != null && devType != AudioDeviceInfo.TYPE_TELEPHONY) {
                    log("uplink route LOST -> deviceType=$devType (expected TYPE_TELEPHONY=18)")
                    routeLost.set(true)
                }
            }
            track.addOnRoutingChangedListener(listener, null)
            routingListener = listener
            routeLost.set(false)
            awaitingRouteGate = true
            totalWrittenFrames = 0L
            writtenSpeechFrames = 0L
            lastSpeechEndFrame = 0L
            speechPendingEmit = false
            audioTrack = track
            log("uplink track opened 48k stereo preferred=$pref routed=${track.routedDevice?.type}")
            return track
        }
    }

    private fun releaseTrack() {
        val pair = synchronized(trackLock) {
            val prev = audioTrack
            val prevListener = routingListener
            audioTrack = null
            routingListener = null
            awaitingRouteGate = false
            speechPendingEmit = false
            prev to prevListener
        }
        val t = pair.first
        val l = pair.second
        if (t != null) {
            runCatching { if (l != null) t.removeOnRoutingChangedListener(l) }
            runCatching {
                if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.stop()
                t.release()
            }
        }
    }

    private fun monoToStereo(mono: ByteArray): ByteArray {
        val samples = mono.size / 2
        val stereo = ByteArray(samples * 4)
        var si = 0
        var di = 0
        while (si + 1 < mono.size) {
            val lo = mono[si]
            val hi = mono[si + 1]
            stereo[di] = lo
            stereo[di + 1] = hi
            stereo[di + 2] = lo
            stereo[di + 3] = hi
            si += 2
            di += 4
        }
        return stereo
    }

    private fun captureLoop() {
        val minBuf = AudioRecord.getMinBufferSize(
            BridgeProtocol.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val rec = AudioRecord.Builder()
            .setContext(ShellAttributionContext())
            .setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(BridgeProtocol.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            .setBufferSizeInBytes(max(minBuf * 2, BridgeProtocol.FRAME_BYTES_20MS * 8))
            .build()

        val buf = ByteArray(BridgeProtocol.FRAME_BYTES_20MS)
        var lastCallCheck = 0L
        var callerHungUp = false
        try {
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                log("AudioRecord failed to initialize (state=${rec.state})")
                return
            }
            rec.startRecording()
            while (active.get()) {
                val n = rec.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                if (n > 0) {
                    BridgeProtocol.writeFrame(socketOut, BridgeProtocol.OP_DOWNLINK_PCM, 0, buf, n)
                } else if (n < 0) {
                    log("AudioRecord read error: $n")
                    break
                }
                val now = System.currentTimeMillis()
                if (now - lastCallCheck > 400) {
                    lastCallCheck = now
                    if (!isInCall()) {
                        callerHungUp = true
                        break
                    }
                }
            }
        } catch (t: Throwable) {
            if (active.get()) log("captureLoop ended: $t")
        } finally {
            runCatching { rec.stop(); rec.release() }
            if (callerHungUp && active.get()) {
                stopAfterHangup("caller_hangup")
            }
        }
    }

    private fun playbackLoop() {
        var consecutiveDeadErrors = 0
        var nextTrackRetryMs = 0L
        // 20 ms stereo comfort-noise keepalive frame (48 kHz * 0.02 s * 2 ch * 2 bytes = 3840 bytes).
        // Advances LCG per frame (no 50 Hz periodicity even at higher comfort-noise floors) so the
        // Qualcomm EVS/AMR-WB modem DTX/VAD gate stays warm.
        val comfortNoiseBuf = ByteArray(BridgeProtocol.UPLINK_FRAME_BYTES_20MS * 2)
        val noiseAmp = router.comfortNoiseLsb().coerceIn(0, 64)
        var noiseSeed = 0x5A3C1E9D
        fun fillComfortNoiseFrame(): ByteArray {
            if (noiseAmp <= 0) {
                comfortNoiseBuf.fill(0)
                return comfortNoiseBuf
            }
            val span = noiseAmp * 2 + 1
            var i = 0
            while (i + 3 < comfortNoiseBuf.size) {
                noiseSeed = noiseSeed * 1664525 + 1013904223
                val s = ((noiseSeed ushr 16) and 0x7FFF) % span - noiseAmp
                val lo = (s and 0xff).toByte()
                val hi = ((s ushr 8) and 0xff).toByte()
                comfortNoiseBuf[i] = lo; comfortNoiseBuf[i + 1] = hi
                comfortNoiseBuf[i + 2] = lo; comfortNoiseBuf[i + 3] = hi
                i += 4
            }
            return comfortNoiseBuf
        }
        try {
            while (active.get()) {
                if (flushRequested.getAndSet(false)) {
                    // Drain stale queued audio cleanly without tearing down the HAL track
                    uplinkQueue.clear()
                }
                if (routeLost.getAndSet(false)) {
                    consecutiveDeadErrors++
                    val backoffMs = minOf(1000L, 150L shl (consecutiveDeadErrors - 1).coerceAtMost(3))
                    nextTrackRetryMs = System.currentTimeMillis() + backoffMs
                    log("uplink routeLost x$consecutiveDeadErrors -> releaseTrack + backoff ${backoffMs}ms")
                    releaseTrack()
                    continue
                }
                val activeTrack = audioTrack
                if (activeTrack != null && speechPendingEmit) {
                    val head = activeTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    if (head >= lastSpeechEndFrame) {
                        val rem = pendingSpeechMs()
                        val drainedEpoch = lastSpeechEpoch
                        speechPendingEmit = false
                        emitUplinkDrained(drainedEpoch, rem)
                    }
                }
                val now = System.currentTimeMillis()
                if (audioTrack == null && now < nextTrackRetryMs) {
                    Thread.sleep(minOf(40L, nextTrackRetryMs - now))
                    continue
                }
                val chunk = uplinkQueue.poll(20, TimeUnit.MILLISECONDS)
                val stereo = if (chunk == null) {
                    // Only write keepalive comfort noise once the track is open (no premature open before first utterance)
                    if (audioTrack == null) continue
                    fillComfortNoiseFrame()
                } else {
                    if (chunk.epoch < validEpoch.get()) continue
                    monoToStereo(chunk.pcm)
                }

                val track = audioTrack ?: openUplinkTrack()
                if (track == null) {
                    consecutiveDeadErrors++
                    val backoffMs = minOf(1000L, 150L shl (consecutiveDeadErrors - 1).coerceAtMost(3))
                    nextTrackRetryMs = System.currentTimeMillis() + backoffMs
                    log("openUplinkTrack failed x$consecutiveDeadErrors -> backoff ${backoffMs}ms")
                    continue
                }
                // Gate first real speech chunk on TYPE_TELEPHONY routing (write zeroed 10 ms silence frames up to 400 ms)
                if (chunk != null && awaitingRouteGate) {
                    val gateDeadline = System.currentTimeMillis() + 400L
                    val silence10msBytes = BridgeProtocol.UPLINK_FRAME_BYTES_20MS // 1920 B = 10 ms stereo @ 48 kHz
                    val zeroGate10ms = ByteArray(silence10msBytes)
                    var routedOk = track.routedDevice?.type == AudioDeviceInfo.TYPE_TELEPHONY
                    while (!routedOk && active.get() && !routeLost.get() && System.currentTimeMillis() < gateDeadline) {
                        val w = track.write(zeroGate10ms, 0, silence10msBytes, AudioTrack.WRITE_BLOCKING)
                        if (w < 0) break
                        totalWrittenFrames += w / 4L
                        routedOk = track.routedDevice?.type == AudioDeviceInfo.TYPE_TELEPHONY
                    }
                    if (!routedOk) {
                        consecutiveDeadErrors++
                        val backoffMs = minOf(1000L, 150L shl (consecutiveDeadErrors - 1).coerceAtMost(3))
                        nextTrackRetryMs = System.currentTimeMillis() + backoffMs
                        log("uplink route gate TIMEOUT (routed=${track.routedDevice?.type}) x$consecutiveDeadErrors -> backoff ${backoffMs}ms")
                        releaseTrack()
                        continue
                    }
                    awaitingRouteGate = false
                    log("uplink route gate READY routed=${track.routedDevice?.type}")
                }
                var offset = 0
                val chunkEpoch = chunk?.epoch
                while (offset < stereo.size && active.get() && !routeLost.get() && (chunkEpoch == null || chunkEpoch >= validEpoch.get())) {
                    if (flushRequested.getAndSet(false)) {
                        uplinkQueue.clear()
                        break
                    }
                    val written = track.write(
                        stereo,
                        offset,
                        stereo.size - offset,
                        AudioTrack.WRITE_BLOCKING,
                    )
                    if (written == AudioTrack.ERROR_DEAD_OBJECT) {
                        consecutiveDeadErrors++
                        val backoffMs = minOf(1000L, 150L shl (consecutiveDeadErrors - 1).coerceAtMost(3))
                        nextTrackRetryMs = System.currentTimeMillis() + backoffMs
                        log("AudioTrack DEAD_OBJECT (-6) x$consecutiveDeadErrors -> backoff ${backoffMs}ms before reopen")
                        releaseTrack()
                        break
                    }
                    if (written < 0) {
                        consecutiveDeadErrors++
                        val backoffMs = minOf(1000L, 150L shl (consecutiveDeadErrors - 1).coerceAtMost(3))
                        nextTrackRetryMs = System.currentTimeMillis() + backoffMs
                        log("AudioTrack write error: $written x$consecutiveDeadErrors -> backoff ${backoffMs}ms")
                        releaseTrack()
                        break
                    }
                    if (written > 0) {
                        consecutiveDeadErrors = 0
                        nextTrackRetryMs = 0L
                        val frames = written / 4L // stereo PCM16 = 4 bytes/frame
                        totalWrittenFrames += frames
                        if (chunkEpoch != null) {
                            writtenSpeechFrames += frames
                            // Track exact HAL playbackHeadPosition watermark for OP_UPLINK_DRAINED
                            lastSpeechEndFrame = totalWrittenFrames
                            lastSpeechEpoch = chunkEpoch
                            speechPendingEmit = true
                        }
                    }
                    offset += written
                }
            }
        } catch (_: InterruptedException) {
            // normal shutdown
        } finally {
            releaseTrack()
        }
    }

    private class ShellAttributionContext : ContextWrapper(null) {
        override fun getPackageName(): String = "com.android.shell"
        override fun getOpPackageName(): String = "com.android.shell"
        override fun getAttributionTag(): String? = null
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(Process.myUid()).setPackageName("com.android.shell").build()
        override fun getDeviceId(): Int = 0
        override fun getApplicationContext(): Context = this
    }
}
