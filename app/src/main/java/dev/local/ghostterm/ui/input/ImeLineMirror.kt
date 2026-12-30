package dev.local.ghostterm.ui.input

/**
 * Text the keyboard can see before the cursor: what already reached the terminal on the current
 * line. Keyboards that hold Backspace ask for it to decide whether there is anything left to
 * delete, so it must shrink as edits reach the shell and stay empty when nothing remains.
 */
internal class ImeLineMirror {
    private val line = StringBuilder()

    fun apply(edit: CompositionEdit) {
        dropLast(edit.backspaces)
        if (edit.text.isEmpty()) return
        val lineBreak = maxOf(edit.text.lastIndexOf('\n'), edit.text.lastIndexOf('\r'))
        if (lineBreak >= 0) line.setLength(0)
        line.append(edit.text, lineBreak + 1, edit.text.length)
    }

    /** Mirrors a backward-kill-word: drop trailing spaces plus the word before them. */
    fun deleteWord() {
        var end = line.length
        while (end > 0 && Character.isWhitespace(Character.codePointBefore(line, end))) {
            end -= Character.charCount(Character.codePointBefore(line, end))
        }
        while (end > 0 && !Character.isWhitespace(Character.codePointBefore(line, end))) {
            end -= Character.charCount(Character.codePointBefore(line, end))
        }
        line.setLength(end)
    }

    fun clear() {
        line.setLength(0)
    }

    fun beforeCursor(length: Int): String {
        if (length <= 0 || line.isEmpty()) return ""
        var start = (line.length - length).coerceAtLeast(0)
        if (start > 0 && line[start].isLowSurrogate() && line[start - 1].isHighSurrogate()) start--
        return line.substring(start)
    }

    private fun dropLast(count: Int) {
        var end = line.length
        var remaining = count
        while (end > 0 && remaining > 0) {
            end -= Character.charCount(Character.codePointBefore(line, end))
            remaining--
        }
        line.setLength(end)
    }
}
