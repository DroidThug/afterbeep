package dev.afterbeep.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Phone
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.afterbeep.ui.theme.Ab

/** Triage Prism glyph: one incoming white call line splitting into Mint, Amber, and Coral rays. */
@Composable
fun TriagePrismMark(
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    monochrome: Boolean = false,
    tint: Color = Ab.Text,
) {
    Canvas(modifier.size(size)) {
        val sx = this.size.width / 256f
        val sy = this.size.height / 256f
        val strokeW = 14f * sx

        // Incoming beam
        drawLine(
            color = tint,
            start = Offset(22f * sx, 146f * sy),
            end = Offset(96f * sx, 131f * sy),
            strokeWidth = strokeW,
            cap = StrokeCap.Round,
        )
        // Outgoing 3 triage rays
        drawLine(
            color = if (monochrome) tint.copy(0.75f) else Ab.Mint,
            start = Offset(160f * sx, 122f * sy),
            end = Offset(230f * sx, 112f * sy),
            strokeWidth = strokeW,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = if (monochrome) tint.copy(0.55f) else Ab.Amber,
            start = Offset(162f * sx, 130f * sy),
            end = Offset(232f * sx, 138f * sy),
            strokeWidth = strokeW,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = if (monochrome) tint.copy(0.40f) else Ab.Coral,
            start = Offset(164f * sx, 138f * sy),
            end = Offset(226f * sx, 164f * sy),
            strokeWidth = strokeW,
            cap = StrokeCap.Round,
        )
        // Rounded glass prism triangle
        val tri = Path().apply {
            moveTo(122.4f * sx, 76.2f * sy)
            cubicTo(124.8f * sx, 71.9f * sy, 131.2f * sx, 71.9f * sy, 133.6f * sx, 76.2f * sy)
            lineTo(179.4f * sx, 159.4f * sy)
            cubicTo(181.7f * sx, 163.6f * sy, 178.7f * sx, 168.8f * sy, 173.8f * sx, 168.8f * sy)
            lineTo(82.2f * sx, 168.8f * sy)
            cubicTo(77.3f * sx, 168.8f * sy, 74.3f * sx, 163.6f * sy, 76.6f * sx, 159.4f * sy)
            close()
        }
        drawPath(tri, color = Color(0xFF111317).copy(alpha = 0.85f))
        drawPath(tri, color = tint, style = Stroke(width = 16f * sx, join = StrokeJoin.Round))
    }
}

/** Lowercase "triage" wordmark paired with the Prism mark (no trailing amber dot). */
@Composable
fun Wordmark(modifier: Modifier = Modifier, size: Int = 28) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        TriagePrismMark(size = (size * 0.92f).dp)
        Spacer(Modifier.width(9.dp))
        Text(
            "triage",
            fontSize = size.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-size * 0.032).sp,
            color = Ab.Text,
        )
    }
}

/** Single breathing Luma status dot for the top-right header. */
@Composable
fun LumaStatusDot(
    color: Color,
    pulsing: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val t = rememberInfiniteTransition(label = "lumaDot")
    val scale by t.animateFloat(1f, 2.3f, infiniteRepeatable(tween(1900, easing = FastOutSlowInEasing)), label = "s")
    val alpha by t.animateFloat(0.55f, 0f, infiniteRepeatable(tween(1900, easing = FastOutSlowInEasing)), label = "a")
    Box(
        modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(Ab.Glass1)
            .border(1.dp, Ab.Hairline, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (pulsing) {
            Box(
                Modifier
                    .size(9.dp)
                    .graphicsLayer { scaleX = scale; scaleY = scale; this.alpha = alpha }
                    .clip(CircleShape)
                    .background(color)
            )
        }
        Box(Modifier.size(9.dp).clip(CircleShape).background(color))
    }
}

/** Legacy pill helper kept for SetupScreen / compact inline status chips. */
@Composable
fun StatusPill(label: String, color: Color, pulsing: Boolean, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val t = rememberInfiniteTransition(label = "pulse")
    val scale by t.animateFloat(1f, 2.2f, infiniteRepeatable(tween(1600, easing = FastOutSlowInEasing)), label = "s")
    val alpha by t.animateFloat(0.5f, 0f, infiniteRepeatable(tween(1600, easing = FastOutSlowInEasing)), label = "a")
    Row(
        modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.11f))
            .border(1.dp, color.copy(alpha = 0.24f), RoundedCornerShape(50))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(9.dp)) {
            if (pulsing) Box(
                Modifier.size(7.dp).graphicsLayer { scaleX = scale; scaleY = scale; this.alpha = alpha }
                    .clip(CircleShape).background(color)
            )
            Box(Modifier.size(7.dp).clip(CircleShape).background(color))
        }
        Spacer(Modifier.width(7.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = color)
    }
}

