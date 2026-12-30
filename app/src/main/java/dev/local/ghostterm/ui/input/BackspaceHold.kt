package dev.local.ghostterm.ui.input

/** What one single-character backward delete should send. */
internal enum class BackspaceAction { Single, Word }

/**
 * Decides when a held Backspace starts deleting whole words.
 *
 * The keyboard repeats `deleteSurroundingText` on its own schedule while the key is held.
 * Nothing here schedules or repeats keys: each call to [action] answers one request from the
 * keyboard, so releasing the key stops input at once with no trailing deletes.
 *
 * A keyboard's first repeat waits for the long-press delay (about 500 ms on Android), which is
 * much longer than its repeat interval. That first gap is allowed up to
 * [FIRST_REPEAT_GRACE_MS] without moving the press time. Once repeats are established, a gap of
 * at least twice the observed repeat interval (and at least [MIN_RELEASE_GAP_MS]) means the key
 * was released and pressed again, so the next request starts a fresh hold. A quick tap right
 * after a long hold is therefore a single character delete, not another word delete.
 */
internal class BackspaceHold {
    private sealed interface HoldState {
        data object Idle : HoldState
        data class Pressed(val start: Long) : HoldState
        data class FirstRepeat(val start: Long, val previous: Long) : HoldState
        data class Repeating(val start: Long, val previous: Long, val interval: Long) : HoldState
    }

    private var state: HoldState = HoldState.Idle

    fun action(now: Long): BackspaceAction = when (val current = state) {
        HoldState.Idle -> {
            state = HoldState.Pressed(start = now)
            BackspaceAction.Single
        }
        is HoldState.Pressed -> {
            val gap = now - current.start
            state = if (gap in 0L..FIRST_REPEAT_GRACE_MS) {
                HoldState.FirstRepeat(start = current.start, previous = now)
            } else {
                HoldState.Pressed(start = now)
            }
            BackspaceAction.Single
        }
        is HoldState.FirstRepeat -> {
            val gap = now - current.previous
            if (gap in 0L..MAX_REPEAT_INTERVAL_MS) {
                state = HoldState.Repeating(start = current.start, previous = now, interval = gap)
                if (now - current.start >= HOLD_TO_WORD_MS) BackspaceAction.Word else BackspaceAction.Single
            } else {
                state = HoldState.Pressed(start = now)
                BackspaceAction.Single
            }
        }
        is HoldState.Repeating -> {
            val gap = now - current.previous
            val releaseGap = maxOf(MIN_RELEASE_GAP_MS, current.interval * 2)
            if (gap in 0L until releaseGap) {
                val nextInterval = ((current.interval + gap) / 2).coerceAtMost(MAX_REPEAT_INTERVAL_MS)
                state = HoldState.Repeating(start = current.start, previous = now, interval = nextInterval)
                if (now - current.start >= HOLD_TO_WORD_MS) BackspaceAction.Word else BackspaceAction.Single
            } else {
                state = HoldState.Pressed(start = now)
                BackspaceAction.Single
            }
        }
    }

    fun reset() {
        state = HoldState.Idle
    }

    companion object {
        /** Holding Backspace this long turns it into word deletion. */
        const val HOLD_TO_WORD_MS = 3_000L

        /** The first repeat waits for the long-press delay, about 500 ms, plus jitter. */
        const val FIRST_REPEAT_GRACE_MS = 650L

        /** Slowest repeat cadence that counts as a held key rather than deliberate tapping. */
        const val MAX_REPEAT_INTERVAL_MS = 200L

        /** Smallest gap treated as a release once a repeat cadence has been measured. */
        const val MIN_RELEASE_GAP_MS = 80L
    }
}
