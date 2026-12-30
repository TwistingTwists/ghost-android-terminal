package dev.local.ghostterm.ui.input

/** Terminal input for one keyboard edit: keys first, then any new text. */
internal data class CompositionEdit(val backspaces: Int = 0, val deletes: Int = 0, val text: String = "")

/**
 * Turns a keyboard's composing text into terminal input.
 *
 * Ghost Terminal sends text to the PTY as soon as a key produces it, so a keyboard's local
 * buffer is only a scratch copy. Keyboards that stage a word there (autocorrect keyboards, unlike
 * Gboard with suggestions off) report the growing word, then ask for deletions against it. Every
 * report has to become terminal input: the new tail as text, and a deletion as Backspace, since
 * the terminal already holds what the buffer holds.
 */
internal class TerminalComposition {
    private var sent = ""

    /** `setComposingText`: the word as it now reads, which may grow, shrink or be corrected. */
    fun composing(text: String): CompositionEdit = diff(text, reset = false)

    /** `commitText`: [text] reaches the shell, so nothing stays staged afterwards. */
    fun committed(text: String): CompositionEdit = diff(text, reset = true)

    /** `deleteSurroundingText`, in code points, as Backspace and Delete keys. */
    fun deleted(before: Int, after: Int): CompositionEdit {
        val backspaces = before.coerceIn(0, MAX_KEYS)
        sent = dropLastCodePoints(sent, backspaces)
        return CompositionEdit(backspaces = backspaces, deletes = after.coerceIn(0, MAX_KEYS))
    }

    /** Drop staged characters the terminal already lost without producing key presses. */
    fun forget(count: Int) {
        if (count <= 0) return
        sent = dropLastCodePoints(sent, count)
    }

    /** A new composition starts from what the terminal already holds. */
    fun reset() {
        sent = ""
    }

    private fun diff(text: String, reset: Boolean): CompositionEdit {
        val common = commonPrefixLength(sent, text)
        val edit = CompositionEdit(
            backspaces = sent.codePointCount(common, sent.length),
            text = text.substring(common),
        )
        sent = if (reset) "" else text
        return edit
    }

    private fun dropLastCodePoints(text: String, count: Int): String {
        if (count <= 0 || text.isEmpty()) return text
        var end = text.length
        var remaining = count
        while (end > 0 && remaining > 0) {
            end -= Character.charCount(Character.codePointBefore(text, end))
            remaining--
        }
        return text.substring(0, end)
    }

    private companion object {
        /** A keyboard asking for a whole-line deletion must not become an unbounded key burst. */
        const val MAX_KEYS = 64

        /** Bytes differ per character, but an IME edit only ever rewrites a whole character. */
        fun commonPrefixLength(first: String, second: String): Int {
            var index = 0
            while (index < first.length && index < second.length && first[index] == second[index]) index++
            // A shared high surrogate is not a shared character; leave it to be retyped whole.
            if (index > 0 && index < first.length && index < second.length &&
                first[index - 1].isHighSurrogate()
            ) index--
            return index
        }
    }
}
