package dev.local.ghostterm.async

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Shared monotonic clock base in milliseconds for all [NoticeQueue] instances.
 * Keeps cross-owner admission ordering on one clock (`CLOCK_MONOTONIC` on Android/Linux).
 */
fun monotonicMillis(): Long = System.nanoTime() / 1_000_000L

/** Opaque receipt identity unique across all [NoticeQueue] instances in the process. */
@JvmInline
value class NoticeId internal constructor(val value: Long) {
    companion object {
        private val sequence = AtomicLong(1L)
        internal fun next(): NoticeId = NoticeId(sequence.getAndIncrement())
    }
}

/** Opaque lease token identifying one visible presentation of a receipt. */
@JvmInline
value class PresentationToken internal constructor(val value: Long) {
    companion object {
        private val sequence = AtomicLong(1L)
        fun next(): PresentationToken = PresentationToken(sequence.getAndIncrement())
    }
}

/** Immutable snapshot of the current head receipt exposed by a [NoticeQueue]. */
data class NoticeReceipt<out T>(
    val id: NoticeId,
    val value: T,
    val admittedAtMs: Long,
    val remainingMs: Long,
    val omitted: Int,
    val presenting: Boolean = false,
)

/** Schedules a single delayed callback; closing the returned handle cancels it if still pending. */
fun interface NoticeScheduler {
    fun schedule(delayMs: Long, task: () -> Unit): AutoCloseable
}

/**
 * Adapts a [CoroutineScope] into a [NoticeScheduler] without hardcoding a dispatcher.
 * Closing the returned handle cancels the scheduled coroutine job.
 */
fun coroutineNoticeScheduler(scope: CoroutineScope): NoticeScheduler =
    NoticeScheduler { delayMs, task ->
        val job = scope.launch {
            delay(delayMs)
            task()
        }
        AutoCloseable { job.cancel() }
    }

/**
 * Owner-private, bounded FIFO receipt queue with presentation-gated visible timers.
 *
 * ```
 * Empty --post--> Pending(head, remaining)
 * Pending --present(head, token)--> Showing(head, token, startedAt, remaining, timer)
 * Showing(head, T1) --present(head, T2)--> Showing(head, T2, startedAt', remaining', timer') | advance
 * Showing --hide(current token)--> Pending(head, remaining') | advance
 * Showing --valid expiry(id, token, gen)--> next Pending or Empty
 * Pending / Showing --dismiss(current id)--> next Pending or Empty
 * Pending / Showing --clear--> Empty (stays open)
 * Any open state --close / parent Job completion--> Closed (terminal)
 * ```
 *
 * - All state mutations are serialized under [lock].
 * - [NoticeScheduler.schedule] and [AutoCloseable.close] are always invoked outside [lock],
 *   so synchronous fake schedulers cannot deadlock.
 * - No timer exists until [present] is called for the current head; waiting entries never expire.
 * - Promoted heads always start in `Pending` with their full duration and carry any [omitted]
 *   count accumulated while waiting entries overflowed [maxWaiting].
 * - Expiry checks receipt ID, presentation token, and an internal generation counter so stale
 *   timers from a previous lease—even with a reused token after pause/resume—are no-ops.
 */
