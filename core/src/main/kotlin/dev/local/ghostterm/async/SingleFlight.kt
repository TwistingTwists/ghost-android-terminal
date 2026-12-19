package dev.local.ghostterm.async

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Serialized single-flight async primitive with attempt-scoped commits and terminal close.
 *
 * ```
 *   Idle --[launch()]--> Active(token, job) --[finish / cancel / error]--> Idle
 *     |                        |
 *     +---[close() / closeAndJoin()]---+--> Closed (terminal; rejects launches & late commits)
 * ```
 *
 * - At most one attempt runs at a time; concurrent [launch] calls return `false`.
 * - [Attempt.commit] runs on [scope]'s dispatcher and silently drops updates once the attempt
 *   is cancelled, finished, or closed.
 * - [Attempt.io] runs blocking work on [io] and resumes on [scope]'s dispatcher.
 * - [onSuccess], [onCancel], and [onError] are suppressed once [close] is called;
 *   [onFinish] always runs once for every admitted attempt (useful for resource cleanup).
 */
class SingleFlight(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher? = null,
) : AutoCloseable {
    private sealed interface State {
        data object Idle : State
        data class Active(val token: Any, val job: Job, val cancelled: Boolean = false) : State
        data object Closed : State
    }

    private enum class Outcome { Complete, Cancelled, Closed }

    private val lock = Any()
    private var state: State = State.Idle

    val active: Boolean get() = synchronized(lock) { state is State.Active }
    val closed: Boolean get() = synchronized(lock) { state == State.Closed }

    inner class Attempt internal constructor(private val token: Any) {
        val isCurrent: Boolean
            get() = synchronized(lock) {
                val current = state as? State.Active
                current != null && current.token === token && !current.cancelled
            }

        /** Run [block] on [scope]'s dispatcher only while this attempt is still current. */
        fun commit(block: () -> Unit) {
            if (!isCurrent) return
            scope.launch {
                if (isCurrent) block()
            }
        }

        /** Execute blocking I/O work on [io] and return to [scope]'s dispatcher. */
        suspend fun <T> io(block: suspend () -> T): T =
            withContext(checkNotNull(io) { "SingleFlight requires an io dispatcher for io {}" }) { block() }
    }

    /**
     * Admit one attempt if idle and [scope] is active. Returns `false` otherwise.
     *
     * [onStart] runs synchronously on the caller's thread before [task] starts.
     * [onSuccess] and [onError] run only while this attempt is still current.
     * [onCancel] runs when cancelled while not [closed].
     * [onFinish] always runs once when an admitted attempt ends, even after [close].
     */
    fun <T> launch(
        onStart: () -> Unit = {},
        onSuccess: (T) -> Unit = {},
        onCancel: () -> Unit = {},
        onError: (Exception) -> Unit = {},
        onFinish: () -> Unit = {},
        task: suspend Attempt.() -> T,
    ): Boolean {
        val token = Any()
        val attempt = Attempt(token)
        val bodyEntered = AtomicBoolean(false)
        val finished = AtomicBoolean(false)

        fun releaseToIdle(): Boolean = synchronized(lock) {
            val current = state as? State.Active
            if (current != null && current.token === token) {
                state = State.Idle
                true
            } else {
                false
            }
        }

        fun resolveOutcome(): Outcome = synchronized(lock) {
            val current = state as? State.Active
            when {
                current == null || current.token !== token -> Outcome.Closed
                current.cancelled -> Outcome.Cancelled
                else -> Outcome.Complete
            }
        }

        fun completeFinish() {
            if (finished.compareAndSet(false, true)) onFinish()
        }

        val job: Job = synchronized(lock) {
            if (state != State.Idle || !scope.isActive) return false
            val created = scope.launch(start = CoroutineStart.LAZY) {
                bodyEntered.set(true)
                try {
                    val result = attempt.task()
                    when (resolveOutcome()) {
                        Outcome.Complete -> onSuccess(result)
                        Outcome.Cancelled -> onCancel()
                        Outcome.Closed -> Unit
                    }
                } catch (cancelled: CancellationException) {
                    val shouldCancel = synchronized(lock) { (state as? State.Active)?.token === token }
                    if (shouldCancel) onCancel()
                    throw cancelled
                } catch (error: Exception) {
                    when (resolveOutcome()) {
                        Outcome.Complete -> onError(error)
                        Outcome.Cancelled -> onCancel()
                        Outcome.Closed -> Unit
                    }
                } finally {
                    releaseToIdle()
                    completeFinish()
                }
            }
            state = State.Active(token, created)
            created
        }

        var started = false
        try {
            onStart()
            started = true
        } finally {
            if (!started) {
                releaseToIdle()
                job.cancel()
                completeFinish()
            }
        }

        job.invokeOnCompletion { cause ->
            val wasActive = releaseToIdle()
            if (!bodyEntered.get()) {
                try {
                    if (wasActive && cause is CancellationException) onCancel()
                } finally {
                    completeFinish()
                }
            }
        }

        job.start()
        return true
    }

    fun cancel() {
        val job = synchronized(lock) {
            val current = state as? State.Active ?: return
            state = current.copy(cancelled = true)
            current.job
        }
        job.cancel()
    }

    suspend fun stop() {
        val job = synchronized(lock) {
            val current = state as? State.Active ?: return
            state = current.copy(cancelled = true)
            current.job
        }
        job.cancelAndJoin()
    }

    override fun close() {
        closeLocked()?.cancel()
    }

    /**
     * Transition terminally to closed, cancel any active attempt without invoking `onCancel`,
     * and wait until it finishes unwinding. Safe when idle or called repeatedly.
     */
    suspend fun closeAndJoin() {
        closeLocked()?.cancelAndJoin()
    }

    private fun closeLocked(): Job? = synchronized(lock) {
        val current = state as? State.Active
        state = State.Closed
        current?.job
    }
}
