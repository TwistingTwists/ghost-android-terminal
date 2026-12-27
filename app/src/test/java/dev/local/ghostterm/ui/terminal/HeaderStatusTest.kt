package dev.local.ghostterm.ui.terminal

import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The header status dot's pure state and accessibility decisions. */
class HeaderStatusTest {
    private val id = SessionId("header-status")

    @Test
    fun reportsConnectedForALiveLocalSession() {
        val local = SessionInfo(id, Environment.Android, "Phone")
        assertEquals(HeaderStatus.Connected, headerStatus(local))
    }

    @Test
    fun reportsConnectedForAnAttachedLinkedPaneWithNoLocalSession() {
        assertEquals(HeaderStatus.Connected, headerStatus(null))
    }

    @Test
    fun reportsReconnectingWhenTheLocalSessionIsDisconnected() {
        val local = SessionInfo(id, Environment.Android, "Phone", disconnected = true)
        assertEquals(HeaderStatus.Reconnecting, headerStatus(local))
    }

    @Test
    fun reportsExitedWhenTheLocalSessionHasAnExitCode() {
        val local = SessionInfo(id, Environment.Android, "Phone", exitCode = 0)
        assertEquals(HeaderStatus.Exited, headerStatus(local))
    }

    @Test
    fun letsReconnectingWinWhenDisconnectedAlsoHasAnExitCode() {
        val local = SessionInfo(id, Environment.Android, "Phone", exitCode = 1, disconnected = true)
        assertEquals(HeaderStatus.Reconnecting, headerStatus(local))
    }

    @Test
    fun labelsEveryStateForTalkBack() {
        assertEquals(
            listOf("Connected", "Reconnecting", "Exited"),
            HeaderStatus.entries.map { it.label },
        )
    }

    @Test
    fun fillsOnlyTheHealthyDotSoDisconnectedAndExitedAreNotColorOnly() {
        assertTrue(HeaderStatus.Connected.isFilledDot())
        assertFalse(HeaderStatus.Reconnecting.isFilledDot())
        assertFalse(HeaderStatus.Exited.isFilledDot())
    }
}
