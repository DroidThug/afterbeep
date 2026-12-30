package dev.afterbeep.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import dev.afterbeep.screening.TranscriptLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.sqrt

data class Voicemail(
    val id: String,
    val number: String,
    val name: String?,
    val receivedAt: Long,
    val durationMs: Long,
    val file: File,
    val unread: Boolean,
    val archived: Boolean,
    val source: String = SOURCE_VOICEMAIL,
    val transcript: List<TranscriptLine> = emptyList(),
    val summary: String? = null,
    val category: String? = null,
) {
    val displayName: String get() = name ?: number.ifBlank { "Unknown caller" }

    companion object {
        const val SOURCE_VOICEMAIL = "voicemail"
        const val SOURCE_SCREENED = "screened"
        const val SOURCE_LIVE_VOICEMAIL = "live_voicemail"
        const val SOURCE_BLOCKED = "blocked"
    }
}

/**
 * Messages are written by the engine (shell uid) into the app's external files dir:
 *   inbox/<id>.wav + inbox/<id>.json
 * Read/archived state is app-owned (SharedPreferences).
 */
class VoicemailRepository(private val ctx: Context) {
    val dataDir: File = ctx.getExternalFilesDir(null)!!.also { it.mkdirs() }
    val inboxDir: File = File(dataDir, "inbox").also { it.mkdirs() }
    val greetingFile: File get() = File(dataDir, "greeting.wav")
    val settings = SettingsStore(ctx)

    private val statePrefs = ctx.getSharedPreferences("vm_state", Context.MODE_PRIVATE)
    private val nameCache = java.util.Collections.synchronizedMap(HashMap<String, String?>())
    private val waveCache = java.util.concurrent.ConcurrentHashMap<String, FloatArray>()
    private val stereoWaveCache = java.util.concurrent.ConcurrentHashMap<String, Pair<FloatArray, FloatArray>>()

    private val _messages = MutableStateFlow<List<Voicemail>>(emptyList())
    val messages: StateFlow<List<Voicemail>> = _messages.asStateFlow()

    suspend fun refresh() = withContext(Dispatchers.IO) {
        val list = inboxDir.listFiles { f -> f.name.endsWith(".json") && !f.name.endsWith(".tmp") }.orEmpty()
            .mapNotNull { runCatching { parse(it) }.getOrNull() }
            .filter { it.source == Voicemail.SOURCE_BLOCKED || it.file.exists() }
            .sortedByDescending { it.receivedAt }
        _messages.value = list
    }

    private fun parse(f: File): Voicemail {
        val o = JSONObject(f.readText())
        val id = o.getString("id")
        val number = o.optString("number")
        val source = o.optString("source", Voicemail.SOURCE_VOICEMAIL).ifBlank { Voicemail.SOURCE_VOICEMAIL }
        val trArr = o.optJSONArray("transcript")
        val transcript = if (trArr != null) {
            buildList(trArr.length()) {
                for (i in 0 until trArr.length()) {
                    val item = trArr.optJSONObject(i) ?: continue
                    val text = item.optString("text")
                    if (text.isNotBlank()) {
                        add(
                            TranscriptLine(
                                fromCaller = item.optBoolean("fromCaller", true),
                                text = text,
                                timestampMs = item.optLong("timestampMs", 0L),
                            )
                        )
                    }
                }
            }
        } else {
            emptyList()
        }
        return Voicemail(
            id = id,
            number = number,
            name = lookupName(number),
            receivedAt = o.optLong("receivedAt"),
            durationMs = o.optLong("durationMs"),
            file = File(inboxDir, o.optString("file", "$id.wav")),
            unread = !statePrefs.getBoolean("read:$id", false),
            archived = statePrefs.getBoolean("archived:$id", false),
            source = source,
            transcript = transcript,
            summary = o.optString("summary", "").takeIf { it.isNotBlank() },
            category = o.optString("category", "").takeIf { it.isNotBlank() },
        )
    }

    /** Atomically patch post-call AI summary + category into inbox/<id>.json and refresh. */
    suspend fun patchSummary(id: String, summary: String, category: String) = withContext(Dispatchers.IO) {
        val dst = File(inboxDir, "$id.json")
        if (!dst.exists()) return@withContext
        val ok = runCatching {
            val o = JSONObject(dst.readText())
            o.put("summary", summary.take(90))
            o.put("category", category)
            val tmp = File(inboxDir, "$id.json.tmp")
            tmp.writeText(o.toString())
            if (!tmp.renameTo(dst)) {
                tmp.copyTo(dst, overwrite = true)
                tmp.delete()
            }
            true
        }.onFailure {
            android.util.Log.w("Triage", "patchSummary failed for $id: ${it.message}")
        }.getOrDefault(false)
        if (ok) refresh()
    }

    fun markRead(id: String) { statePrefs.edit().putBoolean("read:$id", true).apply(); patch(id) { it.copy(unread = false) } }
    fun markUnread(id: String) { statePrefs.edit().putBoolean("read:$id", false).apply(); patch(id) { it.copy(unread = true) } }
    fun setArchived(id: String, archived: Boolean) {
        statePrefs.edit().putBoolean("archived:$id", archived).apply(); patch(id) { it.copy(archived = archived) }
    }

    fun delete(id: String) {
        File(inboxDir, "$id.wav").delete()
        File(inboxDir, "$id.json").delete()
        statePrefs.edit().remove("read:$id").remove("archived:$id").apply()
        _messages.value = _messages.value.filterNot { it.id == id }
    }

