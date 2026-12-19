package dev.local.ghostterm.core

import dev.local.ghostterm.async.NoticeId
import dev.local.ghostterm.async.NoticeQueue
import dev.local.ghostterm.async.NoticeReceipt
import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.PresentationToken
import dev.local.ghostterm.async.coroutineNoticeScheduler
import dev.local.ghostterm.async.monotonicMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

enum class FeedbackTone {
    Info,
    Success,
    Warning,
    Error,
}

data class FeedbackNotice(
    val message: String,
    val tone: FeedbackTone = FeedbackTone.Error,
)

/**
 * Origin-scoped, owner-private feedback receipt queue backed by [NoticeQueue].
 *
 * ```
 *   Open --[report / perform failure]--> queue.post(FeedbackNotice, durationMs)
 *     ^                                    (coalesces adjacent identical message + tone)
 *     |                                    (6_000 ms Warning/Error, 2_000 ms Info/Success)
 *     +--[present / hide / dismiss / clear]--> delegates to private NoticeQueue
 *   Open --[close() / parentScope cancel]--> Closed (rejects late reports, clears backlog)
 * ```
 *
 * Concurrent callers on UI and IO threads are serialized by [NoticeQueue].
 * [perform] always rethrows [CancellationException] without reporting an error receipt.
 */
class Feedback(
    clock: () -> Long = ::monotonicMillis,
    parentScope: CoroutineScope? = null,
    scheduler: NoticeScheduler = requireNotNull(parentScope) {
        "Feedback requires either a scheduler or a parentScope"
    }.let(::coroutineNoticeScheduler),
    maxWaiting: Int = NoticeQueue.DEFAULT_MAX_WAITING,
) : AutoCloseable {
    private val queue = NoticeQueue<FeedbackNotice>(
        maxWaiting = maxWaiting,
        clock = clock,
        parentScope = parentScope,
        scheduler = scheduler,
        coalesce = { existing, incoming ->
            existing.message == incoming.message && existing.tone == incoming.tone
        },
    )

    val closed: Boolean get() = queue.closed

    fun observe(): StateFlow<NoticeReceipt<FeedbackNotice>?> = queue.observe()

    fun report(message: String, tone: FeedbackTone = FeedbackTone.Error): NoticeId? =
        queue.post(FeedbackNotice(message, tone), durationFor(tone))

    fun present(id: NoticeId, token: PresentationToken): Boolean = queue.present(id, token)

    fun hide(token: PresentationToken) = queue.hide(token)

    fun dismiss(id: NoticeId) = queue.dismiss(id)

    fun clear() = queue.clear()

    override fun close() = queue.close()

    inline fun perform(
        fallback: String = "Terminal action failed.",
        tone: FeedbackTone = FeedbackTone.Error,
        action: () -> Unit,
    ) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            report(error.message ?: fallback, tone)
        }
    }

    companion object {
        const val ROUTINE_DURATION_MS = 2_000L
        const val ALERT_DURATION_MS = 6_000L

        fun durationFor(tone: FeedbackTone): Long = when (tone) {
            FeedbackTone.Info, FeedbackTone.Success -> ROUTINE_DURATION_MS
            FeedbackTone.Warning, FeedbackTone.Error -> ALERT_DURATION_MS
        }
    }
}
