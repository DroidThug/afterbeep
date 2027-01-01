package dev.afterbeep.ui.screens

import android.content.Context
import android.media.AudioManager
import android.text.format.DateUtils
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.PhoneForwarded
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.afterbeep.TriageApp
import dev.afterbeep.audio.PlaybackState
import dev.afterbeep.data.Voicemail
import dev.afterbeep.engine.EngineStatus
import dev.afterbeep.engine.routing.CallRouter
import dev.afterbeep.ui.MainViewModel
import dev.afterbeep.ui.components.Avatar
import dev.afterbeep.ui.components.LumaStatusDot
import dev.afterbeep.ui.components.LumaVeilBackdrop
import dev.afterbeep.ui.components.PlayButton
import dev.afterbeep.ui.components.Rings
import dev.afterbeep.ui.components.StereoWaveform
import dev.afterbeep.ui.components.TriagePrismMark
import dev.afterbeep.ui.components.Wordmark
import dev.afterbeep.ui.components.formatDuration
import dev.afterbeep.ui.theme.Ab

private enum class TriageFilter(val label: String) {
    All("All"), Unread("Unread"), Screened("Screened"), Voicemail("Voicemail"), Blocked("Blocked")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InboxScreen(vm: MainViewModel, openId: String?, consumedOpen: () -> Unit, onEngineClick: () -> Unit) {
    val messages by vm.messages.collectAsStateWithLifecycle()
    val status by vm.engineStatus.collectAsStateWithLifecycle()
    val playback by vm.player.state.collectAsStateWithLifecycle()
    val stereoWaves by vm.stereoWaves.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current

    var filter by rememberSaveable { mutableStateOf(TriageFilter.All) }
    var filterMenuOpen by remember { mutableStateOf(false) }
    var showArchived by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var showOutboundSheet by remember { mutableStateOf(false) }

    val pool = remember(messages, showArchived) { messages.filter { it.archived == showArchived } }
    val filtered = remember(pool, filter, expanded) {
        pool.filter { m ->
            when (filter) {
                TriageFilter.All -> true
                TriageFilter.Unread -> m.unread || m.id == expanded
                TriageFilter.Screened -> m.source == Voicemail.SOURCE_SCREENED || m.source == Voicemail.SOURCE_LIVE_VOICEMAIL
                TriageFilter.Voicemail -> m.source == Voicemail.SOURCE_VOICEMAIL
                TriageFilter.Blocked -> m.source == Voicemail.SOURCE_BLOCKED
            }
        }
    }

    val unreadCount = pool.count { it.unread }
    val blockedCount = pool.count { it.source == Voicemail.SOURCE_BLOCKED }
    val listState = rememberLazyListState()

    LaunchedEffect(openId, messages.size) {
        if (openId != null && messages.any { it.id == openId }) {
            val hit = messages.first { it.id == openId }
            showArchived = hit.archived
            filter = TriageFilter.All
            expanded = openId
            consumedOpen()
        }
    }

    Box(Modifier.fillMaxSize().background(Ab.Ink)) {
        // Subtle AGSL Luma Veil whisper fading quietly behind the top header
        Box(Modifier.fillMaxWidth().height(210.dp)) {
            LumaVeilBackdrop(intensity = 0.20f)
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.6f to Ab.Ink.copy(alpha = 0.55f),
                        1f to Ab.Ink,
                    )
                )
            )
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().statusBarsPadding(),
            contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 134.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            item {
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Wordmark(size = 28)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (showArchived) "${pool.size} archived"
                            else buildString {
                                append("$unreadCount unheard")
                                if (blockedCount > 0) append(" · $blockedCount blocked")
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = Ab.Muted,
                        )
                    }
                    // Top-right Outbound AI Call trigger (Duplex-style)
                    Box(
                        Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(Ab.Glass1)
                            .border(1.dp, Ab.Hairline, CircleShape)
                            .clickable { showOutboundSheet = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Rounded.PhoneForwarded,
                            contentDescription = "New AI call",
                            tint = Ab.Mint,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    // Top-right Archive toggle (cleaner than a 6th filter pill)
                    Box(
                        Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(if (showArchived) Ab.Glass3 else Ab.Glass1)
                            .border(1.dp, if (showArchived) Ab.HairlineHi else Ab.Hairline, CircleShape)
                            .clickable { showArchived = !showArchived; expanded = null },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (showArchived) Icons.Rounded.Unarchive else Icons.Rounded.Archive,
                            contentDescription = "Archived",
                            tint = if (showArchived) Ab.Text else Ab.Muted,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    EngineDot(status, onEngineClick)
                }
            }

            item {
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val allSel = filter == TriageFilter.All
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(if (allSel) Ab.Glass3 else Ab.Glass1)
                            .border(1.dp, if (allSel) Ab.HairlineHi else Ab.Hairline, RoundedCornerShape(50))
                            .clickable { filter = TriageFilter.All; expanded = null }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("All", style = MaterialTheme.typography.labelLarge, color = if (allSel) Ab.Text else Ab.Muted)
                        if (pool.isNotEmpty()) {
                            Spacer(Modifier.width(6.dp))
                            Text("${pool.size}", style = MaterialTheme.typography.labelSmall, color = if (allSel) Ab.Text.copy(0.8f) else Ab.Faint)
                        }
                    }

                    Box {
                        val subSel = filter != TriageFilter.All
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(if (subSel) Ab.Glass3 else Ab.Glass1)
                                .border(1.dp, if (subSel) Ab.HairlineHi else Ab.Hairline, RoundedCornerShape(50))
                                .clickable { filterMenuOpen = true }
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Rounded.FilterList,
                                contentDescription = "Filter",
                                tint = if (subSel) Ab.Text else Ab.Muted,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (subSel) filter.label else "Filter",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (subSel) Ab.Text else Ab.Muted,
                            )
                        }