    private fun patch(id: String, f: (Voicemail) -> Voicemail) {
        _messages.value = _messages.value.map { if (it.id == id) f(it) else it }
    }

    fun lookupName(number: String): String? {
        if (number.isBlank()) return null
        synchronized(nameCache) {
            if (nameCache.containsKey(number)) return nameCache[number]
        }
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        val name = runCatching {
            ctx.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull()
        nameCache[number] = name
        return name
    }

    /** Numbers of starred contacts, for the "favourites ring through" rule. */
    fun starredNumbers(): List<String> {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return emptyList()
        return runCatching {
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.STARRED}=1", null, null
            )?.use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }.orEmpty()
        }.getOrDefault(emptyList())
    }

    /** Normalized 10-digit tails of all saved contacts so the shell daemon can distinguish known vs unknown callers. */
    fun allContactNumberTails(): List<String> {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return emptyList()
        return runCatching {
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                null, null, null
            )?.use { c ->
                buildSet {
                    while (c.moveToNext()) {
                        val tail = dev.afterbeep.engine.routing.CallRouter.digitsTail(c.getString(0).orEmpty())
                        if (tail.length >= 7) add(tail)
                    }
                }.toList()
            }.orEmpty()
        }.getOrDefault(emptyList())
    }

    fun forgetWaveform(file: File) {
        waveCache.remove(file.path)
        stereoWaveCache.remove(file.path)
    }

    /** Dual-channel normalized RMS buckets (caller/Left, assistant/Right) for StereoWaveform. */
    suspend fun stereoWaveform(file: File, bars: Int = 46): Pair<FloatArray, FloatArray> = withContext(Dispatchers.IO) {
        stereoWaveCache[file.path]?.let { return@withContext it }
        val left = FloatArray(bars)
        val right = FloatArray(bars)
        runCatching {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() <= 44) return@use
                val hdr = ByteArray(44)
                raf.readFully(hdr)
                val channels = (((hdr[22].toInt() and 0xff) or ((hdr[23].toInt() and 0xff) shl 8))).coerceIn(1, 2)
                val frameBytes = channels * 2
                val dataLen = (raf.length() - 44).coerceAtLeast(0)
                val frames = (dataLen / frameBytes).toInt()
                if (frames == 0) return@use
                val bytes = ByteArray(frames * frameBytes)
                raf.seek(44); raf.readFully(bytes)
                val per = (frames / bars).coerceAtLeast(1)
                var max = 1e-6f
                for (b in 0 until bars) {
                    var sumL = 0.0
                    var sumR = 0.0
                    val start = b * per
                    val end = minOf(frames, start + per)
                    val cnt = (end - start).coerceAtLeast(1)
                    for (i in start until end) {
                        val base = i * frameBytes
                        val l = ((bytes[base].toInt() and 0xff) or (bytes[base + 1].toInt() shl 8)).toShort() / 32768.0
                        sumL += l * l
                        if (channels == 2) {
                            val r = ((bytes[base + 2].toInt() and 0xff) or (bytes[base + 3].toInt() shl 8)).toShort() / 32768.0
                            sumR += r * r
                        }
                    }
                    left[b] = sqrt(sumL / cnt).toFloat()
                    right[b] = sqrt(sumR / cnt).toFloat()
                    if (left[b] > max) max = left[b]
                    if (right[b] > max) max = right[b]
                }
                for (b in 0 until bars) {
                    left[b] = (left[b] / max).coerceIn(0.05f, 1f)
                    right[b] = if (channels == 2) (right[b] / max).coerceIn(0.04f, 1f) else 0.04f
                }
            }
        }
        val pair = left to right
        stereoWaveCache[file.path] = pair
        pair
    }

    /** ~[bars] normalized RMS buckets for drawing a waveform (supports mono and stereo PCM16 WAV). */
    suspend fun waveform(file: File, bars: Int = 56): FloatArray = withContext(Dispatchers.IO) {
        waveCache[file.path]?.let { return@withContext it }
        val out = FloatArray(bars)
        runCatching {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() <= 44) return@use
                val hdr = ByteArray(44)
                raf.readFully(hdr)
                val channels = (((hdr[22].toInt() and 0xff) or ((hdr[23].toInt() and 0xff) shl 8))).coerceIn(1, 2)
                val frameBytes = channels * 2
                val dataLen = (raf.length() - 44).coerceAtLeast(0)
                val frames = (dataLen / frameBytes).toInt()
                if (frames == 0) return@use
                val bytes = ByteArray(frames * frameBytes)
                raf.seek(44); raf.readFully(bytes)
                val per = (frames / bars).coerceAtLeast(1)
                var max = 1e-6f
                for (b in 0 until bars) {
                    var sum = 0.0
                    val start = b * per
                    val end = minOf(frames, start + per)
                    for (i in start until end) {
                        val base = i * frameBytes
                        val l = ((bytes[base].toInt() and 0xff) or (bytes[base + 1].toInt() shl 8)).toShort() / 32768.0
                        val s = if (channels == 2) {
                            val r = ((bytes[base + 2].toInt() and 0xff) or (bytes[base + 3].toInt() shl 8)).toShort() / 32768.0
                            (l + r) * 0.5
                        } else {
                            l
                        }
                        sum += s * s
                    }
                    out[b] = sqrt(sum / (end - start).coerceAtLeast(1)).toFloat()
                    if (out[b] > max) max = out[b]
                }
                for (b in 0 until bars) out[b] = (out[b] / max).coerceIn(0.06f, 1f)
            }
        }
        waveCache[file.path] = out
        out
    }
}
