package dev.local.ghostterm.runtime

import java.io.File
import dev.local.ghostterm.core.Foreground
import dev.local.ghostterm.core.LocalHistory
import dev.local.ghostterm.core.ReadingPage
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.GuardedSelection
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.ParserState
import dev.local.ghostterm.core.RESYNC_TIMEOUT_MS
import dev.local.ghostterm.core.Readiness
import dev.local.ghostterm.core.Resync
import dev.local.ghostterm.core.SessionCommand
import dev.local.ghostterm.core.Shell
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.vt.LiveVt
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class RepaintBoundary(val time: Long, val flags: Int)

/**
 * Child process and pump ownership for [PtyShell].
 *
 * ```
 *   Created --[start(wakeFd)]--> Running(wakeFd) --[finish()]--> Exited --[restart()]--> Spawning
 *      |                             |                             |                        |
 *   [stop()]                      [stop()]                      [stop()]                 [stop()]
 *      |                             v                             |                        |
 *      |                     Stopping(wakeFd) --[finish()]---------+------------------------+
 *      |                                                           v                        |
 *      +------------------------------------------------------> Destroyed <-----------------+
 *                                                                  ^
 *   Spawning --[spawn ok]--> Created   Spawning --[spawn failed]--> Exited
 * ```
 *
 * `wakeFd` is opened before entering [Running] and lives only in [Running] and [Stopping].
 * A running pump owns cleanup and closes `wakeFd` once on [finish]. Only an exited child can restart.
 */
internal sealed interface PtyPhase {
    data object Created : PtyPhase
    data class Running(val wakeFd: Int) : PtyPhase
    data object Exited : PtyPhase
    data object Spawning : PtyPhase
    data class Stopping(val wakeFd: Int) : PtyPhase
    data object Destroyed : PtyPhase

    fun start(wakeFd: Int): Running {
        check(this == Created) { "Cannot start a $this terminal" }
        return Running(wakeFd)
    }

    fun restart(): PtyPhase {
        check(this == Exited) { "This session has ended." }
        return Spawning
    }

    fun finish(): PtyPhase = when (this) {
        is Running -> Exited
        is Stopping -> Destroyed
        else -> error("No pump to finish")
    }

