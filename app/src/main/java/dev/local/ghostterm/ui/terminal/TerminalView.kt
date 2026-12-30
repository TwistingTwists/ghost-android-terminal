package dev.local.ghostterm.ui.terminal

import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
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
import dev.local.ghostterm.ui.terminal.selection.SelectionAttempt
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.ui.input.ImeOutput
import dev.local.ghostterm.ui.input.TerminalIme
import dev.local.ghostterm.ui.terminal.scroll.TouchScroll

/** A remote TUI can receive a mouse click and still need the on-screen keyboard. */
internal fun tapShowsKeyboard(revealOnTap: Boolean, consumed: Boolean, remote: Boolean = false): Boolean =
    revealOnTap && (!consumed || remote)

internal class TerminalView(context: Context) : View(context) {
    var port: TerminalPort = TerminalPort()
        private set
    var frame: Frame? = null
        private set
    private var painted: Frame? = null
    private var paintedRenderer: TerminalRenderer? = null
    private var paintedCursor = false
    private var frozen: FrozenScreen? = null
    // Unlike Reader, a held screen keeps the live input connection and keyboard.
    private var held: FrozenScreen? = null
    private var inputGeneration = 0
    private var fontSizeSp = 13f
    private var inputSuspended = false
    private var renderer = TerminalRenderer(context, fontSizeSp)
    val selection = TerminalSelectionController(
        view = this,
        cellSize = { frozen?.cellSize() ?: renderer.cellSize() },
        reader = { frozen },
        currentFrame = { frozen?.frame ?: frame },
        currentPort = { port },
    )
    private val ime = TerminalIme()
    private val cursor = CursorBlink(this) { !inputSuspended && frame?.cursor != null && frame?.cursorBlinking == true }
    private val gestures = TerminalGestures(
        this, selection, TouchScroll(this, ::presentFrame), { renderer }, { frozen }, { held }, { fontSizeSp }, { !inputSuspended },
    )
    var onKeyboardDismissed: (() -> Unit)? = null
    val inputFocus = TerminalInputFocus(this)

    fun captureLastDrawn(): FrozenScreen? {
        val screen = painted ?: return null
        return FrozenScreen(screen, paintedRenderer ?: return null, paintedCursor)
    }

    fun read(screen: FrozenScreen, copy: (String) -> Unit) {
        if (frozen === screen) return
        gestures.scroll.stop()
        selection.clear()
        inputGeneration++
        held = null
        frozen = screen
        frame = screen.frame
        inputSuspended = true
        ime.resetInput()
        hideKeyboard()
        cursor.reset()
        port = TerminalPort(selection = TerminalPort.Selection(
            onNotice = port.selection.onNotice,
            begin = { displayed, column, row, link ->
                val opened = displayed === screen.frame && (link?.let(screen::select)
                    ?: screen.select(column, row, SelectionEdit.Begin))
                if (!opened) null else {
                    invalidate()
                    SelectionAttempt(
                        edit = { x, y, edit -> screen.select(x, y, edit).also { invalidate() } },
                        text = { if (screen.frame.selectionStart != null) screen.copy() else null },
                        clear = { screen.select(0, 0, SelectionEdit.Clear) },
                        isActive = { screen.frame.hasSelection },
                        adjustBounds = { left, right -> screen.adjustBounds(left, right).also { invalidate() } },
                        copy = copy,
                    )
                }
            },
        ))
        screen.pan(0f, 0f, width, height)
        invalidate()
    }

    fun clearReaderSelection(): Boolean {
        if (frozen == null) return false
        if (!selection.selected) return false
        selection.clear()
        return true
    }

    /** Atomically bind immutable display state and callbacks from Compose. */
    fun bind(display: TerminalDisplay? = null, port: TerminalPort? = null) {
        if (frozen != null) {
            selection.clear()
            frozen = null
            inputGeneration++
            ime.resetInput()
            invalidate()
        }
        val imageSupportChanged = if (port != null) {
            val changed = (this.port.input.onImage == null) != (port.input.onImage == null)
            if (this.port.viewport.history !== port.viewport.history) gestures.scroll.stop()
            this.port = port
            changed
        } else false
        if (display != null) {
            if (fontSizeSp != display.fontSizeSp) {
                gestures.scroll.stop()
                held = null
                renderer.release()
                fontSizeSp = display.fontSizeSp
                renderer = TerminalRenderer(context, display.fontSizeSp)
                invalidate()
            }
            if (inputSuspended != display.inputSuspended) {
                inputSuspended = display.inputSuspended
                if (inputSuspended) {
                    gestures.scroll.stop()
                    ime.resetInput()
                    selection.stopDrag()
                }
                cursor.reset()
            }
            if (!display.readingSnapshot || display.frame == null) held = null
            else if (held?.frame !== display.frame) {
                gestures.stop()
                selection.clear()
                held = FrozenScreen(display.frame, renderer, false)
                invalidate()
            }
            if (gestures.scroll.accept(this.port.viewport.history, display.frame)) presentFrame(display.frame)
        }
        if (imageSupportChanged && hasFocus()) {
            context.getSystemService(InputMethodManager::class.java)?.restartInput(this)
        }
    }

