package dev.local.ghostterm.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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

internal sealed interface TerminalShortcut {
    data class Key(val key: TerminalKey) : TerminalShortcut
    data object ToggleCtrl : TerminalShortcut
    data object Interrupt : TerminalShortcut
    data object ToggleKeyboard : TerminalShortcut
    data object ExitFullscreen : TerminalShortcut
}

private class Shortcut(val label: String, val description: String, val shortcut: TerminalShortcut)

/** One 48 dp key and the peek of the next one, so the rail is worth scrolling. */
internal const val MIN_RAIL_DP = 88f

/** Where the Esc/Ctrl/Tab modifiers render: outside the scrolling rail or inside it. */
internal enum class RailLayout { Pinned, Scrolling }

/**
 * Decides whether Esc, Ctrl and Tab stay pinned left of the scrolling rail.
 *
 * The row is [contentWidthDp] wide, already net of the bar's 4 dp horizontal padding, so do not
 * subtract that padding again here. Pinned modifiers take `3 * [keyWidthDp]`; the actions on the
 * right take two more keys for dictation and the keyboard, plus Exit's key in fullscreen. What is
 * left is the scrolling rail that holds `^C` and the arrows, and the modifiers stay pinned only
 * while that rail keeps at least [MIN_RAIL_DP]. Below that they scroll with it instead of
 * squeezing the rail into a sliver.
 *
 * Pure: no density or layout reads, so callers pass the width and key size as plain dp values.
 */
internal fun railLayout(contentWidthDp: Float, keyWidthDp: Float, fullscreen: Boolean): RailLayout {
    val modifierKeys = 3f * keyWidthDp
    val actionKeys = (if (fullscreen) 3f else 2f) * keyWidthDp
    val railWidthDp = contentWidthDp - modifierKeys - actionKeys
    return if (railWidthDp >= MIN_RAIL_DP) RailLayout.Pinned else RailLayout.Scrolling
}

private val arrows = listOf(
    Shortcut("←", "Left arrow", TerminalShortcut.Key(TerminalKey.Left)),
    Shortcut("↓", "Down arrow", TerminalShortcut.Key(TerminalKey.Down)),
    Shortcut("↑", "Up arrow", TerminalShortcut.Key(TerminalKey.Up)),
    Shortcut("→", "Right arrow", TerminalShortcut.Key(TerminalKey.Right)),
    Shortcut("PgUp", "Page up", TerminalShortcut.Key(TerminalKey.PageUp)),
    Shortcut("PgDn", "Page down", TerminalShortcut.Key(TerminalKey.PageDown)),
)

/**
 * Keys above the terminal. The rail scrolls while the keyboard is up and opens a second row of
 * arrows and page keys when the keyboard is down and there is height to spare.
 */
@Composable
internal fun TerminalShortcutBar(
    ctrlLatched: Boolean,
    keyboardVisible: Boolean,
    expanded: Boolean,
    fullscreen: Boolean,
    dictation: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    onShortcut: (TerminalShortcut) -> Unit,
) {
    val scroll = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxWidth().then(modifier).padding(horizontal = 4.dp)) {
        val keyWidth = maxOf(48.dp, 32.dp * LocalDensity.current.fontScale)
        val pinPrimary = railLayout(
            contentWidthDp = maxWidth.value,
            keyWidthDp = keyWidth.value,
            fullscreen = fullscreen,
        ) == RailLayout.Pinned
        val primaryKeys: @Composable () -> Unit = {
            ShortcutKey("Esc", "Escape", Modifier.widthIn(min = keyWidth)) {
                onShortcut(TerminalShortcut.Key(TerminalKey.Escape))
            }
            ShortcutKey("Ctrl", "Control", Modifier.widthIn(min = keyWidth), latched = ctrlLatched) {
                onShortcut(TerminalShortcut.ToggleCtrl)
            }
            ShortcutKey("Tab", "Tab", Modifier.widthIn(min = keyWidth)) {
                onShortcut(TerminalShortcut.Key(TerminalKey.Tab))
            }
        }
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (pinPrimary) primaryKeys()
                Box(Modifier.weight(1f).clipToBounds().scrollEdgeFades(scroll)) {
                    Row(Modifier.horizontalScroll(scroll)
                        .semantics { contentDescription = "Scrollable terminal keys" }) {
                        if (!pinPrimary) primaryKeys()
                        ShortcutKey("^C", "Interrupt foreground process", Modifier.widthIn(min = keyWidth)) {
                            onShortcut(TerminalShortcut.Interrupt)
                        }
                        if (!expanded) arrows.forEach { arrow -> arrowKey(arrow, keyWidth, onShortcut) }
                    }
                }
                dictation()
                ShortcutKey(if (keyboardVisible) "⌄" else "⌨",
                    if (keyboardVisible) "Hide keyboard" else "Show keyboard",
                    Modifier.widthIn(min = keyWidth), labelSize = 14.sp) {
                    onShortcut(TerminalShortcut.ToggleKeyboard)
                }
                if (fullscreen) {
                    ShortcutKey("Exit", "Exit fullscreen", Modifier.widthIn(min = keyWidth), emphasized = true) {
                        onShortcut(TerminalShortcut.ExitFullscreen)
                    }
                }
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Row(Modifier.fillMaxWidth().padding(top = 2.dp)) {
                    arrows.forEach { arrow ->
                        arrowKey(arrow, keyWidth, onShortcut, Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun arrowKey(
    arrow: Shortcut,
    keyWidth: Dp,
    onShortcut: (TerminalShortcut) -> Unit,
    modifier: Modifier = Modifier.widthIn(min = keyWidth),
) {
    ShortcutKey(arrow.label, arrow.description, modifier) { onShortcut(arrow.shortcut) }
}

private fun Modifier.scrollEdgeFades(scroll: ScrollState): Modifier = drawWithContent {
    drawContent()
    val edgeWidth = 12.dp.toPx().coerceAtMost(size.width / 2f)
    if (edgeWidth <= 0f) return@drawWithContent
    val shade = Color.White.copy(alpha = 0.18f)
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

@Composable
private fun ShortcutKey(
    label: String,
    description: String,
    modifier: Modifier = Modifier,
    latched: Boolean? = null,
    emphasized: Boolean = false,
    labelSize: TextUnit = 12.sp,
    onClick: () -> Unit,
) {
    val highlighted = emphasized || latched == true
    val colors = ButtonDefaults.textButtonColors(
        containerColor = if (highlighted) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent,
        contentColor = if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
    )
    TextButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp).semantics {
            contentDescription = description
            if (latched != null) stateDescription = if (latched) "On" else "Off"
        },
        colors = colors,
        contentPadding = PaddingValues(horizontal = 4.dp),
    ) {
        Text(label, fontFamily = FontFamily.Monospace, maxLines = 1, fontSize = labelSize,
            fontWeight = if (highlighted) FontWeight.Bold else FontWeight.Medium)
    }
}
