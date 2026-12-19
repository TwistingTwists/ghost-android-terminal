package dev.local.ghostterm.ui.workspace

import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.ui.notices.NoticeSourceOrder
import dev.local.ghostterm.ui.notices.NoticeTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The overlay a session earns, the words it prints, and its projection onto a shared [LiveChip]:
 * the terminal itself is never touched, so these values are the whole of what the user reads.
 */
class SessionOverlayTest {
    private fun session(
        exitCode: Int? = null,
        disconnected: Boolean = false,
        attempt: Int = 0,
        lastError: String? = null,
    ) = SessionInfo(SessionId("build"), Environment.Alpine, "build", exitCode, disconnected, attempt, lastError)

    private fun inputSuspended(info: SessionInfo): Boolean = sessionOverlay(info) != null

    @Test
    fun saysNothingWhileTheSessionIsLive() {
        val live = session()
        assertNull(sessionOverlay(live))
        assertFalse(inputSuspended(live))
    }

    @Test
    fun countsTheAttemptOnceThereIsOne() {
        assertEquals("Reconnecting…", sessionOverlay(session(disconnected = true))?.text())
        assertEquals("Reconnecting… attempt 3", sessionOverlay(session(disconnected = true, attempt = 3))?.text())
    }

    @Test
    fun keepsTheReasonForTheOverlayWhenOneIsKnown() {
        val info = session(disconnected = true, attempt = 2, lastError = "connection reset")
        assertEquals(
            SessionOverlay.Reconnecting(attempt = 2, reason = "connection reset"),
            sessionOverlay(info),
        )
        assertTrue(inputSuspended(info))
    }

    @Test
    fun spellsOutASessionThatIsOver() {
        val info = session(exitCode = 7)
        assertEquals(SessionOverlay.Ended(7), sessionOverlay(info))
        assertEquals("Session ended", sessionOverlay(info)?.text())
        assertTrue(inputSuspended(info))
    }

    @Test
    fun theEndOfTheSessionWinsOverADisconnect() {
        val info = session(exitCode = 0, disconnected = true, attempt = 4, lastError = "connection reset")
        val overlay = requireNotNull(sessionOverlay(info))
        assertEquals(SessionOverlay.Ended(0), overlay)
        assertTrue(inputSuspended(info))

        var reopened = false
        val chip = overlay.toLiveChip { reopened = true }
        assertEquals("Session ended", chip.text)
        assertNull(chip.detail)
        assertEquals(NoticeTone.Warning, chip.tone)
        assertEquals(NoticeSourceOrder.CONNECTION, chip.source)
        assertFalse(chip.isTransfer)
        assertEquals("New session", chip.action?.label)
        chip.action?.onClick?.invoke()
        assertTrue(reopened)
    }

    @Test
    fun aSessionTheHostEndedIsWordedAsEndedAndNeverAsAReconnect() {
        // A transport that reports the far end closed the session leaves the same state a one-shot
        // command does, so the overlay offers a new session instead of counting tries.
        val ended = requireNotNull(sessionOverlay(session(exitCode = 0)))

        assertEquals(SessionOverlay.Ended(0), ended)
        assertEquals("Session ended", ended.text())
        assertFalse(ended is SessionOverlay.Reconnecting)
    }

    @Test
    fun reconnectingProjectsToProgressLiveChipWithOptionalReason() {
        val withoutReason = SessionOverlay.Reconnecting(attempt = 0, reason = null).toLiveChip()
        assertEquals("local-session-reconnecting", withoutReason.key)
        assertEquals("Reconnecting…", withoutReason.text)
        assertNull(withoutReason.detail)
        assertNull(withoutReason.progress)
        assertEquals(NoticeTone.Progress, withoutReason.tone)
        assertNull(withoutReason.action)
        assertEquals(NoticeSourceOrder.CONNECTION, withoutReason.source)
        assertFalse(withoutReason.isTransfer)

        val blankReason = SessionOverlay.Reconnecting(attempt = 1, reason = "   ").toLiveChip()
        assertEquals("Reconnecting… attempt 1", blankReason.text)
        assertNull(blankReason.detail)

        val withReason = SessionOverlay.Reconnecting(attempt = 2, reason = "broken pipe").toLiveChip()
        assertEquals("Reconnecting… attempt 2", withReason.text)
        assertEquals("broken pipe", withReason.detail)
        assertEquals(NoticeTone.Progress, withReason.tone)
        assertNull(withReason.action)
    }

    @Test
    fun endedProjectsToWarningLiveChipWithOptionalNewSessionAction() {
        val withoutAction = SessionOverlay.Ended(exitCode = 130).toLiveChip(onNewSession = null)
        assertEquals("local-session-ended-130", withoutAction.key)
        assertEquals("Session ended", withoutAction.text)
        assertNull(withoutAction.detail)
        assertNull(withoutAction.progress)
        assertEquals(NoticeTone.Warning, withoutAction.tone)
        assertNull(withoutAction.action)
        assertEquals(NoticeSourceOrder.CONNECTION, withoutAction.source)
        assertFalse(withoutAction.isTransfer)

        var clicks = 0
        val withAction = SessionOverlay.Ended(exitCode = 1).toLiveChip { clicks++ }
        assertNotNull(withAction.action)
        assertEquals("New session", withAction.action?.label)
        withAction.action?.onClick?.invoke()
        assertEquals(1, clicks)
    }
}
