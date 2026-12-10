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
import dev.local.ghostterm.core.config.ModifierPinning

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

/** Where the Esc/Ctrl/Tab modifiers render: outside the scrolling rail or inside it. */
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

/** The shipped bar: three modifiers and dictation, keyboard and Exit in fullscreen. */
internal fun railLayout(contentWidthDp: Float, keyWidthDp: Float, fullscreen: Boolean): RailLayout =
    railLayout(
        contentWidthDp = contentWidthDp,
        keyWidthDp = keyWidthDp,
        pinnedModifiers = 3,
        trailingKeys = if (fullscreen) 3 else 2,
    )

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
    dictation: @Composable (description: String?) -> Unit,
    modifier: Modifier = Modifier,
    onShortcut: (TerminalShortcut) -> Unit,
) {
    if (!model.visible) return
    val scroll = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxWidth().then(modifier).padding(horizontal = 4.dp)) {
        val keyWidth = maxOf(48.dp, 32.dp * LocalDensity.current.fontScale)
        val pinPrimary = when (model.pinModifiers) {
            ModifierPinning.Always -> model.pinned.isNotEmpty()
            ModifierPinning.Never -> false
            ModifierPinning.Auto -> model.pinned.isNotEmpty() && railLayout(
                contentWidthDp = maxWidth.value,
                keyWidthDp = keyWidth.value,
                pinnedModifiers = model.pinned.size,
                trailingKeys = model.trailing.size,
            ) == RailLayout.Pinned
        }
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (pinPrimary) {
                    Row { BarEntries(model.pinned, keyWidth, ctrlLatched, false, dictation, onShortcut) }
                }
                Box(Modifier.weight(1f).clipToBounds().scrollEdgeFades(scroll)) {
                    Row(Modifier.horizontalScroll(scroll)
                        .semantics { contentDescription = "Scrollable terminal keys" }) {
                        // Pinned modifiers are drawn outside; unpinned ones keep their file order.
                        val rail = if (pinPrimary) {
                            model.rail.filterNot { it is BarEntry.Key && it.modifier }
                        } else {
                            model.rail
                        }
                        BarEntries(rail, keyWidth, ctrlLatched, false, dictation, onShortcut)
                    }
                }
                Row {
                    BarEntries(model.trailing, keyWidth, ctrlLatched, false, dictation, onShortcut)
                }
            }
            AnimatedVisibility(
                visible = model.expandedVisible && expandedAllowed,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Row(Modifier.fillMaxWidth().padding(top = 2.dp)) {
                    BarEntries(model.expanded, keyWidth, ctrlLatched, true, dictation, onShortcut)
                }
            }
        }
    }
}

@Composable
private fun RowScope.BarEntries(
    entries: List<BarEntry>,
    keyWidth: Dp,
    ctrlLatched: Boolean,
    weightEach: Boolean,
    dictation: @Composable (description: String?) -> Unit,
    onShortcut: (TerminalShortcut) -> Unit,
) {
    entries.forEach { entry ->
        val modifier = if (weightEach) Modifier.weight(1f) else Modifier.widthIn(min = keyWidth)
        when (entry) {
            is BarEntry.Dictation -> Box(
                modifier = if (weightEach) Modifier.weight(1f) else Modifier,
                contentAlignment = Alignment.Center,
            ) { dictation(entry.description) }
            is BarEntry.Key -> ShortcutKey(
                label = entry.label,
                description = entry.description,
                modifier = modifier,
                latched = ctrlLatched.takeIf { entry.shortcut == TerminalShortcut.ToggleCtrl },
                emphasized = entry.emphasized,
                labelSize = entry.labelSizeSp.sp,
            ) { onShortcut(entry.shortcut) }
        }
    }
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