class NoticeQueue<T>(
    private val maxWaiting: Int = DEFAULT_MAX_WAITING,
    private val clock: () -> Long = ::monotonicMillis,
    private val parentScope: CoroutineScope? = null,
    private val scheduler: NoticeScheduler = requireNotNull(parentScope) {
        "NoticeQueue requires either a scheduler or a parentScope"
    }.let(::coroutineNoticeScheduler),
    private val coalesce: ((existing: T, incoming: T) -> Boolean)? = null,
) : AutoCloseable {
    private class Entry<T>(
        val id: NoticeId,
        val value: T,
        val admittedAtMs: Long,
        var remainingMs: Long,
        val omitted: Int,
    )

    private class Presentation(
        val id: NoticeId,
        val token: PresentationToken,
        val generation: Long,
        val startedAtMs: Long,
        var timer: AutoCloseable? = null,
    )

    private class ReceiptStream<T> {
        private val backing = MutableStateFlow<NoticeReceipt<T>?>(null)
        private val readOnly: StateFlow<NoticeReceipt<T>?> = backing.asStateFlow()

        fun publish(receipt: NoticeReceipt<T>?) {
            backing.value = receipt
        }

        fun flow(): StateFlow<NoticeReceipt<T>?> = readOnly
    }

    private val lock = Any()
    private val stream = ReceiptStream<T>()
    private val waiting = ArrayDeque<Entry<T>>()

    private var isClosed = false
    private var head: Entry<T>? = null
    private var presentation: Presentation? = null
    private var waitingOmitted = 0
    private var generation = 0L
    private var parentHandle: DisposableHandle? = null

    val closed: Boolean get() = synchronized(lock) { isClosed }

    init {
        require(maxWaiting >= 0) { "maxWaiting must be >= 0, got $maxWaiting" }
        val handle = parentScope?.coroutineContext?.get(Job)?.invokeOnCompletion { close() }
        val alreadyClosed = synchronized(lock) {
            if (isClosed) {
                true
            } else {
                parentHandle = handle
                false
            }
        }
        if (alreadyClosed) handle?.dispose()
    }

    fun observe(): StateFlow<NoticeReceipt<T>?> = stream.flow()

    /**
     * Admit [value] with visible lifetime [durationMs].
     *
     * Returns the admitted [NoticeId], the matched [NoticeId] when coalesced against the current
     * head or last waiting item, or `null` if the queue is already [closed].
     */
    fun post(value: T, durationMs: Long): NoticeId? {
        require(durationMs > 0L) { "durationMs must be > 0, got $durationMs" }
        synchronized(lock) {
            if (isClosed) return null
            val currentHead = head
            val matcher = coalesce
            if (currentHead != null && matcher != null && matcher(currentHead.value, value)) {
                return currentHead.id
            }
            val tail = waiting.lastOrNull()
            if (tail != null && matcher != null && matcher(tail.value, value)) {
                return tail.id
            }
            val entry = Entry(
                id = NoticeId.next(),
                value = value,
                admittedAtMs = clock(),
                remainingMs = durationMs,
                omitted = 0,
            )
            if (currentHead == null) {
                head = entry
                publishLocked()
            } else {
                if (waiting.size >= maxWaiting) {
                    if (maxWaiting > 0) {
                        waiting.removeFirst()
                        waiting.addLast(entry)
                    }
                    waitingOmitted += 1
                } else {
                    waiting.addLast(entry)
                }
            }
            return entry.id
        }
    }

    /**
     * Begin or hand off visible presentation of [id] under [token].
     *
     * - Returns `true` if [token] is now actively presenting [id] (including idempotent repeat).
     * - Returns `false` if closed, [id] is not the current head, or elapsed time on handoff
     *   exhausted the head and advanced the queue.
     */
    fun present(id: NoticeId, token: PresentationToken): Boolean {
        val timerToClose: AutoCloseable?
        val scheduleGen: Long
        val scheduleDelay: Long

        synchronized(lock) {
            if (isClosed) return false
            val currentHead = head ?: return false
            if (currentHead.id != id) return false

            val now = clock()
            val active = presentation
            if (active != null && active.token == token) {
                return true
            }

            if (active != null) {
                timerToClose = active.timer
                val elapsed = (now - active.startedAtMs).coerceAtLeast(0L)
                val remaining = (currentHead.remainingMs - elapsed).coerceAtLeast(0L)
                currentHead.remainingMs = remaining
                if (remaining == 0L) {
                    promoteNextLocked()
                    scheduleGen = -1L
                    scheduleDelay = 0L
                } else {
                    val gen = ++generation
                    presentation = Presentation(currentHead.id, token, gen, now)
                    publishLocked()
                    scheduleGen = gen
                    scheduleDelay = remaining
                }
            } else {
                timerToClose = null
                val remaining = currentHead.remainingMs
                if (remaining <= 0L) {
                    promoteNextLocked()
                    scheduleGen = -1L
                    scheduleDelay = 0L
                } else {
                    val gen = ++generation
                    presentation = Presentation(currentHead.id, token, gen, now)
                    publishLocked()
                    scheduleGen = gen
                    scheduleDelay = remaining
                }
            }
        }

        timerToClose?.close()
        if (scheduleGen < 0L) return false
        scheduleExpiry(id, token, scheduleGen, scheduleDelay)
        return true
    }

    /**
     * Pause presentation if [token] is the active lease, deducting elapsed visible time.
     * Advances once if remaining time reached zero. Stale tokens are no-ops.
     */
    fun hide(token: PresentationToken) {
        val timerToClose = synchronized(lock) {
            if (isClosed) return
            val currentHead = head ?: return
            val active = presentation ?: return
            if (active.token != token) return

            val elapsed = (clock() - active.startedAtMs).coerceAtLeast(0L)
            val remaining = (currentHead.remainingMs - elapsed).coerceAtLeast(0L)
            currentHead.remainingMs = remaining
            if (remaining == 0L) {
                promoteNextLocked()
            } else {
                presentation = null
                publishLocked()
            }
            active.timer
        }
        timerToClose?.close()
    }

    /**
     * Dismiss the current head if its identity matches [id], promoting the next waiting entry
     * as `Pending`. Repeated taps or stale IDs are no-ops.
     */
    fun dismiss(id: NoticeId) {
        val timerToClose = synchronized(lock) {
            if (isClosed) return
            val currentHead = head ?: return
            if (currentHead.id != id) return
            val activeTimer = presentation?.timer
            promoteNextLocked()
            activeTimer
        }
        timerToClose?.close()
    }

    /**
     * Clear the current head, waiting backlog, and omitted count without closing the queue.
     * Subsequent [post] calls continue to be accepted.
     */
    fun clear() {
        val timerToClose = synchronized(lock) {
            if (isClosed) return
            val activeTimer = presentation?.timer
            presentation = null
            head = null
            waiting.clear()
            waitingOmitted = 0
            generation += 1
            publishLocked()
            activeTimer
        }
        timerToClose?.close()
    }

    /**
     * Terminally close the queue: invalidate active tokens, clear head/waiting/omitted state,
     * reject late posts, and cancel the active timer and parent completion handle outside [lock].
     */
    override fun close() {
        val timerToClose: AutoCloseable?
        val handleToDispose: DisposableHandle?
        synchronized(lock) {
            if (isClosed) return
            isClosed = true
            timerToClose = presentation?.timer
            handleToDispose = parentHandle
            parentHandle = null
            presentation = null
            head = null
            waiting.clear()
            waitingOmitted = 0
            generation += 1
            publishLocked()
        }
        timerToClose?.close()
        handleToDispose?.dispose()
    }

    private fun onExpire(id: NoticeId, token: PresentationToken, expiredGeneration: Long) {
        val timerToClose = synchronized(lock) {
            if (isClosed) return
            val currentHead = head ?: return
            val active = presentation ?: return
            if (currentHead.id != id || active.token != token || active.generation != expiredGeneration) {
                return
            }
            val activeTimer = active.timer
            promoteNextLocked()
            activeTimer
        }
        timerToClose?.close()
    }

    private fun scheduleExpiry(id: NoticeId, token: PresentationToken, scheduledGeneration: Long, delayMs: Long) {
        var handle: AutoCloseable? = null
        var completed = false
        try {
            handle = scheduler.schedule(delayMs) { onExpire(id, token, scheduledGeneration) }
            completed = true
        } finally {
            val orphan = synchronized(lock) {
                val active = presentation
                when {
                    !completed -> {
                        if (!isClosed && active != null && active.generation == scheduledGeneration) {
                            presentation = null
                            publishLocked()
                        }
                        null
                    }
                    !isClosed && active != null && active.generation == scheduledGeneration -> {
                        active.timer = handle
                        null
                    }
                    else -> handle
                }
            }
            orphan?.close()
        }
    }

    private fun promoteNextLocked() {
        presentation = null
        generation += 1
        val next = waiting.removeFirstOrNull()
        if (next == null) {
            head = null
            waitingOmitted = 0
        } else {
            val carriedOmitted = waitingOmitted
            waitingOmitted = 0
            head = Entry(
                id = next.id,
                value = next.value,
                admittedAtMs = next.admittedAtMs,
                remainingMs = next.remainingMs,
                omitted = carriedOmitted,
            )
        }
        publishLocked()
    }

    private fun publishLocked() {
        val currentHead = head
        stream.publish(
            if (currentHead == null) {
                null
            } else {
                NoticeReceipt(
                    id = currentHead.id,
                    value = currentHead.value,
                    admittedAtMs = currentHead.admittedAtMs,
                    remainingMs = currentHead.remainingMs,
                    omitted = currentHead.omitted,
                    presenting = presentation != null,
                )
            },
        )
    }

    companion object {
        const val DEFAULT_MAX_WAITING = 16
    }
}
