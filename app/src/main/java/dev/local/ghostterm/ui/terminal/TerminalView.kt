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

private sealed interface DisplayMode {
    val frame: Frame?
    val reader: FrozenScreen? get() = null
    val held: FrozenScreen? get() = null
    val inputSuspended: Boolean

    data class Live(
        override val frame: Frame? = null,
        // Unlike Reader, a held screen keeps the live input connection and keyboard.
        override val held: FrozenScreen? = null,
        override val inputSuspended: Boolean = false,
    ) : DisplayMode

    data class Reader(val screen: FrozenScreen) : DisplayMode {
        override val frame: Frame get() = screen.frame
        override val reader: FrozenScreen get() = screen
        override val inputSuspended: Boolean get() = true
    }
}

private data class LastDrawn(
    val frame: Frame,
    val renderer: TerminalRenderer,
    val cursorVisible: Boolean,
)

internal class TerminalView(context: Context) : View(context) {
    var port: TerminalPort = TerminalPort()
        private set
    val frame: Frame?
        get() = mode.frame
    private var mode: DisplayMode = DisplayMode.Live()
    private var lastDrawn: LastDrawn? = null
    private var inputGeneration = 0
    private var fontSizeSp = 13f
    private var renderer = TerminalRenderer(context, fontSizeSp)
    val selection = TerminalSelectionController(
        view = this,
        cellSize = { mode.reader?.cellSize() ?: renderer.cellSize() },
        reader = { mode.reader },
        currentFrame = { mode.frame },
        currentPort = { port },
    )
    private val ime = TerminalIme()
    private val cursor = CursorBlink(this) { !mode.inputSuspended && mode.frame?.cursor != null && mode.frame?.cursorBlinking == true }
    private val gestures = TerminalGestures(
        this, selection, TouchScroll(this, ::presentFrame), { renderer }, { mode.reader }, { mode.held }, { fontSizeSp }, { !mode.inputSuspended },
    )
    val inputFocus = TerminalInputFocus(this)

    fun captureLastDrawn(): FrozenScreen? = lastDrawn?.let { FrozenScreen(it.frame, it.renderer, it.cursorVisible) }

    fun read(screen: FrozenScreen, copy: (String) -> Unit) {
        if (mode.reader === screen) return
        gestures.scroll.stop()
        selection.clear()
        inputGeneration++
        mode = DisplayMode.Reader(screen)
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
        if (mode !is DisplayMode.Reader) return false
        if (!selection.selected) return false
        selection.clear()
        return true
    }

