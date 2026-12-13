package dev.local.ghostterm.ui.workspace

import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.ui.components.RowStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawerModelTest {
    @Test
    fun closeProtectsBusyUnknownAndReconnectingSessions() {
        val live = session("build")
        assertTrue(live.canCloseDirectly("zsh"))
        assertTrue(!live.canCloseDirectly("codex"))
        assertTrue(!live.canCloseDirectly(null))
        assertTrue(!live.copy(disconnected = true).canCloseDirectly("sh"))
    }

    private fun session(name: String, exitCode: Int? = null) =
        SessionInfo(SessionId(name), Environment.Alpine, name, exitCode)

    @Test
    fun marksTheSelectedSessionActiveAndTheRestRunning() {
        // The drawer is the only session list now, so the row's status is decided in one place:
        // the session on screen is Active, a live shell behind it is Running.
        val rows = listOf(session("a"), session("b")).drawerRunning(SessionId("b"))

        assertEquals(listOf(RowStatus.Running, RowStatus.Active), rows.map { it.status })
        assertEquals("b", rows[1].name)
    }

    @Test
    fun keepsAShellWithNoSelectionRunningRatherThanActive() {
        // A session can be open while nothing is selected (the list is restored before the
        // selection is): no row may claim to be on screen then.
        val rows = listOf(session("a")).drawerRunning(null)

        assertEquals(RowStatus.Running, rows.single().status)
    }

    @Test
    fun omitsExitedShellsFromTheDrawer() {
        val sessions = listOf(session("live"), session("dead", exitCode = 0), session("live2"))

        assertEquals(listOf("live", "live2"), sessions.drawerRunning(null).map { it.name })
    }

    @Test
    fun keepsAReconnectingSessionRunningRatherThanExited() {
        // The child has gone but the session has not: the engine still holds the frame, so the
        // row says it is on its way back instead of joining the exited shells.
        val down = SessionInfo(SessionId("down"), Environment.Alpine, "build", disconnected = true, attempt = 2)

        val row = down.drawerRow(null)

        assertEquals(RowStatus.Reconnecting, row.status)
        assertEquals(listOf("build"), listOf(down).drawerRunning(null).map { it.name })
    }

    @Test
    fun doesNotRepeatTheEnvironmentWhenTheSessionIsNamedAfterIt() {
        // "Alpine" over "Alpine · This phone" says the same word twice and truncates the rest.
        assertEquals("This phone", session("Alpine").drawerRow(null).detail)
    }

    @Test
    fun keepsTheEnvironmentForARenamedSession() {
        val renamed = SessionInfo(SessionId("x"), Environment.Alpine, "build")

        assertEquals("Alpine · This phone", renamed.drawerRow(null).detail)
    }
}
