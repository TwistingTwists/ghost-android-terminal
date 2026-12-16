package dev.local.ghostterm.ui.terminal

import android.content.Context
import android.graphics.Canvas
import android.text.InputType
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputContentInfo
import android.view.inputmethod.InputMethodManager
import androidx.core.view.SoftwareKeyboardControllerCompat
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

internal class TerminalView(context: Context) : View(context) {
    var port: TerminalPort = TerminalPort()
        private set
    var frame: Frame? = null
        private set
    private var fontSizeSp = 13f
    private var inputSuspended = false
    private var renderer = TerminalRenderer(context, fontSizeSp)
    private val selection = TerminalSelectionController(
        view = this,
        cellSize = { renderer.cellSize() },
        currentFrame = { frame },
        currentPort = { port },
    )
    private val composition = TerminalComposition()
    private var cursorVisible = true
    private var scrollOffset = 0f
    private var multiTouch = false
    private var scaleFontSize = fontSizeSp
    private var keyboardRequested = false

    /** Atomically bind immutable display state and callbacks from Compose. */
    fun bind(display: TerminalDisplay? = null, port: TerminalPort? = null) {
        val imageSupportChanged = if (port != null) {
            val changed = (this.port.input.onImage == null) != (port.input.onImage == null)
            this.port = port
            changed
        } else false
        if (display != null) {
            if (fontSizeSp != display.fontSizeSp) {
                fontSizeSp = display.fontSizeSp
                renderer = TerminalRenderer(context, display.fontSizeSp)
                invalidate()
            }
            if (inputSuspended != display.inputSuspended) {
                inputSuspended = display.inputSuspended
                if (inputSuspended) {
                    composition.reset()
                    selection.stopDrag()
                }
                resetCursorBlink()
            }
            if (!display.freezeFrame && frame !== display.frame) {
                val resetBlink = frame?.cursor != display.frame?.cursor ||
                    frame?.cursorBlinking != display.frame?.cursorBlinking ||
                    frame?.cursorStyle != display.frame?.cursorStyle
                frame = display.frame
                if (resetBlink) resetCursorBlink()
                invalidate()
            }
        }
        if (imageSupportChanged && hasFocus()) {
            context.getSystemService(InputMethodManager::class.java)?.restartInput(this)
        }
    }

    private val cursorBlink = object : Runnable {
        override fun run() {
            if (shouldBlink()) {
                cursorVisible = !cursorVisible
                invalidate()
                postDelayed(this, CURSOR_BLINK_MS)
            }
        }
    }

    private val showRequestedKeyboard = Runnable {
        if (keyboardRequested && isAttachedToWindow && hasWindowFocus()) {
            keyboardRequested = false
            showKeyboard()
        }
    }

