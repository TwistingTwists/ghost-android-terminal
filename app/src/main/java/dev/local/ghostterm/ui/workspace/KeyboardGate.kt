package dev.local.ghostterm.ui.workspace

import kotlinx.coroutines.withTimeoutOrNull

/**
 * Defer grid changes while a previously visible keyboard is hidden by the application.
 *
 * Ready --cover(height > 0)--> Suppressed(height) --restore--> Restoring(height)
 *   ^                            ^                                   |
 *   |                            +------- cover or interruption -----+
 *   +------------------ original height reached or timeout -----------+
 *
 * A nested overlay inherits the first target. A late completion cannot release a newer gate.
 */
internal class KeyboardGate(savedHeight: Int = 0) {
    private sealed class Phase(val height: Int) {
        data object Ready : Phase(0)
        class Suppressed(height: Int) : Phase(height)
        class Restoring(height: Int) : Phase(height)
    }

    private var phase: Phase = if (savedHeight > 0) Phase.Suppressed(savedHeight) else Phase.Ready
    val ready get() = phase === Phase.Ready
    val pendingHeight get() = phase.height

    fun cover(height: Int) {
        val target = if (ready) height else pendingHeight
        if (target > 0) phase = Phase.Suppressed(target)
    }

    /** The caller supplies platform events. Only the winning restoration delivers a grid. */
    suspend fun restore(request: () -> Unit, awaitHeight: suspend (Int) -> Unit, reportGrid: () -> Unit) {
        val paused = phase as? Phase.Suppressed ?: return
        val attempt = Phase.Restoring(paused.height)
        phase = attempt
        try {
            request()
            // A hardware keyboard or rotation can make the old height unreachable.
            withTimeoutOrNull(900) { awaitHeight(attempt.height) }
            if (phase === attempt) {
                phase = Phase.Ready
                reportGrid()
            }
        } finally {
            if (phase === attempt) phase = paused
        }
    }
}
