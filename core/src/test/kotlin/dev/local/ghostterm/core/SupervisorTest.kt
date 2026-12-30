package dev.local.ghostterm.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

        fun exit(code: Int) = requireNotNull(exit).invoke(code)

        override fun send(bytes: ByteArray) = Unit
        override fun key(key: TerminalKey, modifiers: KeyModifiers) = Unit
        override fun paste(text: String) = true
        override fun resize(grid: Grid) = Unit
        override val selection: SessionSelection get() = error("Unexpected selection")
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

    /** The same supervisor over a command whose clean exit is the far end closing the session. */
    private fun reportedEnd(): Supervisor = Supervisor(
        shell = shell,
        gate = gate,
        timers = timers,
        scope = CoroutineScope(Dispatchers.Unconfined),
        report = { reports += it },
        endsOnCleanExit = true,
    ).also { it.start() }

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
        // to reveal, and no second ladder to start. The exit that follows the try is rung one, not
        // a reset, so the overlay has a number to name.
        started()
        shell.exitOnRestart = 255

        shell.exit(255)
        timers.fire()

        assertEquals(1, shell.restarts)
        assertEquals(0, shell.resyncs)
        assertEquals(false, gate.isOpen)
        assertEquals(Supervision(disconnected = true, attempt = 1, lastError = "exited (255)"), reports.last())
        assertEquals(1_000L, timers.waiting)
    }

    @Test
    fun everyFailedTryIsCountedAndOnlyAReconnectStartsItOver() {
        started()
        shell.exitOnRestart = 255

        shell.exit(255)
        assertEquals(0, reports.last().attempt)

        repeat(3) { index ->
            timers.fire()
            assertEquals(index + 1, reports.last().attempt)
            assertEquals(index + 1, shell.restarts)
        }

        // The next try finds a screen: that is the reconnect, and the count starts over there.
        shell.exitOnRestart = null
        timers.fire()

        assertEquals(4, shell.restarts)
        assertEquals(Supervision(disconnected = false), reports.last())

        shell.exit(255)
        assertEquals(Supervision(disconnected = true, attempt = 0, lastError = "exited (255)"), reports.last())
    }

    @Test
    fun aCleanExitIsStillADropForACommandThatCannotTellIt() {
        // nc leaves with status 0 when the link is cut, so a command that has not asked to be read
        // that way keeps the ladder and never claims the session ended.
        started()

        shell.exit(0)

        assertEquals(Supervision(disconnected = true, attempt = 0, lastError = "exited (0)"), reports.single())
        assertEquals(false, gate.isOpen)
        assertEquals(500L, timers.waiting)
    }

    @Test
    fun aTransportThatSaysTheFarEndClosedEndsTheSession() {
        reportedEnd()

        shell.exit(0)

        assertEquals(Supervision(disconnected = false, attempt = 0, exitCode = 0), reports.single())
        assertEquals(false, gate.isOpen)
        // The frame is still held, so the ended session keeps the screen it stopped on.
        assertEquals(1, shell.holds.size)
        assertEquals(0, shell.restarts)
        assertEquals(false, timers.fire())
    }

    @Test
    fun aSessionTheFarEndClosedMidOutageStopsTheLadder() {
        reportedEnd()
        shell.exitOnRestart = 255

        shell.exit(255)
        timers.fire()
        assertEquals(1, reports.last().attempt)

        // The next try connects and the far end closes it: that is an end, not another rung.
        shell.exitOnRestart = 0
        timers.fire()

        assertEquals(Supervision(disconnected = false, attempt = 2, exitCode = 0), reports.last())
        assertEquals(2, shell.restarts)
        assertEquals(false, timers.fire())
        // Held on the drop, on the failed try's exit, and on the end: the frame is never dropped.
        assertEquals(3, shell.holds.size)
    }

    @Test
    fun aCleanExitWhileATryIsBeingReportedEndsTheSessionInsteadOfRevealingIt() {
        // The far end closes while the supervisor is publishing the try: after the ladder decided
        // to re-reveal the child it still believes is there, before the reveal runs. That exit owns
        // the session, so the reveal must not put the overlay back up over it or line up a try.
        val exits = mutableListOf<Supervision>()
        val supervised = Supervisor(
            shell = shell,
            gate = gate,
            timers = timers,
            scope = CoroutineScope(Dispatchers.Unconfined),
            report = { state ->
                exits += state
                if (state.exitCode == null && state.attempt == 2) shell.exit(Supervisor.ENDED_STATUS)
            },
            endsOnCleanExit = true,
        )
        supervised.start()
        shell.ready = false

        shell.exit(255)
        timers.fire()
        assertEquals(1, shell.resyncs)

        timers.fire()

        assertEquals(Supervision(disconnected = false, attempt = 2, exitCode = 0), exits.last())
        // No second reveal: the child it was for is gone, and the session is over.
        assertEquals(1, shell.resyncs)
        assertEquals(false, gate.isOpen)
        assertEquals(false, timers.fire())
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

    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        val pendingCount: Int get() = queue.size
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }
        fun drain() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    @Test
    fun respawnAndRevealRunOffTheTimerThreadOnInjectedIoDispatcher() {
        val io = ManualDispatcher()
        val supervised = Supervisor(
            shell = shell,
            gate = gate,
            timers = timers,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            report = { reports += it },
            ioDispatcher = io,
        )
        supervised.start()
        shell.exit(255)

        // Firing the retry timer must not run blocking restart/resync synchronously.
        assertTrue(timers.fire())
        assertEquals(0, shell.restarts)
        assertEquals(0, shell.resyncs)
        assertEquals(1, io.pendingCount)
        assertFalse(gate.isOpen)

        io.drain()
        assertEquals(1, shell.restarts)
        assertEquals(1, shell.resyncs)
        assertTrue(gate.isOpen)
        assertEquals(Supervision(disconnected = false), reports.last())
    }

    @Test
    fun stopWhileRespawnIsQueuedNeverRestartsTheShell() {
        val io = ManualDispatcher()
        val supervised = Supervisor(
            shell = shell,
            gate = gate,
            timers = timers,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            report = { reports += it },
            ioDispatcher = io,
        )
        supervised.start()
        shell.exit(255)
        assertTrue(timers.fire())
        val reportedBeforeStop = reports.size

        supervised.stop()
        io.drain()

        assertEquals(0, shell.restarts)
        assertEquals(0, shell.resyncs)
        assertFalse(gate.isOpen)
        assertEquals(reportedBeforeStop, reports.size)
        assertFalse(timers.fire())
    }

    @Test
    fun stopDuringBlockingRestartDoesNotRevealOrScheduleRetry() {
        val workers = Executors.newFixedThreadPool(2)
        val io = workers.asCoroutineDispatcher()
        try {
            for (throwOnRestart in listOf(false, true)) {
                val restartEntered = CountDownLatch(1)
                val releaseRestart = CountDownLatch(1)
                val restartFinished = CountDownLatch(1)
                val resyncs = AtomicInteger(0)
                val localReports = mutableListOf<Supervision>()
                val localGate = InputGate()
                val localTimers = FakeTimers()
                val blockingShell = object : Shell {
                    private var exitCb: ((Int) -> Unit)? = null
                    override val frame = MutableStateFlow(Frame(emptyList(), 0, null))
                    override val frames = 0L
                    override val selection: SessionSelection get() = error("unused")
                    override fun start(onExit: (Int) -> Unit) { exitCb = onExit }
                    override fun restart(onExit: (Int) -> Unit) {
                        restartEntered.countDown()
                        try {
                            check(releaseRestart.await(5, TimeUnit.SECONDS))
                            if (throwOnRestart) throw IllegalStateException("closed")
                            exitCb = onExit
                        } finally {
                            restartFinished.countDown()
                        }
                    }
                    override fun resync(): Resync {
                        resyncs.incrementAndGet()
                        return Resync(ready = Readiness.Idle)
                    }
                    override fun hold() = Unit
                    override fun close() = Unit
                    override fun send(bytes: ByteArray) = Unit
                    override fun key(key: TerminalKey, modifiers: KeyModifiers) = Unit
                    override fun paste(text: String) = true
                    override fun resize(grid: Grid) = Unit
                    override fun scroll(lines: Int) = Unit
                    override fun scrollAt(lines: Int, x: Float, y: Float) = Unit
                    override fun tap(x: Float, y: Float, modifiers: KeyModifiers) = false
                    fun exit(code: Int) = requireNotNull(exitCb).invoke(code)
                }

                val supervised = Supervisor(
                    shell = blockingShell,
                    gate = localGate,
                    timers = localTimers,
                    scope = CoroutineScope(SupervisorJob() + io),
                    report = { synchronized(localReports) { localReports += it } },
                )
                supervised.start()
                blockingShell.exit(255)
                assertTrue(localTimers.fire())
                assertTrue(restartEntered.await(5, TimeUnit.SECONDS))

                supervised.stop()
                val countAtStop = synchronized(localReports) { localReports.size }
                releaseRestart.countDown()
                assertTrue(restartFinished.await(5, TimeUnit.SECONDS))
                // Submit a fence on the same 2-thread pool / small settle via direct executor submit
                val drained = CountDownLatch(1)
                workers.execute { drained.countDown() }
                assertTrue(drained.await(5, TimeUnit.SECONDS))

                assertEquals(0, resyncs.get())
                assertFalse(localGate.isOpen)
                assertFalse(localTimers.fire())
                assertEquals(countAtStop, synchronized(localReports) { localReports.size })
            }
        } finally {
            io.close()
            workers.shutdownNow()
        }
    }

    @Test
    fun concurrentDropsRunRestartAndResyncInParallelWithoutBlockingTimerThread() {
        val count = 8
        val workers = Executors.newFixedThreadPool(count)
        val io = workers.asCoroutineDispatcher()
        val restartBarrier = CyclicBarrier(count)
        val resyncBarrier = CyclicBarrier(count)
        val reconnected = CountDownLatch(count)
        val realTimers = ThreadTimers()
        val immediateTimers = object : Scheduler {
            override fun after(delayMs: Long, action: () -> Unit): Timer = realTimers.after(0L, action)
        }
        val scope = CoroutineScope(SupervisorJob() + io)
        val supervisors = mutableListOf<Supervisor>()
        val exits = mutableListOf<(Int) -> Unit>()
        try {
            repeat(count) {
                val localShell = object : Shell {
                    override val frame = MutableStateFlow(Frame(emptyList(), 0, null))
                    override val frames = 0L
                    override val selection: SessionSelection get() = error("unused")
                    override fun start(onExit: (Int) -> Unit) { exits += onExit }
                    override fun restart(onExit: (Int) -> Unit) {
                        restartBarrier.await(5, TimeUnit.SECONDS)
                    }
                    override fun resync(): Resync {
                        resyncBarrier.await(5, TimeUnit.SECONDS)
                        return Resync(ready = Readiness.Idle)
                    }
                    override fun hold() = Unit
                    override fun close() = Unit
                    override fun send(bytes: ByteArray) = Unit
                    override fun key(key: TerminalKey, modifiers: KeyModifiers) = Unit
                    override fun paste(text: String) = true
                    override fun resize(grid: Grid) = Unit
                    override fun scroll(lines: Int) = Unit
                    override fun scrollAt(lines: Int, x: Float, y: Float) = Unit
                    override fun tap(x: Float, y: Float, modifiers: KeyModifiers) = false
                }
                val s = Supervisor(
                    shell = localShell,
                    gate = InputGate(),
                    timers = immediateTimers,
                    scope = scope,
                    report = { state -> if (!state.disconnected && state.exitCode == null) reconnected.countDown() },
                )
                s.start()
                supervisors += s
            }

            // All 8 drop simultaneously: if either restart or resync serialized on the single timer
            // thread, the 8-party CyclicBarrier would deadlock and time out.
            exits.forEach { it(255) }
            assertTrue("All 8 sessions must restart and resync concurrently", reconnected.await(5, TimeUnit.SECONDS))
        } finally {
            supervisors.forEach(Supervisor::stop)
            io.close()
            workers.shutdownNow()
        }
    }

    @Test
    fun cleanExitDuringBlockingResyncImmediatelyCancelsTheRevealJob() {
        val workers = Executors.newFixedThreadPool(1)
        val io = workers.asCoroutineDispatcher()
        val scopeJob = SupervisorJob()
        try {
            val resyncEntered = CountDownLatch(1)
            val resyncInterrupted = CountDownLatch(1)
            val resyncFinished = CountDownLatch(1)
            val neverReleased = CountDownLatch(1)
            val localReports = mutableListOf<Supervision>()
            val localGate = InputGate()
            val localTimers = FakeTimers()
            val blockingShell = object : Shell {
                private var exitCb: ((Int) -> Unit)? = null
                override val frame = MutableStateFlow(Frame(emptyList(), 0, null))
                override val frames = 0L
                override val selection: SessionSelection get() = error("unused")
                override fun start(onExit: (Int) -> Unit) { exitCb = onExit }
                override fun restart(onExit: (Int) -> Unit) { exitCb = onExit }
                override fun resync(): Resync {
                    resyncEntered.countDown()
                    try {
                        neverReleased.await(5, TimeUnit.SECONDS)
                        return Resync(ready = Readiness.Timeout)
                    } catch (interrupted: InterruptedException) {
                        resyncInterrupted.countDown()
                        throw interrupted
                    } finally {
                        resyncFinished.countDown()
                    }
                }
                override fun hold() = Unit
                override fun close() = Unit
                override fun send(bytes: ByteArray) = Unit
                override fun key(key: TerminalKey, modifiers: KeyModifiers) = Unit
                override fun paste(text: String) = true
                override fun resize(grid: Grid) = Unit
                override fun scroll(lines: Int) = Unit
                override fun scrollAt(lines: Int, x: Float, y: Float) = Unit
                override fun tap(x: Float, y: Float, modifiers: KeyModifiers) = false
                fun exit(code: Int) = requireNotNull(exitCb).invoke(code)
            }

            val supervised = Supervisor(
                shell = blockingShell,
                gate = localGate,
                timers = localTimers,
                scope = CoroutineScope(scopeJob + io),
                report = { synchronized(localReports) { localReports += it } },
                endsOnCleanExit = true,
            )
            supervised.start()
            blockingShell.exit(255)
            assertTrue(localTimers.fire())
            assertTrue(resyncEntered.await(5, TimeUnit.SECONDS))

            blockingShell.exit(Supervisor.ENDED_STATUS)

            assertTrue("end() must interrupt in-flight resync immediately", resyncInterrupted.await(2, TimeUnit.SECONDS))
            assertTrue("in-flight reveal job must finish promptly", resyncFinished.await(2, TimeUnit.SECONDS))
            val drained = CountDownLatch(1)
            workers.execute { drained.countDown() }
            assertTrue(drained.await(2, TimeUnit.SECONDS))

            assertTrue("ended supervisor must not leak child jobs", scopeJob.children.none())
            assertFalse(localGate.isOpen)
            assertFalse(localTimers.fire())
            assertEquals(
                Supervision(disconnected = false, attempt = 1, exitCode = Supervisor.ENDED_STATUS),
                synchronized(localReports) { localReports.last() },
            )
        } finally {
            scopeJob.cancel()
            io.close()
            workers.shutdownNow()
        }
    }

    @Test
    fun exitDuringRevealTimeoutReportDoesNotSkipBackoffOrArmDuplicateTimer() {
        var triggeredExit = false
        val supervised = Supervisor(
            shell = shell,
            gate = gate,
            timers = timers,
            scope = CoroutineScope(Dispatchers.Unconfined),
            report = { state ->
                reports += state
                if (!triggeredExit && state.disconnected && state.lastError == "The screen did not come back.") {
                    triggeredExit = true
                    shell.exit(255)
                }
            },
        )
        shell.ready = false
        supervised.start()

        shell.exit(255)
        assertEquals(500L, timers.waiting)

        // First retry spawns and resync times out; during that timeout report, the child exits
        // and arms the 1_000 ms retry timer. Returning from report() must not arm a second timer
        // or consume the 2_000 ms backoff rung.
        assertTrue(timers.fire())
        assertTrue(triggeredExit)
        assertEquals(1, shell.restarts)
        assertEquals(1, shell.resyncs)
        assertEquals(1_000L, timers.waiting)
        assertEquals(Supervision(disconnected = true, attempt = 1, lastError = "exited (255)"), reports.last())

        // The armed 1_000 ms timer respawns the exited child and reconnects without skipping 1_000 ms
        // or leaving any duplicate retry timer pending behind it.
        shell.ready = true
        assertTrue(timers.fire())
        assertEquals(listOf(500L, 1_000L), timers.fired)
        assertEquals(2, shell.restarts)
        assertEquals(2, shell.resyncs)
        assertTrue(gate.isOpen)
        assertEquals(Supervision(disconnected = false), reports.last())
        assertEquals(Supervisor.HEALTHY_RUN_MS, timers.waiting)
    }
}
