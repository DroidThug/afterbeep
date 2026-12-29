package dev.afterbeep.screening

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt

/**
 * Dual-channel 16 kHz stereo PCM16 WAV recorder clocked by incoming downlinkPcm frames:
 *  - Left channel  = caller (16 kHz mono VOICE_DOWNLINK)
 *  - Right channel = assistant uplink (48 kHz -> 16 kHz 3-sample-averaged mono from QuickReplyEngine)
 *
 * Writes atomically to inbox/<id>.wav.tmp -> inbox/<id>.wav and inbox/<id>.json.tmp -> inbox/<id>.json
 * so VoicemailRepository never observes half-written files.
 */
class StereoWaveRecorder(
    private val inboxDir: File,
    private val callerNumber: String,
    private val startedAtMs: Long = System.currentTimeMillis(),
) {
    private val id: String = buildId(startedAtMs)
    private val wavTmp = File(inboxDir, "$id.wav.tmp")
    private val wavFinal = File(inboxDir, "$id.wav")
    private val jsonTmp = File(inboxDir, "$id.json.tmp")
    private val jsonFinal = File(inboxDir, "$id.json")

    private val lock = Any()
    private val ringCapSamples = SAMPLE_RATE * 10 // 10 s bounded uplink ring buffer
    private val uplinkRing = ShortArray(ringCapSamples)
    private var ringHead = 0
    private var ringTail = 0
    private var ringCount = 0

    private var out: BufferedOutputStream? = null
    private var totalFramesWritten = 0L
    private var closed = false
    @Volatile private var sawCallerSpeech = false

    val hasCallerSpeech: Boolean get() = sawCallerSpeech
    val durationMs: Long get() = synchronized(lock) { (totalFramesWritten * 1000L) / SAMPLE_RATE }

    init {
        runCatching {
            inboxDir.mkdirs()
            val bos = BufferedOutputStream(FileOutputStream(wavTmp), 16_384)
            bos.write(ByteArray(HEADER_BYTES)) // placeholder; patched on finish()
            out = bos
            Log.i(TAG, "Started stereo recording id=$id number=$callerNumber")
        }.onFailure {
            Log.w(TAG, "Failed to open $wavTmp: ${it.message}")
            closed = true
        }
    }

    /** Push 16 kHz mono uplink samples (already 3:1-averaged from 48 kHz). */
    fun pushUplink16k(pcm16k: ByteArray) {
        if (pcm16k.size < 2) return
        val samples = pcm16k.size / 2
        synchronized(lock) {
            if (closed) return
            for (i in 0 until samples) {
                val s = ((pcm16k[2 * i].toInt() and 0xff) or (pcm16k[2 * i + 1].toInt() shl 8)).toShort()
                uplinkRing[ringTail] = s
                ringTail = (ringTail + 1) % ringCapSamples
                if (ringCount < ringCapSamples) {
                    ringCount++
                } else {
                    ringHead = (ringHead + 1) % ringCapSamples
                }
            }
        }
    }

    /** Clear buffered uplink samples on barge-in flush so Right channel stays aligned with what caller heard. */
    fun clearUplink() {
        synchronized(lock) {
            ringHead = 0
            ringTail = 0
            ringCount = 0
        }
    }

    /** Clocked write: for each 16 kHz downlink PCM16 frame, pop matching uplink samples and interleave stereo. */
    fun onDownlink16k(downlinkPcm: ByteArray, detectSpeech: Boolean = true) {
        val frames = downlinkPcm.size / 2
        if (frames <= 0) return
        synchronized(lock) {
            val stream = out ?: return
            if (closed) return
            val interleaved = ByteArray(frames * 4)
            var sumSq = 0.0
            for (i in 0 until frames) {
                val lLo = downlinkPcm[2 * i]
                val lHi = downlinkPcm[2 * i + 1]
                val lSample = ((lLo.toInt() and 0xff) or (lHi.toInt() shl 8)).toShort()
                if (detectSpeech && !sawCallerSpeech) {
                    sumSq += lSample.toDouble() * lSample.toDouble()
                }

                val rSample: Short = if (ringCount > 0) {
                    val v = uplinkRing[ringHead]
                    ringHead = (ringHead + 1) % ringCapSamples
                    ringCount--
                    v
                } else {
                    0
                }
                val rInt = rSample.toInt()
                val o = i * 4
                interleaved[o] = lLo
                interleaved[o + 1] = lHi
                interleaved[o + 2] = (rInt and 0xff).toByte()
                interleaved[o + 3] = ((rInt ushr 8) and 0xff).toByte()
            }
            if (detectSpeech && !sawCallerSpeech) {
                val rms = sqrt(sumSq / frames)
                if (rms >= SPEECH_RMS_THRESHOLD) {
                    sawCallerSpeech = true
                }
            }
            runCatching {
                stream.write(interleaved)
                totalFramesWritten += frames
            }.onFailure {
                Log.w(TAG, "Write failed for id=$id: ${it.message}")
                closed = true
            }
        }
    }

    /** Finalize and atomically persist wav + json. Returns true if saved. */
    fun finish(source: String, transcript: List<TranscriptLine>): Boolean {
        val frames: Long
        synchronized(lock) {
            if (closed) return false
            closed = true
            frames = totalFramesWritten
            runCatching {
                out?.flush()
                out?.close()
            }
            out = null
        }

        if (frames <= 0L || !wavTmp.exists()) {
            discard()
            return false
        }

        val dataBytes = frames * CHANNELS * BYTES_PER_SAMPLE
        val durMs = (frames * 1000L) / SAMPLE_RATE
        return runCatching {
            patchWavHeader(wavTmp, dataBytes)
            if (!wavTmp.renameTo(wavFinal)) {
                wavTmp.copyTo(wavFinal, overwrite = true)
                wavTmp.delete()
            }
            val arr = JSONArray()
            for (line in transcript) {
                arr.put(
                    JSONObject()
                        .put("fromCaller", line.fromCaller)
                        .put("text", line.text)
                        .put("timestampMs", line.timestampMs)
                )
            }
            val meta = JSONObject()
                .put("id", id)
                .put("number", callerNumber)
                .put("receivedAt", startedAtMs)
                .put("durationMs", durMs)
                .put("file", wavFinal.name)
                .put("source", source)
                .put("channels", CHANNELS)
                .put("sampleRate", SAMPLE_RATE)
                .put("transcript", arr)
            jsonTmp.writeText(meta.toString())
            if (!jsonTmp.renameTo(jsonFinal)) {
                jsonTmp.copyTo(jsonFinal, overwrite = true)
                jsonTmp.delete()
            }
            Log.i(TAG, "Saved $source id=$id durMs=$durMs frames=$frames lines=${transcript.size}")
            true
        }.getOrElse {
            Log.w(TAG, "Failed to finalize id=$id: ${it.message}")
            discard()
            false
        }
    }

    /** Abort recording and delete any temp files. */
    fun discard() {
        synchronized(lock) {
            closed = true
            runCatching { out?.close() }
            out = null
            ringHead = 0
            ringTail = 0
            ringCount = 0
        }
        runCatching { wavTmp.delete() }
        runCatching { jsonTmp.delete() }
    }

    private fun patchWavHeader(file: File, dataBytes: Long) {
        val header = ByteArray(HEADER_BYTES)
        val riffSize = (36L + dataBytes).coerceAtMost(0xFFFFFFFFL).toInt()
        val byteRate = SAMPLE_RATE * CHANNELS * BYTES_PER_SAMPLE
        val blockAlign = CHANNELS * BYTES_PER_SAMPLE

        fun putStr(off: Int, s: String) {
            for (i in s.indices) header[off + i] = s[i].code.toByte()
        }
        fun put32(off: Int, v: Int) {
            header[off] = (v and 0xff).toByte()
            header[off + 1] = ((v ushr 8) and 0xff).toByte()
            header[off + 2] = ((v ushr 16) and 0xff).toByte()
            header[off + 3] = ((v ushr 24) and 0xff).toByte()
        }
        fun put16(off: Int, v: Int) {
            header[off] = (v and 0xff).toByte()
            header[off + 1] = ((v ushr 8) and 0xff).toByte()
        }

        putStr(0, "RIFF")
        put32(4, riffSize)
        putStr(8, "WAVE")
        putStr(12, "fmt ")
        put32(16, 16) // PCM fmt chunk size
        put16(20, 1)  // PCM linear
        put16(22, CHANNELS)
        put32(24, SAMPLE_RATE)
        put32(28, byteRate)
        put16(32, blockAlign)
        put16(34, BITS_PER_SAMPLE)
        putStr(36, "data")
        put32(40, dataBytes.coerceAtMost(0xFFFFFFFFL).toInt())

        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0)
            raf.write(header)
        }
    }

    companion object {
        private const val TAG = "StereoWaveRecorder"
        private const val HEADER_BYTES = 44
        const val SAMPLE_RATE = 16_000
        const val CHANNELS = 2
        const val BITS_PER_SAMPLE = 16
        const val BYTES_PER_SAMPLE = 2
        // ~-34 dBFS RMS threshold for detecting non-silent caller speech on VOICE_DOWNLINK
        private const val SPEECH_RMS_THRESHOLD = 650.0

        private fun buildId(ts: Long): String {
            val sdf = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
            return "scr_${sdf.format(Date(ts))}"
        }

        /** Downsample 48 kHz mono PCM16 to 16 kHz mono PCM16 via 3-sample average to prevent aliasing. */
        fun downsample48kTo16k(pcm48k: ByteArray): ByteArray {
            val inSamples = pcm48k.size / 2
            val outSamples = inSamples / 3
            if (outSamples <= 0) return ByteArray(0)
            val out = ByteArray(outSamples * 2)
            for (i in 0 until outSamples) {
                val base = i * 6
                val s0 = ((pcm48k[base].toInt() and 0xff) or (pcm48k[base + 1].toInt() shl 8)).toShort().toInt()
                val s1 = ((pcm48k[base + 2].toInt() and 0xff) or (pcm48k[base + 3].toInt() shl 8)).toShort().toInt()
                val s2 = ((pcm48k[base + 4].toInt() and 0xff) or (pcm48k[base + 5].toInt() shl 8)).toShort().toInt()
                val avg = (s0 + s1 + s2) / 3
                out[2 * i] = (avg and 0xff).toByte()
                out[2 * i + 1] = ((avg ushr 8) and 0xff).toByte()
            }
            return out
        }
    }
}
