package com.starpulse.qnx.ui.theme

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight

object HudColors {
    val Background = Color(0xFF000000)
    val Panel = Color(0xFF000000)
    val PanelBorder = Color(0xFF2B3A4E)
    val Cyan = Color(0xFF1A73E8)       // Royal-Cerulean Google Blue
    val Green = Color(0xFF1A73E8)      // Royal-Cerulean Google Blue (live/nominal)
    val Amber = Color(0xFF8AB4F8)      // Soft Cerulean accent
    val Red = Color(0xFF8AB4F8)        // Ice-Cerulean highlight (zero red anywhere)
    val Violet = Color(0xFF4285F4)     // Bright Google Blue
    val TextPrimary = Color(0xFFFFFFFF)
    val TextMuted = Color(0xFFD0D7E2)
    /** Cerulean #007BA7 — explicit exception for the Reset for New Drive button only. */
    val ResetCerulean = Color(0xFF007BA7)
}

private val HudScheme = darkColorScheme(
    primary = HudColors.Cyan,
    onPrimary = Color.White,
    secondary = HudColors.Violet,
    onSecondary = Color.White,
    tertiary = HudColors.Amber,
    onTertiary = Color.Black,
    background = Color.Black,
    onBackground = Color.White,
    surface = Color.Black,
    onSurface = Color.White,
    surfaceVariant = Color(0xFF0A0E14),
    onSurfaceVariant = HudColors.TextMuted,
    outline = HudColors.PanelBorder,
    error = HudColors.Amber,
    onError = Color.Black,
)

private val SpaceXTypography = Typography().let { base ->
    Typography(
        displayLarge = base.displayLarge.copy(fontWeight = FontWeight.Bold),
        displayMedium = base.displayMedium.copy(fontWeight = FontWeight.Bold),
        displaySmall = base.displaySmall.copy(fontWeight = FontWeight.Bold),
        headlineLarge = base.headlineLarge.copy(fontWeight = FontWeight.Bold),
        headlineMedium = base.headlineMedium.copy(fontWeight = FontWeight.Bold),
        headlineSmall = base.headlineSmall.copy(fontWeight = FontWeight.Bold),
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.Bold),
        titleMedium = base.titleMedium.copy(fontWeight = FontWeight.Bold),
        titleSmall = base.titleSmall.copy(fontWeight = FontWeight.Bold),
        bodyLarge = base.bodyLarge.copy(fontWeight = FontWeight.Bold),
        bodyMedium = base.bodyMedium.copy(fontWeight = FontWeight.Bold),
        bodySmall = base.bodySmall.copy(fontWeight = FontWeight.Bold),
        labelLarge = base.labelLarge.copy(fontWeight = FontWeight.Bold),
        labelMedium = base.labelMedium.copy(fontWeight = FontWeight.Bold),
        labelSmall = base.labelSmall.copy(fontWeight = FontWeight.Bold),
    )
}

@Composable
fun StarPulseTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = HudScheme,
        typography = SpaceXTypography,
    ) {
        CompositionLocalProvider(
            LocalTextStyle provides TextStyle(fontWeight = FontWeight.Bold),
            content = content,
        )
    }
}
