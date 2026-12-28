package dev.afterbeep.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.afterbeep.AfterbeepApp
import dev.afterbeep.screening.QuickReplyChip
import dev.afterbeep.screening.ScreeningPhase
import dev.afterbeep.screening.ScreeningUiState
import dev.afterbeep.ui.theme.Ab
import dev.afterbeep.ui.theme.AfterbeepTheme

private data class SheetPalette(
    val sheetBg: Color,
    val sheetBorder: Color,
    val transcriptBg: Color,
    val callerBubbleBg: Color,
    val meBubbleBg: Color,
    val meBubbleText: Color,
    val chipBg: Color,
    val inputBg: Color,
    val sendBg: Color,
    val sendIcon: Color,
    val peekActiveBg: Color,
    val peekActiveFg: Color,
    val answerBg: Color,
    val answerFg: Color,
    val hangupBg: Color,
    val focusBorder: Color,
)

private fun paletteFor(style: String): SheetPalette =
    if (style == "afterbeep") {
        SheetPalette(
            sheetBg = Color(0xF215171C),
            sheetBorder = Color(0x38FF8A4C),
            transcriptBg = Color(0xFF0D0F14),
            callerBubbleBg = Color(0xFF222630),
            meBubbleBg = Ab.Orange.copy(alpha = 0.22f),
            meBubbleText = Ab.Amber,
            chipBg = Color(0xFF232732),
            inputBg = Color(0xFF1C2028),
            sendBg = Ab.Orange,
            sendIcon = Ab.Ink,
            peekActiveBg = Ab.Amber.copy(alpha = 0.22f),
            peekActiveFg = Ab.Amber,
            answerBg = Ab.Mint,
            answerFg = Ab.Ink,
            hangupBg = Ab.Red,
            focusBorder = Ab.Orange,
        )
    } else {
        // Pure ColorOS 17 monochrome glass + standard OnePlus green/red call pills
        SheetPalette(
            sheetBg = Color(0xEB18181B),
            sheetBorder = Color(0x1FFFFFFF),
            transcriptBg = Color(0x12FFFFFF),
            callerBubbleBg = Color(0x18FFFFFF),
            meBubbleBg = Color(0x2EFFFFFF),
            meBubbleText = Color.White,
            chipBg = Color(0x16FFFFFF),
            inputBg = Color(0x14FFFFFF),
            sendBg = Color.White,
            sendIcon = Color(0xFF111111),
            peekActiveBg = Color.White,
            peekActiveFg = Color(0xFF111111),
            answerBg = Color(0xFF1FC774),
            answerFg = Color(0xFF062113),
            hangupBg = Color(0xFFF0444D),
            focusBorder = Color(0x66FFFFFF),
        )
    }

/**
 * Translucent floating bottom sheet shown over the lock screen or current app during
 * live call screening. Supports both Pure ColorOS 17 monochrome glass (default) and
 * Afterbeep warm theme.
 */
class ScreeningActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        enableEdgeToEdge()

        val app = AfterbeepApp.instance
        val coord = app.screening
        setContent {
            AfterbeepTheme {
                val ui by coord.state.collectAsStateWithLifecycle()
                val settings by app.repository.settings.state.collectAsStateWithLifecycle()
                LaunchedEffect(ui.active) {
                    if (!ui.active) finish()
                }
                ScreeningSheet(
                    state = ui,
                    palette = paletteFor(settings.screeningSheetStyle),
                    onChip = { coord.sendQuickReply(it) },
                    onSpeak = { coord.speakCustomText(it) },
                    onTogglePeek = { coord.toggleEarPeek() },
                    onAnswerLive = { coord.answerLive() },
                    onHangup = { coord.hangup() },
                    onDismissSilenceRing = { coord.stopSyntheticRing() },
                )
            }
        }
    }
}