/** Monochrome smoked-glass monogram avatar with optional corner unread dot. */
@Composable
fun Avatar(name: String?, seed: String, size: Dp = 42.dp, unread: Boolean = false) {
    Box(Modifier.size(size)) {
        Box(
            Modifier
                .size(size)
                .clip(CircleShape)
                .background(Brush.linearGradient(listOf(Color(0x1EFFFFFF), Color(0x0AFFFFFF))))
                .border(1.dp, Ab.Hairline, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            val initials = name?.split(" ")?.filter { it.isNotBlank() }?.take(2)?.joinToString("") { it.first().uppercase() }
            if (!initials.isNullOrBlank() && initials.first().isLetter()) {
                Text(initials, color = Ab.Text.copy(alpha = 0.92f), fontWeight = FontWeight.Medium, fontSize = (size.value * 0.32).sp)
            } else {
                Icon(Icons.Rounded.Phone, null, tint = Ab.Text.copy(alpha = 0.85f), modifier = Modifier.size(size * 0.42f))
            }
        }
        if (unread) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(Ab.Text)
                    .border(2.dp, Ab.Ink, CircleShape)
            )
        }
    }
}

/** Single-channel bar waveform (monochrome crisp white played fill). Tap / drag to seek. */
@Composable
fun Waveform(
    bars: FloatArray,
    progress: Float,
    modifier: Modifier = Modifier,
    height: Dp = 42.dp,
    onSeek: ((Float) -> Unit)? = null,
) {
    val seek = if (onSeek != null) Modifier
        .pointerInput(Unit) { detectTapGestures { onSeek((it.x / size.width).coerceIn(0f, 1f)) } }
        .pointerInput(Unit) { detectHorizontalDragGestures { ch, _ -> onSeek((ch.position.x / size.width).coerceIn(0f, 1f)) } }
    else Modifier
    Canvas(modifier.fillMaxWidth().height(height).then(seek)) {
        if (bars.isEmpty()) return@Canvas
        val gap = 3.dp.toPx()
        val w = ((size.width - gap * (bars.size - 1)) / bars.size).coerceAtLeast(1.5f)
        bars.forEachIndexed { i, v ->
            val x = i * (w + gap)
            val h = (v * size.height).coerceAtLeast(w)
            val played = (x + w / 2) / size.width <= progress
            val tl = Offset(x, (size.height - h) / 2)
            drawRoundRect(
                color = if (played) Ab.Text else Ab.Text.copy(alpha = 0.24f),
                topLeft = tl,
                size = Size(w, h),
                cornerRadius = CornerRadius(w / 2),
            )
        }
    }
}

/**
 * Dual-channel stereo waveform: Caller (Left) crisp white above center hairline,
 * Assistant (Right) warm coral / cool mist below center hairline. Tap or drag to seek.
 */
