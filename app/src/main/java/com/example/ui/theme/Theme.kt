package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

enum class ThemeMode(val label: String) {
    DARK_OBSIDIAN("Oscuro Obsidiana"),
    AMOLED_BLACK("Negro AMOLED"),
    LIGHT("Modo Claro")
}

private val ObsidianDarkScheme = darkColorScheme(
    primary = SonoraEmerald,
    onPrimary = SonoraEmeraldDark,
    primaryContainer = Color(0xFF0E3B21),
    onPrimaryContainer = Color(0xFFA2F7B9),
    secondary = SonoraCyan,
    onSecondary = SonoraCyanContainer,
    secondaryContainer = Color(0xFF0C2E38),
    onSecondaryContainer = Color(0xFFA4F4FF),
    tertiary = SonoraRose,
    onTertiary = Color(0xFF3E0012),
    background = ObsidianBackground,
    onBackground = TextPrimaryDark,
    surface = ObsidianSurface,
    onSurface = TextPrimaryDark,
    surfaceVariant = ObsidianSurfaceElevated,
    onSurfaceVariant = TextSecondaryDark,
    surfaceContainerLowest = ObsidianBackground,
    surfaceContainerLow = ObsidianSurface,
    surfaceContainer = ObsidianSurfaceElevated,
    surfaceContainerHigh = ObsidianSurfaceHighest,
    surfaceContainerHighest = Color(0xFF2D374E),
    outline = OutlineDark,
    error = SonoraRose,
    onError = Color.White
)

private val AmoledDarkScheme = ObsidianDarkScheme.copy(
    background = AmoledBackground,
    surface = AmoledSurface,
    surfaceVariant = AmoledSurfaceElevated,
    surfaceContainerLowest = AmoledBackground,
    surfaceContainerLow = AmoledSurface,
    surfaceContainer = AmoledSurfaceElevated,
    surfaceContainerHigh = Color(0xFF1E2432)
)

private val SonoraLightScheme = lightColorScheme(
    primary = SonoraEmeraldLightPrimary,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFC8F7D6),
    onPrimaryContainer = Color(0xFF00210B),
    secondary = Color(0xFF008394),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCEF5FA),
    onSecondaryContainer = Color(0xFF002026),
    tertiary = SonoraRose,
    onTertiary = Color.White,
    background = LightBackground,
    onBackground = TextPrimaryLight,
    surface = LightSurface,
    onSurface = TextPrimaryLight,
    surfaceVariant = LightSurfaceElevated,
    onSurfaceVariant = TextSecondaryLight,
    surfaceContainerLowest = LightSurface,
    surfaceContainerLow = LightSurfaceElevated,
    surfaceContainer = LightSurfaceElevated,
    surfaceContainerHigh = LightSurfaceHighest,
    outline = OutlineLight,
    error = Color(0xFFD32F2F),
    onError = Color.White
)

val SonoraShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

@Composable
fun SonoraTheme(
    themeMode: ThemeMode = ThemeMode.DARK_OBSIDIAN,
    content: @Composable () -> Unit
) {
    val colorScheme = when (themeMode) {
        ThemeMode.DARK_OBSIDIAN -> ObsidianDarkScheme
        ThemeMode.AMOLED_BLACK -> AmoledDarkScheme
        ThemeMode.LIGHT -> SonoraLightScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = SonoraTypography,
        shapes = SonoraShapes,
        content = content
    )
}
