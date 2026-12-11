package dev.local.ghostterm.core

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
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

/** What a supervisor tells its session about the command it owns. */
data class Supervision(
    val disconnected: Boolean = true,
    val attempt: Int = 0,
    val lastError: String? = null,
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
 * [Supervision.attempt] counts the tries made since the last healthy connection, so 0 means the
 * first retry is still pending and the overlay can name the try it is on. A readiness timeout keeps
 * the overlay up and repeats the reveal instead of the command: the child is fine, the screen is
 * not — and the frame it holds is still the last clean one.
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
) {
    private enum class Phase {
        /** A child is running and the gate is open. Nothing is pending. */
        Connected,

        /** The frame is held, the gate is shut, and the next try is on the ladder. */
        Waiting,

        /** A child is running; the overlay stays up until its screen is ready to reveal. */
        Revealing,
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
        val pending = synchronized(lock) {
            stopped = true
            listOfNotNull(retry, health).also {
                retry = null
                health = null
            }
        }
        pending.forEach(Timer::cancel)
    }

    /** A child left without being asked to. Hold the frame, shut the gate, and line up another try. */
    private fun exited(code: Int) {
        val state = synchronized(lock) {
            if (!live || stopped) return
            hold("exited ($code)")
            Supervision(disconnected = true, attempt = attempt, lastError = lastError)
        }
        report(state)
        waitToRetry()
    }

    /** Called with the lock held: the session is disconnected as of this exit. */
    private fun hold(reason: String) {
        gate.close()
        health?.cancel()
        health = null
        epoch++
        attempt = 0
        lastError = reason
        spawned = false
        phase = Phase.Waiting
        shell.hold()
    }

    /** Arms the ladder for the next try. Called with the child already gone. */
    private fun waitToRetry() {
        val delay = backoff.next()
        synchronized(lock) {
            if (stopped) return
            retry?.cancel()
            retry = timers.after(delay) { retry() }
        }
    }

    /** A try's report and what it has to do next. */
    private class Step(val state: Supervision, val spawned: Boolean)

    /** The ladder says it is time: run the command again, or re-reveal the child already running. */
    private fun retry() {
        val step = synchronized(lock) {
            if (stopped) return
            retry = null
            attempt++
            Step(Supervision(disconnected = true, attempt = attempt, lastError = lastError), spawned)
        }
        report(step.state)
        if (step.spawned) reveal() else respawn()
    }

    private fun respawn() {
        val spawnedIn = synchronized(lock) { ++epoch }
        try {
            shell.restart(::exited)
        } catch (failure: Exception) {
            val state = synchronized(lock) {
                lastError = failure.message ?: "Could not start the command."
                Supervision(disconnected = true, attempt = attempt, lastError = lastError)
            }
            report(state)
            waitToRetry()
            return
        }
        // The new child may already have left, which lined up a try of its own.
        val current = synchronized(lock) {
            if (epoch == spawnedIn) spawned = true
            epoch == spawnedIn
        }
        if (current) reveal()
    }

    /** The child is back; the screen is not. Hold the overlay until it is, then open in one step. */
    private fun reveal() {
        val revealedIn = synchronized(lock) {
            phase = Phase.Revealing
            epoch
        }
        scope.launch {
            // `resync` is the shell's own boundary work — cancel, soft reset, repaint, then wait for
            // the repainted screen — so it blocks until the answer is known. It runs here, off the
            // timer thread, so a slow reveal delays this session and no other.
            val ready = runCatching(shell::resync).getOrNull()?.let { it.ready != Readiness.Timeout } ?: false
            val state = synchronized(lock) {
                if (stopped || epoch != revealedIn) return@synchronized null
                if (ready) {
                    attempt = 0
                    lastError = null
                    phase = Phase.Connected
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
                else -> {
                    gate.reopen()
                    report(state)
                }
            }
        }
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