    private fun presentFrame(next: Frame?) {
        selection.reconcile()
        if (frame === next) return
        val resetBlink = frame?.cursor != next?.cursor || frame?.cursorBlinking != next?.cursorBlinking ||
            frame?.cursorStyle != next?.cursorStyle
        frame = next
        if (resetBlink) cursor.reset()
        invalidate()
    }

    init {
        isFocusableInTouchMode = true
        isClickable = true
        contentDescription = "Terminal output. Tap links to open them. Tap to interact or swipe to scroll. Long press to select text. Drag either handle to adjust."
    }


    fun requestKeyboardOnWindowFocus() = inputFocus.requestKeyboardOnWindowFocus()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        gestures.scroll.attach()
        inputFocus.onAttachedToWindow()
        cursor.reset()
    }

    override fun onDetachedFromWindow() {
        gestures.scroll.close()
        renderer.release()
        selection.clear()
        ime.resetLine()
        removeCallbacks(cursor)
        inputFocus.onDetachedFromWindow()
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) gestures.stop()
        inputFocus.onWindowFocusChanged(hasWindowFocus)
        cursor.reset()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) {
            gestures.stop()
            selection.clear()
        }
        cursor.reset()
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        gestures.scroll.stop()
        held?.pan(0f, 0f, width, height)
        frozen?.pan(0f, 0f, width, height) ?: reportGrid()
    }

    fun stopScroll() = gestures.scroll.stop()

    fun measureGrid(): Grid? = if (width > 0 && height > 0) renderer.gridFor(width, height) else null

    fun reportGrid() {
        measureGrid()?.let(port.viewport.onGrid)
    }

    override fun onDraw(canvas: Canvas) {
        val saved = canvas.save()
        try {
            canvas.clipRect(0, 0, width, height)
            frozen?.let {
                it.draw(canvas)
                selection.drawHandles(canvas, it.frame)
                return
            }
            val screen = frame
            painted = null
            if (screen != null) {
                val motion = gestures.scroll
                held?.draw(canvas) ?: renderer.draw(canvas, screen, cursor.visible, motion.translationY, motion.edge, motion.preview)
                selection.drawHandles(canvas, screen)
                painted = screen
                paintedRenderer = renderer
                paintedCursor = cursor.visible
            }
        } finally {
            canvas.restoreToCount(saved)
        }
    }

    override fun onTouchEvent(event: MotionEvent) = gestures.touch(event)

    override fun performClick(): Boolean {
        if (frozen != null) return false
        super.performClick()
        inputFocus.showKeyboard()
        return true
    }

    fun hideKeyboard() = inputFocus.hideKeyboard(!inputSuspended)

    override fun onCheckIsTextEditor() = frozen == null

    override fun onCreateInputConnection(info: EditorInfo): BaseInputConnection {
        info.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        info.contentMimeTypes = if (port.input.onImage != null) arrayOf("image/*") else emptyArray()
        info.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_NONE
        ime.resetInput()
        val generation = inputGeneration
        return object : BaseInputConnection(this, true) {
            private fun active() = generation == inputGeneration && frozen == null
            override fun sendKeyEvent(event: KeyEvent) = active() && super.sendKeyEvent(event)
            override fun commitContent(inputContentInfo: InputContentInfo, flags: Int, opts: android.os.Bundle?) =
                active() && port.input.onImage?.invoke(inputContentInfo, flags) == true

            override fun performContextMenuAction(id: Int): Boolean {
                if (!active()) return false
                if (id != android.R.id.paste) return super.performContextMenuAction(id)
                ime.resetHold()
                port.input.onPaste()
                return true
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!active()) return false
                if (port.input.isCtrlLatched() && text?.length == 1) return commitText(text, newCursorPosition)
                sendIme(ime.composing(text?.toString().orEmpty()))
                return true
            }

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!active()) return false
                sendIme(ime.committed(text?.toString().orEmpty()))
                return true
            }

            override fun finishComposingText(): Boolean {
                if (!active()) return false
                // The composing text already reached the terminal as it was typed.
                ime.finishComposing()
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (!active()) return false
                sendIme(ime.delete(beforeLength, afterLength, SystemClock.uptimeMillis()))
                return true
            }

            /** Keyboards that measure deletions in code points skip [deleteSurroundingText]. */
            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
                deleteSurroundingText(beforeLength, afterLength)

            override fun getTextBeforeCursor(length: Int, flags: Int): CharSequence? =
                if (active()) ime.beforeCursor(length) else null

            override fun getTextAfterCursor(length: Int, flags: Int): CharSequence? =
                if (active()) "" else null

            override fun performEditorAction(actionCode: Int): Boolean {
                if (!active()) return false
                sendIme(ime.enter())
                return true
            }
        }
    }

    private fun sendIme(outputs: List<ImeOutput>) {
        gestures.scroll.stop()
        if (outputs.isEmpty()) return
        cursor.reset()
        for (output in outputs) {
            when (output) {
                is ImeOutput.Key -> port.input.onKey(output.key, output.modifiers)
                is ImeOutput.Text -> port.input.onInput(output.text)
            }
        }
    }

    override fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        gestures.scroll.stop()
        cursor.reset()
        if (frozen != null) return super.onKeyDown(code, event)
        return when (val action = translateKeyDown(code, event.isShiftPressed, event.isCtrlPressed, event.isAltPressed, event.unicodeChar)) {
            HardwareKeyAction.Paste -> { ime.resetHold(); port.input.onPaste(); true }
            is HardwareKeyAction.Special -> {
                when (action.key) {
                    TerminalKey.Backspace -> ime.hardwareBackspace(word = action.modifiers.alt)
                    TerminalKey.Enter -> ime.hardwareEnter()
                    else -> ime.resetHold()
                }
                port.input.onKey(action.key, action.modifiers)
                true
            }
            is HardwareKeyAction.Text -> { ime.hardwareText(action.text); port.input.onInput(action.text); true }
            null -> super.onKeyDown(code, event)
        }
    }
}

