package dev.local.ghostterm.ui.terminal

import android.net.Uri
import android.view.inputmethod.InputContentInfo
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.TerminalKey

/** Immutable display state bound atomically onto [TerminalView]. */
internal data class TerminalDisplay(
    val frame: Frame? = null,
    val fontSizeSp: Float = 13f,
    val inputSuspended: Boolean = false,
    val freezeFrame: Boolean = false,
)

/** Immutable callback port bound atomically onto [TerminalView]. */
internal data class TerminalPort(
    val onInput: (String) -> Unit = {},
    val onKey: (TerminalKey, KeyModifiers) -> Unit = { _, _ -> },
    val onGrid: (Grid) -> Unit = {},
    val onScroll: (Int) -> Unit = {},
    val onTouchScroll: (Int, Float, Float) -> Unit = { _, _, _ -> },
    val onTap: (Float, Float, KeyModifiers) -> Boolean = { _, _, _ -> false },
    val onSelect: (Int, Int, SelectionEdit) -> Boolean = { _, _, _ -> false },
    val onSelectRange: (Frame, CellRange) -> Boolean = { _, _ -> false },
    val onCopySelection: () -> Unit = {},
    val onOpenLink: (Uri) -> Unit = {},
    val onPaste: () -> Unit = {},
    val onImage: ((InputContentInfo, Int) -> Boolean)? = null,
    val onFontSizeChange: (Float) -> Unit = {},
    val isCtrlLatched: () -> Boolean = { false },
    val keyboardOnTap: (consumed: Boolean) -> Boolean = { !it },
)
