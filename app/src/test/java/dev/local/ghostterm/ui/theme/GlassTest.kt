package dev.local.ghostterm.ui.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassTest {
    @Test
    fun keepsChampagneAndSelectedInkAsSeparateTokens() {
        assertEquals(Color(0xfff5d6a6), Champagne)
        assertEquals(Color(0xffffdda8), SelectedInk)
        assertNotEquals(Champagne, SelectedInk)
    }

    @Test
    fun keepsTheRecordingFaceSeparateFromSelectedAndError() {
        assertNotEquals(SelectedInk, RecordingFace)
        assertNotEquals(Champagne, RecordingFace)
        assertNotEquals(SelectedInk, RecordingFaceTop)
        assertTrue(RecordingFace.red > RecordingFace.green && RecordingFace.green >= RecordingFace.blue)
        assertTrue(RecordingFaceTop.red > RecordingFaceTop.green && RecordingFaceTop.green > RecordingFaceTop.blue)
        assertTrue(RecordingInk.red > RecordingInk.green && RecordingInk.green > RecordingInk.blue)
        assertNotEquals(RecordingFaceTop, ErrorFillTop)
        assertNotEquals(RecordingRim, ErrorRim)
        assertEquals(Color(0xff3a2423), RecordingFace)
    }

    @Test
    fun givesEveryRoleItsOwnFace() {
        assertEquals(GlassRole.entries.size, GlassRole.entries.map(::glassFace).toSet().size)
        val selected = glassFace(GlassRole.Selected)
        assertEquals(SelectedFillTop, selected.fillTop)
        assertEquals(SelectedFillBottom, selected.fillBottom)
        assertEquals(SelectedRing, selected.insetRing)
        val panel = glassFace(GlassRole.Panel)
        assertNull(panel.insetRing)
        assertEquals(GlassFillTop, panel.fillTop)
        assertEquals(GlassFillBottom, panel.fillBottom)
        assertEquals(GlassRimTop, panel.rimTop)
        assertEquals(GlassRimDeep, panel.rimDeep)
        assertEquals(GlassRimMid, panel.rimMid)
        assertEquals(GlassRimBottom, panel.rimBottom)
        val raised = glassFace(GlassRole.Raised)
        assertEquals(GlassRaisedTop, raised.fillTop)
        assertNotEquals(panel.fillTop, raised.fillTop)
        val recording = glassFace(GlassRole.Recording)
        assertEquals(RecordingFaceTop, recording.fillTop)
        assertEquals(RecordingFace, recording.fillBottom)
        assertEquals(RecordingRim, recording.rimTop)
        val error = glassFace(GlassRole.Error)
        assertEquals(ErrorFillTop, error.fillTop)
        assertEquals(ErrorFillBottom, error.fillBottom)
        assertEquals(ErrorRim, error.rimTop)
    }

    @Test
    fun supportsTheEffectOnlyOutsideInspectionAndWithHardware() {
        assertTrue(glassEffectSupported(enabled = true, inspection = false, hardwareAccelerated = true))
        assertFalse(glassEffectSupported(enabled = false, inspection = false, hardwareAccelerated = true))
        assertFalse(glassEffectSupported(enabled = true, inspection = true, hardwareAccelerated = true))
        assertFalse(glassEffectSupported(enabled = true, inspection = false, hardwareAccelerated = false))
    }

    @Test
    fun movesOnlyTheRecordingRimWhileStartedAndAnimated() {
        val active = { role: GlassRole ->
            glassMotionActive(
                role = role,
                enabled = true,
                inspection = false,
                started = true,
                animationsEnabled = true,
                hardwareAccelerated = true,
            )
        }
        assertTrue(active(GlassRole.Recording))
        for (role in GlassRole.entries.filter { it != GlassRole.Recording }) {
            assertFalse(active(role))
        }
        assertFalse(
            glassMotionActive(GlassRole.Recording, enabled = false, inspection = false, started = true, animationsEnabled = true, hardwareAccelerated = true),
        )
        assertFalse(
            glassMotionActive(GlassRole.Recording, enabled = true, inspection = true, started = true, animationsEnabled = true, hardwareAccelerated = true),
        )
        assertFalse(
            glassMotionActive(GlassRole.Recording, enabled = true, inspection = false, started = false, animationsEnabled = true, hardwareAccelerated = true),
        )
        assertFalse(
            glassMotionActive(GlassRole.Recording, enabled = true, inspection = false, started = true, animationsEnabled = false, hardwareAccelerated = true),
        )
        assertFalse(
            glassMotionActive(GlassRole.Recording, enabled = true, inspection = false, started = true, animationsEnabled = true, hardwareAccelerated = false),
        )
    }

    @Test
    fun advancesAndWrapsTheReflectionPhase() {
        assertEquals(0.25f, nextGlassPhase(0f, 0.5f, 2f), 0.0001f)
        assertEquals(0.15f, nextGlassPhase(0.9f, 0.5f, 2f), 0.0001f)
        assertEquals(0.75f, nextGlassPhase(0.75f, 0f, 2f), 0.0001f)
        assertEquals(0f, nextGlassPhase(0.4f, 1f, 0f), 0.0001f)
    }
}
