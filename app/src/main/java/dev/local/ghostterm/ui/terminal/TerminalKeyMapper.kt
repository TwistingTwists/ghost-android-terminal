package dev.local.ghostterm.ui.terminal

import android.view.KeyEvent
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.TerminalKey

/** Result of translating an Android hardware key-down event for the terminal. */
internal sealed interface HardwareKeyAction {
    data object Paste : HardwareKeyAction
    data class Special(val key: TerminalKey, val modifiers: KeyModifiers) : HardwareKeyAction
    data class Text(val text: String) : HardwareKeyAction
}

/** Pure hardware-key translation decoupled from Android [KeyEvent] for JVM testing. */
internal fun translateKeyDown(
    code: Int,
    shift: Boolean,
    ctrl: Boolean,
    alt: Boolean,
    unicodeChar: Int,
): HardwareKeyAction? {
    if ((ctrl && shift && code == KeyEvent.KEYCODE_V) || code == KeyEvent.KEYCODE_PASTE) {
        return HardwareKeyAction.Paste
    }
    val key = when (code) {
        KeyEvent.KEYCODE_ESCAPE -> TerminalKey.Escape
        KeyEvent.KEYCODE_TAB -> TerminalKey.Tab
        KeyEvent.KEYCODE_ENTER -> TerminalKey.Enter
        KeyEvent.KEYCODE_DEL -> TerminalKey.Backspace
        KeyEvent.KEYCODE_FORWARD_DEL -> TerminalKey.Delete
        KeyEvent.KEYCODE_DPAD_UP -> TerminalKey.Up
        KeyEvent.KEYCODE_DPAD_DOWN -> TerminalKey.Down
        KeyEvent.KEYCODE_DPAD_LEFT -> TerminalKey.Left
        KeyEvent.KEYCODE_DPAD_RIGHT -> TerminalKey.Right
        KeyEvent.KEYCODE_MOVE_HOME -> TerminalKey.Home
        KeyEvent.KEYCODE_MOVE_END -> TerminalKey.End
        KeyEvent.KEYCODE_PAGE_UP -> TerminalKey.PageUp
        KeyEvent.KEYCODE_PAGE_DOWN -> TerminalKey.PageDown
        else -> null
    }
    if (key != null) return HardwareKeyAction.Special(key, KeyModifiers(shift, ctrl, alt))
    if (ctrl && code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
        return HardwareKeyAction.Text((code - KeyEvent.KEYCODE_A + 1).toChar().toString())
    }
    if (unicodeChar > 0 && Character.isValidCodePoint(unicodeChar)) {
        val text = (if (alt) "\u001b" else "") + String(Character.toChars(unicodeChar))
        return HardwareKeyAction.Text(text)
    }
    return null
}
