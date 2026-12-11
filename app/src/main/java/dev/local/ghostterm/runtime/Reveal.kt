package dev.local.ghostterm.runtime

import dev.local.ghostterm.core.Readiness

/**
 * One publish, at the end of a repaint, instead of one per pty read.
 *
 * A frame snapshot is taken per `consume()`, and a full-screen paint can be split across two of
 * them 16 ms apart (measured: [findings/01] section 7 — 40 frames produced 2 partial paints, each
 * visible for exactly 16 ms, because that is the pump's sleep). "The connection is back" therefore
 * says nothing about the screen: publishing as the bytes arrive can show half of it.
 *
 * A reveal is armed by a resync and holds the frame until the screen it was armed for is finished:
 *
 *  - a prompt mark (OSC 133) means the program is about to wait for input — publish now;
 *  - a quiet window longer than the pump loop means the paint is over — publish now;
 *  - [Limit] publishes whatever is there, because a program that never stops writing must not be
 *    able to freeze the grid.
 *
 * This is the pure half: bytes and events in, a verdict out. `PtyShell` owns the thread work.
 */
internal class Reveal(private val armedAt: Long) {
    private var arrived = 0L
    private var quietSince = armedAt
    private var prompted = false

    /** A consume() returned: [arrived] is whether it read anything, [prompted] an OSC 133 mark. */
    fun observed(now: Long, arrived: Boolean, prompted: Boolean) {
        if (!arrived) return
        this.arrived += 1
        quietSince = now
        if (prompted) this.prompted = true
    }

    /** Null while the frame should stay held. */
    fun decision(now: Long): Readiness? = when {
        arrived == 0L -> if (now - armedAt >= Limit) Readiness.Timeout else null
        prompted -> Readiness.Event
        now - quietSince >= Idle -> Readiness.Idle
        now - armedAt >= Limit -> Readiness.Timeout
        else -> null
    }

    companion object {
        /**
         * The pump sleeps 16 ms between reads and `poll()` waits up to 33 ms for the next one, so
         * a quiet window has to clear both: the floor a paint can hide in is ~49 ms.
         */
        const val Idle = 50_000_000L

        /**
         * The deadline: long enough for a respawn and a connect, short enough that a child which
         * never goes quiet cannot freeze the grid. Only a stream with no gap at all reaches it.
         */
        const val Limit = 800_000_000L
    }
}
