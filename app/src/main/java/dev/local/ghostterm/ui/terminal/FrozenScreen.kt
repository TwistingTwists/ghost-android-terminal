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
    private var spans = IntArray(0)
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
        val left = pane?.start?.first ?: 0
        val row = point.second.coerceIn(pane?.start?.second ?: 0, pane?.end?.second ?: source.rows.lastIndex)
        val col = point.first.coerceIn(left, pane?.end?.first ?: columns - 1)
        val tail = source.rows[row].getOrNull(col)?.columns == 0
        return (if (tail && col > left) col - 1 else col) to row
    }

    fun select(column: Int, row: Int, edit: SelectionEdit): Boolean {
        val point = column to row
        return when (edit) {
            SelectionEdit.Clear -> {
                pane = null
                spans = IntArray(0)
                frame = source
                false
            }
            SelectionEdit.Begin -> select(CellRange(point, point))
            SelectionEdit.MoveStart -> update(point, frame.selectionEnd ?: return false)
            SelectionEdit.MoveEnd -> update(frame.selectionStart ?: return false, point)
        }
    }

    fun select(range: CellRange): Boolean {
        if (!valid(range.start) || !valid(range.end)) return false
        pane = paneAt(range.start)
        return update(range.start, range.end)
    }

    private fun valid(point: Pair<Int, Int>) =
        point.first in (source.rows.getOrNull(point.second)?.indices ?: IntRange.EMPTY)

    fun adjustBounds(left: Int, right: Int): Boolean {
        val start = frame.selectionStart ?: return false
        val end = frame.selectionEnd ?: return false
        if (left !in 0 until columns || right !in left until columns) return false
        pane = CellRange(left to (pane?.start?.second ?: 0), right to (pane?.end?.second ?: source.rows.lastIndex))
        return update(start, end)
    }

    private fun update(start: Pair<Int, Int>, end: Pair<Int, Int>): Boolean {
        frame = source.copy(selectionStart = clamp(start), selectionEnd = clamp(end), hasSelection = true,
            selectionColumns = pane?.let { it.start.first..it.end.first })
        spans = computeSpans(requireNotNull(range()))
        return true
    }

    private fun range(): CellRange? {
        val a = frame.selectionStart ?: return null
        val b = frame.selectionEnd ?: return null
        return if (a.second < b.second || a.second == b.second && a.first <= b.first) CellRange(a, b)
            else CellRange(b, a)
    }

    private fun computeSpans(range: CellRange): IntArray {
        val bounds = pane
        val right = bounds?.end?.first ?: columns - 1
        return FrozenPane.rowSpans(columns, range.start.first, range.start.second,
            range.end.first, range.end.second, bounds?.start?.first ?: 0, bounds?.start?.second ?: 0,
            right, bounds?.end?.second ?: source.rows.lastIndex, bounds != null) ?: IntArray(0)
    }

    private inline fun forRows(visit: (Int, Int, Int) -> Unit) {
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
        if (!frame.hasSelection) return source.text()
        val split = pane?.let { it.start.first > 0 || it.end.first < columns - 1 } == true
        return buildString {
            var emitted = false
            forRows { row, start, end ->
                if (split && end == start + 1 && source.rows[row][start].columns == 0) return@forRows
                if (emitted && (split || row !in source.continuedRows)) append('\n')
                emitted = true
                val rowStart = length
                // Empty VT cells are padding. Literal spaces are input and can matter at a wrap.
                var limit = end
                while (limit > start && source.rows[row][limit - 1].text.isEmpty()) limit--
                for (column in start until limit) {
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
        forRows { row, start, end ->
            canvas.drawRect((start * cells.first).toFloat(), (row * cells.second).toFloat(),
                (end * cells.first).toFloat(), ((row + 1) * cells.second).toFloat(), highlight)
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
