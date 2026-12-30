package dev.afterbeep.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * Triage monochrome obsidian-glass palette born from Luma Veil:
 * - Pure white active controls; color is strictly semantic, never decorative.
 */
object Ab {
    val Ink = Color(0xFF0B0C10)
    val Surface = Color(0xFF12141A)
    val Surface2 = Color(0xFF181B22)
    val Surface3 = Color(0xFF21252F)
    val Outline = Color(0xFF292E3A)
    val Glass1 = Color(0x0BFFFFFF) // ~4.3%
    val Glass2 = Color(0x13FFFFFF) // ~7.5%
    val Glass3 = Color(0x1FFFFFFF) // ~12%
    val Hairline = Color(0x18FFFFFF)
    val HairlineHi = Color(0x33FFFFFF)

    val Text = Color(0xFFF2F4F8)
    val Muted = Color(0xFF9AA1AF)
    val Faint = Color(0xFF7D848F)
    val Slate = Color(0xFF8E95A4)
    val Mist = Color(0xFFD7E2F8)

    // Semantic accents only
    val Mint = Color(0xFF43E5A0)   // cleared / healthy / ring through / call back
    val Amber = Color(0xFFF5B041)  // TRAI 1600- transactional / service
    val Orange = Color(0xFFFF8A4C) // legacy alias kept for ScreeningActivity warm mode
    val Coral = Color(0xFFFF6B4A)  // live screening / intercept
    val Red = Color(0xFFFF5470)    // blocked / auto-drop / destructive

    // Monochrome primary brush (replaces legacy loud orange gradients)
    val Beep = Brush.linearGradient(listOf(Color(0xFFF2F4F8), Color(0xFFDCE2EC)))
    val BeepH = Brush.horizontalGradient(listOf(Color(0xFFF2F4F8), Color(0xFFE6EAF2)))

    val avatarPairs = listOf(
        Color(0xFF232732) to Color(0xFF161921),
    )
}

private val scheme = darkColorScheme(
    primary = Ab.Text,
    onPrimary = Ab.Ink,
    secondary = Ab.Mist,
    tertiary = Ab.Mint,
    background = Ab.Ink,
    onBackground = Ab.Text,
    surface = Ab.Surface,
    onSurface = Ab.Text,
    surfaceVariant = Ab.Surface2,
    onSurfaceVariant = Ab.Muted,
    surfaceContainer = Ab.Surface,
    surfaceContainerHigh = Ab.Surface2,
    surfaceContainerHighest = Ab.Surface3,
    outline = Ab.Outline,
    outlineVariant = Ab.Hairline,
    error = Ab.Red,
)

private val f = FontFamily.SansSerif
private val mono = FontFamily.Monospace

private val type = Typography(
    displaySmall = TextStyle(fontFamily = f, fontWeight = FontWeight.SemiBold, fontSize = 32.sp, letterSpacing = (-1.0).sp),
    headlineMedium = TextStyle(fontFamily = f, fontWeight = FontWeight.SemiBold, fontSize = 27.sp, letterSpacing = (-0.7).sp),
    headlineSmall = TextStyle(fontFamily = f, fontWeight = FontWeight.SemiBold, fontSize = 21.sp, letterSpacing = (-0.4).sp),
    titleLarge = TextStyle(fontFamily = f, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, letterSpacing = (-0.2).sp),
    titleMedium = TextStyle(fontFamily = f, fontWeight = FontWeight.Medium, fontSize = 15.sp, letterSpacing = (-0.1).sp),
    titleSmall = TextStyle(fontFamily = f, fontWeight = FontWeight.Medium, fontSize = 13.5.sp),
    bodyLarge = TextStyle(fontFamily = f, fontWeight = FontWeight.Normal, fontSize = 15.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontFamily = f, fontWeight = FontWeight.Normal, fontSize = 13.5.sp, lineHeight = 19.sp),
    bodySmall = TextStyle(fontFamily = f, fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 16.5.sp),
    labelLarge = TextStyle(fontFamily = f, fontWeight = FontWeight.Medium, fontSize = 13.5.sp, letterSpacing = 0.0.sp),
    labelMedium = TextStyle(fontFamily = mono, fontWeight = FontWeight.Medium, fontSize = 11.5.sp, letterSpacing = 0.2.sp, fontFeatureSettings = "tnum"),
    labelSmall = TextStyle(fontFamily = mono, fontWeight = FontWeight.Medium, fontSize = 10.sp, letterSpacing = 0.8.sp, fontFeatureSettings = "tnum"),
)

@Composable
fun AfterbeepTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = scheme, typography = type, content = content)
