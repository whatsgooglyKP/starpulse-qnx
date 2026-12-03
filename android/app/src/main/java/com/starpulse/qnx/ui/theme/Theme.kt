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
    val PanelBorder = Color(0xFF3A3A3A)
    val Cyan = Color(0xFFFFFFFF)
    val Green = Color(0xFFFFFFFF)
    val Amber = Color(0xFFFFFFFF)
    val Red = Color(0xFFFFFFFF)
    val Violet = Color(0xFFFFFFFF)
    val TextPrimary = Color(0xFFFFFFFF)
    val TextMuted = Color(0xFFD4D4D4)
}

private val HudScheme = darkColorScheme(
    primary = Color.White,
    onPrimary = Color.Black,
    secondary = Color.White,
    onSecondary = Color.Black,
    tertiary = Color.White,
    onTertiary = Color.Black,
    background = Color.Black,
    onBackground = Color.White,
    surface = Color.Black,
    onSurface = Color.White,
    surfaceVariant = Color.Black,
    onSurfaceVariant = Color.White,
    outline = HudColors.PanelBorder,
    error = Color.White,
    onError = Color.Black,
)

private val SpaceXTypography = Typography().let { base ->
    Typography(
        displayLarge = base.displayLarge.copy(fontWeight = FontWeight.Bold, color = Color.White),
        displayMedium = base.displayMedium.copy(fontWeight = FontWeight.Bold, color = Color.White),
        displaySmall = base.displaySmall.copy(fontWeight = FontWeight.Bold, color = Color.White),
        headlineLarge = base.headlineLarge.copy(fontWeight = FontWeight.Bold, color = Color.White),
        headlineMedium = base.headlineMedium.copy(fontWeight = FontWeight.Bold, color = Color.White),
        headlineSmall = base.headlineSmall.copy(fontWeight = FontWeight.Bold, color = Color.White),
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.Bold, color = Color.White),
        titleMedium = base.titleMedium.copy(fontWeight = FontWeight.Bold, color = Color.White),
        titleSmall = base.titleSmall.copy(fontWeight = FontWeight.Bold, color = Color.White),
        bodyLarge = base.bodyLarge.copy(fontWeight = FontWeight.Bold, color = Color.White),
        bodyMedium = base.bodyMedium.copy(fontWeight = FontWeight.Bold, color = Color.White),
        bodySmall = base.bodySmall.copy(fontWeight = FontWeight.Bold, color = Color.White),
        labelLarge = base.labelLarge.copy(fontWeight = FontWeight.Bold, color = Color.White),
        labelMedium = base.labelMedium.copy(fontWeight = FontWeight.Bold, color = Color.White),
        labelSmall = base.labelSmall.copy(fontWeight = FontWeight.Bold, color = Color.White),
    )
}

@Composable
fun StarPulseTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = HudScheme,
        typography = SpaceXTypography,
    ) {
        CompositionLocalProvider(
            LocalTextStyle provides TextStyle(
                color = Color.White,
                fontWeight = FontWeight.Bold,
            ),
            content = content,
        )
    }
}
