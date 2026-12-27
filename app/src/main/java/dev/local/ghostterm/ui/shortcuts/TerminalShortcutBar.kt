package dev.local.ghostterm.ui.shortcuts

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.core.config.ModifierPinning
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.SelectedInk
import dev.local.ghostterm.ui.theme.glass

internal sealed interface TerminalShortcut {
    data class Key(val key: TerminalKey) : TerminalShortcut
    data class Send(val text: String) : TerminalShortcut
    data object ToggleCtrl : TerminalShortcut
    data object Interrupt : TerminalShortcut
    data object ToggleKeyboard : TerminalShortcut
    data object ExitFullscreen : TerminalShortcut
}

/** One 48 dp key and the peek of the next one, so the rail is worth scrolling. */
internal const val MIN_RAIL_DP = 88f

private val KEY_HEIGHT = 40.dp
private val KEY_MIN_WIDTH = 42.dp
private val KEY_INSET = 1.5.dp
private val KEY_CORNER = 8.dp
private val KeyShape = RoundedCornerShape(KEY_CORNER)

private const val KEY_PRESS_SCALE = 0.95f
private const val KEY_PRESS_MS = 100
private const val KEY_DISABLED_FACE_ALPHA = 0.55f
private const val EDGE_FADE_ALPHA = 0.18f

private fun shortcutKeyWidth(fontScale: Float): Dp = maxOf(KEY_MIN_WIDTH, 30.dp * fontScale)

/** The glass role of a shortcut key. Latched Ctrl wins over the emphasized Exit action. */
internal fun shortcutKeyRole(latched: Boolean, emphasized: Boolean): GlassRole = when {
    latched -> GlassRole.Selected
    emphasized -> GlassRole.Raised
    else -> GlassRole.Panel
}

/** Press feedback scales only the painted face, never the cell or the layout. */
internal fun keyPressScale(pressed: Boolean): Float = if (pressed) KEY_PRESS_SCALE else 1f

/** The disabled upload key dims its face; the glyph dims separately through its ink. */
internal fun uploadFaceAlpha(enabled: Boolean): Float = if (enabled) 1f else KEY_DISABLED_FACE_ALPHA

/** Where the configured modifier keys render: outside the scrolling rail or inside it. */
internal enum class RailLayout { Pinned, Scrolling }

/**
 * Decides whether the configured modifier keys stay pinned left of the scrolling rail.
 *
 * The row is [contentWidthDp] wide, already net of the bar's 4 dp horizontal padding, so do not
 * subtract that padding again here. Pinned modifiers take `pinnedModifiers * [keyWidthDp]`; the
 * trailing actions take `trailingKeys * [keyWidthDp]`. What is left is the scrolling rail, and the
 * modifiers stay pinned only while that rail keeps at least [MIN_RAIL_DP]. Below that they scroll
 * with it instead of squeezing the rail into a sliver.
 *
 * Pure: no density or layout reads, so callers pass the width and key size as plain dp values.
 */
internal fun railLayout(
    contentWidthDp: Float,
    keyWidthDp: Float,
    pinnedModifiers: Int,
    trailingKeys: Int,
): RailLayout {
    val pinnedWidth = pinnedModifiers * keyWidthDp
    val trailingWidth = trailingKeys * keyWidthDp
    val railWidthDp = contentWidthDp - pinnedWidth - trailingWidth
    return if (railWidthDp >= MIN_RAIL_DP) RailLayout.Pinned else RailLayout.Scrolling
}

/**
 * Keys above the terminal, resolved from the config file by [barModel].
 *
 * The rail scrolls while the keyboard is up. When the keyboard is down and `expanded_row` is on,
 * a second row opens with the `expanded_keys` group; the default is the six arrows and page keys,
 * so the shipped bar looks and behaves the same.
 */
