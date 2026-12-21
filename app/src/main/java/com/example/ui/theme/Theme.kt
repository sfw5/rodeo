package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@Immutable
data class StatusColors(
  val success: Color,
  val onSuccess: Color,
  val successContainer: Color,
  val active: Color,
  val activeContainer: Color,
  val warning: Color,
  val warningContainer: Color,
  val error: Color,
  val errorContainer: Color,
)

private val DarkStatusColors =
  StatusColors(
    success = StatusSuccessDark,
    onSuccess = ObsidianBg,
    successContainer = Color(0xFF0A3226),
    active = StatusActiveDark,
    activeContainer = Color(0xFF0C2D3D),
    warning = StatusWarningDark,
    warningContainer = Color(0xFF3A2906),
    error = StatusErrorDark,
    errorContainer = Color(0xFF3E1320),
  )

private val LightStatusColors =
  StatusColors(
    success = StatusSuccessLight,
    onSuccess = Color.White,
    successContainer = Color(0xFFD1FAE5),
    active = StatusActiveLight,
    activeContainer = Color(0xFFE0F2FE),
    warning = StatusWarningLight,
    warningContainer = Color(0xFFFEF3C7),
    error = StatusErrorLight,
    errorContainer = Color(0xFFFFE4E6),
  )

val LocalStatusColors = staticCompositionLocalOf { DarkStatusColors }

private val DarkColorScheme =
  darkColorScheme(
    primary = Emerald500,
    onPrimary = ObsidianBg,
    primaryContainer = Emerald950,
    onPrimaryContainer = Emerald400,
    secondary = Cyan300,
    onSecondary = ObsidianBg,
    secondaryContainer = Color(0xFF10313A),
    onSecondaryContainer = Cyan300,
    tertiary = StatusWarningDark,
    background = ObsidianBg,
    onBackground = IceWhite,
    surface = ObsidianSurface,
    onSurface = IceWhite,
    surfaceVariant = ObsidianSurfaceHigh,
    onSurfaceVariant = SlateMuted,
    surfaceContainerLowest = ObsidianBg,
    surfaceContainerLow = ObsidianSurface,
    surfaceContainer = ObsidianSurfaceHigh,
    surfaceContainerHigh = ObsidianSurfaceHighest,
    outline = ObsidianOutline,
    outlineVariant = Color(0xFF1D3038),
    error = StatusErrorDark,
    errorContainer = Color(0xFF3E1320),
    onError = ObsidianBg,
    onErrorContainer = StatusErrorDark,
  )

private val LightColorScheme =
  lightColorScheme(
    primary = Emerald700,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD1FAE5),
    onPrimaryContainer = Emerald950,
    secondary = Cyan700,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCFFAFE),
    onSecondaryContainer = Color(0xFF083344),
    tertiary = StatusWarningLight,
    background = AlabasterBg,
    onBackground = DeepSlateText,
    surface = LightSurface,
    onSurface = DeepSlateText,
    surfaceVariant = LightSurfaceHigh,
    onSurfaceVariant = LightMutedText,
    surfaceContainerLowest = LightSurface,
    surfaceContainerLow = AlabasterBg,
    surfaceContainer = LightSurfaceHigh,
    surfaceContainerHigh = LightSurfaceHighest,
    outline = LightOutline,
    outlineVariant = Color(0xFFD0DFDC),
    error = StatusErrorLight,
    errorContainer = Color(0xFFFFE4E6),
    onError = Color.White,
    onErrorContainer = StatusErrorLight,
  )

val AppShapes =
  Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
  )

@Composable
fun ArchiveWatcherTheme(
  darkTheme: Boolean = isSystemInDarkTheme(),
  content: @Composable () -> Unit,
) {
  val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
  val statusColors = if (darkTheme) DarkStatusColors else LightStatusColors

  CompositionLocalProvider(LocalStatusColors provides statusColors) {
    MaterialTheme(
      colorScheme = colorScheme,
      typography = AppTypography,
      shapes = AppShapes,
      content = content,
    )
  }
}
