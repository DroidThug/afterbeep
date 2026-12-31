package dev.afterbeep.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.afterbeep.engine.routing.CallRouter
import dev.afterbeep.ui.MainViewModel
import dev.afterbeep.ui.components.BeepButton
import dev.afterbeep.ui.components.GhostButton
import dev.afterbeep.ui.components.LumaStatusDot
import dev.afterbeep.ui.components.LumaVeilBackdrop
import dev.afterbeep.ui.components.PlayButton
import dev.afterbeep.ui.components.SectionLabel
import dev.afterbeep.ui.components.Waveform
import dev.afterbeep.ui.components.formatDuration
import dev.afterbeep.ui.theme.Ab

private sealed class VoiceSheet {
    data object DefaultVm : VoiceSheet()
    data object DefaultScreening : VoiceSheet()
    data class Group(val known: Boolean) : VoiceSheet()
    data class Contact(val tail: String, val name: String, val script: String, val existing: Boolean, val durationMs: Long) : VoiceSheet()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GreetingScreen(vm: MainViewModel, onEngineClick: () -> Unit = {}) {
    val info by vm.greetingInfo.collectAsStateWithLifecycle()
    val playback by vm.player.state.collectAsStateWithLifecycle()
    val recording by vm.greeting.recording.collectAsStateWithLifecycle()
    val recordingTarget by vm.greeting.recordingTarget.collectAsStateWithLifecycle()
    val elapsed by vm.greeting.elapsedMs.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val status by vm.engineStatus.collectAsStateWithLifecycle()
    val ctx = LocalContext.current

    var heroMode by rememberSaveable { mutableIntStateOf(0) } // 0 = Voicemail, 1 = Screening
    var activeSheet by remember { mutableStateOf<VoiceSheet?>(null) }
    var sheetScript by remember { mutableStateOf("") }
    var sheetNumber by remember { mutableStateOf("") }
    var sheetName by remember { mutableStateOf("") }
    var sheetTail by remember { mutableStateOf("") }

    val savedClips = remember(settings.contactClipsJson, settings.contactClipsMetaJson) {
        vm.parseContactClipMetas(settings)
    }

