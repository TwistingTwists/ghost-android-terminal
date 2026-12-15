package dev.local.ghostterm.ui.workspace

import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The drawer's actions for one snapshot of the distro states: a shell for each installed guest and
 * one SSH listener per ready guest, with Ubuntu getting the second connection action.
 */
class DrawerActionsTest {
    @Test fun nestedSettingsPreserveTheOriginalKeyboardIntent() {
        val closed = KeyboardPhase.Ready.cover(false)
        assertEquals(KeyboardPhase.Ready, closed.restore())
        val covered = KeyboardPhase.Ready.cover(true).cover(false)
        assertEquals(KeyboardPhase.Suppressed, covered)
        assertEquals(KeyboardPhase.Restoring, covered.restore())
        assertEquals(KeyboardPhase.Suppressed, covered.restore().cover(false))
        val coveredReader = KeyboardPhase.RestoringReader.cover(false)
        assertEquals(KeyboardPhase.SuppressedReader, coveredReader)
        assertEquals(KeyboardPhase.RestoringReader, coveredReader.restore())
    }

    private fun state(vararg states: Pair<Environment, DistroState>) = WorkspaceState(
        sessions = emptyList(),
        distros = states.toMap(),
        token = null,
        tab = WorkspaceTab.Sessions,
        selected = null,
        keyboardSession = null,
        fullscreen = false,
        fontSize = 13f,
        mountPhone = true,
        phonePermission = true,
        askForPhoneStorage = false,
        openAfterStorageRequest = false,
        openedOnLaunch = true,
    )

    @Test
    fun removingTheSelectedShellClearsItsUiAndFallsBackToTheSurvivor() {
        val dead = SessionInfo(SessionId("dead"), Environment.Android, "dead")
        val live = SessionInfo(SessionId("live"), Environment.Android, "live")
        val before = state().copy(
            sessions = listOf(dead, live), selected = dead.id, keyboardSession = dead.id,
            pinned = setOf(dead.id, live.id), confirmClose = dead.id, rename = RenameSession(dead.id, "edit"),
            fullscreen = true,
        )
        val after = before.withSessions(listOf(live))
        assertEquals(live, after.current)
        assertEquals(1, after.count)
        assertEquals(setOf(live.id), after.pinned)
        assertEquals(null, after.confirmClose)
        assertEquals(null, after.rename)
        assertEquals(null, after.keyboardSession)
        assertEquals(true, after.fullscreen)
        assertEquals(state(), after.withSessions(emptyList()))
    }

    private fun labels(vararg states: Pair<Environment, DistroState>): List<String> {
        val snapshot = state(*states)
        return drawerEnvironments(snapshot, open = {}, openSsh = {}).map { it.label }
    }

    @Test
    fun readyGuestsEachGetAShellAndAnSshAction() {
        assertEquals(
            listOf("Android", "Alpine", "Ubuntu LTS", "SSH", "Ubuntu SSH"),
            labels(
                Environment.Alpine to DistroState.Ready,
                Environment.Ubuntu to DistroState.Ready,
            ),
        )
    }

    @Test
    fun anInstalledGuestWithoutAShellActionGetsNoSshUntilItIsReady() {
        assertEquals(
            listOf("Android", "Alpine", "Ubuntu LTS", "SSH"),
            labels(
                Environment.Alpine to DistroState.Ready,
                Environment.Ubuntu to DistroState.NeedsSetup,
            ),
        )
        assertEquals(
            listOf("Android", "Alpine", "SSH"),
            labels(
                Environment.Alpine to DistroState.Ready,
                Environment.Ubuntu to DistroState.Absent,
            ),
        )
    }
}
