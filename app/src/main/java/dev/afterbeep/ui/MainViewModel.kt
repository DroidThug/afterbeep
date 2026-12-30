package dev.afterbeep.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.afterbeep.TriageApp
import dev.afterbeep.audio.GreetingManager
import dev.afterbeep.audio.Player
import dev.afterbeep.audio.Wav
import dev.afterbeep.data.AppSettings
import dev.afterbeep.data.Voicemail
import dev.afterbeep.engine.AutoStartWorker
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as TriageApp
    val repo = app.repository
    val engine = app.engine
    val cloudKeyStore = app.screening.cloudKeyStore
    private val geminiClient = dev.afterbeep.cloud.GeminiTextClient()
    val player = Player(app)
    val clipsDir: File get() = File(repo.dataDir, "clips").also { it.mkdirs() }
    val knownGreetingFile: File get() = File(repo.dataDir, "known_greeting.wav")
    val unknownGreetingFile: File get() = File(repo.dataDir, "unknown_greeting.wav")
    val greeting = GreetingManager(app) { repo.greetingFile }

    val messages: StateFlow<List<Voicemail>> = repo.messages
    val settings: StateFlow<AppSettings> = repo.settings.state
    val engineStatus = engine.status
    val pairing = engine.pairing
    val busy = engine.busy
    val lastError = engine.lastError

    private val _greetingInfo = MutableStateFlow(GreetingInfo())
    val greetingInfo: StateFlow<GreetingInfo> = _greetingInfo.asStateFlow()

    private val _waves = MutableStateFlow<Map<String, FloatArray>>(emptyMap())
    val waves: StateFlow<Map<String, FloatArray>> = _waves.asStateFlow()

    private val _stereoWaves = MutableStateFlow<Map<String, Pair<FloatArray, FloatArray>>>(emptyMap())
    val stereoWaves: StateFlow<Map<String, Pair<FloatArray, FloatArray>>> = _stereoWaves.asStateFlow()

    private val _toast = MutableStateFlow<String?>(null)
    val toast: StateFlow<String?> = _toast.asStateFlow()

    init {
        viewModelScope.launch { while (isActive) { repo.refresh(); delay(3000) } }
        // A message counts as listened once ~90% of it has played (or it ran to the end).
        viewModelScope.launch {
            player.state.collect { s ->
                val id = s.key ?: return@collect
                if (id == "greeting" || s.durationMs <= 0) return@collect
                if (s.positionMs >= s.durationMs * 0.9 || s.durationMs - s.positionMs < 1500) {
                    if (repo.messages.value.any { it.id == id && it.unread }) {
                        repo.markRead(id)
                        app.getSystemService(android.app.NotificationManager::class.java).cancel(id.hashCode())
                    }
                }
            }
        }
        reloadGreeting()
        AutoStartWorker.schedule(app)
    }

    fun loadWave(vm: Voicemail) {
        if (vm.source == Voicemail.SOURCE_BLOCKED) return
        if (!_waves.value.containsKey(vm.id)) {
            viewModelScope.launch { _waves.value = _waves.value + (vm.id to repo.waveform(vm.file)) }
        }
        if (!_stereoWaves.value.containsKey(vm.id)) {
            viewModelScope.launch { _stereoWaves.value = _stereoWaves.value + (vm.id to repo.stereoWaveform(vm.file)) }
        }
    }

    fun play(vm: Voicemail) = player.toggle(vm.id, vm.file)

    fun setUnread(vm: Voicemail, unread: Boolean) {
        if (unread) repo.markUnread(vm.id) else repo.markRead(vm.id)
        _toast.value = if (unread) "Marked as unread" else "Marked as listened"
    }

    fun archive(vm: Voicemail, archived: Boolean) {
        if (player.state.value.key == vm.id) player.release()
        repo.setArchived(vm.id, archived)
        _toast.value = if (archived) "Archived" else "Moved to inbox"
    }

    fun delete(vm: Voicemail) {
        if (player.state.value.key == vm.id) player.release()
        repo.delete(vm.id)
        _toast.value = "Deleted"
    }

    fun callBack(vm: Voicemail) {
        if (vm.number.isBlank()) return
        app.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${vm.number}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** 1-tap Allow from a Blocked card: persists the number tail into the ring-through allowlist. */
    fun allowNumber(vm: Voicemail) {
        val tail = dev.afterbeep.engine.routing.CallRouter.digitsTail(vm.number)
        if (tail.length < 7) return
        updateSettings { s ->
            val arr = runCatching { org.json.JSONArray(s.allowlistNumbersJson) }.getOrDefault(org.json.JSONArray())
            val exists = (0 until arr.length()).any {
                dev.afterbeep.engine.routing.CallRouter.digitsTail(arr.optString(it)) == tail
            }
            if (!exists) arr.put(tail)
            s.copy(allowlistNumbersJson = arr.toString())
        }
        _toast.value = "Allowed ${vm.displayName} — future calls ring through"
    }

    fun hasCloudKey(): Boolean = cloudKeyStore.hasKey()

    fun saveCloudKey(key: String, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            cloudKeyStore.save(key)
            val saved = cloudKeyStore.hasKey()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                _toast.value = if (key.isBlank()) "API key cleared" else "API key saved securely"
                onDone(saved)
            }
        }
    }

    fun clearCloudKey() {
        cloudKeyStore.clear()
        _toast.value = "API key cleared"
    }

    fun testCloudKey(candidateKey: String, onResult: (Boolean, String) -> Unit = { _, _ -> }) {
        val isDraft = candidateKey.isNotBlank()
        val key = candidateKey.trim().ifEmpty { cloudKeyStore.get().orEmpty() }
        if (key.isEmpty()) {
            val msg = "Enter or save an API key first"
            _toast.value = msg
            onResult(false, msg)
            return
        }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val res = geminiClient.testKey(key)
            val ok = res.isSuccess
            val msg = if (ok && isDraft) {
                cloudKeyStore.save(key)
                "Key valid & saved (HTTP 200)"
            } else {
                res.getOrElse { it.message ?: "Request failed" }
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                _toast.value = msg
                onResult(ok, msg)
            }
        }
    }

    fun consumeToast() { _toast.value = null }

    // ---- settings
    fun updateSettings(block: (AppSettings) -> AppSettings) {
        repo.settings.update(block)
        engine.syncConfig()
    }

    // ---- greeting
    fun reloadGreeting() {
        viewModelScope.launch {
            val f = repo.greetingFile
            _greetingInfo.value = if (f.exists()) GreetingInfo(true, Wav.durationMs(f), repo.waveform(f, 64), f.lastModified())
            else GreetingInfo()
        }
    }

    fun recordGreeting() {
        player.release()
        viewModelScope.launch {
            val ok = greeting.record(repo.greetingFile, label = "global")
            _toast.value = if (ok) "Greeting saved" else "Too short — try again"
            invalidateGreetingWave(); reloadGreeting()
        }
    }

    fun stopRecording() = greeting.stop()

    fun generateGreeting(text: String) {
        player.release()
        updateSettings { it.copy(greetingText = text) }
        viewModelScope.launch {
            _greetingInfo.value = _greetingInfo.value.copy(generating = true)
            val ok = greeting.synthesize(text, repo.greetingFile)
            _toast.value = if (ok) "Greeting created" else "Text-to-speech failed"
            invalidateGreetingWave(); reloadGreeting()
        }
    }

    fun importGreeting(uri: Uri) {
        player.release()
        viewModelScope.launch {
            _greetingInfo.value = _greetingInfo.value.copy(generating = true)
            val ok = greeting.importAudio(uri, repo.greetingFile)
            _toast.value = if (ok) "Audio clip imported (16 kHz PCM)" else "Could not decode audio file"
            invalidateGreetingWave(); reloadGreeting()
        }
    }

    /** Persist known/unknown group greetings and pre-synthesize WAVs for live+offline parity. */
    fun saveGroupGreetings(knownText: String, unknownText: String) {
        val cleanKnown = knownText.trim()
        val cleanUnknown = unknownText.trim()
        updateSettings {
            it.copy(knownGreetingText = cleanKnown, unknownGreetingText = cleanUnknown)
        }
        viewModelScope.launch {
            _greetingInfo.value = _greetingInfo.value.copy(generating = true)
            var ok = true
            if (cleanKnown.isNotEmpty()) {
                ok = greeting.synthesize(cleanKnown, knownGreetingFile) && ok
            } else {
                runCatching { knownGreetingFile.delete() }
            }
            if (cleanUnknown.isNotEmpty()) {
                ok = greeting.synthesize(cleanUnknown, unknownGreetingFile) && ok
            } else {
                runCatching { unknownGreetingFile.delete() }
            }
            _greetingInfo.value = _greetingInfo.value.copy(generating = false)
            _toast.value = when {
                cleanKnown.isEmpty() && cleanUnknown.isEmpty() -> "Cleared group greetings"
                ok -> "Group greetings saved"
                else -> "Saved text (voice generation failed)"
            }
        }
    }

    private fun invalidateGreetingWave() = repo.forgetWaveform(repo.greetingFile)

    fun playGreeting() = player.toggle("greeting", repo.greetingFile)

    // ---- per-contact greeting clips (stored under clips/<tail>.wav, metadata in contactClipsMetaJson)
    fun contactClipFile(tail: String): File = File(clipsDir, "$tail.wav")

    fun parseContactClipMetas(settings: AppSettings): List<ContactClipMeta> = runCatching {
        val metaObj = JSONObject(settings.contactClipsMetaJson)
        val mapObj = JSONObject(settings.contactClipsJson)
        val keys = (buildSet {
            val mk = metaObj.keys()
            while (mk.hasNext()) add(mk.next())
            val ck = mapObj.keys()
            while (ck.hasNext()) add(ck.next())
        }).sorted()
        keys.map { tail ->
            val m = metaObj.optJSONObject(tail)
            val fileName = m?.optString("file").takeUnless { it.isNullOrBlank() }
                ?: mapObj.optString(tail, "$tail.wav")
            val f = File(clipsDir, fileName)
            ContactClipMeta(
                tail = tail,
                file = fileName,
                name = m?.optString("name").orEmpty().ifBlank { tail },
                script = m?.optString("script").orEmpty(),
                updatedAt = m?.optLong("updatedAt", 0L) ?: 0L,
                durationMs = if (f.exists()) Wav.durationMs(f) else 0L,
            )
        }
    }.getOrDefault(emptyList())

    fun recordContactClip(tail: String, label: String, script: String = "") {
        player.release()
        val cleanTail = dev.afterbeep.engine.routing.CallRouter.digitsTail(tail)
        if (cleanTail.length < 7) return
        val file = contactClipFile(cleanTail)
        viewModelScope.launch {
            val ok = greeting.record(file, label = "clip:$cleanTail")
            if (ok) {
                putContactClip(cleanTail, file.name, label, script)
                _toast.value = "Saved greeting for $label"
            } else {
                _toast.value = "Too short — try again"
            }
        }
    }

    fun generateContactClip(tail: String, label: String, text: String) {
        player.release()
        val cleanTail = dev.afterbeep.engine.routing.CallRouter.digitsTail(tail)
        if (cleanTail.length < 7 || text.isBlank()) return
        val cleanText = text.trim()
        val file = contactClipFile(cleanTail)
        viewModelScope.launch {
            _greetingInfo.value = _greetingInfo.value.copy(generating = true)
            val ok = greeting.synthesize(cleanText, file)
            _greetingInfo.value = _greetingInfo.value.copy(generating = false)
            if (ok) {
                putContactClip(cleanTail, file.name, label, cleanText)
                _toast.value = "Created greeting for $label"
            } else {
                _toast.value = "Text-to-speech failed"
            }
        }
    }

    fun importContactClip(tail: String, label: String, uri: Uri, script: String = "") {
        player.release()
        val cleanTail = dev.afterbeep.engine.routing.CallRouter.digitsTail(tail)
        if (cleanTail.length < 7) return
        val file = contactClipFile(cleanTail)
        viewModelScope.launch {
            _greetingInfo.value = _greetingInfo.value.copy(generating = true)
            val ok = greeting.importAudio(uri, file)
            _greetingInfo.value = _greetingInfo.value.copy(generating = false)
            if (ok) {
                putContactClip(cleanTail, file.name, label, script)
                _toast.value = "Imported clip for $label"
            } else {
                _toast.value = "Could not decode audio file"
            }
        }
    }

    fun deleteContactClip(tail: String) {
        val cleanTail = dev.afterbeep.engine.routing.CallRouter.digitsTail(tail)
        val file = contactClipFile(cleanTail)
        if (player.state.value.key == "clip:$cleanTail") player.release()
        runCatching { file.delete() }
        updateSettings { s ->
            val mapObj = runCatching { JSONObject(s.contactClipsJson) }.getOrDefault(JSONObject())
            val metaObj = runCatching { JSONObject(s.contactClipsMetaJson) }.getOrDefault(JSONObject())
            mapObj.remove(cleanTail)
            metaObj.remove(cleanTail)
            s.copy(
                contactClipsJson = mapObj.toString(),
                contactClipsMetaJson = metaObj.toString(),
            )
        }
        _toast.value = "Removed contact greeting"
    }

    fun playContactClip(tail: String) {
        val file = contactClipFile(tail)
        if (file.exists()) player.toggle("clip:$tail", file)
    }

    private fun putContactClip(tail: String, fileName: String, name: String, script: String) {
        updateSettings { s ->
            val mapObj = runCatching { JSONObject(s.contactClipsJson) }.getOrDefault(JSONObject())
            val metaObj = runCatching { JSONObject(s.contactClipsMetaJson) }.getOrDefault(JSONObject())
            mapObj.put(tail, fileName)
            metaObj.put(
                tail,
                JSONObject()
                    .put("file", fileName)
                    .put("name", name.ifBlank { tail })
                    .put("script", script.trim())
                    .put("updatedAt", System.currentTimeMillis())
            )
            s.copy(
                contactClipsJson = mapObj.toString(),
                contactClipsMetaJson = metaObj.toString(),
            )
        }
    }

    override fun onCleared() { player.release() }
}

data class ContactClipMeta(
    val tail: String,
    val file: String,
    val name: String,
    val script: String,
    val updatedAt: Long,
    val durationMs: Long,
)

data class GreetingInfo(
    val exists: Boolean = false,
    val durationMs: Long = 0,
    val wave: FloatArray = FloatArray(0),
    val modified: Long = 0,
    val generating: Boolean = false,
)
