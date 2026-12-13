package dev.local.ghostterm.ui.terminal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.net.Uri
import android.text.InputType
import android.view.ActionMode
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputContentInfo
import androidx.core.view.SoftwareKeyboardControllerCompat
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.ui.input.CompositionEdit
import dev.local.ghostterm.ui.input.TerminalComposition

/** A remote TUI can receive a mouse click and still need the on-screen keyboard. */
internal fun tapShowsKeyboard(revealOnTap: Boolean, consumed: Boolean, remote: Boolean = false): Boolean =
    revealOnTap && (!consumed || remote)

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

internal class TerminalView(context: Context) : View(context) {
    var onInput: (String) -> Unit = {}
    var onKey: (TerminalKey, KeyModifiers) -> Unit = { _, _ -> }
    var onGrid: (Grid) -> Unit = {}
    var onScroll: (Int) -> Unit = {}
    var onTouchScroll: (Int, Float, Float) -> Unit = { _, _, _ -> }
    var onTap: (Float, Float, KeyModifiers) -> Boolean = { _, _, _ -> false }
    var onSelect: (Int, Int, SelectionEdit) -> Boolean = { _, _, _ -> false }
    var onSelectRange: (Frame, CellRange) -> Boolean = { _, _ -> false }
    var onCopySelection: () -> Unit = {}
    var onOpenLink: (Uri) -> Unit = {}
    private var toolbar: ActionMode? = null
    private var selected = false
    private var activeHandle: SelectionEdit? = null
    private var touchX = 0f
    private var touchY = 0f
    private var offsetX = 0f
    private var offsetY = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val radius = 7f * resources.displayMetrics.density
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff9fe4ca.toInt() }
    private var menuColumn = 0
    private var menuRow = 0

    private fun handleCenter(screen: Frame, edit: SelectionEdit): PointF? {
        val (column, row) = selectionHandleCell(screen, edit) ?: return null
        val isStart = edit == SelectionEdit.MoveStart
        val anchorX = if (isStart) column else column + (screen.rows.getOrNull(row)?.getOrNull(column)?.columns ?: 1).coerceAtLeast(1)
        val x = anchorX * cellWidth + if (isStart) -radius else radius
        return PointF(x.coerceIn(radius, (width - radius).coerceAtLeast(radius)),
            ((row + 1) * cellHeight + radius).coerceAtMost(height - radius))
    }

    private fun touchedHandle(screen: Frame, x: Float, y: Float): SelectionEdit? {
        if (!selected) return null
        return listOf(SelectionEdit.MoveStart, SelectionEdit.MoveEnd).mapNotNull { edit ->
            handleCenter(screen, edit)?.let { point ->
                val dx = x - point.x
                val dy = y - point.y
                edit to (dx * dx + dy * dy)
            }
        }.filter { it.second <= radius * radius * 9 }.minByOrNull { it.second }?.first
    }

    private fun showToolbar() {
        if (!selected || toolbar != null) return
        toolbar = startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(0, android.R.id.copy, 0, android.R.string.copy).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                menu.add(0, android.R.id.paste, 1, android.R.string.paste).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                return true
            }
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                when (item.itemId) {
                    android.R.id.copy -> onCopySelection()
                    android.R.id.paste -> onPaste()
                    else -> return false
                }
                mode.finish()
                return true
            }
            override fun onDestroyActionMode(mode: ActionMode) {
                toolbar = null
                if (selected) {
                    selected = false
                    onSelect(0, 0, SelectionEdit.Clear)
                    invalidate()
                }
            }
            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                outRect.set(menuColumn * cellWidth, menuRow * cellHeight,
                    (menuColumn + 1) * cellWidth, (menuRow + 1) * cellHeight)
            }
        }, ActionMode.TYPE_FLOATING)
    }

    fun selectionCleared() {
        selected = false
        stopDrag()
        toolbar?.finish()
        invalidate()
    }
    var onPaste: () -> Unit = {}
    var onImage: ((InputContentInfo, Int) -> Boolean)? = null
        set(value) {
            val changed = (field == null) != (value == null)
            field = value
            if (changed && hasFocus()) {
                context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.restartInput(this)
            }
        }
    var isCtrlLatched: () -> Boolean = { false }

    /** `reveal_on_tap`: a plain terminal tap raises the keyboard, and keyboard-only bars with it. */
    var keyboardOnTap: (consumed: Boolean) -> Boolean = { !it }
    private var handleGesture = false
    private var dragging = false
    private var dragColumn = 0
    private var dragRow = 0
    private var edge = 0
    private val edgeScroll = object : Runnable {
        override fun run() {
            if (!dragging || edge == 0) return
            onScroll(edge)
            activeHandle?.let { onSelect(dragColumn, dragRow, it) }
            postDelayed(this, 70)
        }
    }

    private fun position(x: Float, y: Float) {
        val rows = frame?.rows.orEmpty()
        dragRow = (y / cellHeight).toInt().coerceIn(0, rows.lastIndex.coerceAtLeast(0))
        val row = rows.getOrNull(dragRow).orEmpty()
        dragColumn = (x / cellWidth).toInt().coerceIn(0, row.lastIndex.coerceAtLeast(0))
        if (dragColumn > 0 && row[dragColumn].columns == 0) dragColumn--
    }
    var onFontSizeChange: (Float) -> Unit = {}

    var frame: Frame? = null
        set(value) {
            if (field !== value) {
                val resetBlink = field?.cursor != value?.cursor ||
                    field?.cursorBlinking != value?.cursorBlinking ||
                    field?.cursorStyle != value?.cursorStyle
                field = value
                if (resetBlink) resetCursorBlink()
                invalidate()
            }
        }

    var fontSizeSp = 13f
        set(value) {
            if (field == value) return
            field = value
            renderer = TerminalRenderer(context, value)
            invalidate()
        }

    private var renderer = TerminalRenderer(context, fontSizeSp)
    private val cellWidth get() = renderer.cellWidth
    private val cellHeight get() = renderer.cellHeight
    private var cursorVisible = true
    private val cursorBlink = object : Runnable {
        override fun run() {
            if (shouldBlink()) {
                cursorVisible = !cursorVisible
                invalidate()
                postDelayed(this, CURSOR_BLINK_MS)
            }
        }
    }

    private var scrollOffset = 0f
    private var multiTouch = false
    private var scaleFontSize = fontSizeSp
    private val scaleGesture = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            scaleFontSize = fontSizeSp
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            scaleFontSize = (scaleFontSize * detector.scaleFactor).coerceIn(7f, 26f)
            onFontSizeChange(scaleFontSize)
            return true
        }
    })

    private val gesture = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean {
            scrollOffset = 0f
            return true
        }

        override fun onSingleTapUp(event: MotionEvent): Boolean {
            val meta = KeyEvent.normalizeMetaState(event.metaState)
            val ctrl = isCtrlLatched() || meta and KeyEvent.META_CTRL_ON != 0
            val hadSelection = selected
            if (hadSelection) {
                onSelect(0, 0, SelectionEdit.Clear)
                selectionCleared()
                if (!ctrl) return true
            }
            val tool = event.getToolType(0)
            val touch = tool == MotionEvent.TOOL_TYPE_FINGER || tool == MotionEvent.TOOL_TYPE_STYLUS
            val link = if ((ctrl || touch) && event.x >= 0 && event.y >= 0) {
                frame?.linkAt((event.x / cellWidth).toInt(), (event.y / cellHeight).toInt())
            } else null
            val modifiers = KeyModifiers(meta and KeyEvent.META_SHIFT_ON != 0, ctrl, meta and KeyEvent.META_ALT_ON != 0)
            if (link != null) onOpenLink(link)
            else if (!hadSelection) {
                val consumed = onTap(event.x, event.y, modifiers)
                if (keyboardOnTap(consumed)) {
                    performClick()
                } else if (!consumed) {
                    // reveal_on_tap = false keeps the soft keyboard down, not the hardware one.
                    requestFocus()
                }
            }
            return true
        }

        override fun onLongPress(event: MotionEvent) {
            position(event.x, event.y)
            val displayed = frame
            val link = displayed?.printedLinkAt(dragColumn, dragRow)
            selected = (displayed != null && link != null && onSelectRange(displayed, link.range)) ||
                onSelect(dragColumn, dragRow, SelectionEdit.Begin)
            if (selected) {
                dragging = true
                touchX = event.x
                touchY = event.y
                offsetX = 0f
                offsetY = 0f
                activeHandle = null
                handleGesture = false
                menuColumn = dragColumn
                menuRow = dragRow
                requestFocus()
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            }
        }

        override fun onScroll(first: MotionEvent?, last: MotionEvent, dx: Float, dy: Float): Boolean {
            scrollOffset += dy
            val lines = (scrollOffset / cellHeight).toInt()
            if (lines != 0) {
                scrollOffset -= lines * cellHeight
                // Keep the whole swipe in the pane where the finger landed.
                val start = first ?: last
                onTouchScroll(lines, start.x, start.y)
            }
            return true
        }
    })

    init {
        isFocusableInTouchMode = true
        isClickable = true
        contentDescription = "Terminal output. Tap links to open them. Tap to interact or swipe to scroll. Long press to select text. Drag either handle to adjust."
    }

    private val composition = TerminalComposition()

    /**
     * True while the session has no shell to type at. The keyboard may still hold a half-typed
     * word; it is dropped here, so it cannot be committed to whatever shell comes next.
     */
    var inputSuspended: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) composition.reset()
        }
    private var keyboardRequested = false
    private val showRequestedKeyboard = Runnable {
        if (keyboardRequested && isAttachedToWindow && hasWindowFocus()) {
            keyboardRequested = false
            showKeyboard()
        }
    }

    fun requestKeyboardOnWindowFocus() {
        keyboardRequested = true
        if (hasWindowFocus()) post(showRequestedKeyboard)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (keyboardRequested && hasWindowFocus()) post(showRequestedKeyboard)
        resetCursorBlink()
    }

    override fun onDetachedFromWindow() {
        selectionCleared()
        removeCallbacks(cursorBlink)
        removeCallbacks(showRequestedKeyboard)
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus && keyboardRequested) post(showRequestedKeyboard)
        resetCursorBlink()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        resetCursorBlink()
    }

    private fun shouldBlink() =
        isAttachedToWindow && windowVisibility == VISIBLE && hasWindowFocus() &&
            frame?.cursor != null && frame?.cursorBlinking == true

    private fun resetCursorBlink() {
        removeCallbacks(cursorBlink)
        if (!cursorVisible) {
            cursorVisible = true
            invalidate()
        }
        if (shouldBlink()) postDelayed(cursorBlink, CURSOR_BLINK_MS)
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        reportGrid()
    }

    fun reportGrid() {
        if (width > 0 && height > 0) onGrid(Grid((width / cellWidth).coerceIn(2, 300),
            (height / cellHeight).coerceIn(2, 150), cellWidth.coerceAtMost(200), cellHeight.coerceAtMost(200)))
    }

    override fun onDraw(canvas: Canvas) {
        val saved = canvas.save()
        try {
            canvas.clipRect(0, 0, width, height)
            val screen = frame
            if (screen == null) canvas.drawColor(0xff101214.toInt()) else renderer.draw(canvas, screen, cursorVisible)
            if (selected && screen != null) {
                for (edit in listOf(SelectionEdit.MoveStart, SelectionEdit.MoveEnd)) {
                    val cell = selectionHandleCell(screen, edit) ?: continue
                    val center = handleCenter(screen, edit) ?: continue
                    val span = screen.rows.getOrNull(cell.second)?.getOrNull(cell.first)?.columns ?: 1
                    val anchorX = (cell.first + if (edit == SelectionEdit.MoveEnd) span.coerceAtLeast(1) else 0) * cellWidth
                    handlePaint.strokeWidth = radius / 3
                    canvas.drawLine(anchorX.toFloat(), (cell.second + 1) * cellHeight.toFloat(), center.x, center.y, handlePaint)
                    canvas.drawCircle(center.x, center.y, radius, handlePaint)
                }
            }
        } finally {
            canvas.restoreToCount(saved)
        }
    }

    private fun stopDrag() {
        dragging = false
        activeHandle = null
        edge = 0
        removeCallbacks(edgeScroll)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val screen = frame
        if (event.actionMasked == MotionEvent.ACTION_DOWN && screen != null) {
            val handle = touchedHandle(screen, event.x, event.y)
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
                    position(event.x + offsetX, event.y + offsetY)
                    val edit = activeHandle ?: if (dragRow < menuRow || (dragRow == menuRow && dragColumn < menuColumn))
                        SelectionEdit.MoveStart else SelectionEdit.MoveEnd
                    activeHandle = edit
                    onSelect(dragColumn, dragRow, edit)
                    menuColumn = dragColumn
                    menuRow = dragRow
                    val direction = when {
                        event.y < cellHeight -> -1
                        event.y >= height - cellHeight -> 1
                        else -> 0
                    }
                    if (direction != edge) {
                        edge = direction
                        removeCallbacks(edgeScroll)
                        if (edge != 0) postDelayed(edgeScroll, 70)
                    }
                    toolbar?.hide(250)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    stopDrag()
                    // Complete any long-press gesture before accepting the next handle drag.
                    if (!handleGesture) gesture.onTouchEvent(event)
                    showToolbar()
                    toolbar?.invalidateContentRect()
                    return true
                }
            }
        }
        if (event.pointerCount > 1) stopDrag()
        if (event.actionMasked == MotionEvent.ACTION_DOWN) multiTouch = false
        if (event.pointerCount > 1 && !multiTouch) {
            multiTouch = true
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            gesture.onTouchEvent(cancel)
            cancel.recycle()
        }
        scaleGesture.onTouchEvent(event)
        return multiTouch || gesture.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        showKeyboard()
        return true
    }

    private fun showKeyboard() {
        if (requestFocus()) {
            SoftwareKeyboardControllerCompat(this).show()
        }
    }

    fun hideKeyboard() {
        keyboardRequested = false
        SoftwareKeyboardControllerCompat(this).hide()
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(info: EditorInfo): BaseInputConnection {
        info.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        info.contentMimeTypes = if (onImage != null) arrayOf("image/*") else emptyArray()
        info.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, true) {
            override fun commitContent(inputContentInfo: InputContentInfo, flags: Int, opts: android.os.Bundle?) =
                onImage?.invoke(inputContentInfo, flags) == true

            override fun performContextMenuAction(id: Int): Boolean {
                if (id != android.R.id.paste) return super.performContextMenuAction(id)
                onPaste()
                return true
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (isCtrlLatched() && text?.length == 1) return commitText(text, newCursorPosition)
                sendImeEdit(composition.composing(text?.toString().orEmpty()))
                return true
            }

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                sendImeEdit(composition.committed(text?.toString().orEmpty()))
                return true
            }

            override fun finishComposingText(): Boolean {
                // The composing text already reached the terminal as it was typed.
                composition.reset()
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                sendImeEdit(composition.deleted(beforeLength, afterLength))
                return true
            }

            /** Keyboards that measure deletions in code points skip [deleteSurroundingText]. */
            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
                deleteSurroundingText(beforeLength, afterLength)

            override fun performEditorAction(actionCode: Int): Boolean {
                resetCursorBlink()
                onKey(TerminalKey.Enter, KeyModifiers())
                return true
            }
        }
    }

    private fun sendImeEdit(edit: CompositionEdit) {
        if (edit.backspaces > 0 || edit.deletes > 0) resetCursorBlink()
        repeat(edit.backspaces) { onKey(TerminalKey.Backspace, KeyModifiers()) }
        repeat(edit.deletes) { onKey(TerminalKey.Delete, KeyModifiers()) }
        if (edit.text.isNotEmpty()) {
            resetCursorBlink()
            onInput(edit.text.replace("\n", "\r"))
        }
    }

    private companion object {
        const val CURSOR_BLINK_MS = 600L
    }

    override fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        resetCursorBlink()
        if ((event.isCtrlPressed && event.isShiftPressed && code == KeyEvent.KEYCODE_V) || code == KeyEvent.KEYCODE_PASTE) {
            onPaste()
            return true
        }
        val key = when (code) {
            KeyEvent.KEYCODE_ESCAPE -> TerminalKey.Escape
            KeyEvent.KEYCODE_TAB -> TerminalKey.Tab
            KeyEvent.KEYCODE_ENTER -> TerminalKey.Enter
            KeyEvent.KEYCODE_DEL -> TerminalKey.Backspace
            KeyEvent.KEYCODE_FORWARD_DEL -> TerminalKey.Delete
            KeyEvent.KEYCODE_DPAD_UP -> TerminalKey.Up
            KeyEvent.KEYCODE_DPAD_DOWN -> TerminalKey.Down
            KeyEvent.KEYCODE_DPAD_LEFT -> TerminalKey.Left
            KeyEvent.KEYCODE_DPAD_RIGHT -> TerminalKey.Right
            KeyEvent.KEYCODE_MOVE_HOME -> TerminalKey.Home
            KeyEvent.KEYCODE_MOVE_END -> TerminalKey.End
            KeyEvent.KEYCODE_PAGE_UP -> TerminalKey.PageUp
            KeyEvent.KEYCODE_PAGE_DOWN -> TerminalKey.PageDown
            else -> null
        }
        if (key != null) {
            val modifiers = KeyModifiers(event.isShiftPressed, event.isCtrlPressed, event.isAltPressed)
            onKey(key, modifiers)
            return true
        }
        if (event.isCtrlPressed && code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
            onInput((code - KeyEvent.KEYCODE_A + 1).toChar().toString())
            return true
        }
        val point = event.unicodeChar
        if (point > 0 && Character.isValidCodePoint(point)) {
            onInput((if (event.isAltPressed) "\u001b" else "") + String(Character.toChars(point)))
            return true
        }
        return super.onKeyDown(code, event)
    }
}
