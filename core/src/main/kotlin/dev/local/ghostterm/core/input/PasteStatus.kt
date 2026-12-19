package dev.local.ghostterm.core.input

import dev.local.ghostterm.async.NoticeId
import dev.local.ghostterm.async.NoticeQueue
import dev.local.ghostterm.async.NoticeReceipt
import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.PresentationToken
import dev.local.ghostterm.async.coroutineNoticeScheduler
import dev.local.ghostterm.async.monotonicMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface PasteState {
    sealed interface Active : PasteState
    sealed interface Finished : PasteState
    data object Preparing : Active
    data class Copying(val bytes: Long) : Active
    data class Uploading(val bytes: Long) : Active
    data object WaitingForHost : Active
    data object UploadUnconfirmed : Finished
    data object Submitting : Active
    data object PathSent : Finished
    data object SavedOnly : Finished
    data object PathUnconfirmed : Finished
    data class Failed(val reason: String) : Finished
    data object Cancelled : Finished
    data object EnterBlocked : Finished
}

/** A distinct receipt even if two operations produced identical messages. */
@ConsistentCopyVisibility
data class PasteNotice internal constructor(
    val result: PasteState.Finished,
    val receipt: NoticeReceipt<PasteState.Finished>,
) {
    val id: NoticeId get() = receipt.id
    val omitted: Int get() = receipt.omitted
}

data class PasteStatus(val active: PasteState.Active? = null, val notice: PasteNotice? = null)

internal const val PATH_SENT_NOTICE_DURATION_MS = 1_400L
internal const val PASTE_WARNING_DURATION_MS = 6_000L

internal fun pasteNoticeDurationMs(result: PasteState.Finished): Long =
    if (result == PasteState.PathSent) PATH_SENT_NOTICE_DURATION_MS else PASTE_WARNING_DURATION_MS

/**
 * Per-[PasteController] progress and receipt state machine backed by a private [NoticeQueue].
 *
 * Only progress may be conflated. Finished receipts keep distinct [NoticeId]s except
 * `EnterBlocked`, which coalesces against the current head or last waiting entry.
 *
 * ```
 *   Open:
 *     progress(step)          --> active = step
 *     failed(error)           --> classify from active; active = null; post(result, duration)
 *     finish(result)          --> active = null; post(result, duration)
 *     notify(result)          --> post(result, duration) (active unchanged)
 *     present(id, token)      --> NoticeQueue.present(id, token)
 *     hide(token)             --> NoticeQueue.hide(token)
 *     dismiss(id | notice)    --> NoticeQueue.dismiss(id)
 *   Any open state --[close() / parent Job completion]--> Closed:
 *     active = null, NoticeQueue.close() (terminal; late calls ignored)
 * ```
 */
internal class PasteStatusMachine(
    parentScope: CoroutineScope,
    clock: () -> Long = ::monotonicMillis,
    scheduler: NoticeScheduler? = null,
    maxWaiting: Int = NoticeQueue.DEFAULT_MAX_WAITING,
) : AutoCloseable {
    private val lock = Any()
    private val current = MutableStateFlow(PasteStatus())
    val states: StateFlow<PasteStatus> = current.asStateFlow()
    private var active: PasteState.Active? = null
    private var closed = false
    private var parentHandle: DisposableHandle? = null

    private val notices: NoticeQueue<PasteState.Finished>

    init {
        val baseScheduler = scheduler ?: coroutineNoticeScheduler(parentScope)
        val syncingScheduler = NoticeScheduler { delayMs, task ->
            baseScheduler.schedule(delayMs) {
                task()
                publish()
            }
        }
        notices = NoticeQueue(
            maxWaiting = maxWaiting,
            clock = clock,
            parentScope = parentScope,
            scheduler = syncingScheduler,
            coalesce = { existing, incoming ->
                existing is PasteState.EnterBlocked && incoming is PasteState.EnterBlocked
            },
        )
        val handle = parentScope.coroutineContext[Job]?.invokeOnCompletion { close() }
        val alreadyClosed = synchronized(lock) {
            if (closed) {
                true
            } else {
                parentHandle = handle
                false
            }
        }
        if (alreadyClosed) handle?.dispose()
    }

    fun observeReceipt(): StateFlow<NoticeReceipt<PasteState.Finished>?> = notices.observe()

    fun progress(step: PasteState.Active) {
        synchronized(lock) {
            if (closed) return
            active = step
            publishLocked()
        }
    }

    fun failed(error: Exception) {
        val stage = synchronized(lock) {
            if (closed) return
            active.also { active = null }
        }
        val result = when (stage) {
            PasteState.WaitingForHost -> if (error is ImageRejected) {
                PasteState.Failed(error.message ?: "Host declined the image.")
            } else {
                PasteState.UploadUnconfirmed
            }
            is PasteState.Uploading -> PasteState.Failed(error.message ?: "Image upload failed.")
            PasteState.Submitting -> PasteState.PathUnconfirmed
            PasteState.Preparing, is PasteState.Copying -> PasteState.Failed(error.message ?: "Image copy failed.")
            null -> PasteState.Failed(error.message ?: "Paste unconfirmed.")
        }
        notices.post(result, pasteNoticeDurationMs(result))
        publish()
    }

    fun finish(result: PasteState.Finished) {
        synchronized(lock) {
            if (closed) return
            active = null
        }
        notices.post(result, pasteNoticeDurationMs(result))
        publish()
    }

    fun notify(result: PasteState.Finished) {
        synchronized(lock) {
            if (closed) return
        }
        notices.post(result, pasteNoticeDurationMs(result))
        publish()
    }

    fun present(id: NoticeId, token: PresentationToken): Boolean {
        synchronized(lock) {
            if (closed) return false
        }
        val presented = notices.present(id, token)
        publish()
        return presented
    }

    fun hide(token: PresentationToken) {
        notices.hide(token)
        publish()
    }

    fun dismiss(id: NoticeId) {
        notices.dismiss(id)
        publish()
    }

    fun dismiss(notice: PasteNotice) = dismiss(notice.id)

    override fun close() {
        val handleToDispose = synchronized(lock) {
            if (closed) return
            closed = true
            active = null
            current.value = PasteStatus()
            parentHandle.also { parentHandle = null }
        }
        notices.close()
        publish()
        handleToDispose?.dispose()
    }

    private fun publish() {
        synchronized(lock) {
            publishLocked()
        }
    }

    private fun publishLocked() {
        val receipt = if (closed) null else notices.observe().value
        current.value = PasteStatus(
            active = if (closed) null else active,
            notice = receipt?.let { PasteNotice(it.value, it) },
        )
    }
}
