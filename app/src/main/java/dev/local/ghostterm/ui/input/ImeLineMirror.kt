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
        var start = lineBreak + 1
        if (lineBreak >= 0) line.setLength(0)
        if (edit.text.length - start >= MAX_MIRROR_CHARS) {
            line.setLength(0)
            start = edit.text.length - MAX_MIRROR_CHARS
            if (start > 0 && edit.text[start].isLowSurrogate() && edit.text[start - 1].isHighSurrogate()) {
                start++
            }
        }
        line.append(edit.text, start, edit.text.length)
        trimToLimit()
    }

    /**
     * Mirrors readline/zsh `Alt+Backspace`: skips trailing non-word characters (whitespace and
     * separators like `/`, `-`, `.`), then deletes one contiguous alphanumeric word.
     */
    fun deleteWord(): Int {
        var end = line.length
        var removed = 0
        while (end > 0) {
            val cp = Character.codePointBefore(line, end)
            if (Character.isLetterOrDigit(cp)) break
            end -= Character.charCount(cp)
            removed++
        }
        while (end > 0) {
            val cp = Character.codePointBefore(line, end)
            if (!Character.isLetterOrDigit(cp)) break
            end -= Character.charCount(cp)
            removed++
        }
        line.setLength(end)
        return removed
    }

    /** Removes up to [count] trailing code points and returns how many were removed. */
    fun deleteBefore(count: Int): Int = dropLast(count)

    /**
     * Converts a UTF-16 char deletion count from `deleteSurroundingText` into code points using
     * the mirrored tail, falling back 1:1 for any chars beyond what the mirror knows.
     */
    fun codePointsBefore(charCount: Int): Int {
        if (charCount <= 0) return 0
        var index = line.length
        var remaining = charCount
        var codePoints = 0
        while (index > 0 && remaining > 0) {
            val width = Character.charCount(Character.codePointBefore(line, index))
            index -= width
            remaining -= width
            codePoints++
        }
        return codePoints + remaining.coerceAtLeast(0)
    }

    fun clear() {
        line.setLength(0)
    }

    /**
     * Returns at most [length] UTF-16 chars before the cursor. When [length] > 1 and the window
     * starts on a low surrogate, advances past it so no orphan surrogate is returned and the
     * returned length never exceeds [length]. For [length] == 1, preserves AOSP's 1-char slice so
     * keyboards probing `getTextBeforeCursor(1, 0)` still see non-empty text before an emoji.
     */
    fun beforeCursor(length: Int): String {
        if (length <= 0 || line.isEmpty()) return ""
        var start = (line.length - length).coerceAtLeast(0)
        if (length > 1 && start > 0 && line[start].isLowSurrogate() && line[start - 1].isHighSurrogate()) {
            start++
        }
        return line.substring(start)
    }

    private fun trimToLimit() {
        if (line.length <= MAX_MIRROR_CHARS) return
        var drop = line.length - MAX_MIRROR_CHARS
        if (drop < line.length && line[drop].isLowSurrogate() && line[drop - 1].isHighSurrogate()) {
            drop++
        }
        line.delete(0, drop)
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

    companion object {
        /** Retained tail bound so TUIs that never send Enter cannot grow the mirror unboundedly. */
        const val MAX_MIRROR_CHARS = 4_096
    }
}
