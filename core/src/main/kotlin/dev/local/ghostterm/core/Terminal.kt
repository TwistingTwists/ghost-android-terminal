package dev.local.ghostterm.core

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class Environment(val label: String) { Android("Android"), Alpine("Alpine"), Ubuntu("Ubuntu LTS") }

@JvmInline
value class SessionId(val value: String)

data class Grid(val columns: Int, val rows: Int, val cellWidth: Int = 0, val cellHeight: Int = 0) {
    init {
        require(columns in 2..300 && rows in 2..150) { "Grid must be 2–300 columns by 2–150 rows." }
        require(cellWidth in 0..200 && cellHeight in 0..200) { "Invalid cell size." }
    }
}

data class Cell(
    val text: String, val foreground: Int, val background: Int, val style: Int, val columns: Int = 1,
    val hyperlink: String? = null,
)

data class CellRange(val start: Pair<Int, Int>, val end: Pair<Int, Int>)

/** Native operation order is stable. */
enum class SelectionEdit { Begin, MoveStart, MoveEnd, Clear }

/**
 * Opaque identity of one selection attempt.
 *
 * [owner] is the port that issued it, [epoch] names the engine attachment it began on and
 * reference identity separates attempts. A token from an older attempt, an earlier epoch or
 * another session never matches the live one, so a delayed callback can neither copy nor clear a
 * newer selection. [isActive] is readable by the UI and turns false when its attempt ends.
 */
class SelectionToken internal constructor(
    internal val owner: Any,
    internal val epoch: Long,
) {
    @Volatile
    var isActive: Boolean = true
        internal set
}

/** Guarded selection on one session. Every call runs under the owning runtime's lock. */
interface SessionSelection {
    /**
     * Starts an attempt against [displayed], the frame on screen now. A non-null [range] selects
     * that range; otherwise [column] and [row] start the ordinary line selection. Returns null
     * when [displayed] is stale, the engine is not live or the coordinates fall outside it. A
     * failed begin preserves any prior valid attempt.
     */
    fun begin(displayed: Frame, column: Int, row: Int, range: CellRange?): SelectionToken?

    /** Applies one gesture edit for [token]. False for a stale token or a rejected coordinate. */
    fun edit(token: SelectionToken, column: Int, row: Int, edit: SelectionEdit): Boolean

    /** Sets the inclusive [left] and [right] columns for [token]. False for a stale token or invalid bounds. */
    fun adjustBounds(token: SelectionToken, left: Int, right: Int): Boolean

    /** Reads the text for [token], or null when [token] is stale or nothing is selected. */
    fun text(token: SelectionToken): String?

    /** Ends [token] and clears its range, once. A stale token leaves newer selections alone. */
    fun clear(token: SelectionToken)
}

// Primary-screen writes advance the history cache generation even on an A -> B -> A
// repaint. Check the cells themselves and all viewport metadata under the engine lock.
private fun Frame.matchesSelectionTarget(current: Frame): Boolean {
    if (this === current) return true
    return copy(
        cursor = current.cursor,
        cursorStyle = current.cursorStyle,
        cursorBlinking = current.cursorBlinking,
        scrollBounds = scrollBounds?.copy(generation = current.scrollBounds?.generation ?: return false),
    ) == current
}

private fun Frame.columns(): Int? = rows.firstOrNull()?.size?.takeIf { it > 0 }

private fun Frame.holds(point: Pair<Int, Int>, columns: Int, rows: Int) =
    point.first in 0 until columns && point.second in 0 until rows

/**
 * One runtime's guarded [SessionSelection].
 *
 * Idle --accepted begin--> Active(token) --clear or lost anchors--> Idle
 * Any --invalidate--> Idle on next epoch
 *
 * The runtime owns [lock]; every call and every engine callback runs under it. The runtime calls
 * [observe] under that lock after each published frame, and [invalidate] when the engine epoch
 * ends: a real grid change, a replacement or replay, a reconnect boundary or a close. The engine
 * reports whether the range still exists even with both endpoints outside the viewport.
 */
