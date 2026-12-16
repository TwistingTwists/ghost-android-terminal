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
    fun pump(handle: Long): Int
    fun consume(handle: Long): Int
    fun feed(handle: Long, bytes: ByteArray)
    fun send(handle: Long, bytes: ByteArray)
    fun key(handle: Long, key: TerminalKey, modifiers: KeyModifiers)
    fun bracketedPaste(handle: Long): Boolean
    fun resize(handle: Long, grid: Grid)
    fun scroll(handle: Long, lines: Int)
    fun scrollInput(handle: Long, lines: Int, x: Float, y: Float): Boolean
    fun tapInput(handle: Long, x: Float, y: Float, modifiers: KeyModifiers): Boolean
    fun selectCell(handle: Long, column: Int, row: Int, edit: SelectionEdit): Boolean
    fun selectRange(handle: Long, range: CellRange): Boolean
    fun selectionText(handle: Long): String?
    fun frame(handle: Long): Frame?
    fun events(handle: Long): Int
    fun resync(handle: Long): Int
    fun counters(handle: Long): LongArray
    fun primary(handle: Long): Boolean
    fun history(handle: Long, before: Boolean): List<String>
    fun redraw(handle: Long)
}

internal data class CapturedHistory(val page: ReadingPage, val scrolled: Boolean)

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
 * [attach] and [close] serialize ownership transfer against double-free; callers must externally
 * synchronize operational methods against [attach]/[close].
 */
internal class DetachedVt internal constructor(
    initialHandle: Long,
    private val backend: VtBackend,
) : AutoCloseable {
    private val lock = Any()
    @Volatile private var handle: Long = initialHandle

    init {
        require(initialHandle != 0L) { "VT handle must be non-zero" }
    }

    val isOpen: Boolean get() = handle != 0L

    private fun requireHandle(): Long {
        val current = handle
        check(current != 0L) { "DetachedVt has been attached or closed" }
        return current
    }

    fun feed(bytes: ByteArray) = backend.feed(requireHandle(), bytes)
    fun scroll(lines: Int) = backend.scroll(requireHandle(), lines)
    fun resize(grid: Grid) = backend.resize(requireHandle(), grid)
    fun frame(): Frame? = backend.frame(requireHandle())

    /**
     * Attach this parser to [fd] and transfer ownership into a [LiveVt].
     * Once returned, this [DetachedVt] is consumed and [close] becomes a no-op.
     */
    fun attach(fd: Int): LiveVt {
        require(fd >= 0) { "LiveVt requires a non-negative fd (got $fd)" }
        val owned = synchronized(lock) {
            val current = handle
            check(current != 0L) { "DetachedVt has already been attached or closed" }
            handle = 0L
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
        val owned = synchronized(lock) {
            val current = handle
            if (current == 0L) return
            handle = 0L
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
 * [close] is idempotent. Ownership transitions serialize against double-free; callers must
 * externally synchronize operational methods against [park]/[close].
 */
internal class LiveVt internal constructor(
    initialHandle: Long,
    private val backend: VtBackend,
) : AutoCloseable {
    private val lock = Any()
    @Volatile private var handle: Long = initialHandle

    init {
        require(initialHandle != 0L) { "VT handle must be non-zero" }
    }

    val isOpen: Boolean get() = handle != 0L

    private fun requireHandle(): Long {
        val current = handle
        check(current != 0L) { "LiveVt has been parked or closed" }
        return current
    }

    fun reattach(fd: Int) {
        require(fd >= 0) { "LiveVt requires a non-negative fd (got $fd)" }
        backend.attach(requireHandle(), fd)
    }
    fun pump(): Int = backend.pump(requireHandle())
    fun consume(): Int = backend.consume(requireHandle())
    fun feed(bytes: ByteArray) = backend.feed(requireHandle(), bytes)
    fun send(bytes: ByteArray) = backend.send(requireHandle(), bytes)
    fun key(key: TerminalKey, modifiers: KeyModifiers) = backend.key(requireHandle(), key, modifiers)
    fun bracketedPaste(): Boolean = backend.bracketedPaste(requireHandle())
    fun resize(grid: Grid) = backend.resize(requireHandle(), grid)
    fun scroll(lines: Int) = backend.scroll(requireHandle(), lines)
    fun scrollInput(lines: Int, x: Float, y: Float): Boolean = backend.scrollInput(requireHandle(), lines, x, y)
    fun tapInput(x: Float, y: Float, modifiers: KeyModifiers): Boolean =
        backend.tapInput(requireHandle(), x, y, modifiers)
    fun selectCell(column: Int, row: Int, edit: SelectionEdit): Boolean =
        backend.selectCell(requireHandle(), column, row, edit)
    fun selectRange(range: CellRange): Boolean = backend.selectRange(requireHandle(), range)
    fun selectionText(): String? = backend.selectionText(requireHandle())
    fun frame(): Frame? = backend.frame(requireHandle())
    fun events(): Int = backend.events(requireHandle())
    fun resync(): Int = backend.resync(requireHandle())
    fun counters(): LongArray = backend.counters(requireHandle())
    fun primary(): Boolean = backend.primary(requireHandle())
    fun redraw() = backend.redraw(requireHandle())

    fun captureHistory(visible: Frame): CapturedHistory {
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
        val owned = synchronized(lock) {
            val current = handle
            check(current != 0L) { "LiveVt has already been parked or closed" }
            handle = 0L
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
        val owned = synchronized(lock) {
            val current = handle
            if (current == 0L) return
            handle = 0L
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
