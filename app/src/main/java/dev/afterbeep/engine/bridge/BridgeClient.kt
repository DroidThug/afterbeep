package dev.afterbeep.engine.bridge

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

sealed interface BridgeEvent {
    data class CallRinging(
        val number: String,
        val manualOffer: Boolean = false,
        val voicemailMode: Boolean = false,
    ) : BridgeEvent
    data object CallAnswered : BridgeEvent
    data class DownlinkPcm(val pcm: ByteArray) : BridgeEvent
    data class CallEnded(val reason: String) : BridgeEvent
    data class UplinkDrained(val epoch: Int) : BridgeEvent
}

/**
 * App-side client for the shell daemon's loopback TCP duplex PCM bridge.
 * Reads port + auth token from bridge.json, authenticates with OP_AUTH, and handles
 * auto-reconnection, epoch-tagged uplink streaming, barge-in flushing, Ear-Peek RX,
 * synthetic ring mode, and live call takeover.
 */
class BridgeClient(private val dataDir: File) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val playbackEpoch = AtomicInteger(1)
    private val connectionGen = AtomicInteger(0)

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _controlEvents = MutableSharedFlow<BridgeEvent>(extraBufferCapacity = 32)
    val controlEvents: SharedFlow<BridgeEvent> = _controlEvents.asSharedFlow()

    private val _downlinkPcm = MutableSharedFlow<ByteArray>(
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val downlinkPcm: SharedFlow<ByteArray> = _downlinkPcm.asSharedFlow()

    @Volatile private var socket: Socket? = null
    @Volatile private var out: DataOutputStream? = null
    private var loopJob: Job? = null

    val currentEpoch: Int get() = playbackEpoch.get()

    fun start() {
        if (loopJob?.isActive == true) return
        loopJob = scope.launch {
            var lastErrLog = 0L
            while (isActive) {
                try {
                    val infoFile = File(dataDir, BridgeProtocol.BRIDGE_INFO_FILE)
                    if (!infoFile.exists()) {
                        delay(1500)
                        continue
                    }
                    val info = JSONObject(infoFile.readText())
                    val port = info.optInt("port", 0)
                    val token = info.optString("token", "")
                    if (port <= 0 || token.isEmpty()) {
                        delay(1500)
                        continue
                    }

                    val sock = Socket()
                    sock.tcpNoDelay = true
                    sock.connect(InetSocketAddress("127.0.0.1", port), 3000)
                    sock.soTimeout = 3000
                    val output = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 8192))
                    val input = DataInputStream(BufferedInputStream(sock.getInputStream(), 8192))

                    BridgeProtocol.writeFrame(output, BridgeProtocol.OP_AUTH, 0, token.toByteArray(Charsets.UTF_8))
                    val ack = BridgeProtocol.readFrame(input)
                    if (ack.op != BridgeProtocol.OP_PONG) {
                        sock.close()
                        throw IllegalStateException("Unexpected bridge auth ack: ${ack.op}")
                    }
                    sock.soTimeout = 0
                    if (!isActive) {
                        sock.close()
                        break
                    }
                    connectionGen.incrementAndGet()
                    socket = sock
                    out = output
                    _connected.value = true
                    Log.i(TAG, "Connected & authenticated to 127.0.0.1:$port")

                    while (isActive) {
                        val frame = BridgeProtocol.readFrame(input)
                        when (frame.op) {
                            BridgeProtocol.OP_CALL_RINGING ->
                                _controlEvents.tryEmit(
                                    BridgeEvent.CallRinging(
                                        number = String(frame.payload, Charsets.UTF_8),
                                        manualOffer = frame.epoch == BridgeProtocol.RING_MODE_MANUAL_OFFER,
                                        voicemailMode = frame.epoch == BridgeProtocol.RING_MODE_VOICEMAIL,
                                    )
                                )
                            BridgeProtocol.OP_CALL_ANSWERED ->
                                _controlEvents.tryEmit(BridgeEvent.CallAnswered)
                            BridgeProtocol.OP_DOWNLINK_PCM ->
                                _downlinkPcm.tryEmit(frame.payload)
                            BridgeProtocol.OP_CALL_ENDED ->
                                _controlEvents.tryEmit(BridgeEvent.CallEnded(String(frame.payload, Charsets.UTF_8)))
                            BridgeProtocol.OP_UPLINK_DRAINED ->
                                _controlEvents.tryEmit(BridgeEvent.UplinkDrained(frame.epoch))
                        }
                    }
                } catch (t: Throwable) {
                    val now = System.currentTimeMillis()
                    if (_connected.value || now - lastErrLog > 15_000L) {
                        Log.w(TAG, "Bridge connect/read failed: ${t.javaClass.simpleName}: ${t.message}")
                        lastErrLog = now
                    }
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

    /** True = mute physical mic (default during screening), false = chime in live without ending screening. */
    fun setMicMuted(muted: Boolean) {
        send(BridgeProtocol.OP_CMD_MIC_MUTE, payload = byteArrayOf(if (muted) 1 else 0))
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

    /** Asks uid 2000 daemon to flip the most recent answered Call Log row for [number] to missed (type=3). */
    fun markCallAsMissed(number: String) {
        val clean = number.trim()
        if (clean.isEmpty()) return
        send(BridgeProtocol.OP_CMD_MARK_MISSED, payload = clean.toByteArray(Charsets.UTF_8))
    }

    /** Asks uid 2000 daemon to place an outbound call to [number] and attach the duplex bridge when active. */
    fun placeOutboundCall(number: String) {
        val clean = number.trim()
        if (clean.isEmpty()) return
        send(BridgeProtocol.OP_CMD_PLACE_CALL, payload = clean.toByteArray(Charsets.UTF_8))
    }

    private val sendExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "bridge-client-tx").apply { isDaemon = true }
    }

    private fun send(op: Byte, epoch: Int = 0, payload: ByteArray = BridgeProtocol.EMPTY) {
        val gen = connectionGen.get()
        sendExecutor.execute {
            if (gen != connectionGen.get()) return@execute
            if (op == BridgeProtocol.OP_UPLINK_PCM && epoch < playbackEpoch.get()) return@execute
            val o = out ?: return@execute
            runCatching { BridgeProtocol.writeFrame(o, op, epoch, payload) }
                .onFailure { Log.w(TAG, "Bridge send failed (op=$op): ${it.message}") }
        }
    }

    companion object {
        private const val TAG = "AfterbeepBridge"
    }
}
