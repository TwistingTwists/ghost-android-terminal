package dev.local.ghostterm.runtime

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.CursorStyle
import java.io.File
import dev.local.ghostterm.core.Foreground
import dev.local.ghostterm.core.LocalHistory
import dev.local.ghostterm.core.ReadingPage
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.ParserState
import dev.local.ghostterm.core.RESYNC_TIMEOUT_MS
import dev.local.ghostterm.core.Readiness
import dev.local.ghostterm.core.Resync
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.SessionCommand
import dev.local.ghostterm.core.Shell
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.vt.LiveVt
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class RepaintBoundary(val time: Long, val flags: Int)

/**
 * Child process and pump ownership for [PtyShell].
 *
 * ```
 *   Created --[start()]--> Running --[finish()]--> Exited --[restart()]--> Spawning
 *      |                      |                      |                        |
 *   [stop()]               [stop()]               [stop()]                 [stop()]
 *      |                      v                      |                        |
 *      |                   Stopping --[finish()]-----+------------------------+
 *      |                                             v                        |
 *      +---------------------------------------> Destroyed <------------------+
 *                                                    ^
 *   Spawning --[spawn ok]--> Created   Spawning --[spawn failed]--> Exited
 * ```
 *
 * A running pump owns cleanup until it reports exit. Only an exited child can restart.
 */
internal enum class PtyPhase {
    Created, Running, Exited, Spawning, Stopping, Destroyed;

    fun start(): PtyPhase {
        check(this == Created) { "Cannot start a $this terminal" }
        return Running
    }

    fun restart(): PtyPhase {
        check(this == Exited) { "This session has ended." }
        return Spawning
    }

    fun finish() = when (this) {
        Running -> Exited
        Stopping -> Destroyed
        else -> error("No pump to finish")
    }

    fun stop() = when (this) {
        Running, Stopping -> Stopping
        else -> Destroyed
    }
}

/**
 * Frame publish and repaint reveal gate for [PtyShell].
 *
 * ```
 *   Live --[hold()]--> Held
 *    |                   |
 *    +---[arm()]---------+---> Revealing(reveal, boundary, fromRestart, held)
 *                                 |
 *             [settle(ok, alive)]-+-[settle(timeout or dead)]
 *                     |                        |
 *                     v                        v
 *                Live(verdict)        held ? Held(verdict) : Live(verdict)
 * ```
 */
internal sealed interface FrameGate {
    val verdict: Readiness?
    val holding: Boolean

    data class Live(override val verdict: Readiness? = null) : FrameGate {
        override val holding: Boolean get() = false
    }

    data class Held(override val verdict: Readiness? = null) : FrameGate {
        override val holding: Boolean get() = true
    }

    data class Revealing(
        val reveal: Reveal,
        val boundary: RepaintBoundary,
        val fromRestart: Boolean,
        override val holding: Boolean,
    ) : FrameGate {
        override val verdict: Readiness? get() = null
    }

    fun hold(): FrameGate = when (this) {
        is Live -> Held(verdict)
        is Held -> this
        is Revealing -> if (holding) this else copy(holding = true)
    }

    fun arm(reveal: Reveal, boundary: RepaintBoundary, fromRestart: Boolean): Revealing =
        Revealing(reveal, boundary, fromRestart, holding)

    fun claimRestart(): FrameGate =
        if (this is Revealing && fromRestart) copy(fromRestart = false) else this

    fun settle(result: Readiness, childAlive: Boolean): Pair<FrameGate, Boolean> {
        val publish = result != Readiness.Timeout && childAlive
        val next = if (publish || !holding) Live(result) else Held(result)
        return next to publish
    }
}

