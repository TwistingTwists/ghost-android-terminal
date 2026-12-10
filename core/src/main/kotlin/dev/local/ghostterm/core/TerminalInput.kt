package dev.local.ghostterm.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class TerminalInput(private val session: TerminalSession) {
    private val control = MutableStateFlow(false)
    val ctrlLatched = control.asStateFlow()

    fun toggleCtrl() { control.value = !control.value }
    fun clearCtrl() { control.value = false }
    fun isCtrlLatched(): Boolean = control.value

    fun type(text: String) {
        val letter = text.singleOrNull()?.uppercaseChar()
        val input = if (control.value && letter != null && letter in 'A'..'Z') {
            (letter.code - 'A'.code + 1).toChar().toString()
        } else text
        clearCtrl()
        session.send(input.toByteArray())
    }

    /** Types [text] literally: no Ctrl-latch translation. The latch is still consumed. */
    fun sendLiteral(text: String) {
        clearCtrl()
        session.send(text.toByteArray())
    }

    fun key(key: TerminalKey, modifiers: KeyModifiers = KeyModifiers()) {
        session.key(key, modifiers.copy(ctrl = control.value || modifiers.ctrl))
        clearCtrl()
    }

    fun tap(x: Float, y: Float, modifiers: KeyModifiers): Boolean =
        session.tap(x, y, modifiers.copy(ctrl = control.value || modifiers.ctrl)).also { handled ->
            if (handled) clearCtrl()
        }
}