    val globalMicPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) vm.recordGreeting() }
    val contactMicPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok && sheetTail.length >= 7) vm.recordContactClip(sheetTail, sheetName.ifBlank { sheetTail }, sheetScript)
    }
    val globalImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importGreeting(uri)
    }
    val contactImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && sheetTail.length >= 7) {
            vm.importContactClip(sheetTail, sheetName.ifBlank { sheetTail }, uri, sheetScript)
        }
    }
    val phonePicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val uri = if (res.resultCode == Activity.RESULT_OK) res.data?.data else null
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            ctx.contentResolver.query(
                uri,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                ),
                null, null, null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val displayName = c.getString(0).orEmpty()
                    val rawNumber = c.getString(1).orEmpty()
                    val tail = CallRouter.digitsTail(rawNumber)
                    if (tail.length >= 7) {
                        sheetTail = tail
                        sheetNumber = rawNumber
                        sheetName = displayName.ifBlank { rawNumber }
                        val existing = savedClips.firstOrNull { it.tail == tail }
                        sheetScript = existing?.script?.takeIf { it.isNotBlank() }
                            ?: "Hey ${displayName.substringBefore(' ').ifBlank { "there" }}, I can’t pick up right now — leave a message and I’ll call back."
                    }
                }
            }
        }
    }
    val contactsPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) phonePicker.launch(Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI))
    }

    val isGlobalRec = recording && recordingTarget == "global"
    val isContactRec = recording && sheetTail.isNotBlank() && recordingTarget == "clip:$sheetTail"

    Column(
        Modifier
            .fillMaxSize()
            .background(Ab.Ink)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 134.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Voices", style = MaterialTheme.typography.headlineMedium, color = Ab.Text)
                Text("What callers hear, on-device", style = MaterialTheme.typography.bodySmall, color = Ab.Muted)
            }
            val dotColor = when {
                !status.running -> Ab.Red
                status.state in setOf("ringing", "answering", "greeting", "recording", "screening", "voicemail") -> Ab.Amber
                else -> Ab.Mint
            }
            LumaStatusDot(
                color = dotColor,
                pulsing = true,
                onClick = onEngineClick,
            )
        }

        // Hero Default Voice Card with subtle AGSL Luma Veil halo (brightens while recording)
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(26.dp))
                .background(Ab.Glass1)
                .border(1.dp, Ab.Hairline, RoundedCornerShape(26.dp))
        ) {
            LumaVeilBackdrop(
                intensity = if (isGlobalRec) 0.58f else 0.22f,
                modifier = Modifier.matchParentSize(),
            )
            Column(Modifier.padding(16.dp)) {
                // Segmented switcher: Voicemail | Screening
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(50))
                        .background(Color(0x4D000000))
                        .border(1.dp, Ab.Hairline, RoundedCornerShape(50))
                        .padding(3.dp),
                ) {
                    listOf("Voicemail", "Screening").forEachIndexed { i, label ->
                        val sel = heroMode == i
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(50))
                                .background(if (sel) Ab.Glass3 else Color.Transparent)
                                .clickable { heroMode = i }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(label, style = MaterialTheme.typography.labelLarge, color = if (sel) Ab.Text else Ab.Muted)
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
                if (heroMode == 0) {
                    val mine = playback.key == "greeting"
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        PlayButton(mine && playback.playing, 44.dp) { vm.playGreeting() }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Waveform(
                                if (info.exists) info.wave else FloatArray(28) { 0.12f },
                                if (mine) playback.progress else 0f,
                                height = 38.dp,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                when {
                                    isGlobalRec -> "Recording · ${formatDuration(elapsed)}"
                                    info.generating -> "Generating voice…"
                                    info.exists -> "Plays after ${settings.ringSeconds}s unanswered · ${formatDuration(info.durationMs)}"
                                    else -> "No voicemail greeting yet"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = Ab.Muted,
                            )
                        }
                    }

                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GhostButton(
                            text = if (isGlobalRec) "Stop" else "Record",
                            modifier = Modifier.weight(1f),
                            color = if (isGlobalRec) Ab.Coral else Ab.Text,
                        ) {
                            when {
                                isGlobalRec -> vm.stopRecording()
                                recording -> Unit
                                ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> vm.recordGreeting()
                                else -> globalMicPerm.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        }
                        GhostButton("Script", modifier = Modifier.weight(1f)) {
                            sheetScript = settings.greetingText
                            activeSheet = VoiceSheet.DefaultVm
                        }
                        GhostButton("Import", modifier = Modifier.weight(1f)) {
                            globalImport.launch(arrayOf("audio/*"))
                        }
                    }
                } else {
                    Text(
                        "“${settings.screeningOpenerText}”",
                        style = MaterialTheme.typography.bodyLarge,
                        color = Ab.Text.copy(alpha = 0.9f),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Spoken by on-device TTS when screening starts",
                        style = MaterialTheme.typography.labelMedium,
                        color = Ab.Muted,
                    )
                    Spacer(Modifier.height(16.dp))
                    BeepButton("Edit opener", Modifier.fillMaxWidth()) {
                        sheetScript = settings.screeningOpenerText
                        activeSheet = VoiceSheet.DefaultScreening
                    }
                }
            }
        }

        // Caller Groups with inline preview play buttons
        Spacer(Modifier.height(2.dp))
        SectionLabel("Caller Groups")
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(Ab.Glass1)
                .border(1.dp, Ab.Hairline, RoundedCornerShape(22.dp))
        ) {
            VoiceGroupRow(
                title = "Saved contacts",
                subtitle = if (settings.knownGreetingText.isNotBlank()) "Custom opener · pre-synthesized" else "Using default opener",
                trailing = if (settings.knownGreetingText.isNotBlank()) "Custom" else "Default",
                hasPlay = settings.knownGreetingText.isNotBlank() && vm.knownGreetingFile.exists(),
                onPlay = { vm.player.toggle("group:known", vm.knownGreetingFile) },
                onClick = {
                    sheetScript = settings.knownGreetingText
                    activeSheet = VoiceSheet.Group(known = true)
                },
            )
            HorizontalDivider(color = Ab.Hairline)
            VoiceGroupRow(
                title = "Unknown callers",
                subtitle = if (settings.unknownGreetingText.isNotBlank()) "Custom opener · pre-synthesized" else "Using default opener",
                trailing = if (settings.unknownGreetingText.isNotBlank()) "Custom" else "Default",
                hasPlay = settings.unknownGreetingText.isNotBlank() && vm.unknownGreetingFile.exists(),
                onPlay = { vm.player.toggle("group:unknown", vm.unknownGreetingFile) },
                onClick = {
                    sheetScript = settings.unknownGreetingText
                    activeSheet = VoiceSheet.Group(known = false)
                },
            )
        }

        // Per-Contact Clips with inline preview play buttons + Add pill
        Spacer(Modifier.height(2.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("Per-Contact Clips", Modifier.weight(1f))
            Box(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Ab.Glass1)
                    .border(1.dp, Ab.Hairline, RoundedCornerShape(50))
                    .clickable {
                        sheetTail = ""
                        sheetName = ""
                        sheetNumber = ""
                        sheetScript = ""
                        activeSheet = VoiceSheet.Contact("", "", "", existing = false, durationMs = 0L)
                    }
                    .padding(horizontal = 12.dp, vertical = 5.dp)
            ) {
                Text("+ Add", style = MaterialTheme.typography.labelMedium, color = Ab.Text)
            }
        }
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(Ab.Glass1)
                .border(1.dp, Ab.Hairline, RoundedCornerShape(22.dp))
        ) {
            if (savedClips.isEmpty()) {
                Text(
                    "No custom contact clips yet. Tap + Add to personalize any number.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Ab.Muted,
                    modifier = Modifier.padding(16.dp),
                )
            } else {
                savedClips.forEachIndexed { idx, clip ->
                    if (idx > 0) HorizontalDivider(color = Ab.Hairline)
                    val isPlaying = playback.key == "clip:${clip.tail}" && playback.playing
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                sheetTail = clip.tail
                                sheetName = clip.name
                                sheetNumber = clip.tail
                                sheetScript = clip.script
                                activeSheet = VoiceSheet.Contact(clip.tail, clip.name, clip.script, existing = true, durationMs = clip.durationMs)
                            }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(if (isPlaying) Ab.Text else Ab.Glass2)
                                .border(1.dp, Ab.Hairline, CircleShape)
                                .clickable { vm.playContactClip(clip.tail) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                if (isPlaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                                contentDescription = "Preview",
                                tint = if (isPlaying) Ab.Ink else Ab.Text,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(clip.name, style = MaterialTheme.typography.titleMedium, color = Ab.Text)
                            Text(
                                "…${clip.tail.takeLast(4)}" + if (clip.durationMs > 0) " · ${formatDuration(clip.durationMs)}" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = Ab.Muted,
                            )
                        }
                        Icon(Icons.Rounded.ChevronRight, null, tint = Ab.Faint, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }

    // Shared Bottom Sheet Editor
    val sheet = activeSheet
    if (sheet != null) {
        ModalBottomSheet(
            onDismissRequest = { activeSheet = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = Color(0xFF13161C),
            contentColor = Ab.Text,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, bottom = 32.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when (sheet) {
                            VoiceSheet.DefaultVm -> "Default voicemail script"
                            VoiceSheet.DefaultScreening -> "Default screening opener"
                            is VoiceSheet.Group -> if (sheet.known) "Saved contacts" else "Unknown callers"
                            is VoiceSheet.Contact -> if (sheet.existing) sheet.name else "Add contact clip"
                        },
                        style = MaterialTheme.typography.titleLarge,
                        color = Ab.Text,
                        modifier = Modifier.weight(1f),
                    )
                    if (sheet is VoiceSheet.Contact && sheet.existing) {
                        Box(
                            Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(Ab.Red.copy(alpha = 0.10f))
                                .clickable {
                                    vm.deleteContactClip(sheet.tail)
                                    activeSheet = null
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Rounded.DeleteOutline, "Delete clip", tint = Ab.Red, modifier = Modifier.size(18.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                    }
                    Box(
                        Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(Ab.Glass2)
                            .clickable { activeSheet = null },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.Close, "Close", tint = Ab.Muted, modifier = Modifier.size(18.dp))
                    }
                }

                if (sheet is VoiceSheet.Contact && sheet.existing && sheet.durationMs > 0) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Ab.Glass1)
                            .border(1.dp, Ab.Hairline, RoundedCornerShape(14.dp))
                            .clickable { vm.playContactClip(sheet.tail) }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.PlayArrow, null, tint = Ab.Text, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Preview clip", style = MaterialTheme.typography.labelLarge, color = Ab.Text, modifier = Modifier.weight(1f))
                        Text(formatDuration(sheet.durationMs), style = MaterialTheme.typography.labelMedium, color = Ab.Muted)
                    }
                }

                if (sheet is VoiceSheet.Contact && !sheet.existing) {
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = sheetNumber,
                            onValueChange = {
                                sheetNumber = it
                                val tail = CallRouter.digitsTail(it)
                                if (tail.length >= 7) {
                                    sheetTail = tail
                                    if (sheetName.isBlank()) sheetName = it.trim()
                                }
                            },
                            placeholder = { Text("Phone number", color = Ab.Faint) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Ab.HairlineHi,
                                unfocusedBorderColor = Ab.Hairline,
                                focusedContainerColor = Ab.Glass1,
                                unfocusedContainerColor = Ab.Glass1,
                                cursorColor = Ab.Text,
                            ),
                        )
                        GhostButton("Pick") {
                            if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
                                phonePicker.launch(Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI))
                            } else {
                                contactsPerm.launch(Manifest.permission.READ_CONTACTS)
                            }
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))
                SectionLabel("Greeting Script", Modifier.padding(start = 0.dp))
                OutlinedTextField(
                    value = sheetScript,
                    onValueChange = { sheetScript = it },
                    placeholder = { Text("Optional script to generate with voice…", color = Ab.Faint) },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Ab.HairlineHi,
                        unfocusedBorderColor = Ab.Hairline,
                        focusedContainerColor = Ab.Glass1,
                        unfocusedContainerColor = Ab.Glass1,
                        cursorColor = Ab.Text,
                    ),
                )

                Spacer(Modifier.height(14.dp))
                when (sheet) {
                    VoiceSheet.DefaultVm -> {
                        BeepButton(if (info.generating) "Creating…" else "Generate", Modifier.fillMaxWidth(), enabled = !info.generating && sheetScript.isNotBlank()) {
                            vm.generateGreeting(sheetScript)
                            activeSheet = null
                        }
                    }
                    VoiceSheet.DefaultScreening -> {
                        BeepButton("Save opener", Modifier.fillMaxWidth(), enabled = sheetScript.isNotBlank()) {
                            vm.updateSettings { it.copy(screeningOpenerText = sheetScript.trim()) }
                            activeSheet = null
                        }
                    }
                    is VoiceSheet.Group -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            BeepButton(if (info.generating) "Creating…" else "Save", Modifier.weight(1f), enabled = !info.generating) {
                                val nextKnown = if (sheet.known) sheetScript else settings.knownGreetingText
                                val nextUnknown = if (!sheet.known) sheetScript else settings.unknownGreetingText
                                vm.saveGroupGreetings(nextKnown, nextUnknown)
                                activeSheet = null
                            }
                            if (sheetScript.isNotBlank()) {
                                GhostButton("Reset") {
                                    val nextKnown = if (sheet.known) "" else settings.knownGreetingText
                                    val nextUnknown = if (!sheet.known) "" else settings.unknownGreetingText
                                    vm.saveGroupGreetings(nextKnown, nextUnknown)
                                    activeSheet = null
                                }
                            }
                        }
                    }
                    is VoiceSheet.Contact -> {
                        val validTail = sheetTail.length >= 7
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            BeepButton(
                                if (info.generating) "Creating…" else "Generate",
                                Modifier.weight(1f),
                                enabled = !info.generating && validTail && sheetScript.isNotBlank(),
                            ) {
                                vm.generateContactClip(sheetTail, sheetName.ifBlank { sheetTail }, sheetScript)
                                activeSheet = null
                            }
                            GhostButton(
                                if (isContactRec) "Stop (${formatDuration(elapsed)})" else "Record",
                                Modifier.weight(1f),
                                color = if (isContactRec) Ab.Coral else Ab.Text,
                                enabled = isContactRec || (validTail && !recording),
                            ) {
                                when {
                                    isContactRec -> vm.stopRecording()
                                    recording || !validTail -> Unit
                                    ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ->
                                        vm.recordContactClip(sheetTail, sheetName.ifBlank { sheetTail }, sheetScript)
                                    else -> contactMicPerm.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            }
                            GhostButton("Import", enabled = validTail) {
                                if (validTail) contactImport.launch(arrayOf("audio/*"))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VoiceGroupRow(
    title: String,
    subtitle: String,
    trailing: String,
    hasPlay: Boolean,
    onPlay: () -> Unit,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (hasPlay) {
            Box(
                Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(Ab.Glass2)
                    .border(1.dp, Ab.Hairline, CircleShape)
                    .clickable(onClick = onPlay),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.PlayArrow, "Preview", tint = Ab.Text, modifier = Modifier.size(16.dp))
            }
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = Ab.Text)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Ab.Muted)
        }
        Text(trailing, style = MaterialTheme.typography.labelMedium, color = Ab.Muted)
        Spacer(Modifier.width(4.dp))
        Icon(Icons.Rounded.ChevronRight, null, tint = Ab.Faint, modifier = Modifier.size(18.dp))
    }
}