class GuardedSelection(
    private val lock: Any,
    private val onScreen: () -> Frame?,
    private val apply: (column: Int, row: Int, edit: SelectionEdit) -> Boolean,
    private val applyRange: (CellRange) -> Boolean,
    private val readText: () -> String?,
    private val publish: () -> Unit,
    adjustBounds: (Int, Int) -> Boolean = { _, _ -> false },
) : SessionSelection {
    private sealed interface State {
        data object Idle : State
        data class Active(val token: SelectionToken) : State
    }

    private val onAdjustBounds = adjustBounds
    private var epoch = 0L
    private var state: State = State.Idle

    override fun begin(displayed: Frame, column: Int, row: Int, range: CellRange?): SelectionToken? =
        synchronized(lock) {
            val current = onScreen() ?: return@synchronized null
            if (!displayed.matchesSelectionTarget(current)) return@synchronized null
            val columns = current.columns() ?: return@synchronized null
            val rows = current.rows.size
            if (!current.holds(column to row, columns, rows)) return@synchronized null
            if (range != null &&
                (!current.holds(range.start, columns, rows) || !current.holds(range.end, columns, rows)))
                return@synchronized null
            val accepted = if (range != null) applyRange(range) else apply(column, row, SelectionEdit.Begin)
            if (!accepted) return@synchronized null
            end()
            val token = SelectionToken(this, epoch)
            state = State.Active(token)
            publishAndObserve(current)
            token.takeIf { accept(it) }
        }

    override fun edit(token: SelectionToken, column: Int, row: Int, edit: SelectionEdit): Boolean =
        synchronized(lock) {
            val current = onScreen() ?: return@synchronized false
            if (!accept(token) || edit == SelectionEdit.Begin) return@synchronized false
            if (edit == SelectionEdit.Clear) {
                end()
                apply(0, 0, edit)
                publishAndObserve(current)
                return@synchronized true
            }
            val columns = current.columns() ?: return@synchronized false
            val rows = current.rows.size
            if (!current.holds(column to row, columns, rows)) return@synchronized false
            if (!apply(column, row, edit)) return@synchronized false
            publishAndObserve(current)
            accept(token)
        }

    override fun adjustBounds(token: SelectionToken, left: Int, right: Int): Boolean =
        synchronized(lock) {
            val current = onScreen() ?: return@synchronized false
            if (!accept(token)) return@synchronized false
            val columns = current.columns() ?: return@synchronized false
            if (left !in 0 until columns || right !in 0 until columns || left > right)
                return@synchronized false
            if (!onAdjustBounds(left, right)) return@synchronized false
            publishAndObserve(current)
            accept(token)
        }

    override fun text(token: SelectionToken): String? = synchronized(lock) {
        if (onScreen() == null || !accept(token)) return@synchronized null
        readText()
    }

    override fun clear(token: SelectionToken) = synchronized(lock) {
        val current = onScreen() ?: return@synchronized
        if (!accept(token)) return@synchronized
        end()
        apply(0, 0, SelectionEdit.Clear)
        publishAndObserve(current)
    }

    /** Records the frame just published. Called under [lock]. */
    fun observe(frame: Frame) = synchronized(lock) {
        if (!frame.hasSelection) end()
        Unit
    }

    /**
     * Ends the attempt, marks its token inactive, clears the engine range and opens a new epoch:
     * resize, replacement, replay, reconnect or close. The sole owner of invalidation.
     */
    fun invalidate() = synchronized(lock) {
        val previous = end()
        epoch += 1
        if (previous != null) apply(0, 0, SelectionEdit.Clear)
    }

    private fun end(): SelectionToken? {
        val current = state as? State.Active ?: return null
        current.token.isActive = false
        state = State.Idle
        return current.token
    }

    private fun publishAndObserve(before: Frame?) {
        publish()
        val after = onScreen() ?: return
        if (after !== before) observe(after)
    }

    private fun accept(token: SelectionToken) =
        token.isActive && token.owner === this && token.epoch == epoch &&
            (state as? State.Active)?.token === token
}

enum class CursorStyle { Bar, Block, Underline, Hollow }
/**
 * Where a local viewport sits in its history.
 *
 * [offset] counts the top row from the oldest retained line and [maxOffset] is the live tail, both
 * inside this frame. Pruning drops old lines, so the offset of an unmoved viewport falls. [origin]
 * names the oldest retained line instead: it only grows for one source until an epoch break
 * (resize, lost anchor, new engine), which starts above every position published before. An
 * equal [position] is the same row, not the same cells. Only an equal [generation] allows reusing
 * rows between frames.
 */
