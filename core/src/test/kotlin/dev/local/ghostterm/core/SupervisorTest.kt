package dev.local.ghostterm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The retry ladder a supervised command climbs: 0.5 s, doubling to a 10 s cap, and back to the
 * start once a connection has lasted. The clock is the test's, so the ladder costs nothing here.
 */
class SupervisorTest {
    private class FakeShell : Shell {
        var starts = 0
        var restarts = 0
        var resyncs = 0
        var ready = true
        var restartFailure: Exception? = null
        var exitOnRestart: Int? = null
        val holds = mutableListOf<Int>()
        private var exit: ((Int) -> Unit)? = null
        override val frame = MutableStateFlow(Frame(emptyList(), 0, null))
        override val frames = 0L

        override fun start(onExit: (Int) -> Unit) {
            starts++
            exit = onExit
        }

        override fun restart(onExit: (Int) -> Unit) {
            restartFailure?.let { throw it }
            restarts++
            exit = onExit
            exitOnRestart?.let(onExit)
        }

        /** The boundary work, as the pty reports it: what the reveal ended on. */
        override fun resync(): Resync {
            resyncs++
            return Resync(ready = if (ready) Readiness.Idle else Readiness.Timeout)
        }

        override fun hold() {
            holds += 1
        }

        override fun close() = Unit

        fun exit(code: Int) = exit!!.invoke(code)

        override fun send(bytes: ByteArray) = Unit
        override fun key(key: TerminalKey, modifiers: KeyModifiers) = Unit
        override fun paste(text: String) = Unit
        override fun resize(grid: Grid) = Unit
        override fun selectCell(column: Int, row: Int, edit: SelectionEdit) = false
        override fun selectRange(frame: Frame, range: CellRange) = false
        override fun selectionText(): String? = null
        override fun scroll(lines: Int) = Unit
        override fun scrollAt(lines: Int, x: Float, y: Float) = Unit
        override fun tap(x: Float, y: Float, modifiers: KeyModifiers) = false
    }

    private class FakeTimers : Scheduler {
        private inner class Job(val delayMs: Long, val action: () -> Unit) : Timer {
            var cancelled = false
            override fun cancel() {
                cancelled = true
            }
        }

        private val pending = mutableListOf<Job>()
        val fired = mutableListOf<Long>()
        val waiting: Long? get() = pending.firstOrNull { !it.cancelled }?.delayMs

        override fun after(delayMs: Long, action: () -> Unit): Timer = Job(delayMs, action).also { pending += it }

        /** Fires the first timer that was not called off, as the clock reaching it would. */
        fun fire(): Boolean {
            while (true) {
                val job = pending.removeFirstOrNull() ?: return false
                if (job.cancelled) continue
                fired += job.delayMs
                job.action()
                return true
            }
        }
    }

    private val shell = FakeShell()
    private val gate = InputGate()
    private val timers = FakeTimers()
    private val reports = mutableListOf<Supervision>()
    private val supervisor = Supervisor(
        shell = shell,
        gate = gate,
        timers = timers,
        scope = CoroutineScope(Dispatchers.Unconfined),
        report = { reports += it },
    )

    private fun started(): Supervisor = supervisor.also { it.start() }

    @Test
    fun theFirstChildIsTheOpenersAndTheSupervisorTakesOverItsExit() {
        started()

        assertEquals(1, shell.starts)
        assertTrue(gate.isOpen)
        assertTrue(reports.isEmpty())
        assertTrue(shell.holds.isEmpty())

        shell.exit(255)

        assertEquals(listOf(Supervision(disconnected = true, attempt = 0, lastError = "exited (255)")), reports)
        assertEquals(false, gate.isOpen)
        // The frame is frozen from the drop, so a respawn's own failure output cannot be drawn
        // onto the last clean screen the user is still reading.
        assertEquals(1, shell.holds.size)
        assertEquals(500L, timers.waiting)
    }

    @Test
    fun aTrySpawnsResyncsWaitsForAReadyScreenAndOnlyThenOpensTheGate() {
        started()
        shell.exit(255)

        timers.fire()

        assertEquals(1, shell.restarts)
        assertEquals(1, shell.resyncs)
        assertTrue(gate.isOpen)
        assertEquals(
            listOf(
                Supervision(disconnected = true, attempt = 0, lastError = "exited (255)"),
                Supervision(disconnected = true, attempt = 1, lastError = "exited (255)"),
                Supervision(disconnected = false),
            ),
            reports,
        )
    }

