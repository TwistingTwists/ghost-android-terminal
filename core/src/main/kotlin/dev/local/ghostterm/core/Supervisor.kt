package dev.local.ghostterm.core

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * One-shot timers: everything a supervisor needs from time.
 *
 * The seam exists so the retry ladder can be tested against a clock the test moves by hand,
 * instead of one that costs the wall-clock seconds the ladder is made of.
 */
interface Scheduler {
    /** Runs [action] once, [delayMs] from now. Cancelling the returned [Timer] calls it off. */
    fun after(delayMs: Long, action: () -> Unit): Timer
}

/** A scheduled call that has not run yet. Cancelling it twice, or after it ran, does nothing. */
fun interface Timer {
    fun cancel()
}

/** The real one: one daemon thread for every session's timers. */
class ThreadTimers : Scheduler {
    private val executor = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "session-timer").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    override fun after(delayMs: Long, action: () -> Unit): Timer {
        val future = executor.schedule(action, delayMs, TimeUnit.MILLISECONDS)
        return Timer { future.cancel(false) }
    }
}

/**
 * What a supervisor tells its session about the command it owns.
 *
 * [exitCode] is set only when the command said the session is over rather than unreachable: it is
 * the status the session records, and nothing is started again after it.
 */
data class Supervision(
    val disconnected: Boolean = true,
    val attempt: Int = 0,
    val lastError: String? = null,
    val exitCode: Int? = null,
)

/**
 * Keeps a [SessionMode.Supervised] command running for as long as the user has the session open.
 *
 * The first child is the opener's. From the moment it leaves, this owns the session: the engine
 * holds the last clean frame, the input gate shuts, and the command runs again on that same engine
 * with backoff — 0.5 s doubling to a 10 s cap, and back to 0.5 s once a connection has lasted
 * [healthy]. Each try is a fresh spawn, then a [Shell.resync], then the readiness wait; only when the
 * screen is ready does the gate reopen, in one step. Nothing typed while the gate was shut is
 * replayed, because answering a question the user never saw is worse than losing the keystroke.
 *
 * [Supervision.attempt] counts the tries made since the last screen came back, so 0 means the
 * first retry is still pending and the overlay can name the try it is on. It is reset by a
 * reconnect, never by a child leaving: a ladder that keeps failing reads 1, 2, 3… rather than
 * starting over on every exit. A readiness timeout keeps the overlay up and repeats the reveal
 * instead of the command: the child is fine, the screen is not — and the frame it holds is still
 * the last clean one.
 *
 * A command that [endsOnCleanExit] can also say the session itself is over: a status of
 * [ENDED_STATUS] is the far end closing it, not a link that failed, so the session ends where a
 * one-shot's does — the gate shut, the frame held, and nothing started again.
 *
 * `report` runs under the supervisor's lock, so it must report and return — never call back in.
 */
