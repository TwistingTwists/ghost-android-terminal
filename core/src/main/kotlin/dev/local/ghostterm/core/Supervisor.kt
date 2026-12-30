package dev.local.ghostterm.core

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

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
 * `report` runs under no lock, after the state transition commits.
 *
 * ```
 *   Created --[start]--> Connected(epoch, health?)
 *   Connected --[exited(drop)]--> Waiting(epoch+1, attempt=0, lastError, childRunning=false, retry?)
 *   Waiting --[retry, !childRunning]--> Spawning(epoch+1, attempt+1, lastError, work)
 *   Spawning --[restart failed]--> Waiting(epoch, attempt, lastError, childRunning=false, retry?)
 *   Spawning --[restart ok]--> Revealing(epoch, attempt, lastError, work)
 *   Waiting --[retry, childRunning]--> Revealing(epoch, attempt+1, lastError, work)
 *   Revealing --[ready]--> Connected(epoch, health)
 *   Revealing --[timeout]--> Waiting(epoch, attempt, lastError, childRunning=true, retry?)
 *   Waiting | Spawning | Revealing --[exited(drop)]--> Waiting(epoch+1, attempt, lastError, childRunning=false, retry?)
 *   Connected | Waiting | Spawning | Revealing --[exited(ended)]--> Ended
 *   Created | Connected | Waiting | Spawning | Revealing --[stop]--> Stopped
 * ```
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
    private sealed interface State {
        /** Before [start]: the opener has not handed the first child over yet. */
        data object Created : State

        /** A child is running and the gate is open. Only the health timer can be pending. */
        data class Connected(val epoch: Int, val health: Timer? = null) : State

        /** The frame is held, the gate is shut, and the next try is on the ladder. */
        data class Waiting(
            val epoch: Int,
            val attempt: Int,
            val lastError: String?,
            /** A child this supervisor started is running, so the next try re-reveals instead of spawning. */
            val childRunning: Boolean,
            val retry: Timer? = null,
        ) : State

        /** A child restart is queued or running on the IO worker. */
        data class Spawning(
            val epoch: Int,
            val attempt: Int,
            val lastError: String?,
            val work: Job,
        ) : State

        /** A child is running; the overlay stays up until its screen is ready to reveal. */
        data class Revealing(
            val epoch: Int,
            val attempt: Int,
            val lastError: String?,
            val work: Job,
        ) : State

        /** The command said the session is over: the frame is held and nothing runs again. */
        data object Ended : State

        /** The user closed the session: nothing more starts, and every timer and job is cancelled. */
        data object Stopped : State
    }

    private val lock = Any()
    private val backoff = Backoff()
    private var state: State = State.Created

    /** The child the opener spawned is about to run; from here every exit is a drop to recover. */
    fun start() {
        synchronized(lock) {
            check(state is State.Created) { "This supervisor has already started." }
            state = State.Connected(epoch = 0)
        }
        shell.start(::exited)
    }

    /** The user closed the session: nothing more is started, and a timer or job in flight is void. */
    fun stop() {
        var inFlight: Job? = null
        var pending: Timer? = null
        synchronized(lock) {
            when (val current = state) {
                State.Ended, State.Stopped -> return
                State.Created -> Unit
                is State.Connected -> pending = current.health
                is State.Waiting -> pending = current.retry
                is State.Spawning -> inFlight = current.work
                is State.Revealing -> inFlight = current.work
            }
            state = State.Stopped
        }
        inFlight?.cancel()
        pending?.cancel()
    }

    /**
     * A child left without being asked to. Hold the frame, shut the gate, and line up another try —
     * unless the command said its clean status is the far end closing the session, which ends it.
     */
    private fun exited(code: Int) {
        var inFlight: Job? = null
        var pending: Timer? = null
        var retryEpoch: Int? = null
        val reportState = synchronized(lock) {
            val epoch: Int
            val attempt: Int
            when (val active = state) {
                State.Created, State.Ended, State.Stopped -> return
                is State.Connected -> {
                    epoch = active.epoch
                    attempt = 0
                    pending = active.health
                }
                is State.Waiting -> {
                    epoch = active.epoch
                    attempt = active.attempt
                    pending = active.retry
                }
                is State.Spawning -> {
                    epoch = active.epoch
                    attempt = active.attempt
                    inFlight = active.work
                }
                is State.Revealing -> {
                    epoch = active.epoch
                    attempt = active.attempt
                    inFlight = active.work
                }
            }
            if (endsOnCleanExit && code == ENDED_STATUS) {
                end(attempt, code)
            } else {
                val nextEpoch = epoch + 1
                retryEpoch = nextEpoch
                hold(nextEpoch, attempt, "exited ($code)")
            }
        }
        inFlight?.cancel()
        pending?.cancel()
        report(reportState)
        retryEpoch?.let(::waitToRetry)
    }

    /**
     * Called with the lock held: the session is disconnected as of this exit.
     *
     * The attempt count stays: it belongs to the ladder, and this exit is one more rung of it. Only
     * a reconnect resets it, so an outage the overlay is naming keeps climbing.
     */
    private fun hold(nextEpoch: Int, attempt: Int, reason: String): Supervision {
        gate.close()
        state = State.Waiting(
            epoch = nextEpoch,
            attempt = attempt,
            lastError = reason,
            childRunning = false,
        )
        shell.hold()
        return Supervision(disconnected = true, attempt = attempt, lastError = reason)
    }

    /**
     * Called with the lock held: the command said the far end closed the session. The gate shuts,
     * the frame stays, and nothing is started again: a new session is the user's decision.
     */
    private fun end(attempt: Int, code: Int): Supervision {
        gate.close()
        state = State.Ended
        shell.hold()
        return Supervision(disconnected = false, attempt = attempt, exitCode = code)
    }

    /**
     * Arms the ladder for the next try in [expected] epoch. Called after reporting a wait state.
     *
     * Gated on [expected] and `retry == null` so a stale caller returning from `report()` after a
     * newer exit already advanced the epoch cannot consume a second backoff step or overwrite the
     * active timer.
     */
    private fun waitToRetry(expected: Int) {
        synchronized(lock) {
            val current = state as? State.Waiting
            if (current == null || current.epoch != expected || current.retry != null) return
            val delay = backoff.next()
            val next = timers.after(delay) { retry(expected) }
            state = current.copy(retry = next)
        }
    }

    /** A try's report, what it has to do next, and the child it is for. */
    private class Step(val state: Supervision, val childRunning: Boolean, val epoch: Int)

    /** The ladder says it is time: run the command again, or re-reveal the child already running. */
    private fun retry(expected: Int) {
        val step = synchronized(lock) {
            val current = state as? State.Waiting
            if (current == null || current.epoch != expected) return
            val nextAttempt = current.attempt + 1
            state = current.copy(attempt = nextAttempt, retry = null)
            Step(
                Supervision(disconnected = true, attempt = nextAttempt, lastError = current.lastError),
                current.childRunning,
                current.epoch,
            )
        }
        report(step.state)
        if (step.childRunning) reveal(step.epoch) else respawn(step.epoch)
    }

    private fun respawn(expected: Int) {
        val spawnedIn = expected + 1
        val launched = launchLazy { runRespawn(spawnedIn) }
        val start = synchronized(lock) {
            val current = state as? State.Waiting
            if (current == null || current.epoch != expected) {
                false
            } else {
                state = State.Spawning(
                    epoch = spawnedIn,
                    attempt = current.attempt,
                    lastError = current.lastError,
                    work = launched,
                )
                true
            }
        }
        if (start) launched.start() else launched.cancel()
    }

    private suspend fun runRespawn(spawnedIn: Int) {
        try {
            shell.restart(::exited)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val failed = synchronized(lock) {
                val current = state as? State.Spawning
                if (current == null || current.epoch != spawnedIn) return@synchronized null
                val reason = failure.message ?: "Could not start the command."
                state = State.Waiting(
                    epoch = current.epoch,
                    attempt = current.attempt,
                    lastError = reason,
                    childRunning = false,
                )
                Supervision(disconnected = true, attempt = current.attempt, lastError = reason)
            }
            if (failed != null) {
                report(failed)
                waitToRetry(spawnedIn)
            }
            return
        }
        // The new child may already have left, which lined up a try of its own.
        val current = synchronized(lock) {
            val spawning = state as? State.Spawning
            if (spawning == null || spawning.epoch != spawnedIn) return@synchronized false
            state = State.Revealing(
                epoch = spawning.epoch,
                attempt = spawning.attempt,
                lastError = spawning.lastError,
                work = spawning.work,
            )
            true
        }
        if (current) runReveal(spawnedIn)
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
        val launched = launchLazy { runReveal(expected) }
        val start = synchronized(lock) {
            val current = state as? State.Waiting
            if (current == null || current.epoch != expected) {
                false
            } else {
                state = State.Revealing(
                    epoch = current.epoch,
                    attempt = current.attempt,
                    lastError = current.lastError,
                    work = launched,
                )
                true
            }
        }
        if (start) launched.start() else launched.cancel()
    }

    private suspend fun runReveal(revealedIn: Int) {
        // `resync` is the shell's own boundary work — cancel, soft reset, repaint, then wait for
        // the repainted screen — so it blocks until the answer is known. `runInterruptible` links
        // coroutine cancellation to thread interruption so `end()` or `stop()` unblocks it at once.
        val ready = try {
            runInterruptible { shell.resync() }.ready != Readiness.Timeout
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        val reportState = synchronized(lock) {
            val current = state as? State.Revealing
            if (current == null || current.epoch != revealedIn) return@synchronized null
            if (ready) {
                gate.reopen()
                state = State.Connected(epoch = revealedIn, health = armHealth(revealedIn))
                Supervision(disconnected = false)
            } else {
                val reason = "The screen did not come back."
                state = State.Waiting(
                    epoch = current.epoch,
                    attempt = current.attempt,
                    lastError = reason,
                    childRunning = true,
                )
                Supervision(disconnected = true, attempt = current.attempt, lastError = reason)
            }
        }
        when {
            reportState == null -> Unit
            reportState.disconnected -> {
                report(reportState)
                waitToRetry(revealedIn)
            }
            else -> report(reportState)
        }
    }

    private fun launchLazy(block: suspend CoroutineScope.() -> Unit): Job =
        scope.launch(ioDispatcher ?: EmptyCoroutineContext, start = CoroutineStart.LAZY, block = block)

    /** A connection that lasts [healthy] is healthy: the next drop starts the ladder over. */
    private fun armHealth(connectedEpoch: Int): Timer = timers.after(healthy) {
        synchronized(lock) {
            val current = state
            if (current is State.Connected && current.epoch == connectedEpoch) backoff.reset()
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
