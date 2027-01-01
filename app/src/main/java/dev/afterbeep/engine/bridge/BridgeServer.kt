package dev.afterbeep.engine.bridge

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Shell-side loopback TCP server bridging the privileged uid 2000 engine
 * with the main Android app process.
 *
 * Uses 127.0.0.1 on an ephemeral port (avoids Android 17 SELinux denial on untrusted_app -> shell
 * Unix domain sockets) and authenticates every peer with a per-launch 256-bit random token written
 * to the app's scoped external files directory (bridge.json).
 */
class BridgeServer(
    private val dataDir: File,
    private val expectedAppUid: Int,
    private val router: AudioRouter,
    private val acceptCall: () -> Unit,
    private val endCall: () -> Unit,
    private val isInCall: () -> Boolean,
    private val isRinging: () -> Boolean,
    private val waitForInCallMode: () -> Unit,
    private val log: (String) -> Unit,
    private val markCallMissed: (String) -> Unit = {},
    private val placeCall: (String) -> Unit = {},
) {
    private val running = AtomicBoolean(false)
    private val clientSocket = AtomicReference<Socket?>(null)
    private val clientOut = AtomicReference<DataOutputStream?>(null)
    private val activeSession = AtomicReference<DuplexAudioSession?>(null)
    private val answeringInProgress = AtomicBoolean(false)
    private val callDoneLatch = AtomicReference<CountDownLatch?>(null)
    private val authTokenBytes: ByteArray = generateToken().toByteArray(Charsets.UTF_8)

    @Volatile private var serverSocket: ServerSocket? = null

    val isClientConnected: Boolean get() = clientOut.get() != null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Thread(::acceptLoop, "bridge-server").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        closeClient()
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { File(dataDir, BridgeProtocol.BRIDGE_INFO_FILE).delete() }
    }

    /**
     * Hands an incoming call to the connected app for live screening.
     * Blocks until the call ends, is taken over live, or the client disconnects.
     * Returns true if the app handled the call; false if no client was connected.
     */
    @JvmOverloads
    fun handleIncomingCall(
        number: String,
        ringMode: Int = BridgeProtocol.RING_MODE_AUTO,
    ): Boolean {
        val out = clientOut.get() ?: return false
        val latch = CountDownLatch(1)
        callDoneLatch.set(latch)
        try {
            BridgeProtocol.writeFrame(out, BridgeProtocol.OP_CALL_RINGING, ringMode, number.toByteArray(Charsets.UTF_8))
            while (latch.count > 0) {
                if (activeSession.get() == null && !answeringInProgress.get() && !isRinging() && !isInCall()) {
                    runCatching {
                        BridgeProtocol.writeFrame(out, BridgeProtocol.OP_CALL_ENDED, 0, "ring_ended".toByteArray())
                    }
                    return true
                }
                latch.await(250, TimeUnit.MILLISECONDS)
            }
            return true
        } catch (t: Throwable) {
            log("bridge handleIncomingCall error: $t")
            return false
        } finally {
            callDoneLatch.set(null)
            activeSession.getAndSet(null)?.stopAfterHangup("cleanup")
        }
    }

    /**
     * Pixel-style manual screening offer: lets the phone ring normally while showing a "Screen call"
     * button on the app. If the user taps Screen call before [waitUntilMs], blocks until screening ends
     * and returns true. If the user answers/declines on the dialer, returns true. If [waitUntilMs]
     * elapses with no tap, cancels the offer and returns false so Engine falls through to voicemail.
     */
    fun offerManualScreening(number: String, waitUntilMs: Long): Boolean {
        val out = clientOut.get() ?: return false
        val latch = CountDownLatch(1)
        callDoneLatch.set(latch)
        try {
            BridgeProtocol.writeFrame(
                out,
                BridgeProtocol.OP_CALL_RINGING,
                BridgeProtocol.RING_MODE_MANUAL_OFFER,
                number.toByteArray(Charsets.UTF_8),
            )
            while (latch.count > 0) {
                if (activeSession.get() == null && !answeringInProgress.get()) {
                    if (!isRinging()) {
                        log("manual screen offer ended: picked up / declined / caller hung up")
                        runCatching {
                            BridgeProtocol.writeFrame(out, BridgeProtocol.OP_CALL_ENDED, 0, "ring_ended".toByteArray())
                        }
                        return true
                    }
                    if (System.currentTimeMillis() >= waitUntilMs) {
                        log("manual screen offer expired -> falling through to voicemail")
                        runCatching {
                            BridgeProtocol.writeFrame(out, BridgeProtocol.OP_CALL_ENDED, 0, "voicemail_fallback".toByteArray())
                        }
                        return false
                    }
                }
                latch.await(200, TimeUnit.MILLISECONDS)
            }
            return true
        } catch (t: Throwable) {
            log("bridge offerManualScreening error: $t")
            return false
        } finally {
            callDoneLatch.set(null)
            activeSession.getAndSet(null)?.stopAfterHangup("cleanup")
        }
    }

    private fun acceptLoop() {
        try {
            val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
            serverSocket = server
            val port = server.localPort
            writeBridgeInfo(port)
            log("bridge listening on 127.0.0.1:$port (expectedUid=$expectedAppUid)")
            while (running.get()) {
                val sock = server.accept()
                sock.tcpNoDelay = true
                sock.keepAlive = true
                sock.soTimeout = 3000 // enforce auth handshake within 3 s
                val input = DataInputStream(BufferedInputStream(sock.getInputStream(), 8192))
                val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 8192))
                val authed = runCatching {
                    val first = BridgeProtocol.readFrame(input)
                    first.op == BridgeProtocol.OP_AUTH && MessageDigest.isEqual(first.payload, authTokenBytes)
                }.getOrDefault(false)
                if (!authed) {
                    log("bridge REJECTED unauthorized peer ${sock.remoteSocketAddress}")
                    runCatching { sock.close() }
                    continue
                }
                sock.soTimeout = 0 // authenticated: block indefinitely waiting for frames
                BridgeProtocol.writeFrame(out, BridgeProtocol.OP_PONG)
                log("bridge client authenticated from ${sock.remoteSocketAddress}")
                closeClient()
                clientSocket.set(sock)
                clientOut.set(out)
                activeSession.get()?.updateSocketOut(out)
                Thread({ handleClient(sock, input, out) }, "bridge-client").apply {
                    isDaemon = true
                    start()
                }
            }
        } catch (t: Throwable) {
            if (running.get()) log("bridge acceptLoop error: $t")
        }
    }

    private fun handleClient(sock: Socket, input: DataInputStream, out: DataOutputStream) {
        try {
            while (running.get()) {
                val frame = BridgeProtocol.readFrame(input)
                when (frame.op) {
                    BridgeProtocol.OP_PING -> {
                        BridgeProtocol.writeFrame(out, BridgeProtocol.OP_PONG)
                    }
                    BridgeProtocol.OP_CMD_ANSWER -> {
                        val silenceLocal = frame.payload.isEmpty() || frame.payload[0] != 0.toByte()
                        Thread({ startScreeningSession(out, silenceLocal) }, "bridge-answer").apply {
                            isDaemon = true
                            start()
                        }
                    }
                    BridgeProtocol.OP_UPLINK_PCM -> {
                        activeSession.get()?.enqueueUplink(frame.epoch, frame.payload)
                    }
                    BridgeProtocol.OP_CMD_FLUSH_UPLINK -> {
                        activeSession.get()?.flushUplink(frame.epoch)
                    }
                    BridgeProtocol.OP_CMD_PEEK_RX -> {
                        val unmute = frame.payload.isNotEmpty() && frame.payload[0] != 0.toByte()
                        activeSession.get()?.setLocalRxMuted(!unmute)
                    }
                    BridgeProtocol.OP_CMD_MIC_MUTE -> {
                        val muted = frame.payload.isEmpty() || frame.payload[0] != 0.toByte()
                        activeSession.get()?.setMicMuted(muted)
                    }
                    BridgeProtocol.OP_CMD_RING_MODE -> {
                        val ringMode = frame.payload.isNotEmpty() && frame.payload[0] != 0.toByte()
                        activeSession.get()?.setSyntheticRingMode(ringMode)
                    }
                    BridgeProtocol.OP_CMD_TAKEOVER -> {
                        log("bridge: live call takeover requested")
                        activeSession.getAndSet(null)?.stopForTakeover()
                        callDoneLatch.get()?.countDown()
                    }
                    BridgeProtocol.OP_CMD_HANGUP -> {
                        log("bridge: hangup requested")
                        if (isInCall()) endCall()
                        activeSession.getAndSet(null)?.stopAfterHangup("hangup_cmd")
                        callDoneLatch.get()?.countDown()
                    }
                    BridgeProtocol.OP_CMD_MARK_MISSED -> {
                        val number = String(frame.payload, Charsets.UTF_8).trim()
                        if (number.isNotEmpty()) {
                            Thread({ markCallMissed(number) }, "bridge-mark-missed").apply {
                                isDaemon = true
                                start()
                            }
                        }
                    }
                    BridgeProtocol.OP_CMD_PLACE_CALL -> {
                        val number = String(frame.payload, Charsets.UTF_8).trim()
                        if (number.isNotEmpty()) {
                            Thread({ startOutboundSession(out, number) }, "bridge-outbound").apply {
                                isDaemon = true
                                start()
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            log("bridge client disconnected: ${t.javaClass.simpleName}")
        } finally {
            // Only clean up if this socket is still the active client (not superseded by a reconnect)
            if (clientSocket.compareAndSet(sock, null)) {
                clientOut.compareAndSet(out, null)
                activeSession.getAndSet(null)?.let { sess ->
                    if (isInCall()) endCall()
                    sess.stopAfterHangup("client_disconnect")
                }
                callDoneLatch.get()?.countDown()
            }
            runCatching { sock.close() }
        }
    }

    private fun startScreeningSession(out: DataOutputStream, silenceLocal: Boolean) {
        if (activeSession.get() != null || !answeringInProgress.compareAndSet(false, true)) return
        try {
            acceptCall()
            waitForInCallMode()
            val session = DuplexAudioSession(
                router = router,
                socketOut = out,
                isInCall = isInCall,
                onEnded = { reason ->
                    val targetOut = clientOut.get() ?: out
                    runCatching {
                        BridgeProtocol.writeFrame(targetOut, BridgeProtocol.OP_CALL_ENDED, 0, reason.toByteArray(Charsets.UTF_8))
                    }
                    callDoneLatch.get()?.countDown()
                },
                log = log,
            )
            session.start(silenceLocal)
            activeSession.set(session)
            val targetOut = clientOut.get() ?: out
            BridgeProtocol.writeFrame(targetOut, BridgeProtocol.OP_CALL_ANSWERED)
            log("bridge: screening session active (silenceLocal=$silenceLocal)")
        } catch (t: Throwable) {
            log("bridge: startScreeningSession failed: $t")
            activeSession.getAndSet(null)?.stopAfterHangup("start_failed")
        } finally {
            answeringInProgress.set(false)
        }
    }

    private fun startOutboundSession(out: DataOutputStream, number: String) {
        if (activeSession.get() != null || !answeringInProgress.compareAndSet(false, true)) return
        val latch = CountDownLatch(1)
        callDoneLatch.set(latch)
        try {
            log("bridge: placing outbound call")
            placeCall(number)
            // Wait up to 20 s for the cellular stack to enter in-call state (stop early if user hangs up)
            val deadline = System.currentTimeMillis() + 20_000L
            while (!isInCall() && latch.count > 0 && System.currentTimeMillis() < deadline && running.get()) {
                latch.await(150, TimeUnit.MILLISECONDS)
            }
            if (latch.count == 0L) {
                log("bridge: outbound call cancelled before in-call state")
                return
            }
            if (!isInCall()) {
                log("bridge: outbound call did not enter in-call state")
                val targetOut = clientOut.get() ?: out
                runCatching {
                    BridgeProtocol.writeFrame(targetOut, BridgeProtocol.OP_CALL_ENDED, 0, "outbound_failed".toByteArray(Charsets.UTF_8))
                }
                return
            }
            waitForInCallMode()
            val session = DuplexAudioSession(
                router = router,
                socketOut = out,
                isInCall = isInCall,
                onEnded = { reason ->
                    val targetOut = clientOut.get() ?: out
                    runCatching {
                        BridgeProtocol.writeFrame(targetOut, BridgeProtocol.OP_CALL_ENDED, 0, reason.toByteArray(Charsets.UTF_8))
                    }
                    callDoneLatch.get()?.countDown()
                },
                log = log,
            )
            session.start(silenceLocal = true)
            activeSession.set(session)
            answeringInProgress.set(false)
            val targetOut = clientOut.get() ?: out
            BridgeProtocol.writeFrame(targetOut, BridgeProtocol.OP_CALL_ANSWERED)
            log("bridge: outbound duplex session active")
            while (latch.count > 0 && running.get()) {
                latch.await(250, TimeUnit.MILLISECONDS)
            }
        } catch (t: Throwable) {
            log("bridge: startOutboundSession failed: $t")
            val targetOut = clientOut.get() ?: out
            runCatching {
                BridgeProtocol.writeFrame(targetOut, BridgeProtocol.OP_CALL_ENDED, 0, "outbound_error".toByteArray(Charsets.UTF_8))
            }
            activeSession.getAndSet(null)?.stopAfterHangup("outbound_failed")
        } finally {
            answeringInProgress.set(false)
            callDoneLatch.set(null)
            activeSession.getAndSet(null)?.stopAfterHangup("outbound_cleanup")
        }
    }

    private fun writeBridgeInfo(port: Int) {
        val json = JSONObject()
            .put("port", port)
            .put("token", String(authTokenBytes, Charsets.UTF_8))
            .put("pid", android.os.Process.myPid())
            .toString()
        val target = File(dataDir, BridgeProtocol.BRIDGE_INFO_FILE)
        val tmp = File(dataDir, "${BridgeProtocol.BRIDGE_INFO_FILE}.tmp")
        tmp.writeText(json)
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }

    private fun closeClient() {
        clientOut.set(null)
        clientSocket.getAndSet(null)?.let { runCatching { it.close() } }
    }

    private companion object {
        fun generateToken(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
