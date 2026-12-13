package dev.local.ghostterm.core

import dev.local.ghostterm.core.input.PasteTarget

/**
 * The gate in front of one session's pty.
 *
 * A session can outlive its child: the engine keeps the last frame, so the screen stays readable
 * while there is no shell to type at. Both [write] and [capturePaste] drop input
 * while the gate is shut. Dropping rather than buffering is the point — a keystroke held for the
 * shell that has gone would land in whichever shell comes next, answering a question the user
 * never saw. Nothing typed while shut is replayed after [reopen], for the same reason.
 */
class InputGate {
    private val lock = Any()
    private var open = true
    private var generation = 0L

    val isOpen: Boolean get() = synchronized(lock) { open }

    /** Runs [write], or drops it while the gate is shut. */
    fun write(action: () -> Unit) = synchronized(lock) { if (open) action() }

    /** Bind both queued edits and paths to one child. Test and write under the same lock. */
    private fun <T> capture(write: (T) -> Boolean): ((T) -> Boolean)? = synchronized(lock) {
        if (!open) return null
        val child = generation
        return { value ->
            synchronized(lock) { open && generation == child && write(value) }
        }
    }

    fun capturePaste(write: PasteTarget): PasteTarget? = capture(write::submit)?.let(::PasteTarget)

    fun captureEdit(write: () -> Unit): () -> Boolean {
        val edit = capture<Unit> { write(); true } ?: return { false }
        return { edit(Unit) }
    }

    /** The child left: from here every keystroke is dropped. */
    fun close() {
        synchronized(lock) {
            generation += 1
            open = false
        }
    }

    /** A child is there again. Whatever was typed while the gate was shut stays dropped. */
    fun reopen() {
        synchronized(lock) { open = true }
    }
}
