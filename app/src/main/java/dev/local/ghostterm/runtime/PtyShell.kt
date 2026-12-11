package dev.local.ghostterm.runtime

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.CursorStyle
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.ParserState
import dev.local.ghostterm.core.Readiness
import dev.local.ghostterm.core.Resync
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.SessionCommand
import dev.local.ghostterm.core.Shell
import dev.local.ghostterm.core.TerminalKey
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class PtyShell private constructor(
    private val command: SessionCommand,
    private var fd: Int,
    private var pid: Int,
    private var handle: Long,
    private var grid: Grid,
) : Shell {
    private val lock = Any()
    @Volatile private var stopping = false
    private var started = false
    private var exited = false
    @Volatile private var revealing: Reveal? = null
    @Volatile private var revealed: Readiness? = null
    private val revealSignal = Object()
    /** Bumped by every publish, so a caller can count the updates a repaint caused. */
    @Volatile private var drawn = 0L
    private val latest = MutableStateFlow(Frame(emptyList(), 0xff101214.toInt(), null))
    override val frame = latest.asStateFlow()
    override val frames: Long get() = drawn

    companion object {
        fun open(command: SessionCommand, grid: Grid): Shell {
            val (fd, pid) = spawn(command, grid)
            return try {
                PtyShell(command, fd, pid, Native.create(fd, grid.columns, grid.rows), grid)
            } catch (failure: Exception) {
                Native.reap(fd, pid, true)
                throw failure
            }
        }

        private fun spawn(command: SessionCommand, grid: Grid): Pair<Int, Int> {
            val environment = command.variables.map { "${it.key}=${it.value}" }.toTypedArray()
            val (fd, pid) = Native.spawn(command.argv.toTypedArray(), environment, grid.columns, grid.rows)
            return fd to pid
        }
    }

    override fun start(onExit: (Int) -> Unit) {
        synchronized(lock) {
            check(!started)
            publish()
            thread(name = "terminal-$pid", isDaemon = true) {
                try {
                    while (!stopping) {
                        val ready = Native.pump(handle)
                        if (ready == 0) {
                            // Nothing to read. The only thing that can happen is a reveal whose
                            // quiet window has passed: then the frame it holds goes out. poll()
                            // waits 33 ms, which is too coarse to catch a 50 ms window, so a
                            // waiting reveal is woken a few milliseconds at a time.
                            val waiting = synchronized(lock) {
                                settle(System.nanoTime())
                                revealing != null
                            }
                            if (waiting) Thread.sleep(4)
                            continue
                        }
                        val count = synchronized(lock) {
                            val result = if (ready < 0) -1 else Native.consume(handle)
                            if (result != 0) drew(result > 0)
                            result
                        }
                        if (count < 0) break
                        Thread.sleep(16)
                    }
                } finally {
                    synchronized(lock) {
                        exited = true
                        if (stopping) destroyEngine()
                    }
                    synchronized(revealSignal) { revealSignal.notifyAll() }
                    onExit(Native.reap(fd, pid, stopping))
                }
            }
            started = true
        }
    }

    override fun close() {
        stopping = true
        synchronized(lock) {
            if ((!started || exited) && handle != 0L) {
                destroyEngine()
                if (!started) Native.reap(fd, pid, true)
            }
        }
    }

    /**
     * Runs the session's command again on the engine the last child left, so the frame the user was
     * reading stays on screen until the new child paints over it. Only the pty and the pump thread
     * are new; the parser, its scrollback and the frame it holds are the same ones.
     */
    override fun restart(onExit: (Int) -> Unit) {
        synchronized(lock) { check(started && exited && !stopping) { "This session has ended." } }
        val (newFd, newPid) = spawn(command, grid)
        synchronized(lock) {
            if (stopping) {
                Native.reap(newFd, newPid, true)
                throw IllegalStateException("This session has ended.")
            }
            fd = newFd
            pid = newPid
            exited = false
            started = false
        }
        start(onExit)
    }

    private fun destroyEngine() {
        Native.destroy(handle)
        handle = 0
    }

    override fun send(bytes: ByteArray) {
        require(bytes.size <= 65_536) { "Send up to 64 KiB at a time." }
        input { Native.send(handle, bytes) }
    }

    override fun key(key: TerminalKey, modifiers: KeyModifiers) = input {
        Native.key(handle, key.ordinal, modifiers.shift, modifiers.ctrl, modifiers.alt)
    }

    override fun paste(text: String) = input {
        val safeText = text.replace("\u001b", "").replace("\u0000", "")
        val payload = if (Native.bracketedPaste(handle)) "\u001b[200~${safeText}\u001b[201~" else safeText
        Native.send(handle, payload.toByteArray())
    }

    override fun resize(grid: Grid) = synchronized(lock) {
        if (this.grid != grid && handle != 0L && !stopping && !exited) {
            this.grid = grid
            Native.resize(handle, grid.columns, grid.rows, grid.cellWidth, grid.cellHeight)
            publish()
        }
    }

    override fun resync(): Resync {
        val armedAt = System.nanoTime()
        val report = synchronized(lock) {
            check(handle != 0L && !stopping) { "This session has ended." }
            revealing = Reveal(armedAt)
            revealed = null
            Native.resync(handle)
        }
        val counters = await(armedAt)
        return Resync(
            state = ParserState.entries.getOrElse(report shr Native.StateShift and 0xff) { ParserState.Ground },
            cancelled = report and Native.Cancelled != 0,
            softReset = report and Native.ResetModes != 0,
            jiggled = report and Native.Repainted != 0,
            ready = revealed ?: Readiness.Timeout,
            waited = (System.nanoTime() - armedAt) / 1_000_000,
            scanned = counters[0],
            written = counters[1],
        )
    }

    /** Wait for the reveal [resync] armed to publish the repainted screen, then read the counters. */
    private fun await(armedAt: Long): LongArray {
        val deadline = armedAt + Reveal.Limit + 250_000_000L
        synchronized(revealSignal) {
            while (revealing != null && !stopping && !exited) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) break
                revealSignal.wait(left)
            }
        }
        return synchronized(lock) { if (handle != 0L) Native.counters(handle) else LongArray(2) }
    }

    override fun scroll(lines: Int) = synchronized(lock) {
        if (handle != 0L && !stopping) {
            Native.scroll(handle, lines)
            publish()
        }
    }

    override fun scrollAt(lines: Int, x: Float, y: Float) = synchronized(lock) {
        if (lines == 0 || handle == 0L || stopping) return@synchronized
        if (!exited && Native.scrollInput(handle, lines, x, y)) return@synchronized
        scroll(lines)
    }

    override fun tap(x: Float, y: Float, modifiers: KeyModifiers): Boolean = synchronized(lock) {
        handle != 0L && !stopping && !exited &&
            Native.tapInput(handle, x, y, modifiers.shift, modifiers.ctrl, modifiers.alt)
    }

    override fun selectCell(column: Int, row: Int, edit: SelectionEdit): Boolean = synchronized(lock) {
        if (handle == 0L || stopping) return false
        val selected = Native.selectCell(handle, column, row, edit.ordinal)
        publish()
        selected
    }

    override fun selectionText(): String? = synchronized(lock) {
        if (handle == 0L || stopping) null else Native.selectionText(handle)?.decodeToString()
    }

    override fun selectRange(frame: Frame, range: CellRange): Boolean = synchronized(lock) {
        if (handle == 0L || stopping || latest.value !== frame) return false
        val (start, end) = range
        val selected = Native.selectRange(handle, start.first, start.second, end.first, end.second)
        if (selected) publish()
        selected
    }

    /**
     * Input reaches the pty only while the child is there. Once it has exited the engine keeps the
     * frame but nothing is written: what the user types is dropped, never queued for a shell that
     * is not the one they were typing at.
     */
    private fun input(action: () -> Unit) = synchronized(lock) {
        check(handle != 0L && !stopping) { "This session has ended." }
        if (!exited) action()
    }

    private fun publish() {
        val data = Native.frame(handle) ?: return
        drawn += 1
        val chars = ByteBuffer.wrap(data).order(ByteOrder.nativeOrder()).asCharBuffer()
        fun number() = chars.get().code
        fun color(): Int = 0xff000000.toInt() or (number() shl 8) or number()
        val columns = number()
        val rows = number()
        val x = number()
        val y = number()
        val cursorStyle = CursorStyle.entries.getOrElse(number()) { CursorStyle.Bar }
        val cursorBlinking = number() != 0
        val background = color()
        fun endpoint(): Pair<Int, Int>? {
            val column = number()
            val row = number()
            return if (column < columns && row < rows) column to row else null
        }
        val selectionStart = endpoint()
        val selectionEnd = endpoint()
        val links = List(number()) { ByteArray(number()) { number().toByte() }.decodeToString() }
        val continuedRows = mutableSetOf<Int>()
        var lastRowWraps = false
        val cells = List(rows) { row ->
            val wrap = number()
            if (wrap and 2 != 0) continuedRows.add(row)
            if (row == rows - 1) lastRowWraps = wrap and 1 != 0
            List(columns) {
                val fg = color()
                val bg = color()
                val style = number()
                val span = number()
                val link = links.getOrNull(number() - 1)
                val length = number()
                val text = if (length == 0) "" else CharArray(length).also { chars.get(it) }.concatToString()
                Cell(text, fg, bg, style, span, link)
            }
        }
        val cursor = if (x < columns && y < rows) x to y else null
        latest.value = Frame(cells, background, cursor, cursorStyle, cursorBlinking,
            selectionStart, selectionEnd, continuedRows, lastRowWraps)
    }

    /** A consume() drew: draw it, unless a resync is holding the frame for the finished screen. */
    private fun drew(arrived: Boolean) {
        val now = System.nanoTime()
        val events = Native.events(handle)
        val reveal = revealing
        if (reveal == null) {
            publish()
            return
        }
        reveal.observed(now, arrived, events and Native.Prompt != 0)
        settle(now)
    }

    /** End the reveal if it can end, and publish what it was holding — once. */
    private fun settle(now: Long) {
        val reveal = revealing ?: return
        val verdict = reveal.decision(now) ?: return
        revealing = null
        revealed = verdict
        publish()
        synchronized(revealSignal) { revealSignal.notifyAll() }
    }
}
