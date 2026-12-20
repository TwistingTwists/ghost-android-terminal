package dev.local.ghostterm.ui.terminal.selection

import androidx.compose.runtime.mutableStateMapOf
import dev.local.ghostterm.core.Frame

/** Breaks stay intact unless the user explicitly selects the boundary in the preview. */
internal class LinePreview(val original: String) {
    private val lines = original.split('\n')
    private val joined = mutableStateMapOf<Int, Boolean>()
    val count get() = lines.size - 1
    fun joined(index: Int) = joined[index] == true
    fun beforeBreak(index: Int) = lines[index].takeLast(24)

    fun change(index: Int, join: Boolean) {
        joined[index] = join
    }

    fun text(): String = buildString(original.length) {
        lines.forEachIndexed { index, line ->
            if (index > 0 && !joined(index - 1)) append('\n')
            append(line)
        }
    }
}

/** Preview rectangular limits on the visible selected rows, preserving terminal cell widths. */
internal class ColumnPreview private constructor(
    private val frame: Frame,
    private val rows: IntRange,
    val last: Int,
    val initial: IntRange,
) {
    companion object {
        fun create(frame: Frame): ColumnPreview? {
            val last = frame.rows.maxOfOrNull { it.lastIndex } ?: return null
            if (last < 1 || !frame.hasSelection) return null
            val start = frame.selectionStart?.second ?: return null
            val end = frame.selectionEnd?.second ?: return null
            val columns = frame.selectionColumns ?: (0..last)
            if (columns.isEmpty() || columns.first < 0 || columns.last > last) return null
            val rows = minOf(start, end)..maxOf(start, end)
            if (rows.first < 0 || rows.last >= frame.rows.size) return null
            return ColumnPreview(frame, rows, last, columns)
        }
    }

    fun text(left: Int, right: Int): String {
        return rows.joinToString("\n") { row ->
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
