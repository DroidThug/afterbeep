package dev.afterbeep.engine.bridge

import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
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
    private val socketOut: DataOutputStream,
    private val isInCall: () -> Boolean,
    private val onEnded: (String) -> Unit,
    private val log: (String) -> Unit,
) {
    private val active = AtomicBoolean(false)
    private val validEpoch = AtomicInteger(0)
    private val flushRequested = AtomicBoolean(false)

    private data class UplinkChunk(val epoch: Int, val pcm: ByteArray)
    private val uplinkQueue = ArrayBlockingQueue<UplinkChunk>(256)

    @Volatile private var savedAudio: SavedAudioState? = null
    @Volatile private var audioTrack: AudioTrack? = null
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null

    val isActive: Boolean get() = active.get()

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

    /** Instant barge-in cancellation: drops stale frames and signals playbackLoop to reset the track cleanly. */
    fun flushUplink(newEpoch: Int) {
        validEpoch.updateAndGet { max(it, newEpoch) }
        uplinkQueue.clear()
        flushRequested.set(true)
    }

    fun setLocalRxMuted(muted: Boolean) {
        savedAudio?.let { router.setLocalRxMuted(muted, it) }
    }

    fun setSyntheticRingMode(enabled: Boolean) {
        savedAudio?.let { router.setSyntheticRingMode(enabled, it) }
    }

    fun stopForTakeover() {
        stopStreams()
        savedAudio?.let { router.takeoverToLiveCall(it) }
        savedAudio = null
        onEnded("takeover")
    }

    fun stopAfterHangup(reason: String = "hangup_cmd") {
        stopStreams()
        router.restoreAfterHangup(savedAudio)
        savedAudio = null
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

    private fun openUplinkTrack(): AudioTrack {
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(BridgeProtocol.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val minBuf = AudioTrack.getMinBufferSize(
            BridgeProtocol.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufSize = max(minBuf * 4, 48000)
        val track = AudioTrack.Builder()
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
        val tx = router.findTelephonyTxDevice()
        val pref = tx != null && track.setPreferredDevice(tx)
        track.play()
        audioTrack = track
        log("uplink track opened preferred=$pref routed=${track.routedDevice?.type}")
        return track
    }

    private fun releaseTrack() {
        val t = audioTrack
        audioTrack = null
        if (t != null) {
            runCatching {
                if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.stop()
                t.release()
            }
        }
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
        var lastWriteMs = 0L
        var consecutiveDeadErrors = 0
        var nextTrackRetryMs = 0L
        try {
            while (active.get()) {
                if (flushRequested.getAndSet(false)) {
                    releaseTrack()
                    consecutiveDeadErrors = 0
                    nextTrackRetryMs = 0L
                }
                val chunk = uplinkQueue.poll(60, TimeUnit.MILLISECONDS)
                if (chunk == null) {
                    // Release idle in_call_music track after 700 ms so the HAL buffer finishes draining without clipping
                    if (audioTrack != null && System.currentTimeMillis() - lastWriteMs > 700) {
                        releaseTrack()
                    }
                    continue
                }
                if (chunk.epoch < validEpoch.get()) continue

                val now = System.currentTimeMillis()
                if (audioTrack == null && now < nextTrackRetryMs) {
                    continue
                }

                var track = audioTrack ?: openUplinkTrack()
                var offset = 0
                while (offset < chunk.pcm.size && active.get() && chunk.epoch >= validEpoch.get()) {
                    if (flushRequested.getAndSet(false)) {
                        releaseTrack()
                        consecutiveDeadErrors = 0
                        nextTrackRetryMs = 0L
                        break
                    }
                    val written = track.write(
                        chunk.pcm,
                        offset,
                        chunk.pcm.size - offset,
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
                    }
                    offset += written
                    lastWriteMs = System.currentTimeMillis()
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
