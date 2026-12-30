package io.spectrafield.research.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val VoidBg = Color(0xFF070C14)
val CardSurface = Color(0xFF0F1826)
val CardBorder = Color(0xFF1D2D44)
val CyanAccent = Color(0xFF00E5FF)
val EmeraldAccent = Color(0xFF00FFA3)
val AmberAccent = Color(0xFFFFB300)
val VioletAccent = Color(0xFFB388FF)
val CoralAlert = Color(0xFFFF5252)
val TextPrimary = Color(0xFFEAF2FF)
val TextMuted = Color(0xFF8CA2C0)

private val SpectraDarkColors = darkColorScheme(
    primary = CyanAccent,
    onPrimary = Color(0xFF002630),
    secondary = EmeraldAccent,
    onSecondary = Color(0xFF002918),
    tertiary = VioletAccent,
    background = VoidBg,
    onBackground = TextPrimary,
    surface = CardSurface,
    onSurface = TextPrimary,
    surfaceVariant = Color(0xFF152236),
    onSurfaceVariant = TextMuted,
    error = CoralAlert
)

private val SpectraTypography = Typography(
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        letterSpacing = 0.2.sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp
    )
)

@Composable
fun SpectraFieldTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = SpectraDarkColors,
        typography = SpectraTypography,
        content = content
    )
}
