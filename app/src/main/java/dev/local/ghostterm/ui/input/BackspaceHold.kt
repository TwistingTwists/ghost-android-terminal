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
    private var start = NO_HOLD
    private var previous = NO_HOLD
    private var interval = NO_INTERVAL
    private var requests = 0

    fun action(now: Long): BackspaceAction {
        if (start != NO_HOLD && continues(now)) {
            val gap = now - previous
            if (requests >= 2) interval = if (interval == NO_INTERVAL) gap else (interval + gap) / 2
            previous = now
            requests++
        } else {
            start = now
            previous = now
            interval = NO_INTERVAL
            requests = 1
        }
        return if (now - start >= HOLD_TO_WORD_MS) BackspaceAction.Word else BackspaceAction.Single
    }

    fun reset() {
        start = NO_HOLD
        previous = NO_HOLD
        interval = NO_INTERVAL
        requests = 0
    }

    private fun continues(now: Long): Boolean {
        val gap = now - previous
        if (gap < 0) return false
        if (requests < 3) return gap <= FIRST_REPEAT_GRACE_MS
        return gap < maxOf(MIN_RELEASE_GAP_MS, interval * 2)
    }

    companion object {
        /** Holding Backspace this long turns it into word deletion. */
        const val HOLD_TO_WORD_MS = 3_000L

        /** The first repeat waits for the long-press delay, about 500 ms, plus jitter. */
        const val FIRST_REPEAT_GRACE_MS = 650L

        /** Smallest gap treated as a release once a repeat cadence has been measured. */
        const val MIN_RELEASE_GAP_MS = 80L

        private const val NO_HOLD = Long.MIN_VALUE
        private const val NO_INTERVAL = -1L
    }
}
