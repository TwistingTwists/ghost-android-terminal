package dev.local.ghostterm.ui.input

/** What one single-character backward delete should send. */
internal enum class BackspaceAction { Single, Word }

/**
 * Decides when a held Backspace starts deleting whole words.
 *
 * The keyboard repeats `deleteSurroundingText` on its own schedule while the key is held.
 * Nothing here schedules or repeats keys: each call to [action] answers one request from the
 * keyboard, so releasing the key stops input at once with no trailing deletes. A gap longer than
 * [HOLD_GAP_MS] means the key was released and pressed again, so the next request starts a fresh
 * hold.
 */
internal class BackspaceHold {
    private var start = NO_HOLD
    private var previous = NO_HOLD

    fun action(now: Long): BackspaceAction {
        if (start == NO_HOLD || now < previous || now - previous > HOLD_GAP_MS) start = now
        previous = now
        return if (now - start >= HOLD_TO_WORD_MS) BackspaceAction.Word else BackspaceAction.Single
    }

    fun reset() {
        start = NO_HOLD
        previous = NO_HOLD
    }

    companion object {
        /** A pause longer than this ends one hold; a keyboard's repeat runs much faster. */
        const val HOLD_GAP_MS = 500L

        /** Holding Backspace this long turns it into word deletion. */
        const val HOLD_TO_WORD_MS = 3_000L

        private const val NO_HOLD = Long.MIN_VALUE
    }
}
