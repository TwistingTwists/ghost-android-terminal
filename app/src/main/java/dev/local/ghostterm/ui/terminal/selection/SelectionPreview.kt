package dev.local.ghostterm.ui.terminal.selection

import dev.local.ghostterm.core.Frame

/** Breaks stay intact unless the user explicitly selects the boundary in the preview. */
internal class LinePreview(val original: String) {
    private val lines = original.split('\n')
    private val joined = BooleanArray(lines.size - 1)
    val count get() = joined.size
    fun beforeBreak(index: Int) = lines[index].takeLast(24)

    fun change(index: Int, join: Boolean) {
        joined[index] = join
    }

    fun text(): String = buildString(original.length) {
        lines.forEachIndexed { index, line ->
            if (index > 0 && !joined[index - 1]) append('\n')
            append(line)
        }
    }
}

/** Preview rectangular limits on the visible selected rows, preserving terminal cell widths. */
internal class ColumnPreview(private val frame: Frame) {
    private val start = requireNotNull(frame.selectionStart)
    private val end = requireNotNull(frame.selectionEnd)
    val last = frame.rows.maxOf { it.lastIndex }
    val initial = minOf(start.first, end.first).coerceIn(0, last)..maxOf(start.first, end.first).coerceIn(0, last)

    fun text(left: Int, right: Int): String {
        val top = minOf(start.second, end.second).coerceIn(frame.rows.indices)
        val bottom = maxOf(start.second, end.second).coerceIn(frame.rows.indices)
        return (top..bottom).joinToString("\n") { row ->
            buildString {
                val cells = frame.rows[row]
                for (x in left..minOf(right, cells.lastIndex)) {
                    val cell = cells[x]
                    if (cell.columns > 0) append(cell.text.ifEmpty { " " })
                }
            }
        }
    }
}
