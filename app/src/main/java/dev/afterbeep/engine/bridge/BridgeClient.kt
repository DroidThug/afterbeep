package dev.afterbeep.engine.bridge

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.atomic.AtomicInteger

sealed interface BridgeEvent {
    data class CallRinging(val number: String) : BridgeEvent
    data object CallAnswered : BridgeEvent
    data class DownlinkPcm(val pcm: ByteArray) : BridgeEvent
    data class CallEnded(val reason: String) : BridgeEvent
}

/**
 * App-side client for the shell daemon's duplex PCM bridge.
 * Handles auto-reconnection, epoch-tagged uplink streaming, barge-in flushing,
 * Ear-Peek RX toggling, synthetic ring mode, and live call takeover.
 */
class BridgeClient {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val playbackEpoch = AtomicInteger(1)

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _events = MutableSharedFlow<BridgeEvent>(extraBufferCapacity = 128)
    val events: SharedFlow<BridgeEvent> = _events.asSharedFlow()

    @Volatile private var socket: LocalSocket? = null
    @Volatile private var out: DataOutputStream? = null
    private var loopJob: Job? = null

    val currentEpoch: Int get() = playbackEpoch.get()

    fun start() {
        if (loopJob?.isActive == true) return
        loopJob = scope.launch {
            while (isActive) {
                try {
                    val sock = LocalSocket()
                    sock.connect(LocalSocketAddress(BridgeProtocol.SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
                    socket = sock
                    out = DataOutputStream(BufferedOutputStream(sock.outputStream, 8192))
                    _connected.value = true
                    Log.i(TAG, "Connected to @${BridgeProtocol.SOCKET_NAME}")

                    val input = DataInputStream(BufferedInputStream(sock.inputStream, 8192))
                    while (isActive) {
                        val frame = BridgeProtocol.readFrame(input)
                        when (frame.op) {
                            BridgeProtocol.OP_CALL_RINGING ->
                                _events.tryEmit(BridgeEvent.CallRinging(String(frame.payload, Charsets.UTF_8)))
                            BridgeProtocol.OP_CALL_ANSWERED ->
                                _events.tryEmit(BridgeEvent.CallAnswered)
                            BridgeProtocol.OP_DOWNLINK_PCM ->
                                _events.tryEmit(BridgeEvent.DownlinkPcm(frame.payload))
                            BridgeProtocol.OP_CALL_ENDED ->
                                _events.tryEmit(BridgeEvent.CallEnded(String(frame.payload, Charsets.UTF_8)))
                        }
                    }
                } catch (t: Throwable) {
                    if (_connected.value) Log.i(TAG, "Bridge disconnected: ${t.message}")
                } finally {
                    _connected.value = false
                    out = null
                    runCatching { socket?.close() }
                    socket = null
                }
                delay(2000)
            }
        }
    }

    fun stop() {
        loopJob?.cancel()
        loopJob = null
        _connected.value = false
        out = null
        runCatching { socket?.close() }
        socket = null
    }

    fun answerCall(silenceLocal: Boolean = true) {
        send(BridgeProtocol.OP_CMD_ANSWER, payload = byteArrayOf(if (silenceLocal) 1 else 0))
    }

    fun sendUplinkPcm(pcm: ByteArray, epoch: Int = playbackEpoch.get()) {
        send(BridgeProtocol.OP_UPLINK_PCM, epoch = epoch, payload = pcm)
    }

    /** Increments playback epoch and immediately flushes the daemon's AudioTrack buffer (barge-in). */
    fun flushUplinkBargeIn(): Int {
        val next = playbackEpoch.incrementAndGet()
        send(BridgeProtocol.OP_CMD_FLUSH_UPLINK, epoch = next)
        return next
    }

    /** True = silently listen to caller on earpiece/BT while mic stays muted. */
    fun setEarPeek(enabled: Boolean) {
        send(BridgeProtocol.OP_CMD_PEEK_RX, payload = byteArrayOf(if (enabled) 1 else 0))
    }

    /** True = allow local speaker ringtone while keeping cellular voice downlink muted. */
    fun setSyntheticRingMode(enabled: Boolean) {
        send(BridgeProtocol.OP_CMD_RING_MODE, payload = byteArrayOf(if (enabled) 1 else 0))
    }

    fun takeoverLiveCall() {
        send(BridgeProtocol.OP_CMD_TAKEOVER)
    }

    fun hangup() {
        send(BridgeProtocol.OP_CMD_HANGUP)
    }

    private fun send(op: Byte, epoch: Int = 0, payload: ByteArray = BridgeProtocol.EMPTY) {
        val o = out ?: return
        runCatching { BridgeProtocol.writeFrame(o, op, epoch, payload) }
            .onFailure { Log.w(TAG, "Bridge send failed (op=$op): ${it.message}") }
    }

    companion object {
        private const val TAG = "AfterbeepBridge"
    }
}
