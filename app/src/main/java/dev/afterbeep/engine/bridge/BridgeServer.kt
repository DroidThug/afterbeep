package dev.afterbeep.engine.bridge

import android.net.LocalServerSocket
import android.net.LocalSocket
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Shell-side Unix domain socket server bridging the privileged uid 2000 engine
 * with the main Android app process.
 *
 * Security: verifies peerCredentials.uid == expectedAppUid (when > 0) before accepting commands.
 */
class BridgeServer(
    private val expectedAppUid: Int,
    private val router: AudioRouter,
    private val acceptCall: () -> Unit,
    private val endCall: () -> Unit,
    private val isInCall: () -> Boolean,
    private val isRinging: () -> Boolean,
    private val waitForInCallMode: () -> Unit,
    private val log: (String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private val clientSocket = AtomicReference<LocalSocket?>(null)
    private val clientOut = AtomicReference<DataOutputStream?>(null)
    private val activeSession = AtomicReference<DuplexAudioSession?>(null)
    private val callDoneLatch = AtomicReference<CountDownLatch?>(null)

    @Volatile private var serverSocket: LocalServerSocket? = null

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
    }

    /**
     * Hands an incoming call to the connected app for live screening.
     * Blocks until the call ends, is taken over live, or the client disconnects.
     * Returns true if the app handled the call; false if no client was connected.
     */
    fun handleIncomingCall(number: String): Boolean {
        val out = clientOut.get() ?: return false
        val latch = CountDownLatch(1)
        callDoneLatch.set(latch)
        try {
            BridgeProtocol.writeFrame(out, BridgeProtocol.OP_CALL_RINGING, 0, number.toByteArray(Charsets.UTF_8))
            // Wait up to 60 s for the app to answer, or for ringing to stop
            while (latch.count > 0) {
                if (activeSession.get() == null && !isRinging() && !isInCall()) {
                    // Caller hung up or user answered manually before screening started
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

    private fun acceptLoop() {
        try {
            val server = LocalServerSocket(BridgeProtocol.SOCKET_NAME)
            serverSocket = server
            log("bridge listening on @${BridgeProtocol.SOCKET_NAME} (expectedUid=$expectedAppUid)")
            while (running.get()) {
                val sock = server.accept()
                val peerUid = runCatching { sock.peerCredentials.uid }.getOrDefault(-1)
                if (expectedAppUid > 0 && peerUid != expectedAppUid) {
                    log("bridge REJECTED unauthorized peer uid=$peerUid (expected $expectedAppUid)")
                    runCatching { sock.close() }
                    continue
                }
                log("bridge client connected uid=$peerUid")
                closeClient()
                clientSocket.set(sock)
                val out = DataOutputStream(BufferedOutputStream(sock.outputStream, 8192))
                clientOut.set(out)
                handleClient(sock, out)
            }
        } catch (t: Throwable) {
            if (running.get()) log("bridge acceptLoop error: $t")
        }
    }

    private fun handleClient(sock: LocalSocket, out: DataOutputStream) {
        val input = DataInputStream(BufferedInputStream(sock.inputStream, 8192))
        try {
            while (running.get()) {
                val frame = BridgeProtocol.readFrame(input)
                when (frame.op) {
                    BridgeProtocol.OP_PING -> {
                        BridgeProtocol.writeFrame(out, BridgeProtocol.OP_PONG)
                    }
                    BridgeProtocol.OP_CMD_ANSWER -> {
                        val silenceLocal = frame.payload.isEmpty() || frame.payload[0] != 0.toByte()
                        startScreeningSession(out, silenceLocal)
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
                }
            }
        } catch (t: Throwable) {
            log("bridge client disconnected: ${t.javaClass.simpleName}")
        } finally {
            // If a call was actively screened when the app crashed/disconnected, restore audio cleanly
            activeSession.getAndSet(null)?.let { sess ->
                if (isInCall()) endCall()
                sess.stopAfterHangup("client_disconnect")
            }
            callDoneLatch.get()?.countDown()
            closeClient()
        }
    }

    private fun startScreeningSession(out: DataOutputStream, silenceLocal: Boolean) {
        if (activeSession.get() != null) return
        acceptCall()
        waitForInCallMode()
        val session = DuplexAudioSession(
            router = router,
            socketOut = out,
            isInCall = isInCall,
            onEnded = { reason ->
                runCatching {
                    BridgeProtocol.writeFrame(out, BridgeProtocol.OP_CALL_ENDED, 0, reason.toByteArray(Charsets.UTF_8))
                }
                callDoneLatch.get()?.countDown()
            },
            log = log,
        )
        activeSession.set(session)
        session.start(silenceLocal)
        BridgeProtocol.writeFrame(out, BridgeProtocol.OP_CALL_ANSWERED)
        log("bridge: screening session active (silenceLocal=$silenceLocal)")
    }

    private fun closeClient() {
        clientOut.set(null)
        clientSocket.getAndSet(null)?.let { runCatching { it.close() } }
    }
}