internal class PtyShell private constructor(
    private val command: SessionCommand,
    private var fd: Int,
    private var pid: Int,
    private val vt: LiveVt,
    private var grid: Grid,
) : Shell {
    private val lock = Any()
    private var wakeFd = -1 // Published and retired under lock by the pump thread.
    @Volatile private var phase = PtyPhase.Created
    private val stopping get() = phase == PtyPhase.Stopping || phase == PtyPhase.Destroyed
    private val exited get() = phase == PtyPhase.Exited || phase == PtyPhase.Spawning
    @Volatile private var gate: FrameGate = FrameGate.Live()
    private val revealSignal = Object()
    private val holding get() = gate.holding
    /** Bumped by every publish, so a caller can count the updates a repaint caused. */
    @Volatile override var frames = 0L
        private set
    private val latest = MutableStateFlow(Frame(emptyList(), 0xff101214.toInt(), null))
    override val frame = latest.asStateFlow()

    override val history = LocalHistory(
        capture = {
            synchronized(lock) {
                if (!vt.isOpen || stopping) return@synchronized null
                vt.captureHistory(latest.value).page
            }
        },
        redraw = {
            synchronized(lock) {
                if (!vt.isOpen || stopping || exited || holding) return@synchronized false
                vt.redraw()
                publish()
                true
            }
        },
    )

    companion object {
        fun open(command: SessionCommand, grid: Grid): Shell {
            val (fd, pid) = spawn(command, grid)
            return try {
                PtyShell(command, fd, pid, LiveVt.open(fd, grid, NativeVtBackend), grid)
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

        // The paste rules belong to the terminal library: unsafe control bytes (NUL, ESC, DEL) become
        // spaces and, when the remote enabled mode 2004, the text is wrapped in bracketed paste
        // markers. Nothing may be stripped here first — deleting ESC alone leaves the rest of a
        // sequence behind as shell input. The encoder is a parameter so the assembly is unit-testable.
        internal fun pastePayload(
            text: String,
            bracketed: Boolean,
            encode: (ByteArray, Boolean) -> ByteArray = PasteNative::pasteEncode,
        ): ByteArray = encode(text.encodeToByteArray(), bracketed)
    }

    /**
     * Starts the pump for the child this shell holds now.
     *
     * [restart] spawns, re-points the engine and then calls this, so a user closing the session in
     * between is the one case where this runs against a child that is already gone: [close] reaped
     * it and destroyed the engine. Starting a thread there would pump a destroyed handle and reap
     * the same child a second time, which closes an fd and signals a pid somebody else may own by
     * then. A closed session has nothing left to start, so this says so instead.
     */
    override fun start(onExit: (Int) -> Unit) {
        synchronized(lock) {
            val running = phase.start()
            if (!holding) publish()
            thread(name = "terminal-$pid", isDaemon = true) {
                try {
                    synchronized(lock) { wakeFd = Native.openWakeFd() }
                    while (true) {
                        val revealing = synchronized(lock) {
                            if (stopping) null else gate is FrameGate.Revealing
                        } ?: break
                        val ready = Native.pump(fd, wakeFd, revealing)
                        if (stopping) break
                        if (ready == 0) {
                            synchronized(lock) { settle(System.nanoTime()) }
                            continue
                        }
                        val count = synchronized(lock) {
                            val result = if (ready < 0) -1 else vt.consume()
                            if (result != 0) drew(result > 0)
                            result
                        }
                        if (count < 0) break
                        Thread.sleep(16)
                    }
                } finally {
                    val (childFd, childPid, forced) = synchronized(lock) {
                        Native.closeWakeFd(wakeFd)
                        wakeFd = -1
                        val currentFd = fd
                        val currentPid = pid
                        phase = phase.finish()
                        val destroyed = phase == PtyPhase.Destroyed
                        if (destroyed) destroyEngine()
                        Triple(currentFd, currentPid, destroyed)
                    }
                    synchronized(revealSignal) { revealSignal.notifyAll() }
                    onExit(Native.reap(childFd, childPid, forced))
                }
            }
            phase = running
        }
    }

    // Linux stat field 8 is the foreground process group. A guest may hide procfs.
    override fun foreground(): Foreground? {
        val child = synchronized(lock) { if (stopping || exited) return null else pid }
        return try {
            val fields = File("/proc/$child/stat").readText().substringAfterLast(") ").split(' ')
            val group = fields.getOrNull(5)?.toIntOrNull()?.takeIf { it > 0 } ?: return null
            val program = File("/proc/$group/comm").readText().trim().filterNot(Char::isISOControl)
            val folder = try {
                File("/proc/$group/cwd").canonicalFile.name.takeUnless { it == "cwd" || it.isBlank() }
            } catch (_: java.io.IOException) { null }
            if (program.isBlank()) null else Foreground(program, folder?.filterNot(Char::isISOControl))
        } catch (_: java.io.IOException) { null }
    }

    override fun close() {
        synchronized(lock) {
            val old = phase
            phase = old.stop()
            if (old == PtyPhase.Running) Native.wakePump(wakeFd)
            if (phase == PtyPhase.Destroyed && vt.isOpen) {
                destroyEngine()
                if (old == PtyPhase.Created) Native.reap(fd, pid, true)
            }
        }
        synchronized(revealSignal) { revealSignal.notifyAll() }
    }

    /**
     * Runs the session's command again on the engine the last child left, so the frame the user was
     * reading stays on screen until the new child paints over it. Only the pty and the pump thread
     * are new; the parser, its scrollback and the frame it holds are the same ones.
     *
     * The order of the three steps is the point. The engine keeps the frame, so it is re-pointed at
     * the new pty ([Native.attach]); the boundary then runs on that pty — cancel whatever escape
     * sequence the cut left half-read, soft reset, force a repaint and arm the reveal that holds the
     * frame until the repaint is finished; and only then does the pump start. Nothing can reach the
     * parser before the cancel, because the pump is the only reader and it does not exist yet. The
     * scanner decides whether there is anything to cancel, so a clean cut writes nothing.
     */
    override fun restart(onExit: (Int) -> Unit) {
        val size = synchronized(lock) {
            phase = phase.restart()
            grid
        }
        val (newFd, newPid) = try {
            spawn(command, size)
        } catch (failure: Exception) {
            synchronized(lock) { if (phase == PtyPhase.Spawning) phase = PtyPhase.Exited }
            throw failure
        }
        synchronized(lock) {
            if (stopping) {
                Native.reap(newFd, newPid, true)
                throw IllegalStateException("This session has ended.")
            }
            fd = newFd
            pid = newPid
            phase = PtyPhase.Created
            // The engine is the thing that survives: it has to be given the new pty before its
            // pump polls a descriptor whose child is gone, and the boundary has to be behind it
            // so the repaint it forces is asked of the child that is actually connected.
            vt.reattach(newFd)
            armBoundary(fromRestart = true)
        }
        start(onExit)
    }

    private fun destroyEngine() {
        vt.close()
    }

    override fun send(bytes: ByteArray) {
        require(bytes.size <= 65_536) { "Send up to 64 KiB at a time." }
        input { vt.send(bytes) }
    }

    override fun key(key: TerminalKey, modifiers: KeyModifiers) = input {
        vt.key(key, modifiers)
    }

    override fun paste(text: String): Boolean = synchronized(lock) {
        if (!vt.isOpen || stopping || exited) return false
        send(pastePayload(text, vt.bracketedPaste()))
        true
    }

    override fun resize(grid: Grid) = synchronized(lock) {
        if (this.grid != grid && vt.isOpen && !stopping && !exited) {
            this.grid = grid
            vt.resize(grid)
            publish()
        }
    }

    /**
     * Freezes the frame until a [resync] reveals a repainted one: bytes from the pty are still
     * parsed, and none of them are drawn. A dropped transport's child writes its own failure into
     * that pty, and that text must not land on the screen the user is still reading.
     */
    override fun hold() = synchronized(lock) {
        if (!holding) history.freeze()
        gate = gate.hold()
    }

    override fun resync(): Resync {
        val (armed, boundary) = synchronized(lock) {
            check(vt.isOpen && !stopping) { "This session has ended." }
            // A restart armed the boundary before its child's first byte and started a reveal for
            // it: that reveal is this call's answer. Every other call — a live session asking for
            // a repaint, or a retry after one timed out — arms its own.
            val active = when (val current = gate) {
                is FrameGate.Revealing -> {
                    gate = current.claimRestart()
                    current
                }
                else -> armBoundary(fromRestart = false)
            }
            active.boundary
        }
        val counters = await(armed)
        val verdict = synchronized(lock) { gate.verdict } ?: Readiness.Timeout
        return Resync(
            state = ParserState.entries.getOrElse(boundary shr Native.StateShift and 0xff) { ParserState.Ground },
            cancelled = boundary and Native.Cancelled != 0,
            softReset = boundary and Native.ResetModes != 0,
            jiggled = boundary and Native.Repainted != 0,
            ready = verdict,
            waited = (System.nanoTime() - armed) / 1_000_000,
            scanned = counters[0],
            written = counters[1],
        )
    }

    /** Called with the lock held: the reconnect boundary, and the reveal that holds the frame for it. */
    private fun armBoundary(fromRestart: Boolean): FrameGate.Revealing {
        val now = System.nanoTime()
        val boundary = RepaintBoundary(now, if (vt.isOpen) vt.resync() else 0)
        return gate.arm(Reveal(now), boundary, fromRestart).also {
            gate = it
            if (phase == PtyPhase.Running) Native.wakePump(wakeFd)
        }
    }

    /** Wait for the reveal [resync] armed to publish the repainted screen, then read the counters. */
    private fun await(armedAt: Long): LongArray {
        val deadline = armedAt + RESYNC_TIMEOUT_MS * 1_000_000L + 250_000_000L
        synchronized(revealSignal) {
            while (gate is FrameGate.Revealing && !stopping && !exited) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) break
                revealSignal.wait(left)
            }
        }
        return synchronized(lock) { if (vt.isOpen) vt.counters() else LongArray(2) }
    }

    override fun scroll(lines: Int) = synchronized(lock) {
        if (vt.isOpen && !stopping) {
            vt.scroll(lines)
            publish()
        }
    }

    override fun scrollAt(lines: Int, x: Float, y: Float) = synchronized(lock) {
        if (lines == 0 || !vt.isOpen || stopping) return@synchronized
        if (!exited && !holding && vt.scrollInput(lines, x, y)) return@synchronized
        scroll(lines)
    }

    override fun tap(x: Float, y: Float, modifiers: KeyModifiers): Boolean = synchronized(lock) {
        vt.isOpen && !stopping && !exited && !holding && vt.tapInput(x, y, modifiers)
    }

    override fun selectCell(column: Int, row: Int, edit: SelectionEdit): Boolean = synchronized(lock) {
        if (!vt.isOpen || stopping) return false
        val selected = vt.selectCell(column, row, edit)
        publish()
        selected
    }

    override fun selectionText(): String? = synchronized(lock) {
        if (!vt.isOpen || stopping) null else vt.selectionText()
    }

    override fun selectRange(frame: Frame, range: CellRange): Boolean = synchronized(lock) {
        if (!vt.isOpen || stopping || latest.value !== frame) return false
        val selected = vt.selectRange(range)
        if (selected) publish()
        selected
    }

    /**
     * Input reaches the pty only while the child is there. Once it has exited the engine keeps the
     * frame but nothing is written: what the user types is dropped, never queued for a shell that
     * is not the one they were typing at.
     */
    private fun input(action: () -> Unit) = synchronized(lock) {
        check(vt.isOpen && !stopping) { "This session has ended." }
        if (!exited) action()
    }

    private fun publish() {
        val next = vt.frame() ?: return
        frames += 1
        latest.value = next
    }

    /** A consume() drew: draw it, unless the frame is held for a finished screen. */
    private fun drew(arrived: Boolean) {
        val now = System.nanoTime()
        val events = vt.events()
        val active = gate as? FrameGate.Revealing
        if (active == null) {
            if (!holding) publish()
            return
        }
        active.reveal.observed(now, arrived, events and Native.Prompt != 0)
        settle(now)
    }

    /** End the reveal if it can end, and publish what it was holding — once. */
    private fun settle(now: Long) {
        val active = gate as? FrameGate.Revealing ?: return
        val verdict = active.reveal.decision(now) ?: return
        val (next, shouldPublish) = active.settle(verdict, childAlive = !exited)
        gate = next
        // A repaint counts only for a child that is still there. A respawn whose connect fails
        // writes its own error into the pty and exits; that text, and a repaint that never
        // finished, must not be drawn over the last clean frame — the caller retries instead.
        if (shouldPublish) publish()
        synchronized(revealSignal) { revealSignal.notifyAll() }
    }
}

internal fun decodeTerminalFrame(data: ByteArray): Frame {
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
    return Frame(cells, background, cursor, cursorStyle, cursorBlinking,
        selectionStart, selectionEnd, continuedRows, lastRowWraps)
}
