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
import dev.afterbeep.screening.ScreeningPhase
import dev.afterbeep.screening.ScreeningUiState
import dev.afterbeep.ui.theme.Ab
import dev.afterbeep.ui.theme.AfterbeepTheme

/**
 * Translucent ColorOS-style floating bottom sheet shown over the lock screen or current app
 * during live call screening. Displays live transcript, one-tap quick replies, Type-to-Speak,
 * Ear-Peek (Listen In), and Answer Live takeover.
 */
class ScreeningActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        enableEdgeToEdge()

        val coord = AfterbeepApp.instance.screening
        setContent {
            AfterbeepTheme {
                val ui by coord.state.collectAsStateWithLifecycle()
                LaunchedEffect(ui.active) {
                    if (!ui.active) finish()
                }
                ScreeningSheet(
                    state = ui,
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
    onChip: (dev.afterbeep.screening.QuickReplyChip) -> Unit,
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
            .background(Color(0x99000000))
            .clickable(onClick = onDismissSilenceRing),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 12.dp, vertical = 12.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(Color(0xF215171C))
                .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(28.dp))
                .clickable(enabled = false) {}
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header: Caller + status badge
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(state.displayName, style = MaterialTheme.typography.titleLarge, color = Ab.Text)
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
                            .clip(RoundedCornerShape(10.dp))
                            .background(Ab.Mint.copy(alpha = 0.18f))
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("TRAI 1600", style = MaterialTheme.typography.labelSmall, color = Ab.Mint)
                    }
                }
            }

            // Live transcript box
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(170.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0xFF0E1014))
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
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(if (line.fromCaller) Color(0xFF222630) else Ab.Orange.copy(alpha = 0.22f))
                                        .padding(horizontal = 12.dp, vertical = 8.dp)
                                ) {
                                    Text(
                                        line.text,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (line.fromCaller) Ab.Text else Ab.Amber,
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
                            .clip(RoundedCornerShape(20.dp))
                            .background(Color(0xFF232732))
                            .border(1.dp, Color(0x22FFFFFF), RoundedCornerShape(20.dp))
                            .clickable { onChip(chip) }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(chip.label, style = MaterialTheme.typography.labelMedium, color = Ab.Text)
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
                    shape = RoundedCornerShape(22.dp),
                    modifier = Modifier.weight(1f),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Ab.Orange,
                        unfocusedBorderColor = Color(0x33FFFFFF),
                        focusedContainerColor = Color(0xFF1C2028),
                        unfocusedContainerColor = Color(0xFF1C2028),
                        focusedTextColor = Ab.Text,
                        unfocusedTextColor = Ab.Text,
                        cursorColor = Ab.Orange,
                    ),
                )
                Box(
                    Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(if (customText.isNotBlank()) Ab.Orange else Color(0xFF2A2E38))
                        .clickable(enabled = customText.isNotBlank()) {
                            onSpeak(customText)
                            customText = ""
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Speak", tint = Ab.Ink, modifier = Modifier.size(20.dp))
                }
            }

            // Bottom Call Controls: Listen In (Ear-Peek), Hang Up, Answer Live
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Ear-Peek toggle
                Row(
                    Modifier
                        .clip(RoundedCornerShape(24.dp))
                        .background(if (state.earPeekEnabled) Ab.Amber.copy(alpha = 0.22f) else Color(0xFF232732))
                        .clickable(onClick = onTogglePeek)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        if (state.earPeekEnabled) Icons.Rounded.Hearing else Icons.Rounded.VolumeOff,
                        contentDescription = "Listen In",
                        tint = if (state.earPeekEnabled) Ab.Amber else Ab.Muted,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (state.earPeekEnabled) "Listening" else "Listen In",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (state.earPeekEnabled) Ab.Amber else Ab.Text,
                    )
                }

                // Hang Up
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(Ab.Red)
                        .clickable(onClick = onHangup),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.CallEnd, contentDescription = "Hang up", tint = Color.White, modifier = Modifier.size(22.dp))
                }

                // Answer Live (Takeover)
                Row(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(24.dp))
                        .background(Ab.Mint)
                        .clickable(onClick = onAnswerLive)
                        .padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.Call, contentDescription = "Answer Live", tint = Ab.Ink, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Answer Live", style = MaterialTheme.typography.labelLarge, color = Ab.Ink)
                }
            }
        }
    }
}
