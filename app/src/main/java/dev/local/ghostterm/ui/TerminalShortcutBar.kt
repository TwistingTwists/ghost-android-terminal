package dev.local.ghostterm.ui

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
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.core.TerminalKey

internal sealed interface TerminalShortcut {
    data class Key(val key: TerminalKey) : TerminalShortcut
    data object ToggleCtrl : TerminalShortcut
    data object Interrupt : TerminalShortcut
    data object ToggleKeyboard : TerminalShortcut
    data object ExitFullscreen : TerminalShortcut
}

@Composable
internal fun TerminalShortcutBar(
    ctrlLatched: Boolean,
    keyboardVisible: Boolean,
    fullscreen: Boolean,
    dictation: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    onShortcut: (TerminalShortcut) -> Unit,
) {
    val scroll = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxWidth().then(modifier).padding(horizontal = 4.dp)) {
        val keyWidth = maxOf(48.dp, 32.dp * LocalDensity.current.fontScale)
        val pinPrimary = maxWidth >= keyWidth * (if (fullscreen) 7 else 6)
        val primaryKeys: @Composable () -> Unit = {
            ShortcutKey("Esc", "Escape", keyWidth) { onShortcut(TerminalShortcut.Key(TerminalKey.Escape)) }
            ShortcutKey("Ctrl", "Control", keyWidth, latched = ctrlLatched) { onShortcut(TerminalShortcut.ToggleCtrl) }
            ShortcutKey("Tab", "Tab", keyWidth) { onShortcut(TerminalShortcut.Key(TerminalKey.Tab)) }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (pinPrimary) primaryKeys()
            Box(Modifier.weight(1f).clipToBounds().scrollEdgeFades(scroll)) {
                Row(Modifier.horizontalScroll(scroll)
                    .semantics { contentDescription = "Scrollable terminal keys" }) {
                    if (!pinPrimary) primaryKeys()
                    ShortcutKey("^C", "Interrupt foreground process", keyWidth) { onShortcut(TerminalShortcut.Interrupt) }
                    ShortcutKey("←", "Left arrow", keyWidth) { onShortcut(TerminalShortcut.Key(TerminalKey.Left)) }
                    ShortcutKey("↓", "Down arrow", keyWidth) { onShortcut(TerminalShortcut.Key(TerminalKey.Down)) }
                    ShortcutKey("↑", "Up arrow", keyWidth) { onShortcut(TerminalShortcut.Key(TerminalKey.Up)) }
                    ShortcutKey("→", "Right arrow", keyWidth) { onShortcut(TerminalShortcut.Key(TerminalKey.Right)) }
                }
            }
            dictation()
            ShortcutKey(if (keyboardVisible) "⌄" else "⌨",
                if (keyboardVisible) "Hide keyboard" else "Show keyboard", keyWidth) {
                onShortcut(TerminalShortcut.ToggleKeyboard)
            }
            if (fullscreen) {
                ShortcutKey("Exit", "Exit fullscreen", keyWidth, emphasized = true) {
                    onShortcut(TerminalShortcut.ExitFullscreen)
                }
            }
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
    width: Dp,
    latched: Boolean? = null,
    emphasized: Boolean = false,
    onClick: () -> Unit,
) {
    val highlighted = emphasized || latched == true
    val colors = ButtonDefaults.textButtonColors(
        containerColor = if (highlighted) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent,
        contentColor = if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
    )
    TextButton(
        onClick = onClick,
        modifier = Modifier.widthIn(min = width).heightIn(min = 48.dp).semantics {
            contentDescription = description
            if (latched != null) stateDescription = if (latched) "On" else "Off"
        },
        colors = colors,
        contentPadding = PaddingValues(horizontal = 5.dp),
    ) {
        Text(label, fontFamily = FontFamily.Monospace, maxLines = 1,
            fontWeight = if (highlighted) FontWeight.Bold else FontWeight.Medium)
    }
}
