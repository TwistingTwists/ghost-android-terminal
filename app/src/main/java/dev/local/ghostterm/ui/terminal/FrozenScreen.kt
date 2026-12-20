package dev.local.ghostterm.ui.terminal

import android.graphics.Canvas
import android.graphics.Paint
import androidx.annotation.Keep
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.SelectionEdit
import kotlin.math.roundToInt

/** A single painted grid. No session, input channel, bitmap or parser is retained here. */
internal class FrozenScreen(
    private val source: Frame,
    private val renderer: TerminalRenderer,
    private val cursorVisible: Boolean,
) {
    private val cells = renderer.cellSize()
    private val columns = source.rows.maxOfOrNull { it.size } ?: 0
    private val contentWidth = columns * cells.first
    private var pane: CellRange? = null
    private val contentHeight = source.rows.size * cells.second
    private val highlight = Paint().apply { color = 0x667caeee }
    var x = 0
        private set
    var y = 0
        private set
    var frame = source
        private set

    fun cellSize() = cells

    fun pan(dx: Float, dy: Float, width: Int, height: Int) {
        x = (x + dx.roundToInt()).coerceIn(0, (contentWidth - width).coerceAtLeast(0))
        y = (y + dy.roundToInt()).coerceIn(0, (contentHeight - height).coerceAtLeast(0))
    }

    private fun paneAt(point: Pair<Int, Int>): CellRange? {
        if (columns == 0) return null
        val grid = CharArray(columns * source.rows.size)
        source.rows.forEachIndexed { y, row ->
            row.forEachIndexed { x, cell -> grid[y * columns + x] = cell.text.firstOrNull() ?: ' ' }
        }
        val bounds = FrozenPane.bounds(grid, columns, point.first, point.second) ?: return null
        return CellRange(bounds[0] to bounds[1], bounds[2] to bounds[3])
    }

    private fun clamp(point: Pair<Int, Int>): Pair<Int, Int> {
        val area = pane ?: return point
        val row = point.second.coerceIn(area.start.second, area.end.second)
        val col = point.first.coerceIn(area.start.first, area.end.first)
        val tail = source.rows[row].getOrNull(col)?.columns == 0
        return (if (tail && col > area.start.first) col - 1 else col) to row
    }

    fun select(column: Int, row: Int, edit: SelectionEdit): Boolean {
        if (edit == SelectionEdit.Begin) pane = paneAt(column to row)
        if (edit == SelectionEdit.Clear) pane = null
        val point = clamp(column to row)
        frame = when (edit) {
            SelectionEdit.AdjustBounds -> {
                val start = frame.selectionStart ?: return false
                val end = frame.selectionEnd ?: return false
                if (column !in 0 until columns || row !in column until columns) return false
                pane = CellRange(column to (pane?.start?.second ?: 0), row to (pane?.end?.second ?: source.rows.lastIndex))
                frame.copy(selectionStart = clamp(start), selectionEnd = clamp(end))
            }
            SelectionEdit.Clear -> source
            SelectionEdit.Begin -> source.copy(selectionStart = point, selectionEnd = point)
            SelectionEdit.MoveStart -> frame.copy(selectionStart = point)
            SelectionEdit.MoveEnd -> frame.copy(selectionEnd = point)
        }
        return edit != SelectionEdit.Clear
    }

    fun select(range: CellRange) {
        pane = paneAt(range.start)
        frame = source.copy(selectionStart = clamp(range.start), selectionEnd = clamp(range.end))
    }

    private fun range(): CellRange? {
        val a = frame.selectionStart ?: return null
        val b = frame.selectionEnd ?: return null
        return if (a.second < b.second || a.second == b.second && a.first <= b.first) CellRange(a, b)
            else CellRange(b, a)
    }

    private inline fun forRows(range: CellRange, visit: (Int, Int, Int) -> Unit) {
        val bounds = pane
        val right = bounds?.end?.first ?: columns - 1
        val spans = FrozenPane.rowSpans(columns, range.start.first, range.start.second,
            range.end.first, range.end.second, bounds?.start?.first ?: 0, bounds?.start?.second ?: 0,
            right, bounds?.end?.second ?: source.rows.lastIndex, bounds != null) ?: return
        for (i in spans.indices step 3) {
            val row = spans[i]
            val line = source.rows.getOrNull(row) ?: continue
            val first = spans[i + 1]
            val last = spans[i + 2]
            val span = line.getOrNull(last)?.columns?.coerceAtLeast(1) ?: 1
            val end = minOf(last + span, line.size, (pane?.end?.first ?: line.lastIndex) + 1)
            visit(row, minOf(first, end), end)
        }
    }

    fun copy(): String {
        val range = range() ?: return source.text()
        val split = pane?.let { it.start.first > 0 || it.end.first < columns - 1 } == true
        return buildString {
            forRows(range) { row, start, end ->
                if (row != range.start.second && (split || row !in source.continuedRows)) append('\n')
                val rowStart = length
                for (column in start until end) {
                    val cell = source.rows[row][column]
                    if (cell.columns != 0) append(cell.text.ifEmpty { " " })
                }
                if (split) while (length > rowStart && last() == ' ') setLength(length - 1)
            }
        }
    }

    /** Leave the canvas in cell coordinates for the selection handles. */
    fun draw(canvas: Canvas) {
        canvas.translate(-x.toFloat(), -y.toFloat())
        renderer.draw(canvas, source, cursorVisible)
        canvas.drawColor(0x14808080)
        range()?.let { selected ->
            forRows(selected) { row, start, end ->
                canvas.drawRect((start * cells.first).toFloat(), (row * cells.second).toFloat(),
                    (end * cells.first).toFloat(), ((row + 1) * cells.second).toFloat(), highlight)
            }
        }
    }
}

// The immutable grid uses the same divider detector and row clipping as the live VT.
@Keep
private object FrozenPane {
    init { System.loadLibrary("ghostterm") }
    external fun bounds(grid: CharArray, columns: Int, x: Int, y: Int): IntArray?
    external fun rowSpans(columns: Int, startColumn: Int, startRow: Int, endColumn: Int, endRow: Int,
        left: Int, top: Int, right: Int, bottom: Int, clipsColumns: Boolean): IntArray?
}
