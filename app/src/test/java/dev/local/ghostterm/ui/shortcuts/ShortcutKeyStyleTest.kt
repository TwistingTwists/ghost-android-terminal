package dev.local.ghostterm.ui.shortcuts

import dev.local.ghostterm.ui.theme.GlassRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** The shortcut bar's pure state-to-face decisions, without Compose or a device. */
class ShortcutKeyStyleTest {
    @Test
    fun defaultKeysPaintThePanelGlassFace() {
        assertEquals(GlassRole.Panel, shortcutKeyRole(latched = false, emphasized = false))
    }

    @Test
    fun latchedCtrlPaintsTheSelectedGlassFace() {
        assertEquals(GlassRole.Selected, shortcutKeyRole(latched = true, emphasized = false))
        assertNotEquals(GlassRole.Panel, shortcutKeyRole(latched = true, emphasized = false))
    }

    @Test
    fun emphasizedExitKeepsARaisedFaceDistinctFromLatchedCtrl() {
        assertEquals(GlassRole.Raised, shortcutKeyRole(latched = false, emphasized = true))
        assertEquals(GlassRole.Selected, shortcutKeyRole(latched = true, emphasized = true))
    }

    @Test
    fun shortcutKeysNeverRequestTheRecordingOrErrorRoles() {
        val roles = listOf(false, true).flatMap { latched ->
            listOf(false, true).map { emphasized -> shortcutKeyRole(latched, emphasized) }
        }
        assertEquals(setOf(GlassRole.Panel, GlassRole.Raised, GlassRole.Selected), roles.toSet())
    }

    @Test
    fun pressingScalesTheFaceAndReleasingRestoresIt() {
        assertEquals(0.95f, keyPressScale(pressed = true), 0.0001f)
        assertEquals(1f, keyPressScale(pressed = false), 0.0001f)
    }

    @Test
    fun disabledUploadKeyDimsOnlyItsFaceToFiftyFivePercent() {
        assertEquals(1f, uploadFaceAlpha(enabled = true), 0.0001f)
        assertEquals(0.55f, uploadFaceAlpha(enabled = false), 0.0001f)
    }
}