@Composable
internal fun TerminalShortcutBar(
    model: BarModel,
    ctrlLatched: Boolean,
    keyboardVisible: Boolean,
    expandedAllowed: Boolean,
    dictation: @Composable (label: String?, description: String?) -> Unit,
    modifier: Modifier = Modifier,
    sidebar: (@Composable () -> Unit)? = null,
    uploadImage: (@Composable () -> Unit)? = null,
    onShortcut: (TerminalShortcut) -> Unit,
) {
    if (!model.visible) return
    val scroll = rememberScrollState()
    // Keys own their compact 40 dp height instead of Material's 48 dp minimum interactive box.
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
        BoxWithConstraints(Modifier.fillMaxWidth().then(modifier).padding(horizontal = 4.dp)) {
            val keyWidth = shortcutKeyWidth(LocalDensity.current.fontScale)
            val trailingKeys = model.trailing.size + if (uploadImage != null) 1 else 0
            val pinPrimary = when (model.pinModifiers) {
                ModifierPinning.Always -> model.pinned.isNotEmpty()
                ModifierPinning.Never -> false
                ModifierPinning.Auto -> model.pinned.isNotEmpty() && railLayout(
                    contentWidthDp = maxWidth.value - (if (sidebar != null) 48f else 0f),
                    keyWidthDp = keyWidth.value,
                    pinnedModifiers = model.pinned.size,
                    trailingKeys = trailingKeys,
                ) == RailLayout.Pinned
            }
            Column(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    sidebar?.invoke()
                    if (pinPrimary) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            BarEntries(model.pinned, keyWidth, ctrlLatched, false, dictation, onShortcut)
                        }
                    }
                    Box(
                        Modifier.weight(1f).clipToBounds().scrollEdgeFades(
                            scroll,
                            MaterialTheme.colorScheme.onSurface.copy(alpha = EDGE_FADE_ALPHA),
                        ),
                    ) {
                        Row(
                            Modifier.horizontalScroll(scroll)
                                .semantics { contentDescription = "Scrollable terminal keys" },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // Pinned modifiers are drawn outside; unpinned ones keep their file order.
                            val rail = if (pinPrimary) {
                                model.rail.filterNot { it is BarEntry.Key && it.modifier }
                            } else {
                                model.rail
                            }
                            BarEntries(rail, keyWidth, ctrlLatched, false, dictation, onShortcut)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        uploadImage?.invoke()
                        BarEntries(model.trailing, keyWidth, ctrlLatched, false, dictation, onShortcut)
                    }
                }
                // The IME already animates the viewport. A second height animation here
                // would keep resizing the PTY after the keyboard reaches its target.
                if (model.expandedVisible && expandedAllowed) {
                    Row(Modifier.fillMaxWidth().padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        BarEntries(model.expanded, keyWidth, ctrlLatched, true, dictation, onShortcut)
                    }
                }
            }
        }
    }
}

@Composable
internal fun UploadImageKey(
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = MaterialTheme.colorScheme
    val keyWidth = shortcutKeyWidth(LocalDensity.current.fontScale)
    val ink = if (enabled) palette.onSurface else palette.onSurface.copy(alpha = 0.38f)
    GlassKeyButton(
        onClick = onClick,
        role = GlassRole.Panel,
        modifier = modifier,
        enabled = enabled,
        minWidth = keyWidth,
        contentColor = ink,
        contentPadding = PaddingValues(0.dp),
        buttonModifier = Modifier.semantics { contentDescription = "Upload image" },
        faceAlpha = uploadFaceAlpha(enabled),
    ) {
        UploadImageGlyph(ink)
    }
}

@Composable
private fun UploadImageGlyph(tint: Color) {
    Canvas(Modifier.size(18.dp)) {
        val u = size.width / 24f
        val stroke = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawRoundRect(
            color = tint,
            topLeft = Offset(3f * u, 4.5f * u),
            size = Size(18f * u, 15f * u),
            cornerRadius = CornerRadius(3f * u),
            style = stroke,
        )
        drawCircle(
            color = tint,
            radius = 1.4f * u,
            center = Offset(8.5f * u, 9.5f * u),
        )
        drawPath(
            path = Path().apply {
                moveTo(4.2f * u, 18.2f * u)
                lineTo(9.5f * u, 13f * u)
                lineTo(13f * u, 16f * u)
                lineTo(16f * u, 12.5f * u)
                lineTo(19.8f * u, 18.2f * u)
            },
            color = tint,
            style = stroke,
        )
    }
}