                        DropdownMenu(
                            expanded = filterMenuOpen,
                            onDismissRequest = { filterMenuOpen = false },
                            containerColor = Color(0xFF161920),
                        ) {
                            TriageFilter.entries.filter { it != TriageFilter.All }.forEach { f ->
                                val cnt = when (f) {
                                    TriageFilter.Unread -> unreadCount
                                    TriageFilter.Screened -> pool.count { it.source == Voicemail.SOURCE_SCREENED || it.source == Voicemail.SOURCE_LIVE_VOICEMAIL }
                                    TriageFilter.Voicemail -> pool.count { it.source == Voicemail.SOURCE_VOICEMAIL }
                                    TriageFilter.Blocked -> blockedCount
                                    TriageFilter.All -> pool.size
                                }
                                DropdownMenuItem(
                                    text = {
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                            Text(f.label, style = MaterialTheme.typography.bodyMedium, color = Ab.Text, modifier = Modifier.weight(1f))
                                            Spacer(Modifier.width(16.dp))
                                            Text("$cnt", style = MaterialTheme.typography.labelSmall, color = Ab.Muted)
                                        }
                                    },
                                    trailingIcon = if (filter == f) {
                                        { Icon(Icons.Rounded.Check, null, tint = Ab.Text, modifier = Modifier.size(16.dp)) }
                                    } else null,
                                    onClick = {
                                        filter = f
                                        expanded = null
                                        filterMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
                }
            }

            if (filtered.isEmpty()) {
                item { EmptyState(showArchived, filter, status.running) }
            } else {
                items(filtered, key = { it.id }) { m ->
                    LaunchedEffect(m.id) { vm.loadWave(m) }
                    TriageCard(
                        m = m,
                        expanded = expanded == m.id,
                        stereo = stereoWaves[m.id],
                        playback = playback,
                        speakerOn = !playback.earpiece,
                        onToggleSpeaker = { vm.player.toggleEarpiece() },
                        onClick = { expanded = if (expanded == m.id) null else m.id },
                        onPlay = { vm.play(m) },
                        onSeek = { if (playback.key == m.id) vm.player.seek(it) else { vm.play(m); vm.player.seek(it) } },
                        onSpeed = vm.player::cycleSpeed,
                        onCopyLine = { txt -> clipboard.setText(AnnotatedString(txt)) },
                        onCall = { vm.callBack(m) },
                        onAllow = { vm.allowNumber(m) },
                        onArchive = { vm.archive(m, !m.archived); expanded = null },
                        onDelete = { vm.delete(m); expanded = null },
                    )
                }
            }
        }
        if (showOutboundSheet) {
            OutboundAiCallSheet(onDismiss = { showOutboundSheet = false })
        }
    }
}

