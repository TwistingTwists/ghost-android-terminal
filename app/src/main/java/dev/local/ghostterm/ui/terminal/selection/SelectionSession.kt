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
    val isActive: () -> Boolean = { true },
    val adjustBounds: (Int, Int) -> Boolean = { _, _ -> false },
)

internal enum class SelectionCopy { Copied, Stale, Empty }

/**
 * Idle --begin--> Active --startDrag--> Dragging --endDrag--> Active
 * Any --clear / copy / invalidation--> Idle
 *
 * Begin opens the new source before it replaces the active attempt: a failed open leaves the
 * current attempt alone. On success the old UI is released after the new attempt is installed,
 * without calling the old source's clear, because a Reader keeps both attempts on one screen and
 * clearing the old one would wipe the new selection.
 *
 * Only the active attempt is observable. Pointer offsets and handle state belong to the gesture
 * owner and enter through the drag events. Delayed actions present their original identity.
 */
internal class SelectionSession(private val onEnd: () -> Unit) {
    private var active by mutableStateOf<SelectionAttempt?>(null)
    private var drag: SelectionAttempt? = null
    val current get() = active
    val dragging get() = drag != null && drag === active

    fun begin(open: () -> SelectionAttempt?): Boolean {
        val previous = active
        val opened = open() ?: return false
        if (opened === previous) return true
        active = opened
        drag = null
        if (previous != null) onEnd()
        return true
    }

    fun startDrag(expected: SelectionAttempt): Boolean {
        if (expected !== active) return false
        drag = expected
        return true
    }

    fun endDrag(expected: SelectionAttempt? = drag) {
        if (expected != null && drag === expected) drag = null
    }

    fun clear() = clear(active)

    fun clear(expected: SelectionAttempt?) {
        if (expected == null || expected !== active) return
        active = null
        if (drag === expected) drag = null
        expected.clear()
        onEnd()
    }

    fun move(expected: SelectionAttempt, x: Int, y: Int, edit: SelectionEdit): Boolean {
        if (expected !== active) return false
        if (expected.edit(x, y, edit)) return true
        clear(expected)
        return false
    }

    fun adjustBounds(expected: SelectionAttempt, left: Int, right: Int): Boolean {
        if (expected !== active) return false
        if (expected.adjustBounds(left, right)) return true
        clear(expected)
        return false
    }

    fun copy(expected: SelectionAttempt, original: String? = null, replacement: String? = null): SelectionCopy {
        if (expected !== active) return SelectionCopy.Stale
        val text = expected.text()
        if (text.isNullOrEmpty()) {
            clear(expected)
            return SelectionCopy.Empty
        }
        if (original != null && original != text) {
            clear(expected)
            return SelectionCopy.Stale
        }
        expected.copy(replacement ?: text)
        clear(expected)
        return SelectionCopy.Copied
    }

    /** Ends an attempt whose source no longer holds a live selection. */
    fun reconcile() {
        val attempt = active ?: return
        if (!attempt.isActive()) clear(attempt)
    }
}
