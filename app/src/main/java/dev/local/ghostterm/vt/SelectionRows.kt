package dev.local.ghostterm.vt

import dev.local.ghostterm.core.Frame

/** Inclusive cell spans from the VT or a draft bounds adjustment on its painted grid. */
internal class SelectionRows(
    private val source: Frame,
    private val walls: IntRange,
    private val spans: IntArray,
) {
    companion object {
        fun clamp(source: Frame, point: Pair<Int, Int>, walls: IntRange): Pair<Int, Int> {
            val column = point.first.coerceIn(walls)
            val tail = source.rows[point.second].getOrNull(column)?.columns == 0
            return (if (tail && column > walls.first) column - 1 else column) to point.second
        }

        /** A draft never edits the VT. Clamp endpoints before ordering them, as Pane::clamp does. */
        fun preview(source: Frame, walls: IntRange): SelectionRows {
            val a = clamp(source, requireNotNull(source.selectionStart), walls)
            val b = clamp(source, requireNotNull(source.selectionEnd), walls)
            val forward = a.second < b.second || a.second == b.second && a.first <= b.first
            val first = if (forward) a else b
            val last = if (forward) b else a
            val spans = IntArray((last.second - first.second + 1) * 3)
            for (row in first.second..last.second) {
                val i = (row - first.second) * 3
                spans[i] = row
                spans[i + 1] = if (row == first.second) first.first else walls.first
                spans[i + 2] = if (row == last.second) last.first else walls.last
            }
            return SelectionRows(source, walls, spans)
        }
    }

    fun forRows(visit: (Int, Int, Int) -> Unit) {
        for (i in spans.indices step 3) {
            val row = spans[i]
            val line = source.rows.getOrNull(row) ?: continue
            val first = spans[i + 1]
            val last = spans[i + 2]
            val width = line.getOrNull(last)?.columns?.coerceAtLeast(1) ?: 1
            val end = minOf(last + width, line.size, walls.last + 1)
            visit(row, minOf(first, end), end)
        }
    }

    /** Reader copies literal cells. The column preview and split panes trim line padding. */
    fun text(preserveLiteralSpaces: Boolean = false): String {
        val maxColumn = source.rows.maxOfOrNull { it.lastIndex } ?: -1
        val split = walls.first > 0 || walls.last < maxColumn
        return buildString {
            var emitted = false
            forRows { row, start, end ->
                val cells = source.rows[row]
                if (split && end == start + 1 && cells[start].columns == 0) return@forRows
                if (emitted && (split || row !in source.continuedRows)) append('\n')
                emitted = true
                val rowStart = length
                // Empty cells pad the grid. Literal spaces can matter at a soft wrap.
                var limit = end
                while (limit > start && cells[limit - 1].text.isEmpty()) limit--
                for (column in start until limit) {
                    val cell = cells[column]
                    if (cell.columns != 0) append(cell.text.ifEmpty { " " })
                }
                val wrapsToNext = !split && (
                    (row + 1) in source.continuedRows ||
                        (row == source.rows.lastIndex && source.lastRowWraps)
                )
                if (!wrapsToNext && (split || !preserveLiteralSpaces)) while (length > rowStart && last() == ' ') setLength(length - 1)
            }
        }
    }
}
