package com.secondbrain.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object SbColors {
    val Accent = Color(0xFFFF8A1F)
    val AccentSoft = Color(0xFFFFB469)
    val AccentDark = Color(0xFF3A2410)
    val Background = Color(0xFF0D0F13)
    val Surface = Color(0xFF151922)
    val SurfaceElevated = Color(0xFF1C222F)
    val SurfaceHover = Color(0xFF242C3B)
    val Border = Color(0xFF2B3242)
    val BorderSoft = Color(0xFF222936)
    val TextPrimary = Color(0xFFF3F5F8)
    val TextSecondary = Color(0xFF9AA5B5)
    val TextMuted = Color(0xFF6F7A8C)
    val Success = Color(0xFF4ADE80)
    val Warning = Color(0xFFFFB020)
    val Error = Color(0xFFFF6B6B)
}

private val DarkOrangeScheme = darkColorScheme(
    primary = SbColors.Accent,
    onPrimary = Color(0xFF1B1000),
    primaryContainer = SbColors.AccentDark,
    onPrimaryContainer = SbColors.AccentSoft,
    secondary = SbColors.AccentSoft,
    onSecondary = Color(0xFF1B1000),
    background = SbColors.Background,
    onBackground = SbColors.TextPrimary,
    surface = SbColors.Surface,
    onSurface = SbColors.TextPrimary,
    surfaceVariant = SbColors.SurfaceElevated,
    onSurfaceVariant = SbColors.TextSecondary,
    outline = SbColors.Border,
    outlineVariant = SbColors.BorderSoft,
    error = SbColors.Error,
    onError = Color(0xFF2A0808),
)

@Composable
fun SecondBrainTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkOrangeScheme,
        content = content,
    )
}
