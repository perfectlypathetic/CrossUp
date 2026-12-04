package com.example.crossup.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF164E43),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD5EDE6),
    onPrimaryContainer = Color(0xFF0A2E27),
    secondary = Color(0xFF2E8B6E),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD9F2E8),
    onSecondaryContainer = Color(0xFF0E3328),
    tertiary = Color(0xFFD98A16),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFE6BF),
    onTertiaryContainer = Color(0xFF3E2400),
    background = Color(0xFFF6F9F7),
    onBackground = Color(0xFF171D1B),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF171D1B),
    surfaceVariant = Color(0xFFE7EFEA),
    onSurfaceVariant = Color(0xFF404B46),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF6CD6BA),
    onPrimary = Color(0xFF00382C),
    primaryContainer = Color(0xFF144D41),
    onPrimaryContainer = Color(0xFFB5F2DF),
    secondary = Color(0xFF8CD5BC),
    onSecondary = Color(0xFF0A372B),
    secondaryContainer = Color(0xFF1C4F41),
    onSecondaryContainer = Color(0xFFC7EFE1),
    tertiary = Color(0xFFF5B041),
    onTertiary = Color(0xFF422800),
    tertiaryContainer = Color(0xFF5F3C00),
    onTertiaryContainer = Color(0xFFFFDEA8),
    background = Color(0xFF0F1513),
    onBackground = Color(0xFFDFE4E1),
    surface = Color(0xFF161D1B),
    onSurface = Color(0xFFDFE4E1),
    surfaceVariant = Color(0xFF28332F),
    onSurfaceVariant = Color(0xFFBCC9C3),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005)
)

@Composable
fun CrossUpTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = Typography(),
        content = content
    )
}
