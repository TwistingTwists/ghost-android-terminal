package dev.local.ghostterm.ui.input

import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.TerminalKey

/** Terminal input produced by one keyboard edit, in order. */
internal sealed interface ImeOutput {
    data class Key(val key: TerminalKey, val modifiers: KeyModifiers) : ImeOutput
    data class Text(val text: String) : ImeOutput
}

/**
 * Turns keyboard input into terminal input while keeping the keyboard's view of the line real.
 *
 * [beforeCursor] reports only text that reached the terminal, so a keyboard that repeats
 * Backspace because text exists before the cursor keeps repeating while there is something to
 * delete and stops once the line is empty. Holding Backspace switches to Alt+Backspace after
 * [BackspaceHold.HOLD_TO_WORD_MS], so the shell deletes a word per key.
 */
internal class TerminalIme {
    private val composition = TerminalComposition()
    private val hold = BackspaceHold()
    private val mirror = ImeLineMirror()

    fun composing(text: String): List<ImeOutput> {
        hold.reset()
        return send(composition.composing(text))
    }

    fun committed(text: String): List<ImeOutput> {
        hold.reset()
        return send(composition.committed(text))
    }

    fun finishComposing() {
        hold.reset()
        composition.reset()
    }

    fun delete(before: Int, after: Int, now: Long): List<ImeOutput> {
        if (before == 1 && after == 0) {
            return when (hold.action(now)) {
                BackspaceAction.Single -> send(composition.deleted(1, 0))
                BackspaceAction.Word -> wordDelete()
            }
        }
        hold.reset()
        return send(composition.deleted(before, after))
    }

    fun enter(): List<ImeOutput> {
        lineBreak()
        return listOf(ImeOutput.Key(TerminalKey.Enter, KeyModifiers()))
    }

    /** Hardware text bypasses composing, so append it straight to the mirrored line. */
    fun hardwareText(text: String) {
        hold.reset()
        mirror.apply(CompositionEdit(text = text))
    }

    /** Hardware Backspace or Alt+Backspace already sent its key; mirror the deletion. */
    fun hardwareBackspace(word: Boolean = false) {
        hold.reset()
        val removed = if (word) mirror.deleteWord() else mirror.deleteBefore(1)
        composition.forget(removed)
    }

    fun hardwareEnter() {
        lineBreak()
    }

    /** Suspend or reopen the keyboard, or start a new input connection: text stays on the line. */
    fun resetInput() {
        hold.reset()
        composition.reset()
    }

    /** The view's line is gone, such as when the view is torn down. */
    fun resetLine() {
        resetInput()
        mirror.clear()
    }

    fun resetHold() = hold.reset()

    fun beforeCursor(length: Int): String = mirror.beforeCursor(length)

    private fun lineBreak() {
        hold.reset()
        composition.reset()
        mirror.clear()
    }

    private fun wordDelete(): List<ImeOutput> {
        val removed = mirror.deleteWord()
        composition.forget(removed)
        return listOf(ImeOutput.Key(TerminalKey.Backspace, KeyModifiers(alt = true)))
    }

    private fun send(edit: CompositionEdit): List<ImeOutput> {
        mirror.apply(edit)
        val outputs = ArrayList<ImeOutput>(edit.backspaces + edit.deletes + 1)
        repeat(edit.backspaces) { outputs += ImeOutput.Key(TerminalKey.Backspace, KeyModifiers()) }
        repeat(edit.deletes) { outputs += ImeOutput.Key(TerminalKey.Delete, KeyModifiers()) }
        if (edit.text.isNotEmpty()) outputs += ImeOutput.Text(edit.text.replace("\n", "\r"))
        return outputs
    }
}
