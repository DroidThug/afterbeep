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
 * Keeps AudioRecord (VOICE_DOWNLINK) and AudioTrack (TYPE_TELEPHONY -> in_call_music) open
 * concurrently for real-time transcription, <120ms barge-in flushing, Ear-Peek, and live takeover.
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

        val track = buildUplinkTrack()
        audioTrack = track
        track.play()

        captureThread = Thread(::captureLoop, "bridge-rx").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        playbackThread = Thread({ playbackLoop(track) }, "bridge-tx").apply {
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

    /** Instant barge-in cancellation: drops stale frames and flushes AudioTrack HAL buffer. */
    fun flushUplink(newEpoch: Int) {
        validEpoch.updateAndGet { max(it, newEpoch) }
        uplinkQueue.clear()
        flushRequested.set(true)
        runCatching {
            audioTrack?.let { t ->
                if (t.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    t.pause()
                    t.flush()
                    t.play()
                }
            }
        }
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
        runCatching {
            audioTrack?.let {
                it.pause()
                it.flush()
                it.stop()
                it.release()
            }
        }
        audioTrack = null
    }

    private fun buildUplinkTrack(): AudioTrack {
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
        val bufSize = max(minBuf * 2, BridgeProtocol.FRAME_BYTES_20MS * 4)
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
        router.findTelephonyTxDevice()?.let { track.setPreferredDevice(it) }
        return track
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
                // Cleanly restore audio on caller hangup
                stopAfterHangup("caller_hangup")
            }
        }
    }

    private fun playbackLoop(track: AudioTrack) {
        try {
            while (active.get()) {
                val chunk = uplinkQueue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                if (chunk.epoch < validEpoch.get()) continue
                if (flushRequested.getAndSet(false)) continue

                var offset = 0
                while (offset < chunk.pcm.size && active.get() && chunk.epoch >= validEpoch.get()) {
                    val written = track.write(
                        chunk.pcm,
                        offset,
                        chunk.pcm.size - offset,
                        AudioTrack.WRITE_BLOCKING,
                    )
                    if (written < 0) {
                        log("AudioTrack write error: $written")
                        break
                    }
                    offset += written
                }
            }
        } catch (_: InterruptedException) {
            // normal shutdown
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
