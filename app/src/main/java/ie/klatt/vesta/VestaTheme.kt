package ie.klatt.vesta

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance

private val LightScheme = lightColorScheme().withVestaPalette(
    accent = Color(0xFFE8551C),
    background = Color(0xFFFBF1E3),
    surface = Color(0xFFFFFDF8),
    label = Color.Black,
    // UIKit's secondaryLabel uses 60% opacity. Raise it in light mode for AA on both warm surfaces.
    secondaryLabel = Color(0xFF3C3C43).copy(alpha = 0.74f),
)

private val DarkScheme = darkColorScheme().withVestaPalette(
    accent = Color(0xFFFF9D3C),
    background = Color(0xFF241B14),
    surface = Color(0xFF322619),
    label = Color.White,
    secondaryLabel = Color(0xFFEBEBF5).copy(alpha = 0.60f),
)

// Vesta/Theme.swift defines one accent and two warm surfaces. Reuse those for Material's extra roles.
private fun ColorScheme.withVestaPalette(
    accent: Color,
    background: Color,
    surface: Color,
    label: Color,
    secondaryLabel: Color,
): ColorScheme {
    val accentTint = accent.copy(alpha = 0.14f).compositeOver(surface)
    return copy(
        primary = accent,
        onPrimary = Color.Black,
        primaryContainer = accentTint,
        onPrimaryContainer = label,
        secondary = accent,
        onSecondary = Color.Black,
        secondaryContainer = accentTint,
        onSecondaryContainer = label,
        tertiary = accent,
        onTertiary = Color.Black,
        tertiaryContainer = accentTint,
        onTertiaryContainer = label,
        background = background,
        onBackground = label,
        surface = surface,
        onSurface = label,
        surfaceVariant = background,
        onSurfaceVariant = secondaryLabel,
        surfaceTint = accent,
        surfaceDim = background,
        surfaceBright = surface,
        surfaceContainerLowest = surface,
        surfaceContainerLow = surface,
        surfaceContainer = surface,
        surfaceContainerHigh = surface,
        surfaceContainerHighest = surface,
        outline = secondaryLabel,
        outlineVariant = secondaryLabel.copy(alpha = 0.30f),
    )
}

/** The accent for text. In light mode [ColorScheme.primary] is only readable as an icon or a fill, so text is darker. */
internal val ColorScheme.accentText: Color
    get() = if (surface.luminance() > 0.5f) Color(0xFFBA4416) else primary

/** Money coming in. iOS uses the system green; the light variant is darker here so the text meets AA. */
internal val ColorScheme.credit: Color
    get() = if (surface.luminance() > 0.5f) Color(0xFF1E7B34) else Color(0xFF30D158)

@Composable
internal fun VestaTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (darkTheme) DarkScheme else LightScheme, content = content)
}
