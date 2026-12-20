package dev.local.ghostterm.ui.components

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import dev.local.ghostterm.async.NoticeId
import dev.local.ghostterm.async.NoticeQueue
import dev.local.ghostterm.async.NoticeReceipt
import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.PresentationToken
import dev.local.ghostterm.async.SingleFlight
import dev.local.ghostterm.async.coroutineNoticeScheduler
import dev.local.ghostterm.async.monotonicMillis
import kotlinx.coroutines.flow.StateFlow

internal const val SETTINGS_NOTICE_DURATION_MS = 2_000L

/**
 * Confirmed settings operation lifecycle retained across navigation.
 *
 * ```
 *   Idle --[run()]--> Running --[ok / cancel]--> Idle
 *     ^                  |
 *     |               [error]
 *     |                  v
 *     +-[clearError()]- Failed(message) --[run()]--> Running
 * ```
 */
internal sealed interface OperationState {
    data object Idle : OperationState
    data object Running : OperationState
    data class Failed(val message: String) : OperationState

    fun clear(): OperationState = if (this is Failed) Idle else this
}

/**
 * Retain a single confirmed operation, inline failure state, and an owner-private operation
 * confirmation [NoticeQueue] across Activity recreation (rotation).
 *
 * ```
 *   Dialog open  --[beginDialogSession()]--> dialogSession = N
 *   Success      --[reportSuccess(c, N)]--> if N == dialogSession: queue.post(c, 2_000ms)
 *   Rotation     (no clearNotice)        --> queue + dialogSession + remaining time survive
 *   onDismiss    --[clearNotice()]---------> dialogSession++; queue.clear() (queue stays OPEN)
 *   onCleared()  --------------------------> queue.close() (terminal); runner.close()
 * ```
 */
internal class SettingsOperation(
    clock: () -> Long,
    scheduler: NoticeScheduler?,
) : ViewModel() {
    constructor() : this(clock = ::monotonicMillis, scheduler = null)

    private val runner = SingleFlight(viewModelScope)
    private val notices = NoticeQueue<String>(
        clock = clock,
        parentScope = viewModelScope,
        scheduler = scheduler ?: coroutineNoticeScheduler(viewModelScope),
    )
    private val sessionLock = Any()
    private var dialogSession = 0L

    private var state by mutableStateOf<OperationState>(OperationState.Idle)
    val busy get() = state == OperationState.Running
    val error get() = (state as? OperationState.Failed)?.message

    fun beginDialogSession(): Long = synchronized(sessionLock) { ++dialogSession }

    fun observeNotice(): StateFlow<NoticeReceipt<String>?> = notices.observe()
    fun presentNotice(id: NoticeId, token: PresentationToken): Boolean = notices.present(id, token)
    fun hideNotice(token: PresentationToken) = notices.hide(token)
    fun dismissNotice(id: NoticeId) = notices.dismiss(id)

    /**
     * Admit an operation confirmation only if [sessionId] still matches the active dialog session.
     * Returns `null` when dismissed, superseded, or permanently closed in [onCleared].
     */
    fun reportSuccess(message: String, sessionId: Long): NoticeId? =
        synchronized(sessionLock) {
            if (sessionId != dialogSession) null
            else notices.post(message, SETTINGS_NOTICE_DURATION_MS)
        }

    /**
     * Non-terminal clear called on explicit dialog dismissal (`onDismiss`).
     * Invalidates any in-flight operation session so late completion cannot resurrect a confirmation,
     * while keeping the queue open for subsequent dialog opens in the same Activity.
     */
    fun clearNotice() {
        synchronized(sessionLock) {
            dialogSession += 1L
            notices.clear()
        }
    }

    fun clearError() { state = state.clear() }

    fun run(fallback: String, action: suspend () -> Unit) {
        runner.launch(
            onStart = { state = OperationState.Running },
            onSuccess = { state = OperationState.Idle },
            onCancel = { state = OperationState.Idle },
            onError = { state = OperationState.Failed(it.message ?: fallback) },
        ) {
            action()
        }
    }

    internal fun close() {
        notices.close()
        runner.close()
    }

    override fun onCleared() = close()
}

@Composable
internal fun settingsOperation(key: String): SettingsOperation {
    val owner = checkNotNull(LocalActivity.current as? ViewModelStoreOwner)
    return remember(owner, key) { ViewModelProvider(owner)[key, SettingsOperation::class.java] }
}
