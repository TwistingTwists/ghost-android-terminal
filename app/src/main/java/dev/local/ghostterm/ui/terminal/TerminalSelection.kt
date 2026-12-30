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
import dev.local.ghostterm.core.lightBackground
import dev.local.ghostterm.ui.theme.terminalMark
import dev.local.ghostterm.ui.terminal.selection.ColumnPreview
import dev.local.ghostterm.ui.terminal.selection.LinePreview
import dev.local.ghostterm.ui.terminal.selection.SelectionAttempt
import dev.local.ghostterm.ui.terminal.selection.SelectionCopy
import dev.local.ghostterm.ui.terminal.selection.SelectionEditor
import dev.local.ghostterm.ui.terminal.selection.SelectionSession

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

private const val ADJUST = 1
private const val JOIN = 2
private const val STALE_PREVIEW_NOTICE = "Selection changed; preview copy skipped"
private val HANDLES = arrayOf(SelectionEdit.MoveStart, SelectionEdit.MoveEnd)

/** Join needs at least one break in the selected text; a single line has nothing to join. */
internal fun canJoinLines(text: String?): Boolean = text?.contains('\n') == true

private val HIT_RADIUS = 3f
private val HIT_RADIUS_SQUARED = HIT_RADIUS * HIT_RADIUS

