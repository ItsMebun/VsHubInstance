package com.example

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Immutable
data class HubExtendedColors(
    val background: Color,
    val surface: Color,
    val field: Color,
    val tonalContainer: Color,
    val outline: Color,
    val text: Color,
    val secondaryText: Color,
    val accent: Color,
    val onAccent: Color,
    val danger: Color
)

val DarkHubColors = HubExtendedColors(
    background = Color(0xFF0F1115),
    surface = Color(0xFF171A21),
    field = Color(0xFF1E222B),
    tonalContainer = Color(0xFF252C38),
    outline = Color(0xFF2A2F3A),
    text = Color(0xFFE8EAED),
    secondaryText = Color(0xFF9AA0AA),
    accent = Color(0xFF5B9DFF),
    onAccent = Color(0xFF0B111E),
    danger = Color(0xFFF28B82)
)

val LightHubColors = HubExtendedColors(
    background = Color(0xFFF6F8FB),
    surface = Color(0xFFFFFFFF),
    field = Color(0xFFEFF2F7),
    tonalContainer = Color(0xFFE3EAF6),
    outline = Color(0xFFD4DAE4),
    text = Color(0xFF111418),
    secondaryText = Color(0xFF525B69),
    accent = Color(0xFF1E5ECC),
    onAccent = Color(0xFFFFFFFF),
    danger = Color(0xFFC5221F)
)

val LocalHubColors = staticCompositionLocalOf { DarkHubColors }

private val HubDarkColorScheme = darkColorScheme(
    primary = DarkHubColors.accent,
    onPrimary = DarkHubColors.onAccent,
    primaryContainer = DarkHubColors.tonalContainer,
    onPrimaryContainer = DarkHubColors.text,
    secondary = DarkHubColors.accent,
    onSecondary = DarkHubColors.onAccent,
    secondaryContainer = DarkHubColors.tonalContainer,
    onSecondaryContainer = DarkHubColors.text,
    background = DarkHubColors.background,
    onBackground = DarkHubColors.text,
    surface = DarkHubColors.surface,
    onSurface = DarkHubColors.text,
    surfaceVariant = DarkHubColors.field,
    onSurfaceVariant = DarkHubColors.secondaryText,
    surfaceContainerLowest = DarkHubColors.background,
    surfaceContainerLow = DarkHubColors.surface,
    surfaceContainer = DarkHubColors.surface,
    surfaceContainerHigh = DarkHubColors.field,
    surfaceContainerHighest = DarkHubColors.field,
    outline = DarkHubColors.outline,
    outlineVariant = DarkHubColors.outline,
    error = DarkHubColors.danger,
    onError = DarkHubColors.onAccent
)

private val HubLightColorScheme = lightColorScheme(
    primary = LightHubColors.accent,
    onPrimary = LightHubColors.onAccent,
    primaryContainer = LightHubColors.tonalContainer,
    onPrimaryContainer = LightHubColors.text,
    secondary = LightHubColors.accent,
    onSecondary = LightHubColors.onAccent,
    secondaryContainer = LightHubColors.tonalContainer,
    onSecondaryContainer = LightHubColors.text,
    background = LightHubColors.background,
    onBackground = LightHubColors.text,
    surface = LightHubColors.surface,
    onSurface = LightHubColors.text,
    surfaceVariant = LightHubColors.field,
    onSurfaceVariant = LightHubColors.secondaryText,
    surfaceContainerLowest = LightHubColors.background,
    surfaceContainerLow = LightHubColors.surface,
    surfaceContainer = LightHubColors.surface,
    surfaceContainerHigh = LightHubColors.field,
    surfaceContainerHighest = LightHubColors.field,
    outline = LightHubColors.outline,
    outlineVariant = LightHubColors.outline,
    error = LightHubColors.danger,
    onError = Color.White
)

private val HubTypography = Typography(
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 22.sp,
        lineHeight = 28.sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp
    )
)

private val HubShapes = Shapes(
    extraSmall = RoundedCornerShape(12.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(20.dp)
)

object HubTokens {
    val colors: HubExtendedColors
        @Composable
        get() = LocalHubColors.current
}

@Composable
fun HubTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val extendedColors = if (darkTheme) DarkHubColors else LightHubColors
    val colorScheme = if (darkTheme) HubDarkColorScheme else HubLightColorScheme

    CompositionLocalProvider(LocalHubColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = HubTypography,
            shapes = HubShapes,
            content = content
        )
    }
}