/**
 * Keyboard and hardware-focus requests for one terminal view.
 *
 * Requests made while the view is detached or its window is unfocused stay pending until it can
 * satisfy them. Restoring hardware focus never asks for the soft keyboard.
 */
internal class TerminalInputFocus(private val view: View) {
    var onKeyboardDismissed: (() -> Unit)? = null
    private var keyboardRequested = false
    private var focusRestorePending = false

    private val showRequestedKeyboard = Runnable {
        if (keyboardRequested && view.isAttachedToWindow && view.hasWindowFocus()) {
            keyboardRequested = false
            showKeyboard()
        }
    }
    private val restoreFocus = Runnable {
        if (focusRestorePending && view.isAttachedToWindow && view.hasWindowFocus() && view.requestFocus()) {
            focusRestorePending = false
        }
    }

    fun showKeyboard() {
        if (view.requestFocus()) SoftwareKeyboardControllerCompat(view).show()
    }

    fun requestKeyboardOnWindowFocus() {
        keyboardRequested = true
        if (view.hasWindowFocus()) view.post(showRequestedKeyboard)
    }

    fun hideKeyboard(notifyDismissed: Boolean) {
        keyboardRequested = false
        if (notifyDismissed) onKeyboardDismissed?.invoke()
        SoftwareKeyboardControllerCompat(view).hide()
    }

    fun requestHardwareFocus() {
        focusRestorePending = true
        if (!view.isAttachedToWindow || !view.hasWindowFocus()) return
        if (!view.requestFocus()) view.post(restoreFocus)
    }

    fun cancelHardwareFocus() {
        focusRestorePending = false
        view.removeCallbacks(restoreFocus)
    }

    fun onAttachedToWindow() {
        if (keyboardRequested && view.hasWindowFocus()) view.post(showRequestedKeyboard)
        if (focusRestorePending && view.hasWindowFocus()) view.post(restoreFocus)
    }

    fun onDetachedFromWindow() {
        view.removeCallbacks(showRequestedKeyboard)
        view.removeCallbacks(restoreFocus)
    }

    fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        if (hasWindowFocus && keyboardRequested) view.post(showRequestedKeyboard)
        if (hasWindowFocus && focusRestorePending) view.post(restoreFocus)
    }
}


/** Only the visible, focused terminal needs a blink timer. */
private class CursorBlink(private val view: View, private val enabled: () -> Boolean) : Runnable {
    var visible = true
        private set

