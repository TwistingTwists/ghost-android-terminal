package dev.local.ghostterm.ui.terminal.selection

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.local.ghostterm.core.SelectionEdit

/** A capability bound to a single runtime token or immutable Reader source. */
internal class SelectionAttempt(
    val edit: (Int, Int, SelectionEdit) -> Boolean,
    val text: () -> String?,
    val clear: () -> Unit,
    val copy: (String) -> Unit,
)

/**
 * Idle --begin--> Active --touch--> Dragging --up/cancel--> Active
 * Any --clear / copy / invalidation--> Idle
 * Begin supersedes an attempt. Delayed actions must present their original identity.
 * Only the source stores endpoints. Pointer offsets belong to the gesture adapter.
 */
internal class SelectionSession(private val onEnd: () -> Unit) {
    private sealed interface Phase {
        val attempt: SelectionAttempt?
        data object Idle : Phase { override val attempt: SelectionAttempt? = null }
        class Active(override val attempt: SelectionAttempt) : Phase
        class Dragging(override val attempt: SelectionAttempt) : Phase
    }
    private var phase by mutableStateOf<Phase>(Phase.Idle)
    val current get() = phase.attempt
    var dragging: Boolean
        get() = phase is Phase.Dragging
        set(value) {
            val attempt = current ?: return
            if (value != dragging) phase = if (value) Phase.Dragging(attempt) else Phase.Active(attempt)
        }

    fun begin(open: () -> SelectionAttempt?): Boolean {
        clear()
        val attempt = open() ?: return false
        phase = Phase.Active(attempt)
        return true
    }

    fun clear(expected: SelectionAttempt? = current) {
        if (expected == null || expected !== current) return
        phase = Phase.Idle
        expected.clear()
        onEnd()
    }

    fun move(expected: SelectionAttempt, x: Int, y: Int, edit: SelectionEdit): Boolean {
        if (current !== expected) return false
        if (expected.edit(x, y, edit)) return true
        clear(expected)
        return false
    }

    fun copy(expected: SelectionAttempt, original: String? = null, replacement: String? = null) {
        if (current !== expected) return
        val text = expected.text()
        if (!text.isNullOrEmpty() && (original == null || original == text)) expected.copy(replacement ?: text)
        clear(expected)
    }
}
