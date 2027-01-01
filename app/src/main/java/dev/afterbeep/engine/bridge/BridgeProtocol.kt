package dev.afterbeep.engine.bridge

import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * Framed binary IPC protocol over authenticated loopback TCP (127.0.0.1).
 *
 * Wire format (big-endian, 9-byte header):
 *   [1B opcode][4B uint32 epoch][4B int32 payloadLen][payloadLen bytes]
 *
 * Downlink (OP_DOWNLINK_PCM): 16,000 Hz, mono, signed 16-bit LE PCM (640 bytes = 20 ms) for STT.
 * Uplink   (OP_UPLINK_PCM):   48,000 Hz, mono, signed 16-bit LE PCM (1920 bytes = 20 ms),
 *   duplicated to stereo inside DuplexAudioSession to match SM8550 incall_music_uplink natively.
 */
object BridgeProtocol {
    const val SOCKET_NAME = "dev.afterbeep.bridge"
    const val BRIDGE_INFO_FILE = "bridge.json"
    const val SAMPLE_RATE = 16_000
    const val FRAME_BYTES_20MS = 640 // 16000 * 2 bytes * 0.020 s
    const val UPLINK_SAMPLE_RATE = 48_000
    const val UPLINK_FRAME_BYTES_20MS = 1920 // 48000 * 2 bytes * 0.020 s
    const val MAX_FRAME_BYTES = 65_536

    // Daemon -> App
    const val OP_CALL_RINGING: Byte = 0x01      // UTF-8 caller number; epoch: 0 = auto-screen, 1 = manual offer
    const val OP_CALL_ANSWERED: Byte = 0x02     // empty
    const val OP_DOWNLINK_PCM: Byte = 0x03      // raw 16 kHz mono PCM16
    const val OP_CALL_ENDED: Byte = 0x04        // UTF-8 reason ("caller_hangup" | "takeover" | "hangup_cmd" | "error")
    const val OP_PONG: Byte = 0x05              // empty
    const val OP_UPLINK_DRAINED: Byte = 0x06    // empty; epoch = drained speech utterance epoch

    const val RING_MODE_AUTO = 0
    const val RING_MODE_MANUAL_OFFER = 1
    const val RING_MODE_VOICEMAIL = 2

    // App -> Daemon
    const val OP_CMD_ANSWER: Byte = 0x10        // payload[0]: 1 = silenceLocal, 0 = audible
    const val OP_UPLINK_PCM: Byte = 0x11        // raw 16 kHz mono PCM16 tagged with playback epoch
    const val OP_CMD_FLUSH_UPLINK: Byte = 0x12  // epoch = new min valid epoch (instant barge-in cancel)
    const val OP_CMD_PEEK_RX: Byte = 0x13       // payload[0]: 1 = unmute local earpiece (listen in), 0 = mute
    const val OP_CMD_RING_MODE: Byte = 0x14     // payload[0]: 1 = allow speaker ringtone while keeping VC downlink muted
    const val OP_CMD_TAKEOVER: Byte = 0x15      // restore live call audio (MODE_IN_CALL) without hanging up
    const val OP_CMD_HANGUP: Byte = 0x16        // end call immediately
    const val OP_PING: Byte = 0x17              // empty
    const val OP_AUTH: Byte = 0x18              // UTF-8 hex token from bridge.json
    const val OP_CMD_MIC_MUTE: Byte = 0x19      // payload[0]: 1 = mute physical mic, 0 = unmute (chime in)
    const val OP_CMD_MARK_MISSED: Byte = 0x1A   // UTF-8 caller number to flip type=1 -> type=3 in Call Log
    const val OP_CMD_PLACE_CALL: Byte = 0x1B    // UTF-8 number to dial outbound via uid 2000 + attach duplex bridge

    val EMPTY = ByteArray(0)

    data class Frame(
        val op: Byte,
        val epoch: Int,
        val payload: ByteArray,
    )

    @JvmStatic
    fun writeFrame(
        out: DataOutputStream,
        op: Byte,
        epoch: Int = 0,
        payload: ByteArray = EMPTY,
        len: Int = payload.size,
    ) {
        synchronized(out) {
            out.writeByte(op.toInt())
            out.writeInt(epoch)
            out.writeInt(len)
            if (len > 0) out.write(payload, 0, len)
            out.flush()
        }
    }

    @JvmStatic
    fun readFrame(input: DataInputStream): Frame {
        val op = input.readByte()
        val epoch = input.readInt()
        val len = input.readInt()
        require(len in 0..MAX_FRAME_BYTES) { "Invalid bridge frame length: $len" }
        val buf = if (len == 0) EMPTY else ByteArray(len).also { input.readFully(it) }
        return Frame(op, epoch, buf)
    }
}