data class ScrollBounds(val offset: Int, val maxOffset: Int, val generation: Long, val origin: Long) {
    /** The top row across pruning: compare positions between frames, offsets inside one. */
    val position: Long get() = origin + offset
}

data class Frame(
    val rows: List<List<Cell>>,
    val background: Int,
    val cursor: Pair<Int, Int>?,
    val cursorStyle: CursorStyle = CursorStyle.Bar,
    val cursorBlinking: Boolean = true,
    val selectionStart: Pair<Int, Int>? = null,
    val selectionEnd: Pair<Int, Int>? = null,
    val continuedRows: Set<Int> = emptySet(),
    val lastRowWraps: Boolean = false,
    val scrollBounds: ScrollBounds? = null,
    val hasSelection: Boolean = selectionStart != null || selectionEnd != null,
    val selectionColumns: IntRange? = null,
    /** Wheel gestures reach the program as mouse events, not emulated arrow keys. */
    val mouseTracking: Boolean = false,
) {
    fun text(): String = rows.joinToString("\n") { row ->
        row.joinToString("") { if (it.columns == 0) "" else it.text.ifEmpty { " " } }.trimEnd()
    }.trimEnd()
}

/** Whether marks drawn over this frame need dark ink. Weighs the channels the way the eye does. */
val Frame.lightBackground: Boolean
    get() {
        val red = background shr 16 and 0xff
        val green = background shr 8 and 0xff
        val blue = background and 0xff
        return red * 299 + green * 587 + blue * 114 > 128_000
    }

/**
 * One session as the drawer and the control API see it.
 *
 * A session outlives the process behind it. While [disconnected] the child is gone but the engine
 * still holds the last frame, so the session stays open and takes no input: [attempt] counts the
 * reconnect tries and [lastError] says why the link went down, when that is known. The store removes a session
 * on final exit. The control API retains its nullable [exitCode] field for compatibility.
 *
 * [command] is what the session runs, kept so a respawn — or a restore after the app is gone — runs
 * the same thing without asking the mission again.
 */
data class SessionInfo(
    val id: SessionId, val environment: Environment, val title: String, val exitCode: Int? = null,
    val disconnected: Boolean = false, val attempt: Int = 0, val lastError: String? = null,
    val command: SessionCommand? = null,
) {
    sealed interface Phase {
        data object Connected : Phase
        data class Reconnecting(val attempt: Int, val reason: String?) : Phase
        data class Ended(val code: Int) : Phase
    }

    // An exit is final even if a snapshot still carries the preceding disconnect.
    val phase: Phase = when {
        exitCode != null -> Phase.Ended(exitCode)
        disconnected -> Phase.Reconnecting(attempt, lastError)
        else -> Phase.Connected
    }
    val connected: Boolean get() = phase == Phase.Connected
}

enum class TerminalKey {
    Escape, Tab, Enter, Backspace, Up, Down, Left, Right, Home, End, PageUp, PageDown, Delete,
}

data class KeyModifiers(val shift: Boolean = false, val ctrl: Boolean = false, val alt: Boolean = false)

/** Where a resync found the escape parser: [Ground] means nothing was half-read. */
enum class ParserState { Ground, Escape, Csi, Osc, String }

/** What ended a reveal: a prompt mark, a quiet window, or the deadline. */
enum class Readiness { Event, Idle, Timeout }

/**
 * How long a [TerminalSession.resync] waits for the repainted screen before it gives up on it.
 *
 * Long enough for a respawn and a connect, short enough that a program which never goes quiet
 * cannot hold the frame for long. A resync that reaches it reports [Readiness.Timeout] and keeps
 * the last clean frame: the caller retries instead of revealing a half-painted screen.
 */
const val RESYNC_TIMEOUT_MS = 2_000L

/**
 * What [TerminalSession.resync] found and did at a reconnect boundary.
 *
 * [state] is the parser state before the cancel and [cancelled] says a half-read sequence was
 * thrown away; [softReset] and [jiggled] say the modes went back to their defaults and a repaint
 * was forced. [ready] says which signal ended the reveal for the repainted screen and [waited]
 * how long that took. [scanned] and [written] are the byte counters behind the terminal — equal,
 * unless a byte went missing between the scanner and the parser.
 */