    fun stop(): PtyPhase = when (this) {
        is Running -> Stopping(wakeFd)
        is Stopping -> this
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

/**
 * Coalesces sustained PTY bursts to ~60 Hz while keeping interactive output immediate.
 *
 * ```
 *   Idle --[onData / published]--> Cooldown(publishedAtNs, quietFlushUsed)
 *     ^                              |   ^                          |
 *     |                       [onData within window]                |
 *     |                              v   | [shouldFlush / onData >= frameIntervalNs]
 *     +---------[clear()]-------- Pending(publishedAtNs, lastDataNs, quietFlushUsed)
 * ```
 *
 * - Output arriving in [State.Idle] or after an idle gap (>= [frameIntervalNs]) publishes immediately (0 ms).
 * - Follow-up output within the frame window enters [State.Pending]; if the PTY then goes quiet
 *   for [quietFlushNs] (e.g. a 2-chunk TUI redraw), one trailing flush publishes without waiting
 *   for the full 16 ms frame interval.
 * - Sustained bursts never go quiet long enough to trigger the quiet flush, so they publish at
 *   most once per [frameIntervalNs] (~60 Hz) and flush promptly when the burst ends or hits EOF.
 */
internal class FramePacer(
    private val frameIntervalNs: Long = FRAME_INTERVAL_NS,
    private val quietFlushNs: Long = QUIET_FLUSH_NS,
) {
    private sealed interface State {
        data object Idle : State
        data class Cooldown(val publishedAtNs: Long, val quietFlushUsed: Boolean) : State
        data class Pending(val publishedAtNs: Long, val lastDataNs: Long, val quietFlushUsed: Boolean) : State
    }

    private var state: State = State.Idle
    val dirty: Boolean get() = state is State.Pending

    fun published(now: Long, quietFlush: Boolean = false) {
        state = State.Cooldown(publishedAtNs = now, quietFlushUsed = quietFlush)
    }

    fun clear() {
        state = State.Idle
    }

    /** Record newly parsed bytes; returns true when the caller should publish immediately. */
    fun onData(now: Long): Boolean = when (val current = state) {
        State.Idle -> {
            published(now, quietFlush = false)
            true
        }
        is State.Cooldown -> {
            if (now - current.publishedAtNs >= frameIntervalNs) {
                published(now, quietFlush = false)
                true
            } else {
                state = State.Pending(current.publishedAtNs, now, current.quietFlushUsed)
                false
            }
        }
        is State.Pending -> {
            if (now - current.publishedAtNs >= frameIntervalNs) {
                published(now, quietFlush = false)
                true
            } else {
                state = current.copy(lastDataNs = now)
                false
            }
        }
    }

    /** Returns true when a suppressed dirty frame is due for publication now. */
    fun shouldFlush(now: Long): Boolean {
        val pending = state as? State.Pending ?: return false
        if (now - pending.publishedAtNs >= frameIntervalNs) {
            published(now, quietFlush = false)
            return true
        }
        if (!pending.quietFlushUsed && now - pending.lastDataNs >= quietFlushNs) {
            published(now, quietFlush = true)
            return true
        }
        return false
    }

    /** Milliseconds until the next deferred flush, or -1 if no flush is pending. */
    fun pollTimeoutMs(now: Long): Int {
        val pending = state as? State.Pending ?: return -1
        val frameLeft = frameIntervalNs - (now - pending.publishedAtNs)
        val quietLeft = if (!pending.quietFlushUsed) quietFlushNs - (now - pending.lastDataNs) else Long.MAX_VALUE
        val waitNs = minOf(frameLeft, quietLeft)
        if (waitNs <= 0L) return 0
        return ((waitNs + 999_999L) / 1_000_000L).toInt().coerceAtLeast(1)
    }

    companion object {
        const val FRAME_INTERVAL_NS = 16_000_000L
        const val QUIET_FLUSH_NS = 2_000_000L
    }
}

private const val CONSUME_MORE = 2
private const val REVEAL_POLL_MS = 33

/** Low-level PTY descriptor operations; injected so pump pacing and lock races are JVM-testable. */
internal interface PtyIo {
    fun spawn(command: SessionCommand, grid: Grid): Pair<Int, Int>
    fun openWakeFd(): Int
    fun wakePump(wakeFd: Int)
    fun closeWakeFd(wakeFd: Int)
    fun pump(master: Int, wakeFd: Int, timeoutMs: Int): Int
    fun writeFd(fd: Int, bytes: ByteArray)
    fun stopProcess(pid: Int)
    fun reap(fd: Int, pid: Int, stop: Boolean): Int
    fun nanoTime(): Long = System.nanoTime()
    fun encodePaste(bytes: ByteArray, bracketed: Boolean): ByteArray = PasteNative.pasteEncode(bytes, bracketed)
}

private object NativePtyIo : PtyIo {
    override fun spawn(command: SessionCommand, grid: Grid): Pair<Int, Int> {
        val environment = command.variables.map { "${it.key}=${it.value}" }.toTypedArray()
        val (fd, pid) = Native.spawn(command.argv.toTypedArray(), environment, grid.columns, grid.rows)
        return fd to pid
    }

    override fun openWakeFd(): Int = Native.openWakeFd()
    override fun wakePump(wakeFd: Int) = Native.wakePump(wakeFd)
    override fun closeWakeFd(wakeFd: Int) = Native.closeWakeFd(wakeFd)
    override fun pump(master: Int, wakeFd: Int, timeoutMs: Int): Int = Native.pump(master, wakeFd, timeoutMs)
    override fun writeFd(fd: Int, bytes: ByteArray) = PtyNative.writeFd(fd, bytes)
    override fun stopProcess(pid: Int) = PtyNative.stopProcess(pid)
    override fun reap(fd: Int, pid: Int, stop: Boolean): Int = Native.reap(fd, pid, stop)
}

/**
 * Owns PTY descriptor I/O, outgoing write serialization, descriptor retirement, and burst frame
 * pacing for [PtyShell]. Keeping writes on a dedicated monitor prevents paste self-deadlock with
 * the pump thread while guaranteeing no descriptor is closed while a write is in flight.
 */
private class PtyChannel(private val io: PtyIo) {
    private val writeLock = Any()
    private val pacer = FramePacer()

    fun now(): Long = io.nanoTime()
    fun spawn(command: SessionCommand, grid: Grid): Pair<Int, Int> = io.spawn(command, grid)
    fun openWake(): Int = io.openWakeFd()
    fun wake(wakeFd: Int) = io.wakePump(wakeFd)
    fun closeWake(wakeFd: Int) = io.closeWakeFd(wakeFd)
    fun encodePaste(bytes: ByteArray, bracketed: Boolean): ByteArray = io.encodePaste(bytes, bracketed)
    fun clearPace() = pacer.clear()
    fun markPublished() = pacer.published(io.nanoTime())
    fun onData(now: Long): Boolean = pacer.onData(now)
    fun shouldFlush(now: Long): Boolean = pacer.shouldFlush(now)
    fun pollTimeoutMs(now: Long): Int = pacer.pollTimeoutMs(now)

    inline fun <T> serializedWrite(action: () -> T): T = synchronized(writeLock) { action() }
    fun write(fd: Int, bytes: ByteArray) = io.writeFd(fd, bytes)

    /** Reaps a freshly spawned child that was never published to [PtyShell.fd]. */
    fun reapAbandoned(childFd: Int, childPid: Int): Int = io.reap(childFd, childPid, true)

    /** Stop the child (if forced), wait for any in-flight write to finish, then reap and close fd. */
    fun retire(childFd: Int, childPid: Int, forced: Boolean): Int {
        if (forced) io.stopProcess(childPid)
        synchronized(writeLock) {}
        return io.reap(childFd, childPid, forced)
    }

    /** Polls until bytes are readable, flushing due frames on timeout; returns false to stop. */
    fun pollUntilReadable(
        fd: Int,
        wakeFd: Int,
        nextTimeout: () -> Int?,
        isStopping: () -> Boolean,
        onTimeout: () -> Unit,
        onError: () -> Unit,
    ): Boolean {
        while (true) {
            val timeout = nextTimeout() ?: return false
            val ready = io.pump(fd, wakeFd, timeout)
            if (isStopping()) return false
            if (ready > 0) return true
            if (ready < 0) {
                onError()
                return false
            }
            onTimeout()
        }
    }
}

internal class PtyShell internal constructor(
    private val command: SessionCommand,
    private var fd: Int,
    private var pid: Int,
    private val vt: LiveVt,
    @Volatile private var grid: Grid,
    io: PtyIo = NativePtyIo,
) : Shell {
    // Strict lock hierarchy: channel.writeLock -> lock -> vt -> revealSignal (notify only).
    private val channel = PtyChannel(io)
    private val lock = Any()
    @Volatile private var phase: PtyPhase = PtyPhase.Created
    private val stopping get() = phase is PtyPhase.Stopping || phase == PtyPhase.Destroyed
    private val exited get() = phase == PtyPhase.Exited || phase == PtyPhase.Spawning
    @Volatile private var gate: FrameGate = FrameGate.Live()
    private val revealSignal = Object()
    private val holding get() = gate.holding
    /** Bumped by every publish, so a caller can count the updates a repaint caused. */
    @Volatile override var frames = 0L
        private set
    private val latest = MutableStateFlow(Frame(emptyList(), 0xff101214.toInt(), null))
    override val frame = latest.asStateFlow()

    override val selection = GuardedSelection(
        lock = lock,
        onScreen = { if (vt.isOpen && !stopping) latest.value else null },
        apply = { column, row, edit -> vt.isOpen && !stopping && vt.selectCell(column, row, edit) },
        applyRange = { range -> vt.isOpen && !stopping && vt.selectRange(range) },
        readText = { if (vt.isOpen && !stopping) vt.selectionText() else null },
        publish = { publishFrame() },
        adjustBounds = { left, right -> vt.isOpen && !stopping && vt.adjustBounds(left, right) },
    )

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
            val (fd, pid) = NativePtyIo.spawn(command, grid)
            return try {
                PtyShell(command, fd, pid, LiveVt.open(fd, grid, NativeVtBackend), grid)
            } catch (failure: Exception) {
                NativePtyIo.reap(fd, pid, true)
                throw failure
            }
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
            check(phase == PtyPhase.Created) { "Cannot start a $phase terminal" }
            val wakeFd = channel.openWake()
            val running = phase.start(wakeFd)
            // Do not charge the frame pacer for the initial empty frame so the child's first
            // output (e.g. shell prompt) publishes immediately without waiting for a quiet flush.
            if (!holding) publish(recordPacer = false)
            var started = false
            try {
                thread(name = "terminal-$pid", isDaemon = true) { pumpLoop(wakeFd, onExit) }
                started = true
            } finally {
                if (!started) channel.closeWake(wakeFd)
            }
            phase = running
        }
    }

