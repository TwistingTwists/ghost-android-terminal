package dev.local.ghostterm.link

import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.lightBackground
import kotlinx.coroutines.flow.MutableStateFlow

/** A tentative line is paint only. The parser, clipboard and history always
 * use the real frame. Require a prompt AND a confirmed echo before painting. */
internal class TypingPreview {
    data class Paint(val base: Frame, val display: Frame)
    private val paint = MutableStateFlow<Paint?>(null)
    private val enabled = MutableStateFlow(false)
    fun observePaint(): kotlinx.coroutines.flow.StateFlow<Paint?> = paint
    fun observeEnabled(): kotlinx.coroutines.flow.StateFlow<Boolean> = enabled
    private var start = 0
    private var row = 0
    private var prefix = ""
    private var typed = ""
    private var confirmed = 0

    @Synchronized fun hasPending(): Boolean = typed.isNotEmpty()

    @Synchronized fun clear() {
        typed = ""
        confirmed = 0
        prefix = ""
        paint.value = null
    }

    @Synchronized fun toggle() {
        clear()
        enabled.value = !enabled.value
    }

    @Synchronized fun input(frame: Frame, bytes: ByteArray) {
        if (!enabled.value) return
        val (x, y) = frame.cursor ?: return clear()
        val cells = frame.rows.getOrNull(y) ?: return clear()
        val byte = bytes.singleOrNull()?.toInt() ?: return clear()
        if (byte !in 32..126 || frame.selectionStart != null) return clear()
        // Do not accumulate unacknowledged input at a silent prompt.
        if (typed.isNotEmpty() && confirmed == 0) return clear()
        if (typed.isEmpty()) {
            val text = cells.take(x).joinToString("") { it.text.ifEmpty { " " } }
            if (!text.endsWith(' ') || text.trimEnd().lastOrNull() !in listOf('$', '#', '%', '❯', '➜')) return
            start = x
            row = y
            prefix = text
        }
        if (start + typed.length + 1 >= cells.size || typed.length >= 128) return clear()
        typed += byte.toChar()
        reconcile(frame)
    }

    @Synchronized fun reconcile(frame: Frame) {
        if (typed.isEmpty()) return
        val (x, y) = frame.cursor ?: return clear()
        val cells = frame.rows.getOrNull(y) ?: return clear()
        val count = x - start
        if (y != row || count !in confirmed..typed.length || frame.selectionStart != null ||
            start + typed.length >= cells.size || cells.drop(x).any { it.columns != 1 || it.text.isNotBlank() }) return clear()
        val actual = cells.take(x).joinToString("") { it.text.ifEmpty { " " } }
        if (actual != prefix + typed.take(count)) return clear()
        confirmed = count
        if (count == 0 || count == typed.length) {
            paint.value = null
            return
        }
        val ink = if (frame.lightBackground) 0xff2f6b55.toInt() else 0xff86c6b1.toInt()
        val line = cells.toMutableList()
        for (i in count until typed.length) {
            line[start + i] = line[start + i].copy(text = typed[i].toString(), foreground = ink)
        }
        val rows = frame.rows.toMutableList()
        rows[y] = line
        paint.value = Paint(frame, frame.copy(rows = rows, cursor = start + typed.length to y))
    }
}
