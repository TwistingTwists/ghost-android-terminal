package dev.local.ghostterm.ui.terminal

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.ActionMode
import android.view.HapticFeedbackConstants
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.compose.ui.graphics.toArgb
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.ui.theme.Champagne

internal data class HandlePoint(val x: Float, val y: Float)

/**
 * The cell a selection handle sits on, read from the frame the caller already has.
 *
 * A handle is drawn and dragged against the frame that is on screen. Looking the cell up a second
 * time re-read the mutable `frame` field, so a frame that arrived between the two reads could take
 * the handle away and leave the caller asserting a null inside `onDraw` or `onTouchEvent`.
 *
 * Resolving the cell from the one frame it is painted on makes "this frame has no such handle" the
 * ordinary answer rather than a crash: `null` here means skip the draw, or ignore the touch.
 */
internal fun selectionHandleCell(frame: Frame, edit: SelectionEdit): Pair<Int, Int>? =
    if (edit == SelectionEdit.MoveStart) frame.selectionStart else frame.selectionEnd

/** Map view coordinates to a clamped `(column, row)`, backing up over wide-char continuations. */
internal fun cellAt(frame: Frame?, x: Float, y: Float, cellWidth: Int, cellHeight: Int): Pair<Int, Int> {
    val rows = frame?.rows.orEmpty()
    val rowIndex = (y / cellHeight).toInt().coerceIn(0, rows.lastIndex.coerceAtLeast(0))
    val row = rows.getOrNull(rowIndex).orEmpty()
    var colIndex = (x / cellWidth).toInt().coerceIn(0, row.lastIndex.coerceAtLeast(0))
    if (colIndex > 0 && row[colIndex].columns == 0) colIndex--
    return colIndex to rowIndex
}

internal fun handleCenter(
    screen: Frame,
    edit: SelectionEdit,
    cellWidth: Int,
    cellHeight: Int,
    viewWidth: Int,
    viewHeight: Int,
    radius: Float,
): HandlePoint? {
    val (column, row) = selectionHandleCell(screen, edit) ?: return null
    val isStart = edit == SelectionEdit.MoveStart
    val anchorX = if (isStart) column else column + (screen.rows.getOrNull(row)?.getOrNull(column)?.columns ?: 1).coerceAtLeast(1)
    val x = anchorX * cellWidth + if (isStart) -radius else radius
    return HandlePoint(
        x = x.coerceIn(radius, (viewWidth - radius).coerceAtLeast(radius)),
        y = ((row + 1) * cellHeight + radius).coerceAtMost(viewHeight - radius),
    )
}

internal fun touchedHandle(
    screen: Frame,
    selected: Boolean,
    x: Float,
    y: Float,
    cellWidth: Int,
    cellHeight: Int,
    viewWidth: Int,
    viewHeight: Int,
    radius: Float,
): SelectionEdit? {
    if (!selected) return null
    return listOf(SelectionEdit.MoveStart, SelectionEdit.MoveEnd).mapNotNull { edit ->
        handleCenter(screen, edit, cellWidth, cellHeight, viewWidth, viewHeight, radius)?.let { point ->
            val dx = x - point.x
            val dy = y - point.y
            edit to (dx * dx + dy * dy)
        }
    }.filter { it.second <= radius * radius * 9 }.minByOrNull { it.second }?.first
}

internal fun resolveDragEdit(
    active: SelectionEdit?,
    column: Int,
    row: Int,
    anchorColumn: Int,
    anchorRow: Int,
): SelectionEdit = active ?: if (row < anchorRow || (row == anchorRow && column < anchorColumn)) {
    SelectionEdit.MoveStart
} else {
    SelectionEdit.MoveEnd
}

internal fun edgeScrollDirection(y: Float, cellHeight: Int, viewHeight: Int): Int = when {
    y < cellHeight -> -1
    y >= viewHeight - cellHeight -> 1
    else -> 0
}