    /** Atomically bind immutable display state and callbacks from Compose. */
    fun bind(display: TerminalDisplay? = null, port: TerminalPort? = null) {
        if (mode is DisplayMode.Reader) {
            selection.clear()
            mode = DisplayMode.Live()
            inputGeneration++
            ime.resetInput()
            cursor.reset()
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
                updateLive { it.copy(held = null) }
                lastDrawn = null
                renderer.release()
                fontSizeSp = display.fontSizeSp
                renderer = TerminalRenderer(context, display.fontSizeSp)
                invalidate()
            }
            if (mode.inputSuspended != display.inputSuspended) {
                if (display.inputSuspended) {
                    gestures.scroll.stop()
                    ime.resetInput()
                    selection.stopDrag()
                }
                updateLive { it.copy(inputSuspended = display.inputSuspended) }
                cursor.reset()
            }
            val nextHeld = when {
                !display.readingSnapshot || display.frame == null -> null
                mode.held?.frame === display.frame -> mode.held
                else -> {
                    gestures.stop()
                    selection.clear()
                    invalidate()
                    FrozenScreen(display.frame, renderer, false)
                }
            }
            updateLive { it.copy(held = nextHeld) }
            if (gestures.scroll.accept(this.port.viewport.history, display.frame)) presentFrame(display.frame)
        }
        if (imageSupportChanged && hasFocus()) {
            context.getSystemService(InputMethodManager::class.java)?.restartInput(this)
        }
    }

    private inline fun updateLive(transform: (DisplayMode.Live) -> DisplayMode.Live) {
        val current = mode as? DisplayMode.Live ?: return
        mode = transform(current)
    }

    private fun presentFrame(next: Frame?) {
        val live = mode as? DisplayMode.Live ?: return
        selection.reconcile()
        if (live.frame === next) return
        val resetBlink = live.frame?.cursor != next?.cursor || live.frame?.cursorBlinking != next?.cursorBlinking ||
            live.frame?.cursorStyle != next?.cursorStyle
        mode = live.copy(frame = next)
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
        lastDrawn = null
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
        mode.held?.pan(0f, 0f, width, height)
        mode.reader?.pan(0f, 0f, width, height) ?: reportGrid()
    }

    val historyInMotion get() = gestures.scroll.inMotion

    fun stopScroll() = gestures.scroll.stop()

    fun measureGrid(): Grid? = if (width > 0 && height > 0) renderer.gridFor(width, height) else null

    fun reportGrid() {
        measureGrid()?.let(port.viewport.onGrid)
    }

    override fun onDraw(canvas: Canvas) {
        val saved = canvas.save()
        try {
            canvas.clipRect(0, 0, width, height)
            when (val current = mode) {
                is DisplayMode.Reader -> {
                    current.screen.draw(canvas)
                    selection.drawHandles(canvas, current.screen.frame)
                }
                is DisplayMode.Live -> {
                    val screen = current.frame
                    lastDrawn = null
                    if (screen != null) {
                        val motion = gestures.scroll
                        current.held?.draw(canvas) ?: renderer.draw(
                            canvas, screen, cursor.visible, motion.translationY, motion.edge, motion.preview,
                        )
                        selection.drawHandles(canvas, screen)
                        lastDrawn = LastDrawn(screen, renderer, cursor.visible)
                    }
                }
            }
        } finally {
            canvas.restoreToCount(saved)
        }
    }

    override fun onTouchEvent(event: MotionEvent) = gestures.touch(event)

    override fun performClick(): Boolean {
        if (mode is DisplayMode.Reader) return false
        super.performClick()
        inputFocus.showKeyboard()
        return true
    }

    fun hideKeyboard() = inputFocus.hideKeyboard(!mode.inputSuspended)

    override fun onCheckIsTextEditor() = mode !is DisplayMode.Reader

    override fun onCreateInputConnection(info: EditorInfo): BaseInputConnection {
        info.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        info.contentMimeTypes = if (port.input.onImage != null) arrayOf("image/*") else emptyArray()
        info.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_NONE
        ime.resetInput()
        val generation = inputGeneration
        return TerminalInputConnection(
            view = this,
            ime = ime,
            active = { generation == inputGeneration && !mode.inputSuspended },
            port = { port },
            sendIme = ::sendIme,
        )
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
        if (mode.inputSuspended) return super.onKeyDown(code, event)
        gestures.scroll.stop()
        cursor.reset()
        return when (val action = translateKeyDown(code, event.isShiftPressed, event.isCtrlPressed, event.isAltPressed, event.unicodeChar)) {
            HardwareKeyAction.Paste -> { ime.resetHold(); port.input.onPaste(); true }
            is HardwareKeyAction.Special -> {
                when (action.key) {
                    TerminalKey.Backspace -> {
                        if (action.modifiers.ctrl || port.input.isCtrlLatched()) ime.resetHold()
                        else ime.hardwareBackspace(word = action.modifiers.alt)
                    }
                    TerminalKey.Enter -> ime.hardwareEnter()
                    else -> ime.resetHold()
                }
                port.input.onKey(action.key, action.modifiers)
                true
            }
            is HardwareKeyAction.Text -> {
                ime.hardwareText(action.text, ctrlLatched = port.input.isCtrlLatched())
                port.input.onInput(action.text)
                true
            }
            null -> super.onKeyDown(code, event)
        }
    }
}

private class TerminalInputConnection(
    view: View,
    private val ime: TerminalIme,
    private val active: () -> Boolean,
    private val port: () -> TerminalPort,
    private val sendIme: (List<ImeOutput>) -> Unit,
) : BaseInputConnection(view, true) {
    private var consumingSoftBackspace = false

    override fun sendKeyEvent(event: KeyEvent): Boolean {
        if (!active()) {
            consumingSoftBackspace = false
            return false
        }
        if (event.keyCode == KeyEvent.KEYCODE_DEL) {
            val plain = !event.isAltPressed && !event.isCtrlPressed && !event.isShiftPressed
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (plain && !port().input.isCtrlLatched()) {
                    consumingSoftBackspace = true
                    sendIme(ime.delete(1, 0, SystemClock.uptimeMillis()))
                    return true
                }
                consumingSoftBackspace = false
            } else if (event.action == KeyEvent.ACTION_UP && consumingSoftBackspace) {
                consumingSoftBackspace = false
                return true
            }
        }
        return super.sendKeyEvent(event)
    }

    override fun commitContent(inputContentInfo: InputContentInfo, flags: Int, opts: android.os.Bundle?) =
        active() && port().input.onImage?.invoke(inputContentInfo, flags) == true

    override fun performContextMenuAction(id: Int): Boolean {
        if (!active()) return false
        if (id != android.R.id.paste) return super.performContextMenuAction(id)
        ime.resetHold()
        port().input.onPaste()
        return true
    }

    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
        if (!active()) return false
        sendIme(ime.composing(text?.toString().orEmpty(), ctrlLatched = port().input.isCtrlLatched()))
        return true
    }

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
        if (!active()) return false
        sendIme(ime.committed(text?.toString().orEmpty(), ctrlLatched = port().input.isCtrlLatched()))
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
        sendIme(ime.deleteChars(beforeLength, afterLength, SystemClock.uptimeMillis(), ctrlLatched = port().input.isCtrlLatched()))
        return true
    }

    /** Keyboards that measure deletions in code points skip [deleteSurroundingText]. */
    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
        if (!active()) return false
        sendIme(ime.delete(beforeLength, afterLength, SystemClock.uptimeMillis(), ctrlLatched = port().input.isCtrlLatched()))
        return true
    }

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