@Composable
private fun ScreeningSheet(
    state: ScreeningUiState,
    palette: SheetPalette,
    onChip: (QuickReplyChip) -> Unit,
    onSpeak: (String) -> Unit,
    onTogglePeek: () -> Unit,
    onAnswerLive: () -> Unit,
    onHangup: () -> Unit,
    onDismissSilenceRing: () -> Unit,
) {
    val coord = AfterbeepApp.instance.screening
    var customText by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    LaunchedEffect(state.transcript.size, state.partialText) {
        if (state.transcript.isNotEmpty()) {
            listState.animateScrollToItem(state.transcript.lastIndex)
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0x88000000))
            .clickable(onClick = onDismissSilenceRing),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 12.dp, vertical = 12.dp)
                .clip(RoundedCornerShape(30.dp))
                .background(palette.sheetBg)
                .border(1.dp, palette.sheetBorder, RoundedCornerShape(30.dp))
                .clickable(enabled = false) {}
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Subtle eyebrow with signature Afterbeep dot
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(Ab.Orange))
                Text("Afterbeep · Live Screening", style = MaterialTheme.typography.labelSmall, color = Ab.Muted)
            }

            // Header: Caller + status badge
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(state.displayName, style = MaterialTheme.typography.titleLarge, color = Color.White)
                    val sub = buildString {
                        if (state.callerName != null && state.callerNumber.isNotBlank()) {
                            append(state.callerNumber); append(" · ")
                        }
                        append(
                            when (state.phase) {
                                ScreeningPhase.ANSWERING -> "Answering silently…"
                                ScreeningPhase.GREETING -> "Playing greeting…"
                                ScreeningPhase.SPEAKING -> "Speaking reply…"
                                else -> if (state.earPeekEnabled) "Listening in (mic muted)" else "Live screening"
                            }
                        )
                    }
                    Text(sub, style = MaterialTheme.typography.bodySmall, color = Ab.Muted)
                }
                if (state.isTrai1600) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(Color(0x1FFFFFFF))
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("TRAI 1600", style = MaterialTheme.typography.labelSmall, color = Color.White)
                    }
                }
            }

            // Live transcript box
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(170.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(palette.transcriptBg)
                    .padding(12.dp)
            ) {
                if (state.transcript.isEmpty() && state.partialText.isBlank()) {
                    Text(
                        "Waiting for caller to speak…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Ab.Faint,
                        modifier = Modifier.align(Alignment.Center),
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(state.transcript) { line ->
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = if (line.fromCaller) Arrangement.Start else Arrangement.End,
                            ) {
                                Box(
                                    Modifier
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(if (line.fromCaller) palette.callerBubbleBg else palette.meBubbleBg)
                                        .padding(horizontal = 12.dp, vertical = 8.dp)
                                ) {
                                    Text(
                                        line.text,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (line.fromCaller) Color.White else palette.meBubbleText,
                                    )
                                }
                            }
                        }
                        if (state.partialText.isNotBlank()) {
                            item {
                                Text(
                                    state.partialText + " …",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontStyle = FontStyle.Italic,
                                    color = Ab.Muted,
                                    modifier = Modifier.padding(horizontal = 4.dp),
                                )
                            }
                        }
                    }
                }
            }

            // One-tap quick-reply chips
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                coord.defaultChips.forEach { chip ->
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(palette.chipBg)
                            .clickable { onChip(chip) }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(chip.label, style = MaterialTheme.typography.labelMedium, color = Color.White)
                    }
                }
            }

            // Type-to-Speak bar
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = customText,
                    onValueChange = { customText = it },
                    placeholder = { Text("Type to speak into call…", style = MaterialTheme.typography.bodySmall, color = Ab.Faint) },
                    singleLine = true,
                    shape = RoundedCornerShape(99.dp),
                    modifier = Modifier.weight(1f),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = palette.focusBorder,
                        unfocusedBorderColor = Color(0x1FFFFFFF),
                        focusedContainerColor = palette.inputBg,
                        unfocusedContainerColor = palette.inputBg,
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        cursorColor = Color.White,
                    ),
                )
                Box(
                    Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(if (customText.isNotBlank()) palette.sendBg else palette.chipBg)
                        .clickable(enabled = customText.isNotBlank()) {
                            onSpeak(customText)
                            customText = ""
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.AutoMirrored.Rounded.Send,
                        contentDescription = "Speak",
                        tint = if (customText.isNotBlank()) palette.sendIcon else Ab.Muted,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }

            // Bottom Call Controls: Listen In (Ear-Peek), Hang Up, Answer Live
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(99.dp))
                        .background(if (state.earPeekEnabled) palette.peekActiveBg else palette.chipBg)
                        .clickable(onClick = onTogglePeek)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        if (state.earPeekEnabled) Icons.Rounded.Hearing else Icons.Rounded.VolumeOff,
                        contentDescription = "Listen In",
                        tint = if (state.earPeekEnabled) palette.peekActiveFg else Ab.Muted,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (state.earPeekEnabled) "Listening" else "Listen In",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (state.earPeekEnabled) palette.peekActiveFg else Color.White,
                    )
                }

                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(palette.hangupBg)
                        .clickable(onClick = onHangup),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.CallEnd, contentDescription = "Hang up", tint = Color.White, modifier = Modifier.size(22.dp))
                }

                Row(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(99.dp))
                        .background(palette.answerBg)
                        .clickable(onClick = onAnswerLive)
                        .padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.Call, contentDescription = "Answer Live", tint = palette.answerFg, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Answer", style = MaterialTheme.typography.labelLarge, color = palette.answerFg)
                }
            }
        }
    }
}
