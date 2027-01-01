package dev.afterbeep.ui

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.afterbeep.TriageApp
import dev.afterbeep.screening.QuickReplyChip
import dev.afterbeep.screening.ScreeningPhase
import dev.afterbeep.screening.ScreeningUiState
import dev.afterbeep.ui.components.LumaVeilBackdrop
import dev.afterbeep.ui.theme.Ab
import dev.afterbeep.ui.theme.TriageTheme
import kotlinx.coroutines.delay

/**
 * Full-screen ColorOS 17–style live call screening screen.
 *
 * Features:
 * - Real live wallpaper blur (Android 12+ Window.setBackgroundBlurRadius) + warm ambient scrim
 * - Native AGSL Luma Veil shimmer while waiting for the caller's first words, crossfading out on reveal
 * - Borderless caller transcript text + frosted right-aligned reply bubbles
 * - Embedded ↑ send button inside the Type-to-Speak pill
 * - 3-button bottom bar: Listen In (Ear-Peek), Hang Up, and Answer Live
 */
class ScreeningActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        enableEdgeToEdge()

        val app = TriageApp.instance
        val coord = app.screening
        if (app.repository.settings.state.value.flagSecureScreening) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
        if (intent?.getBooleanExtra(EXTRA_START_MANUAL_SCREENING, false) == true) {
            coord.acceptManualScreening()
        }
        setContent {
            TriageTheme {
                val ui by coord.state.collectAsStateWithLifecycle()
                val settings by app.repository.settings.state.collectAsStateWithLifecycle()
                LaunchedEffect(ui.active) {
                    if (!ui.active) finish()
                }
                FullScreenScreeningUi(
                    state = ui,
                    warmTheme = settings.screeningSheetStyle == "afterbeep",
                    onMinimize = { finish() },
                    onChip = { coord.sendQuickReply(it) },
                    onSpeak = { coord.speakCustomText(it) },
                    onTyping = { coord.pauseSilenceMonitorForTyping() },
                    onTogglePeek = { coord.toggleEarPeek() },
                    onToggleChimeIn = { coord.toggleChimeIn() },
                    onAnswerLive = { coord.answerLive() },
                    onHangup = { coord.hangup() },
                    onTapCanvas = { coord.stopSyntheticRing() },
                )
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_START_MANUAL_SCREENING, false)) {
            TriageApp.instance.screening.acceptManualScreening()
        }
    }

    companion object {
        const val EXTRA_START_MANUAL_SCREENING = "start_manual_screening"
    }
}

