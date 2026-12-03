package com.starpulse.qnx.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object HudColors {
    val Background = Color(0xFF05080D)
    val Panel = Color(0xFF0C131C)
    val PanelBorder = Color(0xFF1C2A3A)
    val Cyan = Color(0xFF22D3EE)
    val Green = Color(0xFF34D399)
    val Amber = Color(0xFFFBBF24)
    val Red = Color(0xFFF87171)
    val Violet = Color(0xFFA78BFA)
    val TextPrimary = Color(0xFFE6EDF5)
    val TextMuted = Color(0xFF7D8DA1)
}

private val HudScheme = darkColorScheme(
    primary = HudColors.Cyan,
    onPrimary = Color(0xFF00141A),
    secondary = HudColors.Green,
    tertiary = HudColors.Violet,
    background = HudColors.Background,
    onBackground = HudColors.TextPrimary,
    surface = HudColors.Panel,
    onSurface = HudColors.TextPrimary,
    surfaceVariant = Color(0xFF121C28),
    onSurfaceVariant = HudColors.TextMuted,
    outline = HudColors.PanelBorder,
    error = HudColors.Red,
)

@Composable
fun StarPulseTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = HudScheme, content = content)
}