internal fun touchedHandle(
    screen: Frame,
    selected: Boolean,
    x: Float,
    y: Float,
    cellWidth: Int,
    cellHeight: Int,
    area: HandleArea,
    radius: Float,
    out: FloatArray = FloatArray(4),
): SelectionEdit? {
    if (!selected) return null
    val limit = radius * radius * HIT_RADIUS_SQUARED
    var best: SelectionEdit? = null
    var bestDistance = Float.MAX_VALUE
    for (edit in HANDLES) {
        if (!area.positionInto(screen, edit, cellWidth, cellHeight, radius, out)) continue
        val dx = x - out[0]
        val dy = y - out[1]
        val distance = dx * dx + dy * dy
        if (distance <= limit && distance < bestDistance) {
            best = edit
            bestDistance = distance
        }
    }
    return best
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

internal enum class EdgeScrollDirection(val step: Int) {
    Up(-1),
    Down(1),
}

internal fun edgeScrollDirection(y: Float, cellHeight: Int, viewHeight: Int): EdgeScrollDirection? = when {
    y < cellHeight -> EdgeScrollDirection.Up
    y >= viewHeight - cellHeight -> EdgeScrollDirection.Down
    else -> null
}

/** Whether a selection drag is still awaiting slop/direction or locked onto a handle. */
internal sealed interface DragTarget {
    data class Pending(
        val anchorColumn: Int,
        val anchorRow: Int,
        val touchX: Float,
        val touchY: Float,
    ) : DragTarget

    data class Handle(val edit: SelectionEdit) : DragTarget
}

/**
 * Pointer, handle, and edge-scroll ownership for one selection drag gesture.
 *
 * ```
 * Idle --[long press]--> Active(target=Pending, fromHandle=false, edgeScroll=null)
 *      --[handle grab]-> Active(target=Handle,  fromHandle=true,  edgeScroll=null)
 * Active --[move past slop]--> Active(target=Handle, edgeScroll=EdgeScroll?)
 * Active --[up / cancel / release]--> Idle
 * ```
 */
internal sealed interface HandleDrag {
    data object Idle : HandleDrag

    data class Active(
        val attempt: SelectionAttempt,
        val target: DragTarget,
        val fromHandle: Boolean,
        val offsetX: Float,
        val offsetY: Float,
        val column: Int,
        val row: Int,
        val edgeScroll: EdgeScroll? = null,
    ) : HandleDrag {
        data class EdgeScroll(val direction: EdgeScrollDirection, val task: Runnable)

        val handle: SelectionEdit? get() = (target as? DragTarget.Handle)?.edit

        fun withinSlop(x: Float, y: Float, touchSlop: Int): Boolean {
            val pending = target as? DragTarget.Pending ?: return false
            val dx = x - pending.touchX
            val dy = y - pending.touchY
            return dx * dx + dy * dy < touchSlop * touchSlop
        }

        fun resolveEdit(column: Int, row: Int): SelectionEdit = when (val current = target) {
            is DragTarget.Handle -> current.edit
            is DragTarget.Pending -> resolveDragEdit(null, column, row, current.anchorColumn, current.anchorRow)
        }
    }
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
    private var menuColumn = 0
    private var menuRow = 0
    private var toolbar: ActionMode? = null
    private val editor = SelectionEditor(view)
    private val session = SelectionSession(::release)
    private var drag: HandleDrag = HandleDrag.Idle
    private val location = IntArray(2)
    private val handleXY = FloatArray(4)
    val active get() = session.current
    fun copy(attempt: SelectionAttempt) = session.copy(attempt)
    val selected get() = session.current != null
    private val dragging get() = session.dragging && drag is HandleDrag.Active
    private val touchSlop = ViewConfiguration.get(view.context).scaledTouchSlop
    private val radius = 7f * view.resources.displayMetrics.density
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun changeEdge(direction: EdgeScrollDirection?, attempt: SelectionAttempt) {
        val active = drag as? HandleDrag.Active ?: return
        if (active.attempt !== attempt || active.edgeScroll?.direction == direction) return
        active.edgeScroll?.let { view.removeCallbacks(it.task) }
        if (direction == null) {
            drag = active.copy(edgeScroll = null)
            return
        }
        val task = object : Runnable {
            override fun run() {
                val current = drag as? HandleDrag.Active ?: return
                if (!session.dragging || current.attempt !== attempt || session.current !== attempt ||
                    current.edgeScroll?.task !== this) return
                currentPort().selection.onScroll(direction.step)
                val handle = current.handle ?: return
                if (session.move(attempt, current.column, current.row, handle)) {
                    val after = drag as? HandleDrag.Active
                    if (after?.edgeScroll?.task === this && after.attempt === attempt) view.postDelayed(this, 70)
                }
            }
        }
        drag = active.copy(edgeScroll = HandleDrag.Active.EdgeScroll(direction, task))
        view.postDelayed(task, 70)
    }

    fun clear() = session.clear()
    fun clear(expected: SelectionAttempt) = session.clear(expected)

    /** Ends an attempt whose runtime selection is gone, such as after a grid change or clear. */
    fun reconcile() = session.reconcile()

    private fun release() {
        stopDrag()
        editor.dismiss()
        val previous = toolbar
        toolbar = null
        previous?.finish()
        view.invalidate()
    }

    fun stopDrag() {
        (drag as? HandleDrag.Active)?.edgeScroll?.let { view.removeCallbacks(it.task) }
        drag = HandleDrag.Idle
        session.endDrag()
    }

    fun begin(displayed: Frame, column: Int, row: Int): Boolean {
        val link = displayed.printedLinkAt(column, row)
        return session.begin { currentPort().selection.begin(displayed, column, row, link?.range) }
    }

    fun move(attempt: SelectionAttempt, x: Int, y: Int, edit: SelectionEdit) =
        session.move(attempt, x, y, edit)

    private fun notice(message: String) {
        currentPort().selection.onNotice(message)
    }

    fun onLongPress(event: MotionEvent) {
        val (cellWidth, cellHeight) = cellSize()
        val displayed = currentFrame() ?: return
        val (col, row) = cellAt(displayed, event.x + panX, event.y + panY, cellWidth, cellHeight)
        stopDrag()
        if (!begin(displayed, col, row)) return
        val attempt = session.current ?: return
        if (!session.startDrag(attempt)) return
        drag = HandleDrag.Active(
            attempt = attempt,
            target = DragTarget.Pending(col, row, event.x, event.y),
            fromHandle = false,
            offsetX = panX.toFloat(),
            offsetY = panY.toFloat(),
            column = col,
            row = row,
        )
        menuColumn = col
        menuRow = row
        view.requestFocus()
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    fun drawHandles(canvas: Canvas, screen: Frame) {
        val attempt = session.current ?: return
        if (!attempt.isActive()) return
        val (cellWidth, cellHeight) = cellSize()
        val area = HandleArea.visible(view, panX, panY, location)
        handlePaint.color = terminalMark(screen.lightBackground).toArgb()
        handlePaint.strokeWidth = radius / 3
        for (edit in HANDLES) {
            val cell = selectionHandleCell(screen, edit) ?: continue
            if (!area.positionInto(screen, edit, cellWidth, cellHeight, radius, handleXY)) continue
            val span = screen.rows.getOrNull(cell.second)?.getOrNull(cell.first)?.columns ?: 1
            val anchorColumn = cell.first + if (edit == SelectionEdit.MoveEnd) span.coerceAtLeast(1) else 0
            canvas.drawLine(
                anchorColumn.toFloat() * cellWidth,
                (cell.second + 1).toFloat() * cellHeight,
                handleXY[0],
                handleXY[1],
                handlePaint,
            )
            canvas.drawCircle(handleXY[0], handleXY[1], radius, handlePaint)
        }
    }

    /** Returns `true` if the selection handles or active drag consumed [event]. */
    fun onTouchEvent(event: MotionEvent, forwardUp: (MotionEvent) -> Unit): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_CANCEL) {
            val active = drag as? HandleDrag.Active ?: return false
            stopDrag()
            // A later handle release can open the toolbar, even in fullscreen.
            if (!active.fromHandle) forwardUp(event)
            return true
        }
        if (event.pointerCount > 1) {
            if (dragging) stopDrag()
            return false
        }
        val (cellWidth, cellHeight) = cellSize()
        val screen = currentFrame()
        if (action == MotionEvent.ACTION_DOWN && screen != null) {
            val attempt = session.current
            val handle = touchedHandle(screen, selected, event.x + panX, event.y + panY,
                cellWidth, cellHeight, HandleArea.visible(view, panX, panY, location), radius, handleXY)
            val cell = handle?.let { selectionHandleCell(screen, it) }
            if (attempt != null && handle != null && cell != null) {
                if (!attempt.isActive()) {
                    session.clear(attempt)
                    return false
                }
                stopDrag()
                if (!session.startDrag(attempt)) return false
                val (column, row) = cell
                drag = HandleDrag.Active(
                    attempt = attempt,
                    target = DragTarget.Handle(handle),
                    fromHandle = true,
                    // Preserve where the finger grabbed the handle so it never jumps a row.
                    offsetX = (column + .5f) * cellWidth - event.x,
                    offsetY = (row + .5f) * cellHeight - event.y,
                    column = column,
                    row = row,
                )
                menuColumn = column
                menuRow = row
                return true
            }
        }
        val active = drag as? HandleDrag.Active
        if (session.dragging && active != null) {
            val attempt = active.attempt
            if (session.current !== attempt) {
                stopDrag()
                return true
            }
            when (action) {
                MotionEvent.ACTION_MOVE -> {
                    if (active.withinSlop(event.x, event.y, touchSlop)) return true
                    val (col, row) = cellAt(screen, event.x + active.offsetX, event.y + active.offsetY,
                        cellWidth, cellHeight)
                    val edit = active.resolveEdit(col, row)
                    drag = active.copy(target = DragTarget.Handle(edit), column = col, row = row)
                    if (!move(attempt, col, row, edit)) {
                        stopDrag()
                        return true
                    }
                    menuColumn = col
                    menuRow = row
                    val direction = if (reader() != null) null else edgeScrollDirection(event.y, cellHeight, view.height)
                    changeEdge(direction, attempt)
                    toolbar?.hide(250)
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val fromHandle = active.fromHandle
                    stopDrag()
                    // Complete any long-press gesture before accepting the next handle drag.
                    if (!fromHandle) forwardUp(event)
                    if (toolbar == null) showToolbar(attempt) else toolbar?.invalidate()
                    toolbar?.invalidateContentRect()
                    return true
                }
            }
        }
        return false
    }

    private fun showToolbar(attempt: SelectionAttempt) {
        if (session.current !== attempt) return
        if (toolbar != null) return
        toolbar = view.startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(0, android.R.id.copy, 0, android.R.string.copy).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                menu.add(0, ADJUST, 1, "Adjust bounds").isEnabled =
                    currentFrame()?.let { ColumnPreview.create(it) } != null
                menu.add(0, JOIN, 2, "Join lines").isEnabled = canJoinLines(attempt.text())
                if (reader() == null) {
                    menu.add(0, android.R.id.paste, 3, android.R.string.paste).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                }
                return true
            }
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                val live = session.current === attempt && attempt.isActive()
                menu.findItem(ADJUST)?.isEnabled = live && currentFrame()?.let { ColumnPreview.create(it) } != null
                menu.findItem(JOIN)?.isEnabled = live && canJoinLines(attempt.text())
                return true
            }
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                if (session.current !== attempt) return false
                when (item.itemId) {
                    ADJUST -> {
                        val frame = currentFrame() ?: return false
                        val preview = ColumnPreview.create(frame) ?: return false
                        editor.bounds(preview) { left, right ->
                            if (session.adjustBounds(attempt, left, right)) toolbar?.invalidate()
                        }
                        return true
                    }
                    JOIN -> {
                        val original = attempt.text() ?: return false
                        if (!canJoinLines(original)) return false
                        editor.join(LinePreview(original)) { joined ->
                            if (session.copy(attempt, original, joined) == SelectionCopy.Stale) {
                                notice(STALE_PREVIEW_NOTICE)
                            }
                        }
                        return true
                    }
                    android.R.id.copy -> copy(attempt)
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
