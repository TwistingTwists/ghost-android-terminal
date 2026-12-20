package dev.local.ghostterm.vt

import androidx.annotation.Keep
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame

/** Reader uses the live VT's divider detector and row clipping without retaining its handle. */
@Keep
internal object FrozenPane {
    init { System.loadLibrary("ghostterm") }

    fun at(source: Frame, columns: Int, point: Pair<Int, Int>): CellRange? {
        if (columns == 0) return null
        val grid = CharArray(columns * source.rows.size)
        source.rows.forEachIndexed { y, row ->
            row.forEachIndexed { x, cell -> grid[y * columns + x] = cell.text.firstOrNull() ?: ' ' }
        }
        val bounds = bounds(grid, columns, point.first, point.second) ?: return null
        return CellRange(bounds[0] to bounds[1], bounds[2] to bounds[3])
    }

    fun selectedRows(frame: Frame, columns: Int, pane: CellRange?): SelectionRows {
        val start = requireNotNull(frame.selectionStart)
        val end = requireNotNull(frame.selectionEnd)
        val walls = frame.selectionColumns ?: (0 until columns)
        val spans = rowSpans(
            columns, start.first, start.second, end.first, end.second,
            walls.first, pane?.start?.second ?: 0, walls.last, pane?.end?.second ?: frame.rows.lastIndex,
            pane != null,
        )
        return SelectionRows(frame, walls, spans ?: IntArray(0))
    }

    private external fun bounds(grid: CharArray, columns: Int, x: Int, y: Int): IntArray?
    private external fun rowSpans(columns: Int, startColumn: Int, startRow: Int, endColumn: Int, endRow: Int,
        left: Int, top: Int, right: Int, bottom: Int, clipsColumns: Boolean): IntArray?
}
