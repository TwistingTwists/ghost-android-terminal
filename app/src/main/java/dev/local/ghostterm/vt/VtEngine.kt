package dev.local.ghostterm.vt

import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.ReadingPage
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.TerminalKey

/** Low-level native VT engine bindings; injected so typestate ownership is JVM-testable. */
internal interface VtBackend {
    fun create(fd: Int, columns: Int, rows: Int): Long
    fun destroy(handle: Long)
    fun attach(handle: Long, fd: Int)
    fun consume(handle: Long): Int
    fun feed(handle: Long, bytes: ByteArray)
    fun send(handle: Long, bytes: ByteArray)
    fun key(handle: Long, key: TerminalKey, modifiers: KeyModifiers)
    fun bracketedPaste(handle: Long): Boolean
    fun resize(handle: Long, grid: Grid)
    fun scroll(handle: Long, lines: Int)
    fun moveHistory(handle: Long, expected: Frame, lines: Int, commit: Boolean = true): Frame? = null
    fun scrollInput(handle: Long, lines: Int, x: Float, y: Float): Boolean
    fun tapInput(handle: Long, x: Float, y: Float, modifiers: KeyModifiers): Boolean
    fun selectCell(handle: Long, column: Int, row: Int, edit: SelectionEdit): Boolean
    fun adjustBounds(handle: Long, left: Int, right: Int): Boolean = false
    fun selectRange(handle: Long, range: CellRange): Boolean
    fun selectionText(handle: Long): String?
    fun frame(handle: Long): Frame?
    fun frame(handle: Long, previous: Frame?): Frame? = frame(handle)
    fun events(handle: Long): Int
    fun resync(handle: Long): Int
    fun counters(handle: Long): LongArray
    fun primary(handle: Long): Boolean
    fun history(handle: Long, before: Boolean): List<String>
    fun redraw(handle: Long)
}

internal data class CapturedHistory(val page: ReadingPage, val scrolled: Boolean)

// CAN (0x18) aborts any half-parsed escape/CSI/OSC/DCS/string state before RIS (ESC c) resets
// modes, active/alt screen, scrollback, and anchor epoch for an in-place live-overflow snapshot.
private val SNAPSHOT_RESET_SEQUENCE = byteArrayOf(0x18, 0x1b, 'c'.code.toByte())

/**
 * Detached VT engine with no attached file descriptor (`fd = -1`).
 *
 * ```
 *   DetachedVt.create(...) ──► DetachedVt --[attach(fd)]--> LiveVt --[park()]--> DetachedVt
 *                                  │                           │
 *                               [close()]                   [close()]
 *                                  ▼                           ▼
 *                               Destroyed                   Destroyed
 * ```
 *
 * Replay operations ([feed], [scroll], [resize], [frame]) are valid here, while input operations
 * (`send`, `key`, `tap`) do not exist on this type so historical replay can never write to a socket.
 * [attach] and [close] wait for in-flight parser calls before consuming the handle.
 */
internal class DetachedVt internal constructor(
    initialHandle: Long,
    private val backend: VtBackend,
) : AutoCloseable {
    @Volatile private var handle: Long = initialHandle
    private var lastFrame: Frame? = null

    init {
        require(initialHandle != 0L) { "VT handle must be non-zero" }
    }

    val isOpen: Boolean get() = handle != 0L

    private fun requireHandle(): Long {
        val current = handle
        check(current != 0L) { "DetachedVt has been attached or closed" }
        return current
    }

    @Synchronized fun feed(bytes: ByteArray) = backend.feed(requireHandle(), bytes)
    @Synchronized fun scroll(lines: Int) = backend.scroll(requireHandle(), lines)
    @Synchronized fun resize(grid: Grid) = backend.resize(requireHandle(), grid)
    @Synchronized fun frame(): Frame? = backend.frame(requireHandle(), lastFrame)?.also { lastFrame = it }

    /**
     * Attach this parser to [fd] and transfer ownership into a [LiveVt].
     * Once returned, this [DetachedVt] is consumed and [close] becomes a no-op.
     */
    fun attach(fd: Int): LiveVt {
        require(fd >= 0) { "LiveVt requires a non-negative fd (got $fd)" }
        val owned = synchronized(this) {
            val current = handle
            check(current != 0L) { "DetachedVt has already been attached or closed" }
            handle = 0L
            lastFrame = null
            current
        }
        var result: LiveVt? = null
        try {
            backend.attach(owned, fd)
            result = LiveVt(owned, backend)
            return result
        } finally {
            if (result == null) backend.destroy(owned)
        }
    }

    override fun close() {
        val owned = synchronized(this) {
            val current = handle
            if (current == 0L) return
            handle = 0L
            lastFrame = null
            current
        }
        backend.destroy(owned)
    }

    companion object {
        fun create(columns: Int, rows: Int, backend: VtBackend): DetachedVt =
            DetachedVt(backend.create(-1, columns, rows), backend)
    }
}

/**
 * Live VT engine attached to a PTY or Ghost Link socket descriptor.
 *
 * [park] detaches the descriptor (`fd = -1`) and transfers ownership back into a [DetachedVt],
 * consuming this [LiveVt] so use-after-park or double-destroy is impossible.
 * [close] is idempotent. Ownership transitions wait for native operations on this handle.
 */
