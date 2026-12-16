package dev.local.ghostterm.ui.terminal

import android.graphics.Canvas
import android.graphics.Paint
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
    private val contentWidth = (source.rows.maxOfOrNull { it.size } ?: 0) * cells.first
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

    fun select(column: Int, row: Int, edit: SelectionEdit): Boolean {
        val point = column to row
        frame = when (edit) {
            SelectionEdit.Clear -> source
            SelectionEdit.Begin -> source.copy(selectionStart = point, selectionEnd = point)
            SelectionEdit.MoveStart -> frame.copy(selectionStart = point)
            SelectionEdit.MoveEnd -> frame.copy(selectionEnd = point)
        }
        return edit != SelectionEdit.Clear
    }

    fun select(range: CellRange) {
        frame = source.copy(selectionStart = range.start, selectionEnd = range.end)
    }

    private fun range(): CellRange? {
        val a = frame.selectionStart ?: return null
        val b = frame.selectionEnd ?: return null
        return if (a.second < b.second || a.second == b.second && a.first <= b.first) CellRange(a, b)
            else CellRange(b, a)
    }

    private inline fun forRows(range: CellRange, visit: (Int, Int, Int) -> Unit) {
        for (row in range.start.second..range.end.second) {
            val line = source.rows.getOrNull(row) ?: continue
            val first = if (row == range.start.second) range.start.first else 0
            val last = if (row == range.end.second) range.end.first else line.lastIndex
            val span = line.getOrNull(last)?.columns?.coerceAtLeast(1) ?: 1
            visit(row, first, (last + span).coerceAtMost(line.size))
        }
    }

    fun copy(): String {
        val range = range() ?: return source.text()
        return buildString {
            forRows(range) { row, start, end ->
                if (row != range.start.second && row !in source.continuedRows) append('\n')
                for (column in start until end) {
                    val cell = source.rows[row][column]
                    if (cell.columns != 0) append(cell.text.ifEmpty { " " })
                }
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
