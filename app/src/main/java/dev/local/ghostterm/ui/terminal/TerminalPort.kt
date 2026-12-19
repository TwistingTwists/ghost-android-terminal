package dev.local.ghostterm.ui.terminal

import android.net.Uri
import android.view.inputmethod.InputContentInfo
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.ui.terminal.scroll.HistoryScroll

/** Immutable display state bound atomically onto [TerminalView]. */
internal data class TerminalDisplay(
    val frame: Frame?,
    val fontSizeSp: Float,
    val inputSuspended: Boolean,
)

/** Immutable callback port bound atomically onto [TerminalView]. */
internal data class TerminalPort(
    val input: Input = Input(),
    val viewport: Viewport = Viewport(),
    val selection: Selection = Selection(),
) {
    data class Input(
        val onInput: (String) -> Unit = {},
        val onKey: (TerminalKey, KeyModifiers) -> Unit = { _, _ -> },
        val onPaste: () -> Unit = {},
        val onImage: ((InputContentInfo, Int) -> Boolean)? = null,
        val isCtrlLatched: () -> Boolean = { false },
    )

    data class Viewport(
        val onGrid: (Grid) -> Unit = {},
        val history: HistoryScroll? = null,
        val onTouchScroll: (Int, Float, Float) -> Unit = { _, _, _ -> },
        val onTap: (Float, Float, KeyModifiers) -> Boolean = { _, _, _ -> false },
        val onOpenLink: (Uri) -> Unit = {},
        val onFontSizeChange: (Float) -> Unit = {},
        val keyboardOnTap: (consumed: Boolean) -> Boolean = { !it },
    )

    data class Selection(
        val onScroll: (Int) -> Unit = {},
        val onSelect: (Int, Int, SelectionEdit) -> Boolean = { _, _, _ -> false },
        val onSelectRange: (Frame, CellRange) -> Boolean = { _, _ -> false },
        val onCopySelection: () -> Unit = {},
    )
}