    private fun pumpLoop(wakeFd: Int, onExit: (Int) -> Unit) {
        try {
            var continueDrain = false
            while (true) {
                if (!continueDrain && !channel.pollUntilReadable(
                        fd = fd,
                        wakeFd = wakeFd,
                        nextTimeout = {
                            synchronized(lock) {
                                if (stopping) return@synchronized null
                                val now = channel.now()
                                when {
                                    gate is FrameGate.Revealing -> REVEAL_POLL_MS
                                    !holding && channel.shouldFlush(now) -> { publish(recordPacer = false); -1 }
                                    !holding -> channel.pollTimeoutMs(now)
                                    else -> -1
                                }
                            }
                        },
                        isStopping = { stopping },
                        onTimeout = {
                            synchronized(lock) {
                                val now = channel.now()
                                if (gate is FrameGate.Revealing) settle(now)
                                else if (!holding && channel.shouldFlush(now)) publish(recordPacer = false)
                            }
                        },
                        onError = { synchronized(lock) { drew(arrived = false, eof = true) } },
                    )
                ) break
                val count = synchronized(lock) {
                    if (stopping) return@synchronized -2
                    val result = vt.consume()
                    if (result < 0) drew(arrived = false, eof = true)
                    else if (result > 0) drew(arrived = true, eof = false)
                    result
                }
                if (count < 0) break
                continueDrain = count == CONSUME_MORE
                if (continueDrain) Thread.yield()
            }
        } finally {
            val (childFd, childPid, forced) = synchronized(lock) {
                channel.closeWake(wakeFd)
                val currentFd = fd
                val currentPid = pid
                phase = phase.finish()
                val destroyed = phase == PtyPhase.Destroyed
                if (destroyed) destroyEngine() else vt.detach()
                Triple(currentFd, currentPid, destroyed)
            }
            synchronized(revealSignal) { revealSignal.notifyAll() }
            onExit(channel.retire(childFd, childPid, forced))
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
        val reapNow = synchronized(lock) {
            val old = phase
            phase = old.stop()
            if (old is PtyPhase.Running) channel.wake(old.wakeFd)
            selection.invalidate()
            if (phase == PtyPhase.Destroyed && vt.isOpen) {
                destroyEngine()
                if (old == PtyPhase.Created) fd to pid else null
            } else null
        }
        synchronized(revealSignal) { revealSignal.notifyAll() }
        if (reapNow != null) channel.retire(reapNow.first, reapNow.second, forced = true)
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
            channel.spawn(command, size)
        } catch (failure: Exception) {
            synchronized(lock) { if (phase == PtyPhase.Spawning) phase = PtyPhase.Exited }
            throw failure
        }
        synchronized(lock) {
            if (stopping) {
                channel.reapAbandoned(newFd, newPid)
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
        selection.invalidate()
        vt.close()
    }

    override fun send(bytes: ByteArray) {
        require(bytes.size <= 65_536) { "Send up to 64 KiB at a time." }
        channel.serializedWrite {
            val targetFd = synchronized(lock) {
                check(vt.isOpen && !stopping) { "This session has ended." }
                if (exited) return
                fd
            }
            channel.write(targetFd, bytes)
        }
    }

    /**
     * Input reaches the pty only while the child is there. Once it has exited the engine keeps the
     * frame but nothing is written: what the user types is dropped, never queued for a shell that
     * is not the one they were typing at.
     */
    override fun key(key: TerminalKey, modifiers: KeyModifiers) = channel.serializedWrite {
        synchronized(lock) {
            check(vt.isOpen && !stopping) { "This session has ended." }
            if (!exited) vt.key(key, modifiers)
        }
    }

    override fun paste(text: String): Boolean = channel.serializedWrite {
        val (targetFd, bracketed) = synchronized(lock) {
            if (!vt.isOpen || stopping || exited) return false
            fd to vt.bracketedPaste()
        }
        val payload = pastePayload(text, bracketed, channel::encodePaste)
        require(payload.size <= 65_536) { "Send up to 64 KiB at a time." }
        if (stopping || exited) return false
        channel.write(targetFd, payload)
        true
    }

    override fun resize(grid: Grid) {
        if (grid == this.grid) return
        synchronized(lock) {
            if (this.grid != grid && vt.isOpen && !stopping && !exited) {
                this.grid = grid
                selection.invalidate()
                vt.resize(grid)
                publish()
            }
        }
    }

    /**
     * Freezes the frame until a [resync] reveals a repainted one: bytes from the pty are still
     * parsed, and none of them are drawn. A dropped transport's child writes its own failure into
     * that pty, and that text must not land on the screen the user is still reading.
     */
    override fun hold() = synchronized(lock) {
        if (!holding) history.freeze()
        channel.clearPace()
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
            waited = (channel.now() - armed) / 1_000_000,
            scanned = counters[0],
            written = counters[1],
        )
    }

    /** Called with the lock held: the reconnect boundary, and the reveal that holds the frame for it. */
    private fun armBoundary(fromRestart: Boolean): FrameGate.Revealing {
        selection.invalidate()
        channel.clearPace()
        val now = channel.now()
        val boundary = RepaintBoundary(now, if (vt.isOpen) vt.resync() else 0)
        return gate.arm(Reveal(now), boundary, fromRestart).also {
            gate = it
            (phase as? PtyPhase.Running)?.let { running -> channel.wake(running.wakeFd) }
        }
    }

    /** Wait for the reveal [resync] armed to publish the repainted screen, then read the counters. */
    private fun await(armedAt: Long): LongArray {
        val deadline = armedAt + RESYNC_TIMEOUT_MS * 1_000_000L + 250_000_000L
        synchronized(revealSignal) {
            while (gate is FrameGate.Revealing && !stopping && !exited) {
                val left = (deadline - channel.now()) / 1_000_000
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

    // A held or revealing frame is drawn in the new colours when its gate opens.
    override fun repaint() = synchronized(lock) {
        if (vt.isOpen && !stopping && gate is FrameGate.Live) publish(recordPacer = false)
    }

    override fun previewHistory(expected: Frame, lines: Int): Frame? = synchronized(lock) {
        if (stopping || gate !is FrameGate.Live || latest.value !== expected) return null
        vt.moveHistory(expected, lines, commit = false)
    }

    override fun moveHistory(expected: Frame, lines: Int, allowed: () -> Boolean): Frame? = synchronized(lock) {
        if (stopping || gate !is FrameGate.Live || latest.value !== expected || !allowed()) return null
        val moved = vt.moveHistory(expected, lines) ?: return null
        if (moved !== expected) {
            frames++
            latest.value = moved
            selection.observe(moved)
        }
        latest.value
    }

    override fun scrollAt(lines: Int, x: Float, y: Float) = synchronized(lock) {
        if (lines == 0 || !vt.isOpen || stopping) return@synchronized
        if (!exited && !holding && vt.scrollInput(lines, x, y)) return@synchronized
        scroll(lines)
    }

    override fun tap(x: Float, y: Float, modifiers: KeyModifiers): Boolean = synchronized(lock) {
        vt.isOpen && !stopping && !exited && !holding && vt.tapInput(x, y, modifiers)
    }

    private fun publishFrame(): Frame? {
        val next = vt.frame() ?: return null
        frames += 1
        latest.value = next
        return next
    }

    private fun publish(recordPacer: Boolean = true) {
        val next = publishFrame() ?: return
        if (recordPacer) channel.markPublished()
        selection.observe(next)
    }

    /** A consume() drew: draw it, unless the frame is held or rate-limited during a burst. */
    private fun drew(arrived: Boolean, eof: Boolean) {
        val now = channel.now()
        val events = vt.events()
        val active = gate as? FrameGate.Revealing
        if (active == null) {
            if (holding) return
            if (eof) {
                publish()
            } else if (arrived && channel.onData(now)) {
                publish(recordPacer = false)
            }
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
