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

    fun composing(text: String, ctrlLatched: Boolean = false): List<ImeOutput> {
        hold.reset()
        if (ctrlLatched) return ctrlEdit(text, commit = false)
        if (containsControl(text)) {
            applyControl(text, resetComposition = true)
            return listOf(ImeOutput.Text(text.replace("\n", "\r")))
        }
        return send(composition.composing(text))
    }

    fun committed(text: String, ctrlLatched: Boolean = false): List<ImeOutput> {
        hold.reset()
        if (ctrlLatched) return ctrlEdit(text, commit = true)
        if (containsControl(text)) {
            applyControl(text, resetComposition = true)
            return listOf(ImeOutput.Text(text.replace("\n", "\r")))
        }
        return send(composition.committed(text))
    }

    fun finishComposing() {
        hold.reset()
        composition.reset()
    }

    /** `deleteSurroundingText` counts UTF-16 chars; convert against the mirrored tail. */
    fun deleteChars(
        beforeChars: Int,
        afterChars: Int,
        now: Long,
        ctrlLatched: Boolean = false,
    ): List<ImeOutput> = delete(mirror.codePointsBefore(beforeChars), afterChars, now, ctrlLatched)

    fun delete(before: Int, after: Int, now: Long, ctrlLatched: Boolean = false): List<ImeOutput> {
        if (ctrlLatched && before > 0 && after == 0) {
            hold.reset()
            return List(before.coerceAtMost(MAX_CTRL_DELETES)) {
                ImeOutput.Key(TerminalKey.Backspace, KeyModifiers())
            }
        }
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
    fun hardwareText(text: String, ctrlLatched: Boolean = false) {
        hold.reset()
        if (ctrlLatched) {
            ctrlByte(text)?.let { control ->
                applyControl(control, resetComposition = false)
                return
            }
        }
        if (containsControl(text)) {
            applyControl(text, resetComposition = false)
            return
        }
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

    private fun ctrlEdit(text: String, commit: Boolean): List<ImeOutput> {
        ctrlByte(text)?.let { control ->
            applyControl(control, resetComposition = true)
            return listOf(ImeOutput.Text(control))
        }
        if (containsControl(text)) {
            applyControl(text, resetComposition = true)
            return listOf(ImeOutput.Text(text.replace("\n", "\r")))
        }
        val edit = if (commit) composition.committed(text) else composition.composing(text)
        ctrlByte(edit.text)?.let { control ->
            applyControl(control, resetComposition = true)
            return listOf(ImeOutput.Text(control))
        }
        if (edit.backspaces > 0) {
            // Never emit diff backspaces while Ctrl is latched, or TerminalInput turns them into Ctrl+Backspace.
            composition.reset()
            return if (edit.text.isEmpty()) emptyList() else send(CompositionEdit(text = edit.text))
        }
        return send(edit)
    }

    private fun ctrlByte(text: String): String? {
        val letter = text.singleOrNull()?.uppercaseChar() ?: return null
        if (letter !in 'A'..'Z') return null
        return (letter.code - 'A'.code + 1).toChar().toString()
    }

    private fun applyControl(text: String, resetComposition: Boolean) {
        when {
            '\u0003' in text || '\u0015' in text -> lineBreak()
            text == "\u0017" -> {
                hold.reset()
                val removed = mirror.deleteWord()
                if (resetComposition) composition.reset() else composition.forget(removed)
            }
            else -> resetInput()
        }
    }

    private fun containsControl(text: String): Boolean =
        text.any { (it < ' ' && it != '\t' && it != '\n' && it != '\r') || it == '\u007f' }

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

    private companion object {
        const val MAX_CTRL_DELETES = 64
    }
}