internal class LiveVt internal constructor(
    initialHandle: Long,
    private val backend: VtBackend,
) : AutoCloseable {
    @Volatile private var handle: Long = initialHandle
    private var lastFrame: Frame? = null

    init {
        require(initialHandle != 0L) { "VT handle must be non-zero" }
    }

    val isOpen: Boolean get() = handle != 0L

    private fun requireHandle(): Long {
        val current = handle
        check(current != 0L) { "LiveVt has been parked or closed" }
        return current
    }

    @Synchronized fun reattach(fd: Int) {
        require(fd >= 0) { "LiveVt requires a non-negative fd (got $fd)" }
        backend.attach(requireHandle(), fd)
    }
    /** Forget the descriptor of a child that ended, before its number can belong to something else. */
    @Synchronized fun detach() = backend.attach(requireHandle(), -1)
    @Synchronized fun consume(): Int = backend.consume(requireHandle())
    @Synchronized fun feed(bytes: ByteArray) = backend.feed(requireHandle(), bytes)
    @Synchronized fun send(bytes: ByteArray) = backend.send(requireHandle(), bytes)
    @Synchronized fun key(key: TerminalKey, modifiers: KeyModifiers) = backend.key(requireHandle(), key, modifiers)
    @Synchronized fun bracketedPaste(): Boolean = backend.bracketedPaste(requireHandle())
    @Synchronized fun resize(grid: Grid) = backend.resize(requireHandle(), grid)
    @Synchronized fun scroll(lines: Int) = backend.scroll(requireHandle(), lines)
    @Synchronized fun moveHistory(expected: Frame, lines: Int, commit: Boolean = true): Frame? {
        val bounds = expected.scrollBounds ?: return null
        val delta = lines.coerceIn(-bounds.offset, bounds.maxOffset - bounds.offset)
        val handle = requireHandle()
        if (delta == 0) return expected
        val moved = backend.moveHistory(handle, expected, delta, commit)
        if (commit && moved != null) lastFrame = null
        return moved
    }
    @Synchronized fun scrollInput(lines: Int, x: Float, y: Float): Boolean = backend.scrollInput(requireHandle(), lines, x, y)
    @Synchronized fun tapInput(x: Float, y: Float, modifiers: KeyModifiers): Boolean =
        backend.tapInput(requireHandle(), x, y, modifiers)
    @Synchronized fun selectCell(column: Int, row: Int, edit: SelectionEdit): Boolean =
        backend.selectCell(requireHandle(), column, row, edit)
    @Synchronized fun adjustBounds(left: Int, right: Int) = backend.adjustBounds(requireHandle(), left, right)
    @Synchronized fun selectRange(range: CellRange): Boolean = backend.selectRange(requireHandle(), range)
    @Synchronized fun selectionText(): String? = backend.selectionText(requireHandle())
    @Synchronized fun frame(): Frame? = backend.frame(requireHandle(), lastFrame)?.also { lastFrame = it }
    @Synchronized fun events(): Int = backend.events(requireHandle())
    @Synchronized fun resync(): Int = backend.resync(requireHandle())
    @Synchronized fun counters(): LongArray = backend.counters(requireHandle())
    @Synchronized fun primary(): Boolean = backend.primary(requireHandle())
    @Synchronized fun redraw() = backend.redraw(requireHandle())

    /**
     * Resets this live parser in-place and replays a full-screen snapshot without reallocating the
     * native VT engine. Detaches [fd] during reset and replay so no escape sequence can write to
     * the remote socket, clears any native selection, aborts any half-parsed escape sequence (CAN)
     * before a hard reset (RIS), feeds [payload], scrolls to the live bottom, and decodes a fresh
     * full frame.
     */
    @Synchronized fun resetForSnapshot(fd: Int, payload: ByteArray): Frame? {
        require(fd >= 0) { "LiveVt requires a non-negative fd (got $fd)" }
        val h = requireHandle()
        backend.selectCell(h, 0, 0, SelectionEdit.Clear)
        backend.attach(h, -1)
        return try {
            backend.feed(h, SNAPSHOT_RESET_SEQUENCE)
            if (payload.isNotEmpty()) backend.feed(h, payload)
            backend.scroll(h, 0)
            lastFrame = null
            backend.frame(h, null)?.also { lastFrame = it }
        } finally {
            backend.attach(h, fd)
        }
    }

    @Synchronized fun captureHistory(visible: Frame): CapturedHistory {
        val h = requireHandle()
        val above = backend.history(h, before = true)
        val below = backend.history(h, before = false)
        return CapturedHistory(
            page = ReadingPage(above + visible.text().lines() + below, above.size),
            scrolled = below.isNotEmpty(),
        )
    }

    /**
     * Detach the live file descriptor (`fd = -1`) and transfer ownership into a [DetachedVt].
     * Once returned, this [LiveVt] is consumed and [close] becomes a no-op.
     */
    fun park(): DetachedVt {
        val owned = synchronized(this) {
            val current = handle
            check(current != 0L) { "LiveVt has already been parked or closed" }
            handle = 0L
            lastFrame = null
            current
        }
        var result: DetachedVt? = null
        try {
            backend.attach(owned, -1)
            result = DetachedVt(owned, backend)
            return result
        } finally {
            if (result == null) backend.destroy(owned)
        }
    }

    override fun close() {
        val owned = synchronized(this) {
            val current = handle
            if (current == 0L) return
            handle = 0L
            lastFrame = null
            current
        }
        backend.destroy(owned)
    }

    companion object {
        fun open(fd: Int, grid: Grid, backend: VtBackend): LiveVt {
            require(fd >= 0) { "LiveVt requires a non-negative fd (got $fd)" }
            return LiveVt(backend.create(fd, grid.columns, grid.rows), backend)
        }
    }
}
