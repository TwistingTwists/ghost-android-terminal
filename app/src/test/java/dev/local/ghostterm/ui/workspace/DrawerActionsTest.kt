package dev.local.ghostterm.ui.workspace

import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Environment
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The drawer's actions for one snapshot of the distro states: a shell for each installed guest and
 * one SSH listener per ready guest, with Ubuntu getting the second connection action.
 */
class DrawerActionsTest {
    private fun state(vararg states: Pair<Environment, DistroState>) = WorkspaceState(
        sessions = emptyList(),
        distros = states.toMap(),
        token = null,
        tab = WorkspaceTab.Sessions,
        selected = null,
        keyboardSession = null,
        fullscreen = false,
        drawerOpen = false,
        fontSize = 13f,
        mountPhone = true,
        phonePermission = true,
        askForPhoneStorage = false,
        openAfterStorageRequest = false,
        openAfterSetup = emptySet(),
        openedOnLaunch = true,
    )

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
