package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val PlayFiDarkColorScheme = darkColorScheme(
    primary = PlayFiBlue,
    onPrimary = TextPrimary,
    primaryContainer = DeepCobaltGlow,
    onPrimaryContainer = TextPrimary,
    secondary = PlayFiBlue,
    onSecondary = TextPrimary,
    secondaryContainer = DeepCobaltMid,
    onSecondaryContainer = TextPrimary,
    tertiary = PlayFiBlue,
    background = CharcoalBackground,
    onBackground = TextPrimary,
    surface = CharcoalSurface,
    onSurface = TextPrimary,
    surfaceVariant = CharcoalSurfaceVariant,
    onSurfaceVariant = TextSecondary,
    outline = SubtleDivider,
    error = FavoriteHeartRed,
    onError = TextPrimary,
)

private val PlayFiShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
)

@Composable
fun PlayFiTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = PlayFiDarkColorScheme,
        typography = PlayFiTypography,
        shapes = PlayFiShapes,
        content = content,
    )
}