@Composable
private fun FullScreenScreeningUi(
    state: ScreeningUiState,
    warmTheme: Boolean,
    onMinimize: () -> Unit,
    onChip: (QuickReplyChip) -> Unit,
    onSpeak: (String) -> Unit,
    onTyping: () -> Unit,
    onTogglePeek: () -> Unit,
    onToggleChimeIn: () -> Unit,
    onAnswerLive: () -> Unit,
    onHangup: () -> Unit,
    onTapCanvas: () -> Unit,
) {
    val coord = TriageApp.instance.screening
    var customText by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    // Live call duration timer anchored to call start so minimize/reopen preserves elapsed time
    var elapsedSec by remember { mutableIntStateOf(0) }
    LaunchedEffect(state.active, state.startedAtMs) {
        while (state.active) {
            elapsedSec = if (state.startedAtMs > 0L) {
                ((System.currentTimeMillis() - state.startedAtMs) / 1000L).toInt().coerceAtLeast(0)
            } else 0
            delay(1000)
        }
    }

    val hasCallerSpoken = state.transcript.any { it.fromCaller } || state.partialText.isNotBlank()
    // Keep Luma Veil subtly alive whenever listening/speaking; brighter & taller before first caller words
    val veilAlpha by animateFloatAsState(
        targetValue = when {
            !hasCallerSpoken -> 0.78f
            state.phase == ScreeningPhase.SPEAKING -> 0.56f
            else -> 0.36f
        },
        animationSpec = tween(durationMillis = 550),
        label = "lumaVeilAlpha",
    )

    LaunchedEffect(state.transcript.size, state.partialText) {
        listState.animateScrollToItem(state.transcript.size)
    }

    val answerGreen = if (warmTheme) Ab.Mint else Color(0xFF1FC774)
    val hangupRed = if (warmTheme) Ab.Red else Color(0xFFE53935)
    val glassFill = Color(0x1CFFFFFF)
    val glassBorder = if (warmTheme) Color(0x38FF8A4C) else Color(0x28FFFFFF)

    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0C10))
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        if (warmTheme) Color(0x663B2318) else Color(0x66202633),
                        Color(0x40101116),
                        Color(0x000A0B0F),
                    ),
                    center = Offset(780f, 520f),
                    radius = 1200f,
                )
            )
            .clickable(interactionSource = null, indication = null, onClick = onTapCanvas)
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 20.dp),
        ) {
            // Top bar: pushed below ColorOS dynamic island call pill so controls never overlap
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 96.dp, bottom = 14.dp),
            ) {
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onMinimize)
                        .align(Alignment.CenterStart),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Minimize",
                        tint = Color.White.copy(alpha = 0.88f),
                        modifier = Modifier.size(24.dp),
                    )
                }

                Column(
                    Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        state.displayName,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        letterSpacing = (-0.3).sp,
                    )
                    Spacer(Modifier.height(4.dp))
                    val timer = "%02d:%02d".format(elapsedSec / 60, elapsedSec % 60)
                    val subtitle = buildString {
                        append(
                            when {
                                state.isOutbound -> "AI Call · "
                                state.liveVoicemailMode -> "Voicemail active · "
                                state.isTrai1600 -> "TRAI 1600 · "
                                else -> "Live Screening · "
                            }
                        )
                        append(timer)
                    }
                    Text(
                        subtitle,
                        fontSize = 14.sp,
                        color = Color.White.copy(alpha = 0.62f),
                    )
                }
            }

            // Airy conversation canvas: frosted bubbles for our replies, borderless white text for caller
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                items(
                    items = state.transcript,
                    key = { "${it.timestampMs}-${it.fromCaller}-${it.text.hashCode()}" },
                ) { line ->
                    if (line.fromCaller) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Start,
                        ) {
                            Box(
                                Modifier
                                    .wrapContentWidth()
                                    .widthIn(max = 290.dp)
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(Color(0x33000000))
                                    .border(1.dp, Color(0x28FFFFFF), RoundedCornerShape(20.dp))
                                    .padding(horizontal = 16.dp, vertical = 12.dp)
                            ) {
                                Text(
                                    text = line.text,
                                    fontSize = 17.sp,
                                    lineHeight = 24.sp,
                                    color = Color.White.copy(alpha = 0.96f),
                                )
                            }
                        }
                    } else {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            Box(
                                Modifier
                                    .wrapContentWidth()
                                    .widthIn(max = 290.dp)
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(glassFill)
                                    .border(1.dp, glassBorder, RoundedCornerShape(20.dp))
                                    .padding(horizontal = 16.dp, vertical = 12.dp)
                            ) {
                                Text(
                                    text = line.text,
                                    fontSize = 16.sp,
                                    lineHeight = 23.sp,
                                    color = if (warmTheme) Ab.Amber else Color.White.copy(alpha = 0.92f),
                                )
                            }
                        }
                    }
                }

                // Persistent Luma Veil status card (taller pre-reveal, compact strip while actively listening/speaking)
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (state.partialText.isNotBlank()) {
                            Box(
                                Modifier
                                    .wrapContentWidth()
                                    .widthIn(max = 290.dp)
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(Color(0x26000000))
                                    .border(1.dp, Color(0x24FFFFFF), RoundedCornerShape(20.dp))
                                    .padding(horizontal = 16.dp, vertical = 12.dp)
                            ) {
                                Text(
                                    text = state.partialText + "…",
                                    fontSize = 17.sp,
                                    lineHeight = 24.sp,
                                    color = Color.White.copy(alpha = 0.84f),
                                )
                            }
                        }
                        Box(
                            Modifier
                                .fillMaxWidth(if (!hasCallerSpoken) 0.92f else 0.72f)
                                .height(if (!hasCallerSpoken) 116.dp else 46.dp)
                                .clip(RoundedCornerShape(if (!hasCallerSpoken) 22.dp else 16.dp))
                                .border(1.dp, glassBorder, RoundedCornerShape(if (!hasCallerSpoken) 22.dp else 16.dp))
                        ) {
                            LumaVeilBackdrop(
                                intensity = veilAlpha,
                                warmTint = warmTheme,
                            )
                            Text(
                                text = when {
                                    state.isOutbound && state.phase == ScreeningPhase.ANSWERING -> "Dialing…"
                                    state.phase == ScreeningPhase.GREETING -> if (state.liveVoicemailMode) "Playing voicemail greeting…" else "Playing greeting…"
                                    state.phase == ScreeningPhase.SPEAKING -> "Speaking reply…"
                                    state.chimeInEnabled -> "Mic live — speaking to caller"
                                    state.earPeekEnabled -> "Listening in (mic muted)"
                                    state.liveVoicemailMode -> "Voicemail active · recording…"
                                    !hasCallerSpoken -> if (state.isOutbound) "Waiting for answer…" else "Listening for caller…"
                                    else -> "Listening…"
                                },
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color.White.copy(alpha = 0.82f),
                                modifier = Modifier
                                    .align(if (!hasCallerSpoken) Alignment.BottomStart else Alignment.CenterStart)
                                    .padding(horizontal = 16.dp, vertical = if (!hasCallerSpoken) 14.dp else 0.dp),
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            // Quick-reply frosted pill chips
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                state.chips.ifEmpty { coord.defaultChips }.forEach { chip ->
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(Color(0x22FFFFFF))
                            .border(1.dp, Color(0x28FFFFFF), RoundedCornerShape(99.dp))
                            .clickable { onChip(chip) }
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        Text(
                            chip.label,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color.White.copy(alpha = 0.94f),
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            // Full-width frosted capsule with embedded circular ↑ button
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .clip(RoundedCornerShape(99.dp))
                    .background(Color(0x1EFFFFFF))
                    .border(1.dp, Color(0x2BFFFFFF), RoundedCornerShape(99.dp))
                    .padding(start = 20.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (customText.isEmpty()) {
                        Text(
                            if (state.autonomousActive) "Whisper hint to AI..." else "Type to speak...",
                            fontSize = 16.sp,
                            color = Color.White.copy(alpha = 0.62f),
                        )
                    }
                    BasicTextField(
                        value = customText,
                        onValueChange = {
                            customText = it
                            if (it.isNotEmpty()) onTyping()
                        },
                        singleLine = true,
                        textStyle = TextStyle(color = Color.White, fontSize = 16.sp),
                        cursorBrush = SolidColor(Color.White),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = {
                            if (customText.isNotBlank()) {
                                onSpeak(customText)
                                customText = ""
                            }
                        }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Box(
                    Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(if (customText.isNotBlank()) Color.White else Color.White.copy(alpha = 0.24f))
                        .clickable(enabled = customText.isNotBlank()) {
                            onSpeak(customText)
                            customText = ""
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Rounded.ArrowUpward,
                        contentDescription = "Speak into call",
                        tint = Color(0xFF141519),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Spacer(Modifier.height(18.dp))

            // Bottom 4-button call bar with clear micro-labels: Listen in | Chime in | Hang up | Answer
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.Top,
            ) {
                // Circular Listen-In (Ear-Peek) toggle
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier
                            .size(56.dp)
                            .clip(CircleShape)
                            .background(if (state.earPeekEnabled) Color.White else Color(0x26FFFFFF))
                            .border(1.dp, Color(0x24FFFFFF), CircleShape)
                            .clickable(onClick = onTogglePeek),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (state.earPeekEnabled) Icons.AutoMirrored.Rounded.VolumeUp else Icons.AutoMirrored.Rounded.VolumeOff,
                            contentDescription = "Listen in",
                            tint = if (state.earPeekEnabled) Color(0xFF141519) else Color.White,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                    Spacer(Modifier.height(5.dp))
                    Text(
                        if (state.earPeekEnabled) "Listening" else "Listen in",
                        fontSize = 11.sp,
                        color = Color.White.copy(alpha = 0.72f),
                    )
                }

                // Circular Chime-in (temporary mic unmute) toggle
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier
                            .size(56.dp)
                            .clip(CircleShape)
                            .background(if (state.chimeInEnabled) Color(0xFFFF8A4C) else Color(0x26FFFFFF))
                            .border(1.dp, Color(0x24FFFFFF), CircleShape)
                            .clickable(onClick = onToggleChimeIn),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (state.chimeInEnabled) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                            contentDescription = "Chime in",
                            tint = if (state.chimeInEnabled) Color(0xFF141519) else Color.White,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                    Spacer(Modifier.height(5.dp))
                    Text(
                        if (state.chimeInEnabled) "Mic live" else "Chime in",
                        fontSize = 11.sp,
                        color = Color.White.copy(alpha = 0.72f),
                    )
                }

                // Wide Red Hang Up pill
                Column(
                    Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .clip(RoundedCornerShape(99.dp))
                            .background(hangupRed)
                            .clickable(onClick = onHangup),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Rounded.CallEnd,
                            contentDescription = "Hang up",
                            tint = Color.White,
                            modifier = Modifier.size(26.dp),
                        )
                    }
                    Spacer(Modifier.height(5.dp))
                    Text("Hang up", fontSize = 11.sp, color = Color.White.copy(alpha = 0.72f))
                }

                // Wide Green Answer Live pill
                Column(
                    Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .clip(RoundedCornerShape(99.dp))
                            .background(answerGreen)
                            .clickable(onClick = onAnswerLive),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Rounded.Call,
                            contentDescription = "Answer",
                            tint = Color.White,
                            modifier = Modifier.size(26.dp),
                        )
                    }
                    Spacer(Modifier.height(5.dp))
                    Text("Answer", fontSize = 11.sp, color = Color.White.copy(alpha = 0.72f))
                }
            }
        }
    }
}
