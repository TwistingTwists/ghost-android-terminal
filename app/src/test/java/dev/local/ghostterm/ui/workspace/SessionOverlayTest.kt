package dev.local.ghostterm.ui.workspace

import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The overlay a session earns, and the words it prints: the terminal itself is never touched, so
 * these strings are the whole of what the user reads.
 */
class SessionOverlayTest {
    private fun session(
        exitCode: Int? = null,
        disconnected: Boolean = false,
        attempt: Int = 0,
        lastError: String? = null,
    ) = SessionInfo(SessionId("build"), Environment.Alpine, "build", exitCode, disconnected, attempt, lastError)

    @Test
    fun saysNothingWhileTheSessionIsLive() {
        assertNull(sessionOverlay(session()))
    }

    @Test
    fun countsTheAttemptOnceThereIsOne() {
        assertEquals("Reconnecting…", sessionOverlay(session(disconnected = true))!!.text())
        assertEquals("Reconnecting… attempt 3", sessionOverlay(session(disconnected = true, attempt = 3))!!.text())
    }

    @Test
    fun keepsTheReasonForTheOverlayWhenOneIsKnown() {
        assertEquals(
            SessionOverlay.Reconnecting(attempt = 2, reason = "connection reset"),
            sessionOverlay(session(disconnected = true, attempt = 2, lastError = "connection reset")),
        )
    }

    @Test
    fun spellsOutASessionThatIsOver() {
        assertEquals(SessionOverlay.Ended(7), sessionOverlay(session(exitCode = 7)))
        assertEquals("Session ended", sessionOverlay(session(exitCode = 7))!!.text())
    }

    @Test
    fun theEndOfTheSessionWinsOverADisconnect() {
        assertEquals(SessionOverlay.Ended(0), sessionOverlay(session(exitCode = 0, disconnected = true)))
    }

    @Test
    fun aSessionTheHostEndedIsWordedAsEndedAndNeverAsAReconnect() {
        // A transport that reports the far end closed the session leaves the same state a one-shot
        // command does, so the overlay offers a new session instead of counting tries.
        val ended = sessionOverlay(session(exitCode = 0))!!

        assertEquals(SessionOverlay.Ended(0), ended)
        assertEquals("Session ended", ended.text())
        assertFalse(ended is SessionOverlay.Reconnecting)
    }
}
