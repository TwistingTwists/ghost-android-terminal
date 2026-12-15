package dev.local.ghostterm.ui.components

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Retain a single confirmed operation and its result across settings navigation. */
internal class SettingsOperation : ViewModel() {
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    fun clearError() { error = null }

    fun run(fallback: String, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        viewModelScope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: fallback
            } finally {
                busy = false
            }
        }
    }
}

@Composable
internal fun settingsOperation(key: String): SettingsOperation {
    val owner = checkNotNull(LocalActivity.current as? ViewModelStoreOwner)
    return remember(owner, key) { ViewModelProvider(owner)[key, SettingsOperation::class.java] }
}
