package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val RawCineDarkScheme = darkColorScheme(
    primary = TallyAmber,
    onPrimary = OnAmber,
    primaryContainer = TallyAmberDim,
    onPrimaryContainer = TallyAmberBright,
    secondary = CalibratedCyan,
    onSecondary = ObsidianBg,
    secondaryContainer = CalibratedCyanDim,
    onSecondaryContainer = CalibratedCyan,
    tertiary = TallyAmberBright,
    background = ObsidianBg,
    onBackground = TitaniumText,
    surface = StudioSurface,
    onSurface = TitaniumText,
    surfaceVariant = StudioSurfaceElevated,
    onSurfaceVariant = SecondaryText,
    surfaceContainerLowest = ObsidianBg,
    surfaceContainerLow = StudioSurface,
    surfaceContainer = StudioSurfaceElevated,
    surfaceContainerHigh = StudioSurfaceHigh,
    outline = StudioOutline,
    outlineVariant = StudioOutlineSubtle,
    error = SignalRed,
    errorContainer = SignalRedDim,
    onError = ObsidianBg,
    onErrorContainer = SignalRed,
)

private val RawCineShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
)

@Composable
fun RawCineTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = RawCineDarkScheme,
        typography = RawCineTypography,
        shapes = RawCineShapes,
        content = content,
    )
}