data class Resync(
    val state: ParserState = ParserState.Ground, val cancelled: Boolean = false,
    val softReset: Boolean = false, val jiggled: Boolean = false,
    val ready: Readiness = Readiness.Timeout, val waited: Long = 0,
    val scanned: Long = 0, val written: Long = 0,
)

data class Foreground(val program: String, val directory: String?)

/** Bound to the original input generation. False means the terminal declined the write. */
fun interface PasteTarget {
    fun submit(text: String): Boolean
}

interface TerminalSession {
    val history: LocalHistory? get() = null
    fun foreground(): Foreground? = null
    val frame: StateFlow<Frame>

    /** Frames published so far: one per consume that drew, plus resizes and scrolls. */
    val frames: Long

    fun send(bytes: ByteArray)
    fun key(key: TerminalKey, modifiers: KeyModifiers = KeyModifiers())
    /** True when terminal input accepted the complete write. */
    fun paste(text: String): Boolean
    fun capturePaste(): PasteTarget? = PasteTarget(::paste)
    /** Capture an editing action against this attachment before waiting for a paste. */
    fun captureEdit(write: () -> Unit): () -> Boolean = { write(); true }
    fun resize(grid: Grid)
    val selection: SessionSelection
    fun scroll(lines: Int)
    /** Publish the current screen again in the current colours, leaving the viewport where it is. */
    fun repaint() {}
    fun scrollAt(lines: Int, x: Float, y: Float)
    /** Local history only. Return null for stale frames, the same frame at a bound. Never send input. */
    fun moveHistory(expected: Frame, lines: Int, allowed: () -> Boolean = { true }): Frame? = null
    /** Read a neighboring window without publishing or changing the underlying viewport. */
    fun previewHistory(expected: Frame, lines: Int): Frame? = null
    fun tap(x: Float, y: Float, modifiers: KeyModifiers): Boolean

    /**
     * The reconnect boundary: cancel a half-read escape sequence, soft reset, force a repaint and
     * hold the frame until the repainted screen is finished — at most [RESYNC_TIMEOUT_MS].
     *
     * Called by a supervisor after it restarts a dropped command, and by the diagnostic harness. A
     * [Readiness.Timeout] means the frame is still the last clean one: the repaint never finished.
     */
    fun resync(): Resync
}

interface Sessions {
    val list: StateFlow<List<SessionInfo>>

    /**
     * Opens a session on [environment] and starts it.
     *
     * [command] replaces the mission's command, which is how a transport — the thing a drop has to
     * survive — becomes a session of its own: its argv, its environment, and a [SessionMode] that
     * says a child leaving is a drop, not the end.
     */
    fun open(
        environment: Environment,
        mission: Mission = Mission.LoginShell,
        title: String? = null,
        grid: Grid = mission.grid,
        command: SessionCommand? = null,
    ): SessionId
    fun attach(id: SessionId): TerminalSession
    fun rename(id: SessionId, title: String)
    fun close(id: SessionId)
}

/** A session owns its reading position. Switching tabs must not recapture a newer screen. */
class ReadingPage(val lines: List<String>, firstVisible: Int) {
    var row = firstVisible.coerceIn(0, lines.lastIndex.coerceAtLeast(0))
        private set
    var offset = 0
        private set

    fun anchor(index: Int, pixels: Int) {
        row = index.coerceIn(0, lines.lastIndex.coerceAtLeast(0))
        offset = pixels.coerceAtLeast(0)
    }
}

/** The capture and redraw callbacks run under the owning terminal's lock. */
class LocalHistory(
    private val capture: () -> ReadingPage?,
    private val redraw: () -> Boolean,
) {
    private val current = MutableStateFlow<ReadingPage?>(null)
    private val pages = current.asStateFlow()
    fun observe() = pages

    fun freeze() {
        if (current.value == null) current.compareAndSet(null, capture())
    }

    fun dismiss() {
        current.value = null
    }

    fun refresh(): Boolean {
        val previous = current.value ?: return false
        if (!redraw()) return false
        return current.compareAndSet(previous, null)
    }
}