@Composable
private fun EngineDot(status: EngineStatus, onClick: () -> Unit) {
    val color = when {
        !status.running -> Ab.Red
        status.state in setOf("ringing", "answering", "greeting", "recording") -> Ab.Amber
        else -> Ab.Mint
    }
    LumaStatusDot(color = color, pulsing = true, onClick = onClick)
}

@Composable
private fun TriageCard(
    m: Voicemail,
    expanded: Boolean,
    stereo: Pair<FloatArray, FloatArray>?,
    playback: PlaybackState,
    speakerOn: Boolean,
    onToggleSpeaker: () -> Unit,
    onClick: () -> Unit,
    onPlay: () -> Unit,
    onSeek: (Float) -> Unit,
    onSpeed: () -> Unit,
    onCopyLine: (String) -> Unit,
    onCall: () -> Unit,
    onAllow: () -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
) {
    val mine = playback.key == m.id
    val isBlocked = m.source == Voicemail.SOURCE_BLOCKED
    val isScreened = m.source == Voicemail.SOURCE_SCREENED || m.source == Voicemail.SOURCE_LIVE_VOICEMAIL
    val is1600 = CallRouter.isTrai1600Service(CallRouter.normalizeIndiaDigits(m.number))
    var showAllLines by rememberSaveable(m.id) { mutableStateOf(false) }

    val (badgeLabel, badgeColor) = when {
        isBlocked -> "Blocked" to Ab.Red
        isScreened -> "Screened" to Ab.Coral
        else -> "Voicemail" to Ab.Slate
    }

    val snippet = when {
        isBlocked -> "Auto-declined · TRAI 140- prefix"
        !m.summary.isNullOrBlank() -> m.summary
        else -> m.transcript.firstOrNull { it.fromCaller }?.text?.let { "“$it”" }
            ?: m.transcript.firstOrNull()?.text
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(if (expanded) Ab.Glass2 else Ab.Glass1)
            .border(1.dp, if (expanded) Ab.HairlineHi else Ab.Hairline, RoundedCornerShape(22.dp))
            .clickable(onClick = onClick)
            .animateContentSize(spring(stiffness = 480f))
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(m.name, m.number.ifBlank { m.id }, size = 42.dp, unread = m.unread)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        m.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = if (m.unread) FontWeight.SemiBold else FontWeight.Medium,
                        color = Ab.Text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "${relative(m.receivedAt)} · ${formatDuration(m.durationMs)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = Ab.Faint,
                    )
                }
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(badgeColor.copy(alpha = 0.12f))
                            .border(1.dp, badgeColor.copy(alpha = 0.25f), RoundedCornerShape(50))
                            .padding(horizontal = 7.dp, vertical = 2.dp)
                    ) {
                        Text(badgeLabel, fontSize = 10.sp, fontWeight = FontWeight.Medium, color = badgeColor)
                    }
                    if (!m.category.isNullOrBlank() && !isBlocked) {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(Ab.Glass2)
                                .border(1.dp, Ab.Hairline, RoundedCornerShape(50))
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        ) {
                            Text(m.category, fontSize = 10.sp, fontWeight = FontWeight.Medium, color = Ab.Mist)
                        }
                    }
                    if (is1600) {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(Ab.Amber.copy(alpha = 0.12f))
                                .border(1.dp, Ab.Amber.copy(alpha = 0.26f), RoundedCornerShape(50))
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        ) {
                            Text("1600", style = MaterialTheme.typography.labelSmall, color = Ab.Amber)
                        }
                    }
                }
                if (!expanded && !snippet.isNullOrBlank()) {
                    Spacer(Modifier.height(5.dp))
                    Text(
                        snippet,
                        style = MaterialTheme.typography.bodySmall,
                        color = Ab.Muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        AnimatedVisibility(expanded, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
            Column(Modifier.padding(top = 14.dp)) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(Ab.Hairline))
                Spacer(Modifier.height(13.dp))

                if (isBlocked) {
                    Text(
                        "Dropped automatically before ringing under Auto-Drop.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Ab.Muted,
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CardAction("Allow", Ab.Mint, Modifier.weight(1f), enabled = m.number.isNotBlank(), onClick = onAllow)
                        CardAction("Call back", Ab.Text, Modifier.weight(1f), enabled = m.number.isNotBlank(), onClick = onCall)
                        CardAction("Delete", Ab.Red, Modifier.weight(1f), onClick = onDelete)
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        PlayButton(mine && playback.playing, 42.dp, onPlay)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            val left = stereo?.first ?: FloatArray(40) { 0.08f }
                            val right = stereo?.second ?: FloatArray(40) { 0.04f }
                            StereoWaveform(left, right, if (mine) playback.progress else 0f, height = 44.dp, onSeek = onSeek)
                            Spacer(Modifier.height(4.dp))
                            Row {
                                Text(formatDuration(if (mine) playback.positionMs else 0), style = MaterialTheme.typography.labelSmall, color = Ab.Faint)
                                Spacer(Modifier.weight(1f))
                                Text(formatDuration(m.durationMs), style = MaterialTheme.typography.labelSmall, color = Ab.Faint)
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        MiniPill("${playback.speed.let { if (it % 1f == 0f) it.toInt().toString() else it.toString() }}×", false, onSpeed)
                        MiniPill(
                            text = if (speakerOn) "Speaker" else "Earpiece",
                            active = speakerOn,
                            onClick = onToggleSpeaker,
                        )
                        Spacer(Modifier.weight(1f))
                        LegendDot(Ab.Text.copy(0.9f), "Caller")
                        Spacer(Modifier.width(8.dp))
                        LegendDot(Ab.Coral, "You")
                    }

                    if (m.transcript.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        val visible = if (showAllLines || m.transcript.size <= 3) m.transcript else m.transcript.take(2)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            visible.forEach { line ->
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = if (line.fromCaller) Arrangement.Start else Arrangement.End,
                                ) {
                                    Box(
                                        Modifier
                                            .widthIn(max = 260.dp)
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(if (line.fromCaller) Color(0x55000000) else Ab.Glass2)
                                            .border(1.dp, Ab.Hairline, RoundedCornerShape(14.dp))
                                            .clickable { onCopyLine(line.text) }
                                            .padding(horizontal = 11.dp, vertical = 7.dp)
                                    ) {
                                        Text(
                                            line.text,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (line.fromCaller) Ab.Text.copy(0.94f) else Ab.Text.copy(0.78f),
                                        )
                                    }
                                }
                            }
                            if (m.transcript.size > 3) {
                                Text(
                                    if (showAllLines) "Collapse transcript" else "Show all ${m.transcript.size} lines",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = Ab.Muted,
                                    modifier = Modifier.clickable { showAllLines = !showAllLines }.padding(vertical = 4.dp),
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CardAction("Call back", Ab.Mint, Modifier.weight(1f), enabled = m.number.isNotBlank(), onClick = onCall)
                        CardAction(if (m.archived) "Restore" else "Archive", Ab.Text, Modifier.weight(1f), onClick = onArchive)
                        CardAction("Delete", Ab.Red, Modifier.weight(1f), onClick = onDelete)
                    }
                }
            }
        }
    }
}

