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
internal val Champagne = Color(0xfff5d6a6)
/** What shows around and behind the terminal grid. Light matches the engine's light background. */
internal val DarkBacking = Color(0xff101214)
internal val LightBacking = Color(0xfff9f5d7)
/** Marks drawn over terminal content: the cursor and the selection handles. */
internal fun terminalMark(lightBackground: Boolean): Color = if (lightBackground) Color(0xff3c3836) else Champagne

/** Ink for text and glyphs on a warm selected glass surface. */
internal val SelectedInk = Color(0xffffdda8)

/** The mic stop face. Recording stays separate from colorScheme.error, which means failure. */
internal val RecordingFace = Color(0xff3a2423)
internal val RecordingFaceTop = Color(0xff522e2c)
internal val RecordingRim = Color(0xff9e655e)
internal val RecordingInk = Color(0xffffaea0)

/** Dark glass fill for the recording dock capsule; the red RecordingFace stays on the mic stop key. */
internal val CapsuleFillTop = Color(0xf51e2226)
internal val CapsuleFillBottom = Color(0xfc0e1013)

/** The warm amber shared by warning accents and in-progress row dots. */
internal val WarmAccent = Color(0xffe0b062)

/** Glass material fills, rims and reflections. ui/theme/Glass.kt caches the brushes. */
internal val GlassFillTop = Color(0xff24282d)
internal val GlassFillBottom = Color(0xff1b1e22)
internal val GlassRaisedTop = Color(0xff2b3035)
internal val GlassRaisedBottom = Color(0xff202429)
internal val PanelEdge = Color(0x19ffffff)
internal val GlassRimTop = Color(0xff989da3)
internal val GlassRimDeep = Color(0xff272a2e)
internal val GlassRimMid = Color(0xff343639)
internal val GlassRimBottom = Color(0xff74787e)
internal val GlassReflection = Color(0x08ffffff)
internal val GlassShadow = Color(0x33000000)
internal val GlassGlint = Color(0xfff3f9ff)
internal val SelectedFillTop = Color(0xff3b352c)
internal val SelectedFillBottom = Color(0xff292621)
internal val SelectedRing = Color(0x29ffe6bf)
internal val ErrorFillTop = Color(0xff341c1f)
internal val ErrorFillBottom = Color(0xff1a0f11)
internal val ErrorRim = Color(0xff8e4a44)

private val Ink = Color(0xff0c0e10)
private val GraphiteText = Color(0xfff2f3f4)
private val ObsidianColors = darkColorScheme(
    primary = Champagne, onPrimary = Ink, surfaceTint = Champagne,
    primaryContainer = Color(0xff47351e), onPrimaryContainer = Color(0xffffe4bb),
    secondary = Color(0xffc7cdd1), onSecondary = Ink,
    secondaryContainer = Color(0xff30373c), onSecondaryContainer = GraphiteText,
    tertiary = Color(0xff93d9bc), onTertiary = Ink,
    tertiaryContainer = Color(0xff303b2c), onTertiaryContainer = Color(0xffe1efd8),
    background = Ink, onBackground = GraphiteText, surface = Ink, onSurface = GraphiteText,
    surfaceVariant = Color(0xff30363b), onSurfaceVariant = Color(0xffaab3bc),
    surfaceDim = Ink, surfaceBright = Color(0xff3e454c),
    surfaceContainerLowest = Color(0xff0c0c0d), surfaceContainerLow = Color(0xff121518),
    surfaceContainer = Color(0xff191d21), surfaceContainerHigh = Color(0xff22272b),
    surfaceContainerHighest = Color(0xff30353a),
    outline = Color(0xff939da6), outlineVariant = Color(0xff343a40),
    inverseSurface = GraphiteText, inverseOnSurface = Ink, inversePrimary = Color(0xff745021),
)

private val ObsidianType = Typography().run {
    copy(
        titleLarge = titleLarge.copy(fontWeight = FontWeight.Medium, letterSpacing = (-0.4).sp),
        titleMedium = titleMedium.copy(letterSpacing = 0.sp),
        titleSmall = titleSmall.copy(fontSize = 15.sp, lineHeight = 21.sp, letterSpacing = 0.sp),
        labelLarge = labelLarge.copy(letterSpacing = 0.sp),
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
