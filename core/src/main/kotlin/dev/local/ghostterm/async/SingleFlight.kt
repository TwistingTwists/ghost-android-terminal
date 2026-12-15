package dev.local.ghostterm.async

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Serialized single-flight async primitive with attempt-scoped commits and terminal close.
 *
 * ```
 *   Idle --[launch()]--> Active(token, job) --[finish / cancel / error]--> Idle
 *     |                        |
 *     +-------[close()]--------+--> Closed (terminal; rejects launches & late commits)
 * ```
 *
 * - At most one attempt runs at a time; concurrent [launch] calls return `false`.
 * - [Attempt.commit] runs on [scope]'s dispatcher and silently drops updates once the attempt
 *   is cancelled, finished, or closed.
 * - [Attempt.io] runs blocking work on [io] and resumes on [scope]'s dispatcher.
 */
class SingleFlight(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
) : AutoCloseable {
    private sealed interface State {
        data object Idle : State
        data class Active(val token: Any, val job: Job) : State
        data object Closed : State
    }

    private var state: State = State.Idle

    val active: Boolean get() = state is State.Active
    val closed: Boolean get() = state == State.Closed

    inner class Attempt internal constructor(private val token: Any) {
        val isCurrent: Boolean get() = (state as? State.Active)?.token === token

        /** Run [block] on [scope]'s dispatcher only while this attempt is still current. */
        fun commit(block: () -> Unit) {
            scope.launch {
                if (isCurrent) block()
            }
        }

        /** Execute blocking I/O work on [io] and return to [scope]'s dispatcher. */
        suspend fun <T> io(block: suspend () -> T): T = withContext(io) { block() }
    }

    /**
     * Admit one attempt if idle. Returns `false` when already active or closed.
     *
     * [onStart] runs synchronously on the caller's thread before [task] starts.
     * [onCancel] and [onError] run only while this attempt is still current (never after [close]).
     */
    fun launch(
        onStart: () -> Unit = {},
        onCancel: () -> Unit = {},
        onError: (Exception) -> Unit = {},
        task: suspend Attempt.() -> Unit,
    ): Boolean {
        if (state != State.Idle) return false
        val token = Any()
        val attempt = Attempt(token)
        onStart()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                attempt.task()
            } catch (cancelled: CancellationException) {
                if (attempt.isCurrent) onCancel()
                throw cancelled
            } catch (error: Exception) {
                if (attempt.isCurrent) onError(error)
            } finally {
                if ((state as? State.Active)?.token === token) state = State.Idle
            }
        }
        state = State.Active(token, job)
        job.start()
        return true
    }

    fun cancel() {
        (state as? State.Active)?.job?.cancel()
    }

    suspend fun stop() {
        (state as? State.Active)?.job?.cancelAndJoin()
    }

    override fun close() {
        val running = state as? State.Active
        state = State.Closed
        running?.job?.cancel()
    }
}
