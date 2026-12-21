package dev.local.ghostterm.ui.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceControlAndStorageTest {

    private fun state(
        tab: WorkspaceTab = WorkspaceTab.Sessions,
        storage: StorageAccess = StorageAccess.Off,
        developerMode: DeveloperMode = DeveloperMode.Locked(),
        revealToken: Boolean = false,
    ) = WorkspaceState(
        sessions = emptyList(),
        distros = emptyMap(),
        token = "secret",
        tab = tab,
        selected = null,
        keyboardSession = null,
        fullscreen = false,
        fontSize = 13f,
        storage = storage,
        developerMode = developerMode,
        openedOnLaunch = true,
        revealToken = revealToken,
    )

    @Test
    fun developerModeRequiresTenTapsAndShowsProgressAfterThree() {
        var mode: DeveloperMode = DeveloperMode.Locked()
        assertFalse(mode.enabled)
        assertEquals(10, (mode as DeveloperMode.Locked).remaining)
        assertFalse(mode.showProgress)

        repeat(2) {
            mode = mode.tap()
            val locked = mode as DeveloperMode.Locked
            assertFalse(locked.enabled)
            assertFalse(locked.showProgress)
        }

        for (expectedTaps in 3..9) {
            mode = mode.tap()
            val locked = mode as DeveloperMode.Locked
            assertEquals(expectedTaps, locked.taps)
            assertEquals(10 - expectedTaps, locked.remaining)
            assertTrue(locked.showProgress)
            assertFalse(locked.enabled)
        }

        mode = mode.tap()
        assertEquals(DeveloperMode.Enabled, mode)
        assertTrue(mode.enabled)
        assertEquals(DeveloperMode.Enabled, mode.tap())

        assertEquals(DeveloperMode.Locked(0), mode.disable())
        assertEquals(DeveloperMode.Locked(0), DeveloperMode.Locked(5).disable())
        assertEquals(DeveloperMode.Locked(0), DeveloperMode.from(false))
        assertEquals(DeveloperMode.Enabled, DeveloperMode.from(true))
    }

    @Test
    fun developerModePromptHandlesSingularAndPlural() {
        assertEquals("7 more taps to enable developer mode", developerModePrompt(7))
        assertEquals("1 more tap to enable developer mode", developerModePrompt(1))
    }

    @Test
    fun storageAccessResolvesAndTransitionsWithoutLeakingOptIn() {
        assertEquals(StorageAccess.Off, StorageAccess.resolve(mountEnabled = false, hasPermission = false))
        assertEquals(StorageAccess.Off, StorageAccess.resolve(mountEnabled = false, hasPermission = true))
        assertEquals(StorageAccess.Active, StorageAccess.resolve(mountEnabled = true, hasPermission = true))
        assertEquals(StorageAccess.MissingPermission, StorageAccess.resolve(mountEnabled = true, hasPermission = false))
        assertEquals(
            StorageAccess.Requesting,
            StorageAccess.resolve(mountEnabled = false, hasPermission = false, requesting = true),
        )

        assertFalse(StorageAccess.Off.enabled)
        assertFalse(StorageAccess.Off.needsGrant)
        assertFalse(StorageAccess.Requesting.enabled)
        assertFalse(StorageAccess.Requesting.needsGrant)
        assertTrue(StorageAccess.Active.enabled)
        assertFalse(StorageAccess.Active.needsGrant)
        assertTrue(StorageAccess.MissingPermission.enabled)
        assertTrue(StorageAccess.MissingPermission.needsGrant)

        assertEquals(StorageAccess.Active, StorageAccess.Off.enable(hasPermission = true))
        assertEquals(StorageAccess.Requesting, StorageAccess.Off.enable(hasPermission = false))
        assertEquals(StorageAccess.Requesting, StorageAccess.Requesting.enable(hasPermission = false))
        assertEquals(StorageAccess.Requesting, StorageAccess.Requesting.enable(hasPermission = true))
        assertEquals(StorageAccess.Active, StorageAccess.Requesting.settle(hasPermission = true))
        assertEquals(StorageAccess.Off, StorageAccess.Requesting.settle(hasPermission = false))

        assertEquals(StorageAccess.MissingPermission, StorageAccess.Active.settle(hasPermission = false))
        assertEquals(StorageAccess.Active, StorageAccess.MissingPermission.settle(hasPermission = true))
        assertEquals(StorageAccess.MissingPermission, StorageAccess.MissingPermission.settle(hasPermission = false))
        assertEquals(StorageAccess.Active, StorageAccess.MissingPermission.enable(hasPermission = true))
        assertEquals(StorageAccess.MissingPermission, StorageAccess.MissingPermission.enable(hasPermission = false))

        for (access in StorageAccess.entries) {
            assertEquals(StorageAccess.Off, access.disable())
        }
        assertEquals(StorageAccess.Off, StorageAccess.Off.settle(hasPermission = true))
    }

    @Test
    fun workspaceStateGatesControlTabAndClearsSecretsWhenLocked() {
        val locked = state(developerMode = DeveloperMode.Locked())
        assertEquals(WorkspaceTab.Sessions, locked.allowedTab(WorkspaceTab.Control))
        assertEquals(WorkspaceTab.About, locked.allowedTab(WorkspaceTab.About))
        assertEquals(WorkspaceTab.Distros, locked.allowedTab(WorkspaceTab.Distros))

        val enabled = state(developerMode = DeveloperMode.Enabled)
        assertEquals(WorkspaceTab.Control, enabled.allowedTab(WorkspaceTab.Control))
        assertEquals(WorkspaceTab.About, enabled.allowedTab(WorkspaceTab.About))

        val fromControl = state(
            tab = WorkspaceTab.Control,
            developerMode = DeveloperMode.Enabled,
            revealToken = true,
        ).withDeveloperMode(DeveloperMode.Locked(0))
        assertEquals(WorkspaceTab.Sessions, fromControl.tab)
        assertFalse(fromControl.revealToken)
        assertFalse(fromControl.developerMode.enabled)

        val fromAbout = state(
            tab = WorkspaceTab.About,
            developerMode = DeveloperMode.Enabled,
            revealToken = true,
        ).withDeveloperMode(DeveloperMode.Locked(0))
        assertEquals(WorkspaceTab.About, fromAbout.tab)
        assertFalse(fromAbout.revealToken)
        assertFalse(fromAbout.developerMode.enabled)
    }
}