    private val scaleGesture = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            scaleFontSize = fontSizeSp
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            scaleFontSize = (scaleFontSize * detector.scaleFactor).coerceIn(7f, 26f)
            port.viewport.onFontSizeChange(scaleFontSize)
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
            val ctrl = port.input.isCtrlLatched() || meta and KeyEvent.META_CTRL_ON != 0
            val hadSelection = selection.selected
            if (hadSelection) {
                port.selection.onSelect(0, 0, SelectionEdit.Clear)
                selection.clear()
                if (!ctrl) return true
            }
            val tool = event.getToolType(0)
            val touch = tool == MotionEvent.TOOL_TYPE_FINGER || tool == MotionEvent.TOOL_TYPE_STYLUS
            val link = if ((ctrl || touch) && event.x >= 0 && event.y >= 0) {
                val (cellWidth, cellHeight) = renderer.cellSize()
                frame?.linkAt((event.x / cellWidth).toInt(), (event.y / cellHeight).toInt())
            } else null
            val modifiers = KeyModifiers(meta and KeyEvent.META_SHIFT_ON != 0, ctrl, meta and KeyEvent.META_ALT_ON != 0)
            if (link != null) port.viewport.onOpenLink(link)
            else if (!hadSelection) {
                val consumed = port.viewport.onTap(event.x, event.y, modifiers)
                if (port.viewport.keyboardOnTap(consumed)) {
                    performClick()
                } else if (!consumed) {
                    // reveal_on_tap = false keeps the soft keyboard down, not the hardware one.
                    requestFocus()
                }
            }
            return true
        }

        override fun onLongPress(event: MotionEvent) = selection.onLongPress(event)

        override fun onScroll(first: MotionEvent?, last: MotionEvent, dx: Float, dy: Float): Boolean {
            val (_, cellHeight) = renderer.cellSize()
            scrollOffset += dy
            val lines = (scrollOffset / cellHeight).toInt()
            if (lines != 0) {
                scrollOffset -= lines * cellHeight
                // Keep the whole swipe in the pane where the finger landed.
                val start = first ?: last
                port.viewport.onTouchScroll(lines, start.x, start.y)
            }
            return true
        }
    })

    init {
        isFocusableInTouchMode = true
        isClickable = true
        contentDescription = "Terminal output. Tap links to open them. Tap to interact or swipe to scroll. Long press to select text. Drag either handle to adjust."
    }

    fun selectionCleared() = selection.clear()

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
        selection.clear()
        removeCallbacks(cursorBlink)
        removeCallbacks(showRequestedKeyboard)
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) selection.stopDrag()
        if (hasWindowFocus && keyboardRequested) post(showRequestedKeyboard)
        resetCursorBlink()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) selection.stopDrag()
        resetCursorBlink()
    }

    private fun shouldBlink() =
        !inputSuspended && isAttachedToWindow && windowVisibility == VISIBLE && hasWindowFocus() &&
            frame?.cursor != null && frame?.cursorBlinking == true

    private fun resetCursorBlink() {
        removeCallbacks(cursorBlink)
        if (!cursorVisible) {
            cursorVisible = true
            invalidate()
        }
        if (shouldBlink()) postDelayed(cursorBlink, CURSOR_BLINK_MS)
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) = reportGrid()

    fun measureGrid(): Grid? = if (width > 0 && height > 0) renderer.gridFor(width, height) else null

    fun reportGrid() {
        measureGrid()?.let(port.viewport.onGrid)
    }

    override fun onDraw(canvas: Canvas) {
        val saved = canvas.save()
        try {
            canvas.clipRect(0, 0, width, height)
            val screen = frame
            if (screen == null) canvas.drawColor(0xff101214.toInt())
            else {
                renderer.draw(canvas, screen, cursorVisible)
                selection.drawHandles(canvas, screen)
            }
        } finally {
            canvas.restoreToCount(saved)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (selection.onTouchEvent(event) { gesture.onTouchEvent(it) }) return true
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
        if (requestFocus()) SoftwareKeyboardControllerCompat(this).show()
    }

    fun hideKeyboard() {
        keyboardRequested = false
        SoftwareKeyboardControllerCompat(this).hide()
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(info: EditorInfo): BaseInputConnection {
        info.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        info.contentMimeTypes = if (port.input.onImage != null) arrayOf("image/*") else emptyArray()
        info.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, true) {
            override fun commitContent(inputContentInfo: InputContentInfo, flags: Int, opts: android.os.Bundle?) =
                port.input.onImage?.invoke(inputContentInfo, flags) == true

            override fun performContextMenuAction(id: Int): Boolean {
                if (id != android.R.id.paste) return super.performContextMenuAction(id)
                port.input.onPaste()
                return true
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (port.input.isCtrlLatched() && text?.length == 1) return commitText(text, newCursorPosition)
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
                port.input.onKey(TerminalKey.Enter, KeyModifiers())
                return true
            }
        }
    }

    private fun sendImeEdit(edit: CompositionEdit) {
        if (edit.backspaces > 0 || edit.deletes > 0) resetCursorBlink()
        repeat(edit.backspaces) { port.input.onKey(TerminalKey.Backspace, KeyModifiers()) }
        repeat(edit.deletes) { port.input.onKey(TerminalKey.Delete, KeyModifiers()) }
        if (edit.text.isNotEmpty()) {
            resetCursorBlink()
            port.input.onInput(edit.text.replace("\n", "\r"))
        }
    }

    override fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        resetCursorBlink()
        return when (val action = translateKeyDown(code, event.isShiftPressed, event.isCtrlPressed, event.isAltPressed, event.unicodeChar)) {
            HardwareKeyAction.Paste -> { port.input.onPaste(); true }
            is HardwareKeyAction.Special -> { port.input.onKey(action.key, action.modifiers); true }
            is HardwareKeyAction.Text -> { port.input.onInput(action.text); true }
            null -> super.onKeyDown(code, event)
        }
    }

    private companion object {
        const val CURSOR_BLINK_MS = 600L
    }
}