    private fun schedule(): Boolean {
        if (!enabled() || !view.isAttachedToWindow || view.windowVisibility != View.VISIBLE || !view.hasWindowFocus()) return false
        return view.postDelayed(this, 600L)
    }

    fun reset() {
        view.removeCallbacks(this)
        if (!visible) {
            visible = true
            view.invalidate()
        }
        schedule()
    }

    override fun run() {
        if (!schedule()) return
        visible = !visible
        view.invalidate()
    }
}

/** Route each touch sequence to selection, pinch, Reader pan, local history or terminal input. */
private class TerminalGestures(
    private val view: TerminalView,
    private val selection: TerminalSelectionController,
    val scroll: TouchScroll,
    private val renderer: () -> TerminalRenderer,
    private val frozen: () -> FrozenScreen?,
    private val held: () -> FrozenScreen?,
    private val fontSize: () -> Float,
    private val interactive: () -> Boolean,
) {
    private var multiTouch = false
    private var scaleFontSize = 0f
    private val port get() = view.port

    fun stop() {
        scroll.stop()
        selection.stopDrag()
    }

    private val scaleGesture = ScaleGestureDetector(view.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            scaleFontSize = fontSize()
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            scaleFontSize = (scaleFontSize * detector.scaleFactor).coerceIn(7f, 26f)
            port.viewport.onFontSizeChange(scaleFontSize)
            return true
        }
    })

    private val gesture = GestureDetector(view.context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean {
            val history = port.viewport.history
            val local = interactive() && !selection.selected && history != null && view.frame?.scrollBounds != null
            scroll.down(local, history, renderer().rowHeight)
            return true
        }

        override fun onSingleTapUp(event: MotionEvent): Boolean {
            if (frozen() != null) {
                view.clearReaderSelection()
                return true
            }
            if (scroll.consumesTap) return true
            if (held() != null) {
                if (port.viewport.keyboardOnTap(false)) view.performClick() else view.requestFocus()
                return true
            }
            val meta = KeyEvent.normalizeMetaState(event.metaState)
            val ctrl = port.input.isCtrlLatched() || meta and KeyEvent.META_CTRL_ON != 0
            val hadSelection = selection.selected
            if (hadSelection) {
                selection.clear()
                if (!ctrl) return true
            }
            val tool = event.getToolType(0)
            val touch = tool == MotionEvent.TOOL_TYPE_FINGER || tool == MotionEvent.TOOL_TYPE_STYLUS
            val link = if ((ctrl || touch) && event.x >= 0 && event.y >= 0) {
                val (cellWidth, cellHeight) = renderer().cellSize()
                view.frame?.linkAt((event.x / cellWidth).toInt(), (event.y / cellHeight).toInt())
            } else null
            val modifiers = KeyModifiers(meta and KeyEvent.META_SHIFT_ON != 0, ctrl, meta and KeyEvent.META_ALT_ON != 0)
            if (link != null) port.viewport.onOpenLink(link)
            else if (!hadSelection) {
                val consumed = port.viewport.onTap(event.x, event.y, modifiers)
                if (port.viewport.keyboardOnTap(consumed)) {
                    view.performClick()
                } else if (!consumed) {
                    // reveal_on_tap = false keeps the soft keyboard down, not the hardware one.
                    view.requestFocus()
                }
            }
            return true
        }

        override fun onLongPress(event: MotionEvent) {
            scroll.stop()
            if (held() == null) selection.onLongPress(event)
        }

        override fun onFling(first: MotionEvent?, last: MotionEvent, vx: Float, vy: Float) = scroll.fling(vy)

        override fun onScroll(first: MotionEvent?, last: MotionEvent, dx: Float, dy: Float): Boolean {
            (frozen() ?: held())?.let {
                it.pan(dx, dy, view.width, view.height)
                view.invalidate()
                return true
            }
            val viewport = port.viewport
            viewport.onHistoryDrag()
            scroll.drag(dy, renderer().rowHeight, viewport.history, first ?: last, viewport.onTouchScroll)
            return true
        }
    })

    fun touch(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_CANCEL || event.pointerCount > 1) scroll.stop()
        if (selection.selected && selection.onTouchEvent(event) { gesture.onTouchEvent(it) }) return true
        if (event.actionMasked == MotionEvent.ACTION_DOWN) multiTouch = false
        if (event.pointerCount > 1 && !multiTouch) {
            multiTouch = true
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            gesture.onTouchEvent(cancel)
            cancel.recycle()
        }
        if (frozen() == null) scaleGesture.onTouchEvent(event)
        val handled = multiTouch || gesture.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) scroll.up()
        return handled
    }
}
