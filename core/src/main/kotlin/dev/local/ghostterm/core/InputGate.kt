package dev.local.ghostterm.core

/**
 * The gate in front of one session's pty.
 *
 * A session can outlive its child: the engine keeps the last frame, so the screen stays readable
 * while there is no shell to type at. [write] is the only way into the pty and it drops everything
 * while the gate is shut. Dropping rather than buffering is the point — a keystroke held for the
 * shell that has gone would land in whichever shell comes next, answering a question the user
 * never saw. Nothing typed while shut is replayed after [reopen], for the same reason.
 */
class InputGate {
    private val lock = Any()
    private var open = true

    val isOpen: Boolean get() = synchronized(lock) { open }

    /** Runs [write], or drops it while the gate is shut. */
    fun write(action: () -> Unit) = synchronized(lock) { if (open) action() }

    /** The child left: from here every keystroke is dropped. */
    fun close() {
        synchronized(lock) { open = false }
    }

    /** A child is there again. Whatever was typed while the gate was shut stays dropped. */
    fun reopen() {
        synchronized(lock) { open = true }
    }
}