internal class Supervisor(
    private val shell: Shell,
    private val gate: InputGate,
    private val timers: Scheduler,
    private val scope: CoroutineScope,
    private val report: (Supervision) -> Unit,
    private val healthy: Long = HEALTHY_RUN_MS,
    /** The command's clean status is the far end closing the session; see [SessionCommand.reportsEndedSession]. */
    private val endsOnCleanExit: Boolean = false,
    private val ioDispatcher: CoroutineDispatcher? = null,
) {
    private enum class Phase {
        /** A child is running and the gate is open. Nothing is pending. */
        Connected,

        /** The frame is held, the gate is shut, and the next try is on the ladder. */
        Waiting,

        /** A child is running; the overlay stays up until its screen is ready to reveal. */
        Revealing,

        /** The command said the session is over: the frame is held and nothing runs again. */
        Ended,
    }

    private val lock = Any()
    private val backoff = Backoff()

    private var live = false
    private var stopped = false
    private var phase = Phase.Waiting
    private var attempt = 0
    private var lastError: String? = null

    /** A child this supervisor started is running, so the next try re-reveals it instead of spawning. */
    private var spawned = false

    /** Bumped by every spawn and every exit, so a late readiness answer lands in the wrong epoch. */
    private var epoch = 0
    private var retry: Timer? = null
    private var health: Timer? = null
    private var work: Job? = null

    /** The child the opener spawned is about to run; from here every exit is a drop to recover. */
    fun start() {
        synchronized(lock) {
            check(!live && !stopped) { "This supervisor has already started." }
            live = true
            phase = Phase.Connected
        }
        shell.start(::exited)
    }

    /** The user closed the session: nothing more is started, and a timer already in flight is void. */
    fun stop() {
        var inFlight: Job? = null
        val pending = synchronized(lock) {
            stopped = true
            inFlight = work
            work = null
            listOfNotNull(retry, health).also {
                retry = null
                health = null
            }
        }
        inFlight?.cancel()
        pending.forEach(Timer::cancel)
    }

    /**
     * A child left without being asked to. Hold the frame, shut the gate, and line up another try —
     * unless the command said its clean status is the far end closing the session, which ends it.
     */
    private fun exited(code: Int) {
        val state = synchronized(lock) {
            if (!live || stopped || phase == Phase.Ended) return
            if (endsOnCleanExit && code == ENDED_STATUS) {
                end()
                Supervision(disconnected = false, attempt = attempt, exitCode = code)
            } else {
                hold("exited ($code)")
                Supervision(disconnected = true, attempt = attempt, lastError = lastError)
            }
        }
        report(state)
        if (state.exitCode == null) waitToRetry()
    }

    /**
     * Called with the lock held: the session is disconnected as of this exit.
     *
     * The attempt count stays: it belongs to the ladder, and this exit is one more rung of it. Only
     * a reconnect resets it, so an outage the overlay is naming keeps climbing.
     */
    private fun hold(reason: String) {
        gate.close()
        health?.cancel()
        health = null
        epoch++
        lastError = reason
        spawned = false
        phase = Phase.Waiting
        shell.hold()
    }

    /**
     * Called with the lock held: the command said the far end closed the session. The gate shuts,
     * the frame stays, and nothing is started again: a new session is the user's decision.
     */
    private fun end() {
        gate.close()
        retry?.cancel()
        retry = null
        health?.cancel()
        health = null
        epoch++
        spawned = false
        lastError = null
        phase = Phase.Ended
        shell.hold()
    }

    /**
     * Arms the ladder for the next try. Called with the child already gone.
     *
     * The step is taken under the lock because the ladder is shared with the exit path and the
     * health timer: two callers that both took a step would skip one, and `reset` on the health
     * timer runs on the same field.
     */
    private fun waitToRetry() {
        synchronized(lock) {
            if (stopped || phase == Phase.Ended) return
            val delay = backoff.next()
            retry?.cancel()
            retry = timers.after(delay) { retry() }
        }
    }

    /** A try's report, what it has to do next, and the child it is for. */
    private class Step(val state: Supervision, val spawned: Boolean, val epoch: Int)

    /** The ladder says it is time: run the command again, or re-reveal the child already running. */
    private fun retry() {
        val step = synchronized(lock) {
            if (stopped || phase == Phase.Ended) return
            retry = null
            attempt++
            Step(Supervision(disconnected = true, attempt = attempt, lastError = lastError), spawned, epoch)
        }
        report(step.state)
        if (step.spawned) reveal(step.epoch) else respawn(step.epoch)
    }

    private fun respawn(expected: Int) {
        synchronized(lock) {
            if (stopped || phase == Phase.Ended || epoch != expected) return
        }
        launchIo {
            val spawnedIn = synchronized(lock) {
                if (stopped || phase == Phase.Ended || epoch != expected) return@launchIo
                ++epoch
            }
            try {
                shell.restart(::exited)
            } catch (failure: Exception) {
                val state = synchronized(lock) {
                    if (stopped || phase == Phase.Ended || epoch != spawnedIn) return@synchronized null
                    lastError = failure.message ?: "Could not start the command."
                    Supervision(disconnected = true, attempt = attempt, lastError = lastError)
                }
                if (state != null) {
                    report(state)
                    waitToRetry()
                }
                return@launchIo
            }
            // The new child may already have left, which lined up a try of its own.
            val current = synchronized(lock) {
                if (stopped || phase == Phase.Ended || epoch != spawnedIn) return@synchronized false
                spawned = true
                phase = Phase.Revealing
                true
            }
            if (current) runReveal(spawnedIn)
        }
    }

    /**
     * The child is back; the screen is not. Hold the overlay until it is, then open in one step.
     *
     * [expected] is the epoch the child this reveal is for was spawned in. A reveal that runs after
     * that child has left — the far end closed the session, or it dropped again — has nothing to
     * say about the screen, and saying it would be worse than quiet: it would put the overlay back
     * up over a session a later exit has already settled, and line up a try of its own.
     */
    private fun reveal(expected: Int) {
        val revealedIn = synchronized(lock) {
            if (stopped || phase == Phase.Ended || epoch != expected) return
            phase = Phase.Revealing
            epoch
        }
        launchIo { runReveal(revealedIn) }
    }

    private fun runReveal(revealedIn: Int) {
        // `resync` is the shell's own boundary work — cancel, soft reset, repaint, then wait for
        // the repainted screen — so it blocks until the answer is known. It runs here, off the
        // timer thread and off Dispatchers.Default, so a slow reveal delays this session and no other.
        val ready = runCatching(shell::resync).getOrNull()?.let { it.ready != Readiness.Timeout } ?: false
        val state = synchronized(lock) {
            if (stopped || phase == Phase.Ended || epoch != revealedIn) return@synchronized null
            if (ready) {
                attempt = 0
                lastError = null
                phase = Phase.Connected
                gate.reopen()
                armHealth()
            } else {
                lastError = "The screen did not come back."
                phase = Phase.Waiting
            }
            Supervision(disconnected = !ready, attempt = attempt, lastError = lastError)
        }
        when {
            state == null -> Unit
            state.disconnected -> {
                report(state)
                waitToRetry()
            }
            else -> report(state)
        }
    }

    private fun launchIo(block: suspend CoroutineScope.() -> Unit) {
        val context = ioDispatcher ?: EmptyCoroutineContext
        val launched = scope.launch(context, block = block)
        val cancel = synchronized(lock) {
            if (stopped) true else {
                work = launched
                false
            }
        }
        if (cancel) launched.cancel()
    }

    /** A connection that lasts [healthy] is healthy: the next drop starts the ladder over. */
    private fun armHealth() {
        health?.cancel()
        health = timers.after(healthy) {
            synchronized(lock) { if (!stopped && phase == Phase.Connected) backoff.reset() }
        }
    }

    companion object {
        /** A connection that lives this long resets the retry ladder. */
        const val HEALTHY_RUN_MS = 5_000L

        /**
         * The status a command that [endsOnCleanExit] leaves to say the far end closed the session,
         * the way ssh leaves with the remote program's status and with 255 for a failed link.
         */
        const val ENDED_STATUS = 0
    }
}

/**
 * Retry spacing for a supervised command: 0.5 s, then doubling to a 10 s cap, and back to the start
 * once a connection has lasted.
 */
internal class Backoff(private val first: Long = FIRST, private val cap: Long = CAP) {
    private var waiting = first

    /** The wait before the next try; the one after it is twice as long, up to [cap]. */
    fun next(): Long = waiting.also { waiting = (it * 2).coerceAtMost(cap) }

    fun reset() {
        waiting = first
    }

    companion object {
        const val FIRST = 500L
        const val CAP = 10_000L
    }
}