internal interface FocusHost {
    val isAttachedToWindow: Boolean
    val hasWindowFocus: Boolean
    fun requestFocus(): Boolean
    fun post(action: Runnable)
    fun removeCallbacks(action: Runnable)
    fun showSoftKeyboard()
    fun hideSoftKeyboard()
}

private class ViewFocusHost(private val view: View) : FocusHost {
    override val isAttachedToWindow: Boolean get() = view.isAttachedToWindow
    override val hasWindowFocus: Boolean get() = view.hasWindowFocus()
    override fun requestFocus(): Boolean = view.requestFocus()
    override fun post(action: Runnable) { view.post(action) }
    override fun removeCallbacks(action: Runnable) { view.removeCallbacks(action) }
    override fun showSoftKeyboard() { SoftwareKeyboardControllerCompat(view).show() }
    override fun hideSoftKeyboard() { SoftwareKeyboardControllerCompat(view).hide() }
}

/**
 * Keyboard and hardware-focus requests for one terminal view.
 *
 * Requests made while the view is detached or its window is unfocused stay pending until it can
 * satisfy them. Restoring hardware focus never asks for the soft keyboard.
 */
internal class TerminalInputFocus internal constructor(private val host: FocusHost) {
    private enum class PendingFocus { None, HardwareOnly, SoftKeyboard }

    constructor(view: View) : this(ViewFocusHost(view))

    var onKeyboardDismissed: (() -> Unit)? = null
    private var pending = PendingFocus.None

    private val applyPending = Runnable {
        if (!host.isAttachedToWindow || !host.hasWindowFocus) return@Runnable
        when (pending) {
            PendingFocus.None -> Unit
            PendingFocus.HardwareOnly -> if (host.requestFocus()) pending = PendingFocus.None
            PendingFocus.SoftKeyboard -> {
                pending = PendingFocus.None
                showKeyboard()
            }
        }
    }

    fun showKeyboard() {
        if (host.requestFocus()) host.showSoftKeyboard()
    }

    fun requestKeyboardOnWindowFocus() {
        pending = PendingFocus.SoftKeyboard
        scheduleIfReady()
    }

    fun hideKeyboard(notifyDismissed: Boolean) {
        pending = PendingFocus.None
        host.removeCallbacks(applyPending)
        if (notifyDismissed) onKeyboardDismissed?.invoke()
        host.hideSoftKeyboard()
    }

    fun requestHardwareFocus() {
        if (pending == PendingFocus.SoftKeyboard) {
            if (host.isAttachedToWindow && host.hasWindowFocus) host.requestFocus()
            return
        }
        if (host.isAttachedToWindow && host.hasWindowFocus && host.requestFocus()) {
            pending = PendingFocus.None
            host.removeCallbacks(applyPending)
            return
        }
        pending = PendingFocus.HardwareOnly
        scheduleIfReady()
    }

    fun cancelHardwareFocus() {
        if (pending == PendingFocus.HardwareOnly) {
            pending = PendingFocus.None
            host.removeCallbacks(applyPending)
        }
    }

    fun onAttachedToWindow() = scheduleIfReady()

    fun onDetachedFromWindow() {
        pending = PendingFocus.None
        host.removeCallbacks(applyPending)
    }

    fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        if (hasWindowFocus) scheduleIfReady()
    }

    private fun scheduleIfReady() {
        if (pending != PendingFocus.None && host.isAttachedToWindow && host.hasWindowFocus) {
            host.removeCallbacks(applyPending)
            host.post(applyPending)
        }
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