@Composable
private fun MiniPill(text: String, active: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(if (active) Ab.Glass3 else Ab.Glass1)
            .border(1.dp, if (active) Ab.HairlineHi else Ab.Hairline, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(text, style = MaterialTheme.typography.labelMedium, color = if (active) Ab.Text else Ab.Muted)
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(4.dp))
        Text(label, fontSize = 10.sp, color = Ab.Faint)
    }
}

@Composable
private fun CardAction(label: String, tint: Color, modifier: Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (tint == Ab.Text) Ab.Glass2 else tint.copy(alpha = 0.09f))
            .border(1.dp, if (tint == Ab.Text) Ab.Hairline else tint.copy(alpha = 0.20f), RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = tint.copy(alpha = if (enabled) 1f else 0.35f))
    }
}

@Composable
private fun EmptyState(archived: Boolean, filter: TriageFilter, running: Boolean) {
    Column(Modifier.fillMaxWidth().padding(top = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Rings(size = 170.dp) { TriagePrismMark(size = 34.dp) }
        Spacer(Modifier.height(18.dp))
        Text(
            when {
                archived -> "Nothing archived"
                filter != TriageFilter.All -> "No ${filter.label.lowercase()} calls"
                else -> "All clear"
            },
            style = MaterialTheme.typography.titleLarge,
            color = Ab.Text,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            when {
                archived -> "Archived calls stay tucked away here."
                filter != TriageFilter.All -> "Try switching back to All to see other entries."
                running -> "Screened calls, voicemails, and blocked\nnumbers will appear here."
                else -> "Engine is off — tap the red status dot above to start."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = Ab.Muted,
            textAlign = TextAlign.Center,
        )
    }
}

private fun relative(t: Long): String =
    DateUtils.getRelativeTimeSpanString(t, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OutboundAiCallSheet(
    onDismiss: () -> Unit,
) {
    var number by remember { mutableStateOf("") }
    var goal by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    val app = TriageApp.instance
    val presets = listOf(
        "Book appointment" to "Book an appointment for tomorrow evening and confirm the time and fee.",
        "Check order status" to "Ask for the current delivery status and estimated arrival time.",
        "Opening hours" to "Ask what time they open and close today.",
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Ab.Surface,
        contentColor = Ab.Text,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
        ) {
            Text("Place an AI call", style = MaterialTheme.typography.titleLarge, color = Ab.Text)
            Spacer(Modifier.height(4.dp))
            Text(
                "Triage dials the number and lets Gemini Live talk for you. You can whisper hints, take over, or hang up anytime.",
                style = MaterialTheme.typography.bodySmall,
                color = Ab.Muted,
            )
            Spacer(Modifier.height(14.dp))
            OutlinedTextField(
                value = number,
                onValueChange = { number = it; errorMsg = null },
                label = { Text("Phone number") },
                placeholder = { Text("+91 98765 43210") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Ab.HairlineHi,
                    unfocusedBorderColor = Ab.Hairline,
                    cursorColor = Ab.Text,
                    focusedTextColor = Ab.Text,
                    unfocusedTextColor = Ab.Text,
                ),
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = goal,
                onValueChange = { goal = it; errorMsg = null },
                label = { Text("What should Gemini say / do?") },
                placeholder = { Text("e.g., Book a haircut tomorrow at 5 PM for Sai") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Ab.HairlineHi,
                    unfocusedBorderColor = Ab.Hairline,
                    cursorColor = Ab.Text,
                    focusedTextColor = Ab.Text,
                    unfocusedTextColor = Ab.Text,
                ),
            )
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                presets.forEach { (label, prompt) ->
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(Ab.Glass2)
                            .border(1.dp, Ab.Hairline, RoundedCornerShape(50))
                            .clickable { goal = prompt; errorMsg = null }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(label, style = MaterialTheme.typography.labelSmall, color = Ab.Muted)
                    }
                }
            }
            if (!errorMsg.isNullOrBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(errorMsg!!, style = MaterialTheme.typography.bodySmall, color = Ab.Coral)
            }
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    val err = app.screening.startOutboundAiCall(number, goal)
                    if (err != null) errorMsg = err else onDismiss()
                },
                modifier = Modifier.fillMaxWidth().height(50.dp),
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Ab.Mint,
                    contentColor = Ab.Ink,
                ),
            ) {
                Icon(Icons.Rounded.PhoneForwarded, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Start AI call", style = MaterialTheme.typography.labelLarge)
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
