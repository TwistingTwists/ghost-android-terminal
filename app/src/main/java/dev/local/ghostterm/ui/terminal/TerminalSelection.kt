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
import dev.local.ghostterm.ui.terminal.selection.ColumnPreview
import dev.local.ghostterm.ui.terminal.selection.LinePreview
import dev.local.ghostterm.ui.terminal.selection.SelectionEditor
import dev.local.ghostterm.ui.terminal.selection.SelectionSession
import dev.local.ghostterm.ui.terminal.selection.SelectionAttempt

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

internal fun touchedHandle(
    screen: Frame,
    selected: Boolean,
    x: Float,
    y: Float,
    cellWidth: Int,
    cellHeight: Int,
    area: HandleArea,
    radius: Float,
): SelectionEdit? {
    if (!selected) return null
    return listOf(SelectionEdit.MoveStart, SelectionEdit.MoveEnd).mapNotNull { edit ->
        area.position(screen, edit, cellWidth, cellHeight, radius)?.let { point ->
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

private const val ADJUST = 1
private const val JOIN = 2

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
    private var toolbar: ActionMode? = null
    private val editor = SelectionEditor(view)
    private val session = SelectionSession(::release)
    val active get() = session.current
    fun copy(attempt: SelectionAttempt) = session.copy(attempt)
    val selected get() = session.current != null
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
    private var dragging: Boolean
        get() = session.dragging
        set(value) { session.dragging = value }
    private var dragColumn = 0
    private var dragRow = 0
    private var edge = 0

    private var edgeScroll: Runnable? = null

    private fun changeEdge(direction: Int, attempt: SelectionAttempt) {
        if (direction == edge) return
        edge = direction
        edgeScroll?.let(view::removeCallbacks)
        edgeScroll = null
        if (direction == 0) return
        val task = object : Runnable {
            override fun run() {
                if (!dragging || edgeScroll !== this || session.current !== attempt) return
                currentPort().selection.onScroll(direction)
                val handle = activeHandle ?: return
                if (session.move(attempt, dragColumn, dragRow, handle) && edgeScroll === this)
                    view.postDelayed(this, 70)
            }
        }
        edgeScroll = task
        view.postDelayed(task, 70)
    }

    fun clear() = session.clear()

    private fun release() {
        stopDrag()
        editor.dismiss()
        val previous = toolbar
        toolbar = null
        previous?.finish()
        view.invalidate()
    }

    fun stopDrag() {
        dragging = false
        activeHandle = null
        edge = 0
        edgeScroll?.let(view::removeCallbacks)
        edgeScroll = null
    }

    fun begin(displayed: Frame, column: Int, row: Int): Boolean {
        val link = displayed.printedLinkAt(column, row)
        return session.begin { currentPort().selection.begin(displayed, column, row, link?.range) }
    }

    fun move(attempt: SelectionAttempt, x: Int, y: Int, edit: SelectionEdit) =
        session.move(attempt, x, y, edit)

    fun onLongPress(event: MotionEvent) {
        val (cellWidth, cellHeight) = cellSize()
        val displayed = currentFrame() ?: return
        val (col, row) = cellAt(displayed, event.x + panX, event.y + panY, cellWidth, cellHeight)
        dragColumn = col
        dragRow = row
        if (begin(displayed, col, row)) {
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
        val area = HandleArea.visible(view, panX, panY)
        for (edit in listOf(SelectionEdit.MoveStart, SelectionEdit.MoveEnd)) {
            val cell = selectionHandleCell(screen, edit) ?: continue
            val center = area.position(screen, edit, cellWidth, cellHeight, radius) ?: continue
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
                cellWidth, cellHeight, HandleArea.visible(view, panX, panY), radius)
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
                    val attempt = session.current ?: return true
                    if (!move(attempt, dragColumn, dragRow, edit)) return true
                    menuColumn = dragColumn
                    menuRow = dragRow
                    val direction = if (reader() != null) 0 else edgeScrollDirection(event.y, cellHeight, view.height)
                    changeEdge(direction, attempt)
                    toolbar?.hide(250)
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    stopDrag()
                    if (!handleGesture) forwardUp(event)
                    return true
                }
                MotionEvent.ACTION_UP -> {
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
        val attempt = session.current ?: return
        if (toolbar != null) return
        toolbar = view.startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(0, android.R.id.copy, 0, android.R.string.copy).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                menu.add(0, ADJUST, 1, "Adjust bounds")
                menu.add(0, JOIN, 2, "Join lines")
                if (reader() == null) {
                    menu.add(0, android.R.id.paste, 3, android.R.string.paste).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                }
                return true
            }
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                if (session.current !== attempt) return false
                when (item.itemId) {
                    ADJUST -> {
                        val frame = currentFrame() ?: return false
                        if (frame.selectionStart == null || frame.selectionEnd == null ||
                            frame.rows.none { it.size > 1 }) return false
                        editor.bounds(ColumnPreview(frame)) { left, right ->
                            session.move(attempt, left, right, SelectionEdit.AdjustBounds)
                        }
                        return true
                    }
                    JOIN -> {
                        val text = attempt.text() ?: return false
                        editor.join(LinePreview(text)) { joined -> session.copy(attempt, text, joined) }
                        return true
                    }
                    android.R.id.copy -> session.copy(attempt)
                    android.R.id.paste -> currentPort().input.onPaste()
                    else -> return false
                }
                mode.finish()
                return true
            }
            override fun onDestroyActionMode(mode: ActionMode) {
                if (toolbar !== mode) return
                toolbar = null
                session.clear(attempt)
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