    @Test
    fun theLadderDoublesToATenSecondCap() {
        started()

        // Every try succeeds, so nothing resets the ladder: each drop pays the next step of it.
        repeat(7) {
            shell.exit(255)
            timers.fire()
        }

        assertEquals(listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 10_000L, 10_000L), timers.fired)
        assertEquals(7, shell.restarts)
    }

    @Test
    fun aConnectionThatLastsResetsTheLadder() {
        started()

        shell.exit(255)
        timers.fire()
        shell.exit(255)
        timers.fire()
        assertEquals(listOf(500L, 1_000L), timers.fired)

        // Nothing dropped it, so the clock walked into the health check and the ladder started over.
        timers.fire()
        assertEquals(listOf(500L, 1_000L, Supervisor.HEALTHY_RUN_MS), timers.fired)

        shell.exit(255)
        timers.fire()
        assertEquals(listOf(500L, 1_000L, Supervisor.HEALTHY_RUN_MS, 500L), timers.fired)
    }

    @Test
    fun aShutGateSwallowsEveryKeystrokeAndReplaysNoneOnTheWayBack() {
        started()
        val typed = mutableListOf<String>()

        shell.exit(255)
        gate.write { typed += "rm -rf ~" }
        assertEquals(emptyList<String>(), typed)

        timers.fire()

        assertTrue(gate.isOpen)
        assertEquals(emptyList<String>(), typed)
        gate.write { typed += "uptime" }
        assertEquals(listOf("uptime"), typed)
    }

    @Test
    fun aScreenThatNeverComesBackKeepsTheOverlayUpAndTriesTheRevealAgain() {
        shell.ready = false
        started()
        shell.exit(255)

        timers.fire()

        assertEquals(1, shell.restarts)
        assertEquals(1, shell.resyncs)
        assertEquals(false, gate.isOpen)
        assertEquals(Supervision(disconnected = true, attempt = 1, lastError = "The screen did not come back."), reports.last())

        // The child is fine, so the next try reveals the screen again instead of spawning another.
        timers.fire()
        assertEquals(1, shell.restarts)
        assertEquals(2, shell.resyncs)
        assertEquals(Supervision(disconnected = true, attempt = 2, lastError = "The screen did not come back."), reports.last())

        shell.ready = true
        timers.fire()
        assertEquals(Supervision(disconnected = false), reports.last())
        assertTrue(gate.isOpen)
    }

    @Test
    fun aCommandThatCannotStartIsTheLastErrorAndTheNextTryComes() {
        shell.restartFailure = IllegalStateException("Install Alpine first.")
        started()

        shell.exit(255)
        timers.fire()

        assertEquals(Supervision(disconnected = true, attempt = 1, lastError = "Install Alpine first."), reports.last())
        assertEquals(false, gate.isOpen)
        assertEquals(1_000L, timers.waiting)

        shell.restartFailure = null
        timers.fire()

        assertEquals(1, shell.restarts)
        assertEquals(Supervision(disconnected = false), reports.last())
        assertTrue(gate.isOpen)
    }

    @Test
    fun aChildThatLeavesDuringItsOwnSpawnKeepsTheOverlayUpAndClimbsTheLadder() {
        // The child leaving inside the restart has already lined up the next try: there is no screen
        // to reveal, and no second ladder to start.
        started()
        shell.exitOnRestart = 255

        shell.exit(255)
        timers.fire()

        assertEquals(1, shell.restarts)
        assertEquals(0, shell.resyncs)
        assertEquals(false, gate.isOpen)
        assertEquals(Supervision(disconnected = true, attempt = 0, lastError = "exited (255)"), reports.last())
        assertEquals(1_000L, timers.waiting)
    }

    @Test
    fun theUsersCloseCancelsEveryTimerAndEveryTry() {
        started()
        shell.exit(255)

        supervisor.stop()
        val reported = reports.size

        assertEquals(false, timers.fire())
        shell.exit(255)
        assertEquals(reported, reports.size)
        assertEquals(0, shell.restarts)
    }
}
