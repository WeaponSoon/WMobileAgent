package com.wmobile.agent.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle

private val AppLightColorScheme = lightColorScheme(
    primary = Color(0xFF4B5EAA),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE3E8FA),
    onPrimaryContainer = Color(0xFF1E2B55),
    secondary = Color(0xFF4D665F),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE1F0EC),
    onSecondaryContainer = Color(0xFF193B34),
    tertiaryContainer = Color(0xFFF3E7F3),
    onTertiaryContainer = Color(0xFF442B45),
    background = Color(0xFFF7F8FC),
    onBackground = Color(0xFF181B22),
    surface = Color.White,
    onSurface = Color(0xFF181B22),
    surfaceVariant = Color(0xFFE7EAF1),
    onSurfaceVariant = Color(0xFF5B6272),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF0F2F8),
    surfaceContainer = Color(0xFFF5F6FA),
    surfaceContainerHigh = Color(0xFFE9EDF5),
    surfaceContainerHighest = Color(0xFFE2E6F0),
    outline = Color(0xFF8A91A3),
    outlineVariant = Color(0xFFD5DAE6),
    error = Color(0xFFB3261E),
    onError = Color.White,
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
)

private val AppDarkColorScheme = darkColorScheme(
    primary = Color(0xFFB8C5FF),
    onPrimary = Color(0xFF1D2D60),
    primaryContainer = Color(0xFF354778),
    onPrimaryContainer = Color(0xFFE0E6FF),
    secondary = Color(0xFFB5CCC5),
    onSecondary = Color(0xFF20352F),
    secondaryContainer = Color(0xFF29473F),
    onSecondaryContainer = Color(0xFFC0E0D5),
    tertiaryContainer = Color(0xFF49354A),
    onTertiaryContainer = Color(0xFFEBD5EC),
    background = Color(0xFF111318),
    onBackground = Color(0xFFE5E8F0),
    surface = Color(0xFF17191F),
    onSurface = Color(0xFFE5E8F0),
    surfaceVariant = Color(0xFF303540),
    onSurfaceVariant = Color(0xFFB9C0CF),
    surfaceContainerLowest = Color(0xFF0D0F13),
    surfaceContainerLow = Color(0xFF1C2029),
    surfaceContainer = Color(0xFF1F242D),
    surfaceContainerHigh = Color(0xFF242A36),
    surfaceContainerHighest = Color(0xFF2B313D),
    outline = Color(0xFF8B93A6),
    outlineVariant = Color(0xFF434A5B),
    error = Color(0xFFF2B8B5),
    onError = Color(0xFF601410),
    errorContainer = Color(0xFF8C1D18),
    onErrorContainer = Color(0xFFF9DEDC),
)

private fun Typography.scaled(scale: Float): Typography = copy(
    displayLarge = displayLarge.scaled(scale),
    displayMedium = displayMedium.scaled(scale),
    displaySmall = displaySmall.scaled(scale),
    headlineLarge = headlineLarge.scaled(scale),
    headlineMedium = headlineMedium.scaled(scale),
    headlineSmall = headlineSmall.scaled(scale),
    titleLarge = titleLarge.scaled(scale),
    titleMedium = titleMedium.scaled(scale),
    titleSmall = titleSmall.scaled(scale),
    bodyLarge = bodyLarge.scaled(scale),
    bodyMedium = bodyMedium.scaled(scale),
    bodySmall = bodySmall.scaled(scale),
    labelLarge = labelLarge.scaled(scale),
    labelMedium = labelMedium.scaled(scale),
    labelSmall = labelSmall.scaled(scale),
)

private fun TextStyle.scaled(scale: Float): TextStyle = if (scale == 1f) this else copy(
    fontSize = fontSize * scale,
    lineHeight = lineHeight * scale,
)

@Composable
fun WMAgentTheme(
    darkTheme: Boolean,
    fontScale: Float,
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) AppDarkColorScheme else AppLightColorScheme
    val typography = remember(fontScale) { Typography().scaled(fontScale) }
    MaterialTheme(colorScheme = colorScheme, typography = typography, content = content)
}