@Composable
fun StereoWaveform(
    callerBars: FloatArray,
    assistantBars: FloatArray,
    progress: Float,
    modifier: Modifier = Modifier,
    height: Dp = 46.dp,
    onSeek: ((Float) -> Unit)? = null,
) {
    val count = minOf(callerBars.size, assistantBars.size)
    val seek = if (onSeek != null) Modifier
        .pointerInput(Unit) { detectTapGestures { onSeek((it.x / size.width).coerceIn(0f, 1f)) } }
        .pointerInput(Unit) { detectHorizontalDragGestures { ch, _ -> onSeek((ch.position.x / size.width).coerceIn(0f, 1f)) } }
    else Modifier
    Canvas(modifier.fillMaxWidth().height(height).then(seek)) {
        if (count == 0) return@Canvas
        val mid = size.height / 2f
        drawRect(Ab.Hairline, Offset(0f, mid - 0.5f), Size(size.width, 1f))
        val gap = 2.5.dp.toPx()
        val w = ((size.width - gap * (count - 1)) / count).coerceAtLeast(1.5f)
        val maxHalf = (mid - 3.dp.toPx()).coerceAtLeast(4f)
        for (i in 0 until count) {
            val x = i * (w + gap)
            val played = (x + w / 2f) / size.width <= progress
            val ch = (callerBars[i] * maxHalf).coerceAtLeast(2f)
            val ah = (assistantBars[i] * maxHalf).coerceAtLeast(2f)
            drawRoundRect(
                color = if (played) Ab.Text else Ab.Text.copy(alpha = 0.28f),
                topLeft = Offset(x, mid - 1.5f - ch),
                size = Size(w, ch),
                cornerRadius = CornerRadius(w / 2f),
            )
            drawRoundRect(
                color = if (played) Ab.Coral.copy(alpha = 0.88f) else Ab.Mist.copy(alpha = 0.20f),
                topLeft = Offset(x, mid + 1.5f),
                size = Size(w, ah),
                cornerRadius = CornerRadius(w / 2f),
            )
        }
    }
}

@Composable
fun PlayButton(playing: Boolean, size: Dp = 44.dp, onClick: () -> Unit) {
    Box(
        Modifier.size(size).clip(CircleShape).background(Ab.Text).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
            contentDescription = if (playing) "Pause" else "Play",
            tint = Ab.Ink,
            modifier = Modifier.size(size * 0.52f),
        )
    }
}

@Composable
fun Card(modifier: Modifier = Modifier, padding: Dp = 16.dp, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(Ab.Glass1)
            .border(1.dp, Ab.Hairline, RoundedCornerShape(22.dp))
            .padding(padding),
        content = content,
    )
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier, dotColor: Color? = null) {
    Row(modifier.padding(start = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (dotColor != null) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor))
            Spacer(Modifier.width(7.dp))
        }
        Text(text.uppercase(), style = MaterialTheme.typography.labelSmall, color = Ab.Faint)
    }
}

/** Crisp monochrome primary pill button. */
@Composable
fun BeepButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, leading: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    Row(
        modifier
            .clip(RoundedCornerShape(50))
            .background(if (enabled) Ab.Text else Ab.Glass2)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        leading?.invoke()
        if (leading != null) Spacer(Modifier.width(7.dp))
        Text(text, style = MaterialTheme.typography.labelLarge, color = if (enabled) Ab.Ink else Ab.Faint)
    }
}

@Composable
fun GhostButton(text: String, modifier: Modifier = Modifier, color: Color = Ab.Text, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier
            .clip(RoundedCornerShape(50))
            .background(Ab.Glass1)
            .border(1.dp, Ab.Hairline, RoundedCornerShape(50))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = MaterialTheme.typography.labelLarge, color = if (enabled) color else Ab.Faint) }
}

/** Concentric subtle mist rings for empty states and onboarding. */
@Composable
fun Rings(modifier: Modifier = Modifier, size: Dp = 160.dp, center: @Composable () -> Unit) {
    val t = rememberInfiniteTransition(label = "rings")
    val p by t.animateFloat(0f, 1f, infiniteRepeatable(tween(2800, easing = LinearEasing), RepeatMode.Restart), label = "p")
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(size)) {
            val max = this.size.minDimension / 2
            for (k in 0 until 3) {
                val f = ((p + k / 3f) % 1f)
                drawCircle(Ab.Mist.copy(alpha = (1 - f) * 0.22f), radius = max * (0.35f + 0.65f * f), style = Stroke(1.2.dp.toPx()))
            }
        }
        Box(
            Modifier.size(size * 0.42f).clip(CircleShape).background(Ab.Surface2)
                .border(1.dp, Ab.HairlineHi, CircleShape),
            contentAlignment = Alignment.Center,
        ) { center() }
    }
}

fun formatDuration(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}
