package dev.local.ghostterm.ui.terminal

import android.graphics.Canvas
import android.graphics.Paint
import dev.local.ghostterm.vt.FrozenPane
import dev.local.ghostterm.vt.SelectionRows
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
    private var selectedRows: SelectionRows? = null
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

    private fun clamp(point: Pair<Int, Int>): Pair<Int, Int> {
        val left = pane?.start?.first ?: 0
        val row = point.second.coerceIn(pane?.start?.second ?: 0, pane?.end?.second ?: source.rows.lastIndex)
        return SelectionRows.clamp(source, point.first to row, left..(pane?.end?.first ?: columns - 1))
    }

    fun select(column: Int, row: Int, edit: SelectionEdit): Boolean {
        val point = column to row
        return when (edit) {
            SelectionEdit.Clear -> {
                pane = null
                selectedRows = null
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
        pane = FrozenPane.at(source, columns, range.start)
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
        selectedRows = FrozenPane.selectedRows(frame, columns, pane)
        return true
    }

    fun copy(): String = selectedRows?.text(preserveLiteralSpaces = true) ?: source.text()

    /** Leave the canvas in cell coordinates for the selection handles. */
    fun draw(canvas: Canvas) {
        canvas.translate(-x.toFloat(), -y.toFloat())
        renderer.draw(canvas, source, cursorVisible)
        canvas.drawColor(0x14808080)
        selectedRows?.forRows { row, start, end ->
            canvas.drawRect((start * cells.first).toFloat(), (row * cells.second).toFloat(),
                (end * cells.first).toFloat(), ((row + 1) * cells.second).toFloat(), highlight)
        }
    }
}