/** Owns selection handles, drag edge-scrolling, and the floating copy/paste ActionMode toolbar. */
internal class TerminalSelectionController(
    private val view: View,
    private val cellSize: () -> Pair<Int, Int>,
    private val reader: () -> FrozenScreen?,
    private val currentFrame: () -> Frame?,
    private val currentPort: () -> TerminalPort,
) {
    private val panX get() = reader()?.x ?: 0
    private val panY get() = reader()?.y ?: 0
    private val gridRight get() = view.width + panX
    private val gridBottom get() = view.height + panY
    private var toolbar: ActionMode? = null
    var selected: Boolean = false
        private set
    private var activeHandle: SelectionEdit? = null
    private var touchX = 0f
    private var touchY = 0f
    private var offsetX = 0f
    private var offsetY = 0f
    private val touchSlop = ViewConfiguration.get(view.context).scaledTouchSlop
    private val radius = 7f * view.resources.displayMetrics.density
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Champagne.toArgb() }
    private var menuColumn = 0
    private var menuRow = 0
    private var handleGesture = false
    private var dragging = false
    private var dragColumn = 0
    private var dragRow = 0
    private var edge = 0

    private val edgeScroll = object : Runnable {
        override fun run() {
            if (!dragging || edge == 0) return
            val port = currentPort()
            port.selection.onScroll(edge)
            activeHandle?.let { port.selection.onSelect(dragColumn, dragRow, it) }
            if (dragging && edge != 0) view.postDelayed(this, 70)
        }
    }

    fun clear() {
        selected = false
        stopDrag()
        toolbar?.finish()
        view.invalidate()
    }

    fun stopDrag() {
        dragging = false
        activeHandle = null
        edge = 0
        view.removeCallbacks(edgeScroll)
    }

    fun onLongPress(event: MotionEvent) {
        val (cellWidth, cellHeight) = cellSize()
        val displayed = currentFrame()
        val (col, row) = cellAt(displayed, event.x + panX, event.y + panY, cellWidth, cellHeight)
        dragColumn = col
        dragRow = row
        val port = currentPort()
        val link = displayed?.printedLinkAt(dragColumn, dragRow)
        selected = (displayed != null && link != null && port.selection.onSelectRange(displayed, link.range)) ||
            port.selection.onSelect(dragColumn, dragRow, SelectionEdit.Begin)
        if (selected) {
            dragging = true
            touchX = event.x
            touchY = event.y
            offsetX = panX.toFloat()
            offsetY = panY.toFloat()
            activeHandle = null
            handleGesture = false
            menuColumn = dragColumn
            menuRow = dragRow
            view.requestFocus()
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }

    fun drawHandles(canvas: Canvas, screen: Frame) {
        if (!selected) return
        val (cellWidth, cellHeight) = cellSize()
        for (edit in listOf(SelectionEdit.MoveStart, SelectionEdit.MoveEnd)) {
            val cell = selectionHandleCell(screen, edit) ?: continue
            val center = handleCenter(screen, edit, cellWidth, cellHeight, gridRight, gridBottom, radius) ?: continue
            val span = screen.rows.getOrNull(cell.second)?.getOrNull(cell.first)?.columns ?: 1
            val anchorX = (cell.first + if (edit == SelectionEdit.MoveEnd) span.coerceAtLeast(1) else 0) * cellWidth
            handlePaint.strokeWidth = radius / 3
            canvas.drawLine(anchorX.toFloat(), (cell.second + 1) * cellHeight.toFloat(), center.x, center.y, handlePaint)
            canvas.drawCircle(center.x, center.y, radius, handlePaint)
        }
    }

    /** Returns `true` if the selection handles or active drag consumed [event]. */
    fun onTouchEvent(event: MotionEvent, forwardUp: (MotionEvent) -> Unit): Boolean {
        val (cellWidth, cellHeight) = cellSize()
        val screen = currentFrame()
        if (event.actionMasked == MotionEvent.ACTION_DOWN && screen != null) {
            val handle = touchedHandle(screen, selected, event.x + panX, event.y + panY,
                cellWidth, cellHeight, gridRight, gridBottom, radius)
            val cell = handle?.let { selectionHandleCell(screen, it) }
            if (handle != null && cell != null) {
                val (column, row) = cell
                activeHandle = handle
                handleGesture = true
                dragging = true
                touchX = event.x
                touchY = event.y
                // Preserve where the finger grabbed the handle so it never jumps a row.
                offsetX = (column + .5f) * cellWidth - event.x
                offsetY = (row + .5f) * cellHeight - event.y
                return true
            }
        }
        if (dragging && event.pointerCount == 1) {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - touchX
                    val dy = event.y - touchY
                    if (activeHandle == null && dx * dx + dy * dy < touchSlop * touchSlop) return true
                    val (col, row) = cellAt(screen, event.x + offsetX, event.y + offsetY, cellWidth, cellHeight)
                    dragColumn = col
                    dragRow = row
                    val edit = resolveDragEdit(activeHandle, dragColumn, dragRow, menuColumn, menuRow)
                    activeHandle = edit
                    currentPort().selection.onSelect(dragColumn, dragRow, edit)
                    menuColumn = dragColumn
                    menuRow = dragRow
                    val direction = if (reader() != null) 0 else edgeScrollDirection(event.y, cellHeight, view.height)
                    if (direction != edge) {
                        edge = direction
                        view.removeCallbacks(edgeScroll)
                        if (edge != 0) view.postDelayed(edgeScroll, 70)
                    }
                    toolbar?.hide(250)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    stopDrag()
                    // Complete any long-press gesture before accepting the next handle drag.
                    if (!handleGesture) forwardUp(event)
                    showToolbar()
                    toolbar?.invalidateContentRect()
                    return true
                }
            }
        }
        if (event.pointerCount > 1) stopDrag()
        return false
    }

    private fun showToolbar() {
        if (!selected || toolbar != null) return
        toolbar = view.startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(0, android.R.id.copy, 0, android.R.string.copy).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                if (reader() == null) {
                    menu.add(0, android.R.id.paste, 1, android.R.string.paste).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                }
                return true
            }
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                when (item.itemId) {
                    android.R.id.copy -> currentPort().selection.onCopySelection()
                    android.R.id.paste -> currentPort().input.onPaste()
                    else -> return false
                }
                mode.finish()
                return true
            }
            override fun onDestroyActionMode(mode: ActionMode) {
                toolbar = null
                if (selected) {
                    selected = false
                    currentPort().selection.onSelect(0, 0, SelectionEdit.Clear)
                    view.invalidate()
                }
            }
            override fun onGetContentRect(mode: ActionMode, target: View, outRect: Rect) {
                val (cellWidth, cellHeight) = cellSize()
                outRect.set(menuColumn * cellWidth, menuRow * cellHeight,
                    (menuColumn + 1) * cellWidth, (menuRow + 1) * cellHeight)
                reader()?.let { outRect.offset(-it.x, -it.y) }
            }
        }, ActionMode.TYPE_FLOATING)
    }
}
