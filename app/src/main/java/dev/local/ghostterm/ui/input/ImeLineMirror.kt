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

    /** Mirrors a backward-kill-word and returns how many code points were removed. */
    fun deleteWord(): Int {
        val before = line.codePointCount(0, line.length)
        var end = line.length
        while (end > 0 && Character.isWhitespace(Character.codePointBefore(line, end))) {
            end -= Character.charCount(Character.codePointBefore(line, end))
        }
        while (end > 0 && !Character.isWhitespace(Character.codePointBefore(line, end))) {
            end -= Character.charCount(Character.codePointBefore(line, end))
        }
        line.setLength(end)
        return before - line.codePointCount(0, line.length)
    }

    /** Removes up to [count] trailing code points and returns how many were removed. */
    fun deleteBefore(count: Int): Int = dropLast(count)

    fun clear() {
        line.setLength(0)
    }

    fun beforeCursor(length: Int): String {
        if (length <= 0 || line.isEmpty()) return ""
        var start = (line.length - length).coerceAtLeast(0)
        if (start > 0 && line[start].isLowSurrogate() && line[start - 1].isHighSurrogate()) start--
        return line.substring(start)
    }

    private fun dropLast(count: Int): Int {
        var end = line.length
        var removed = 0
        var remaining = count
        while (end > 0 && remaining > 0) {
            end -= Character.charCount(Character.codePointBefore(line, end))
            remaining--
            removed++
        }
        line.setLength(end)
        return removed
    }
}
