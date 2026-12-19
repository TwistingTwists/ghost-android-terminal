package dev.local.ghostterm.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** App chrome only. Terminal cells retain the foreground and background supplied by the PTY. */
internal val Champagne = Color(0xfff3ce93)
private val Ink = Color(0xff111112)
private val Ivory = Color(0xfffff7e9)
private val ObsidianColors = darkColorScheme(
    primary = Champagne, onPrimary = Ink, surfaceTint = Champagne,
    primaryContainer = Color(0xff47351e), onPrimaryContainer = Color(0xffffe4bb),
    secondary = Color(0xffe1c7a8), onSecondary = Ink,
    secondaryContainer = Color(0xff39312a), onSecondaryContainer = Ivory,
    tertiary = Color(0xffc6d7bc), onTertiary = Ink,
    tertiaryContainer = Color(0xff303b2c), onTertiaryContainer = Color(0xffe1efd8),
    background = Ink, onBackground = Ivory, surface = Ink, onSurface = Ivory,
    surfaceVariant = Color(0xff3a3836), onSurfaceVariant = Color(0xffc4bbb0),
    surfaceDim = Ink, surfaceBright = Color(0xff403e3c),
    surfaceContainerLowest = Color(0xff0c0c0d), surfaceContainerLow = Color(0xff19191a),
    surfaceContainer = Color(0xff201e1d), surfaceContainerHigh = Color(0xff242325),
    surfaceContainerHighest = Color(0xff302e2d),
    outline = Color(0xff9a8f80), outlineVariant = Color(0xff50483e),
    inverseSurface = Ivory, inverseOnSurface = Ink, inversePrimary = Color(0xff745021),
)

private val ObsidianType = Typography().run {
    copy(
        titleLarge = titleLarge.copy(fontWeight = FontWeight.Medium, letterSpacing = (-0.4).sp),
        titleMedium = titleMedium.copy(letterSpacing = 0.sp),
        titleSmall = titleSmall.copy(fontSize = 15.sp, lineHeight = 21.sp, letterSpacing = 0.sp),
        labelLarge = labelLarge.copy(letterSpacing = 0.35.sp),
    )
}

private val ObsidianShapes = Shapes(
    small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp), extraLarge = RoundedCornerShape(24.dp),
)

@Composable
internal fun ObsidianTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = ObsidianColors, shapes = ObsidianShapes, typography = ObsidianType, content = content)
}
