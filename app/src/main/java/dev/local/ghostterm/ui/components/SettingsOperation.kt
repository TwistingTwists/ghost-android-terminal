package dev.local.ghostterm.ui.components

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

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

/** Retain a single confirmed operation and its result across settings navigation. */
internal class SettingsOperation : ViewModel() {
    private var state by mutableStateOf<OperationState>(OperationState.Idle)
    val busy get() = state == OperationState.Running
    val error get() = (state as? OperationState.Failed)?.message

    fun clearError() { state = state.clear() }

    fun run(fallback: String, action: suspend () -> Unit) {
        if (state == OperationState.Running) return
        state = OperationState.Running
        viewModelScope.launch {
            try {
                action()
                state = OperationState.Idle
            } catch (cancelled: CancellationException) {
                state = OperationState.Idle
                throw cancelled
            } catch (failure: Exception) {
                state = OperationState.Failed(failure.message ?: fallback)
            }
        }
    }
}

@Composable
internal fun settingsOperation(key: String): SettingsOperation {
    val owner = checkNotNull(LocalActivity.current as? ViewModelStoreOwner)
    return remember(owner, key) { ViewModelProvider(owner)[key, SettingsOperation::class.java] }
}