@Composable
private fun RowScope.BarEntries(
    entries: List<BarEntry>,
    keyWidth: Dp,
    ctrlLatched: Boolean,
    weightEach: Boolean,
    dictation: @Composable (label: String?, description: String?) -> Unit,
    onShortcut: (TerminalShortcut) -> Unit,
) {
    entries.forEach { entry ->
        when (entry) {
            is BarEntry.Dictation -> Box(
                modifier = if (weightEach) Modifier.weight(1f) else Modifier,
                contentAlignment = Alignment.Center,
            ) { dictation(entry.label, entry.description) }
            is BarEntry.Key -> ShortcutKey(
                label = entry.label,
                description = entry.description,
                modifier = if (weightEach) Modifier.weight(1f) else Modifier,
                fillWidth = weightEach,
                minWidth = keyWidth,
                latched = ctrlLatched.takeIf { entry.shortcut == TerminalShortcut.ToggleCtrl },
                emphasized = entry.emphasized,
                labelSize = entry.labelSizeSp.sp,
            ) { onShortcut(entry.shortcut) }
        }
    }
}

private fun Modifier.scrollEdgeFades(scroll: ScrollState, shade: Color): Modifier = drawWithContent {
    drawContent()
    val edgeWidth = 12.dp.toPx().coerceAtMost(size.width / 2f)
    if (edgeWidth <= 0f) return@drawWithContent
    if (scroll.canScrollBackward) {
        drawRect(
            brush = Brush.horizontalGradient(listOf(shade, Color.Transparent), endX = edgeWidth),
            size = Size(edgeWidth, size.height),
        )
    }
    if (scroll.canScrollForward) {
        val edgeStart = size.width - edgeWidth
        drawRect(
            brush = Brush.horizontalGradient(
                listOf(Color.Transparent, shade), startX = edgeStart, endX = size.width,
            ),
            topLeft = Offset(edgeStart, 0f),
            size = Size(edgeWidth, size.height),
        )
    }
}

/**
 * A shortcut cell: the full cell stays the tap target and keeps its measured size, while the
 * glass face is painted inset by [KEY_INSET] and scales alone on press. The label or glyph is
 * drawn by the text button above the face, outside the glass effect.
 */
@Composable
private fun GlassKeyButton(
    onClick: () -> Unit,
    role: GlassRole,
    contentColor: Color,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    fillWidth: Boolean = false,
    minWidth: Dp = 0.dp,
    buttonModifier: Modifier = Modifier,
    faceAlpha: Float = 1f,
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale = animateFloatAsState(
        targetValue = keyPressScale(pressed),
        animationSpec = tween(KEY_PRESS_MS),
        label = "shortcutKeyPressScale",
    )
    Box(modifier) {
        Box(
            Modifier
                .matchParentSize()
                .padding(KEY_INSET)
                .graphicsLayer {
                    // Read the animated state in the layer phase so pressing does not recompose keys per frame.
                    val scale = pressScale.value
                    scaleX = scale
                    scaleY = scale
                    alpha = faceAlpha
                }
                // Compact keys skip the shadow layer; the inset face alone reads clearly at this size.
                .glass(role = role, shape = KeyShape, elevation = 0.dp),
        )
        TextButton(
            onClick = onClick,
            enabled = enabled,
            modifier = buttonModifier
                .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier.widthIn(min = minWidth))
                .heightIn(min = KEY_HEIGHT),
            interactionSource = interaction,
            colors = ButtonDefaults.textButtonColors(
                contentColor = contentColor,
                disabledContentColor = contentColor,
            ),
            shape = MaterialTheme.shapes.small,
            contentPadding = contentPadding,
            content = content,
        )
    }
}

@Composable
private fun ShortcutKey(
    label: String,
    description: String,
    modifier: Modifier = Modifier,
    fillWidth: Boolean = false,
    minWidth: Dp = 0.dp,
    latched: Boolean? = null,
    emphasized: Boolean = false,
    labelSize: TextUnit = 11.5.sp,
    onClick: () -> Unit,
) {
    val highlighted = emphasized || latched == true
    val palette = MaterialTheme.colorScheme
    val ink = when {
        latched == true -> SelectedInk
        emphasized -> palette.primary
        else -> palette.onSurface
    }
    GlassKeyButton(
        onClick = onClick,
        role = shortcutKeyRole(latched = latched == true, emphasized = emphasized),
        contentColor = ink,
        contentPadding = PaddingValues(horizontal = 3.dp),
        modifier = modifier,
        fillWidth = fillWidth,
        minWidth = minWidth,
        buttonModifier = Modifier.semantics {
            contentDescription = description
            if (latched != null) stateDescription = if (latched) "On" else "Off"
        },
    ) {
        Text(
            label,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            fontSize = labelSize,
            fontWeight = if (highlighted) FontWeight.Bold else FontWeight.Medium,
        )
    }
}
