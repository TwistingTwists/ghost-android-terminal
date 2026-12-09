package dev.local.ghostterm.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class Feedback {
    private val current = MutableStateFlow<String?>(null)
    private val messages = current.asStateFlow()

    fun observe() = messages

    fun clear() { current.value = null }
    fun report(message: String) { current.value = message }

    inline fun perform(fallback: String = "Terminal action failed.", action: () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            report(error.message ?: fallback)
        }
    }
}
