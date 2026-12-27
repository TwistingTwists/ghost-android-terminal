package dev.local.ghostterm.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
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
        assertEquals(Color(0xff522e2c), RecordingFaceTop)
        assertEquals(Color(0xff9e655e), RecordingRim)
        assertEquals(Color(0xffffaea0), RecordingInk)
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
        assertEquals(PanelEdge, panel.rimTop)
        assertTrue(panel.rimTop.alpha < glassFace(GlassRole.RecordingCapsule).rimTop.alpha)
        assertEquals(Color.Transparent, panel.rimDeep)
        assertEquals(Color.Transparent, panel.rimMid)
        assertEquals(Color.Transparent, panel.rimBottom)
        val raised = glassFace(GlassRole.Raised)
        assertEquals(GlassRaisedTop, raised.fillTop)
        assertNotEquals(panel.fillTop, raised.fillTop)
        val recording = glassFace(GlassRole.Recording)
        assertEquals(RecordingFaceTop, recording.fillTop)
        assertEquals(RecordingFace, recording.fillBottom)
        assertEquals(RecordingRim, recording.rimTop)
        val capsule = glassFace(GlassRole.RecordingCapsule)
        assertEquals(CapsuleFillTop, capsule.fillTop)
        assertEquals(CapsuleFillBottom, capsule.fillBottom)
        assertNull(capsule.insetRing)
        val error = glassFace(GlassRole.Error)
        assertEquals(ErrorFillTop, error.fillTop)
        assertEquals(ErrorFillBottom, error.fillBottom)
        assertEquals(ErrorRim, error.rimTop)
    }

    @Test
    fun givesTheRecordingCapsuleDarkGlassWithTheSilverRimAndNoRedFace() {
        assertEquals(Color(0xf51e2226), CapsuleFillTop)
        assertEquals(Color(0xfc0e1013), CapsuleFillBottom)
        val capsule = glassFace(GlassRole.RecordingCapsule)
        assertEquals(CapsuleFillTop, capsule.fillTop)
        assertEquals(CapsuleFillBottom, capsule.fillBottom)
        assertEquals(GlassRimTop, capsule.rimTop)
        assertEquals(GlassRimDeep, capsule.rimDeep)
        assertEquals(GlassRimMid, capsule.rimMid)
        assertEquals(GlassRimBottom, capsule.rimBottom)
        assertEquals(GlassShadow, capsule.shadow)
        assertNull(capsule.insetRing)
        assertNotEquals(glassFace(GlassRole.Recording), capsule)
        assertNotEquals(glassFace(GlassRole.Panel), capsule)
        assertNotEquals(glassFace(GlassRole.Raised), capsule)
        assertTrue(capsule.fillTop.red < RecordingFaceTop.red)
        assertTrue(capsule.fillTop.green < RecordingFaceTop.green)
        assertTrue(capsule.fillTop.blue < RecordingFaceTop.blue)
        assertTrue(capsule.rimTop.blue >= capsule.rimTop.red)
        assertTrue(capsule.rimTop.blue > RecordingRim.blue)
    }

    @Test
    fun premultipliesTheRimShaderOutput() {
        assertEquals(1f, GlassGlint.alpha, 0f)
        assertTrue(RIM_SHADER.contains("half alpha = half(uTint.a * a);"))
        assertTrue(RIM_SHADER.contains("return half4(half3(uTint.r, uTint.g, uTint.b) * alpha, alpha);"))
        assertFalse(RIM_SHADER.contains("half4(half3(uTint.r, uTint.g, uTint.b), half("))
        assertTrue(RIM_SHADER.contains("clamp(1.0 - smoothstep(0.0, uGlow, d), 0.0, 1.0)"))
    }

    @Test
    fun movesTheRimOnlyForTheRecordingRoles() {
        assertTrue(glassMovesRim(GlassRole.Recording))
        assertTrue(glassMovesRim(GlassRole.RecordingCapsule))
        for (role in GlassRole.entries.filter { !glassMovesRim(it) }) {
            assertFalse(glassMovesRim(role))
            assertFalse(glassEffectSupported(role, enabled = true, inspection = false, hardwareAccelerated = true))
        }
    }

    @Test
    fun supportsTheEffectOnlyOutsideInspectionAndWithHardware() {
        for (role in listOf(GlassRole.Recording, GlassRole.RecordingCapsule)) {
            assertTrue(glassEffectSupported(role, enabled = true, inspection = false, hardwareAccelerated = true))
            assertFalse(glassEffectSupported(role, enabled = false, inspection = false, hardwareAccelerated = true))
            assertFalse(glassEffectSupported(role, enabled = true, inspection = true, hardwareAccelerated = true))
            assertFalse(glassEffectSupported(role, enabled = true, inspection = false, hardwareAccelerated = false))
        }
        assertFalse(glassEffectSupported(GlassRole.Panel, enabled = true, inspection = false, hardwareAccelerated = true))
    }

    @Test
    fun movesOnlyTheRecordingRimsWhileStartedAndAnimated() {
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
        assertTrue(active(GlassRole.RecordingCapsule))
        for (role in GlassRole.entries.filter { !glassMovesRim(it) }) {
            assertFalse(active(role))
        }
        for (role in listOf(GlassRole.Recording, GlassRole.RecordingCapsule)) {
            assertFalse(
                glassMotionActive(role, enabled = false, inspection = false, started = true, animationsEnabled = true, hardwareAccelerated = true),
            )
            assertFalse(
                glassMotionActive(role, enabled = true, inspection = true, started = true, animationsEnabled = true, hardwareAccelerated = true),
            )
            assertFalse(
                glassMotionActive(role, enabled = true, inspection = false, started = false, animationsEnabled = true, hardwareAccelerated = true),
            )
            assertFalse(
                glassMotionActive(role, enabled = true, inspection = false, started = true, animationsEnabled = false, hardwareAccelerated = true),
            )
            assertFalse(
                glassMotionActive(role, enabled = true, inspection = false, started = true, animationsEnabled = true, hardwareAccelerated = false),
            )
        }
    }

    @Test
    fun advancesAndWrapsTheReflectionPhase() {
        assertEquals(0.25f, nextGlassPhase(0f, 0.5f, 2f), 0.0001f)
        assertEquals(0.15f, nextGlassPhase(0.9f, 0.5f, 2f), 0.0001f)
        assertEquals(0.75f, nextGlassPhase(0.75f, 0f, 2f), 0.0001f)
        assertEquals(0f, nextGlassPhase(0.4f, 1f, 0f), 0.0001f)
        assertEquals(0f, nextGlassPhase(0.5f, 1f, 2f), 0.0001f)
        assertEquals(0f, nextGlassPhase(0.25f, 0.75f, 1f), 0.0001f)
        assertEquals(0.85f, nextGlassPhase(0.1f, -0.5f, 2f), 0.0001f)
        assertEquals(0.2f, nextGlassPhase(0.2f, 10f, 2f), 0.0001f)
        assertEquals(0.75f, nextGlassPhase(0.9f, -4.3f, 2f), 0.0001f)
        assertEquals(0.25f, nextGlassPhase(1.25f, 0f, 2f), 0.0001f)
        assertEquals(0.25f, nextGlassPhase(-0.75f, 0f, 2f), 0.0001f)
        assertEquals(0f, nextGlassPhase(0.4f, 1f, -2f), 0.0001f)
    }

    @Test
    fun keepsTheReflectionPhaseFiniteInRangeForNonFiniteInputs() {
        val cases = listOf(
            Triple(Float.NaN, 0.5f, 2f),
            Triple(0.25f, Float.NaN, 2f),
            Triple(0.25f, Float.POSITIVE_INFINITY, 2f),
            Triple(0.25f, Float.NEGATIVE_INFINITY, 2f),
            Triple(0.25f, 0.5f, Float.NaN),
            Triple(0.25f, 0.5f, Float.POSITIVE_INFINITY),
            Triple(0.25f, 0.5f, Float.NEGATIVE_INFINITY),
            Triple(Float.POSITIVE_INFINITY, 0.5f, 2f),
            Triple(Float.NEGATIVE_INFINITY, 0.5f, 2f),
            Triple(Float.MAX_VALUE, Float.MAX_VALUE, 0.001f),
            Triple(Float.MIN_VALUE, -Float.MAX_VALUE, 0.001f),
            Triple(0.25f, 0.5f, 0f),
            Triple(0.25f, 0.5f, -1f),
        )
        for ((current, delta, period) in cases) {
            assertFinitePhase(nextGlassPhase(current, delta, period))
        }
        assertEquals(0f, nextGlassPhase(Float.NaN, 0.5f, 2f), 0f)
        assertEquals(0.25f, nextGlassPhase(0.25f, Float.NaN, 2f), 0f)
        assertEquals(0.25f, nextGlassPhase(0.25f, Float.POSITIVE_INFINITY, 2f), 0f)
        assertEquals(0.25f, nextGlassPhase(0.25f, Float.NEGATIVE_INFINITY, 2f), 0f)
        assertEquals(0f, nextGlassPhase(0.25f, 0.5f, Float.NaN), 0f)
        assertEquals(0f, nextGlassPhase(0.25f, 0.5f, Float.POSITIVE_INFINITY), 0f)
        assertEquals(0f, nextGlassPhase(0.25f, 0.5f, 0f), 0f)
        assertEquals(0f, nextGlassPhase(0.25f, 0.5f, -1f), 0f)
    }

    @Test
    fun scalesMinimumGlowWithDensityAndFloorsTheGlowRadius() {
        assertEquals(24.dp, GlassDefaults.MinimumGlowDp)
        assertEquals(24f, glassMinimumGlowPx(24f, 1f), 0.0001f)
        assertEquals(48f, glassMinimumGlowPx(24f, 2f), 0.0001f)
        assertEquals(66f, glassMinimumGlowPx(24f, 2.75f), 0.0001f)
        assertEquals(0f, glassMinimumGlowPx(0f, 2f), 0.0001f)
        assertEquals(0f, glassMinimumGlowPx(-24f, 2f), 0.0001f)
        assertEquals(0f, glassMinimumGlowPx(24f, -2f), 0.0001f)
        assertEquals(38.4f, glassGlowPx(10f, 24f), 0.0001f)
        assertEquals(38.4f, glassGlowPx(24f, 24f), 0.0001f)
        assertEquals(48f, glassGlowPx(30f, 24f), 0.0001f)
        assertEquals(76.8f, glassGlowPx(10f, 48f), 0.0001f)
        assertEquals(0f, glassGlowPx(0f, 0f), 0.0001f)
    }

    @Test
    fun keepsTheGlowHelpersTotalForNonFiniteInputs() {
        val inputs = listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.MAX_VALUE, -1f)
        for (value in inputs) {
            assertTrue(glassMinimumGlowPx(value, 2f).isFinite())
            assertTrue(glassMinimumGlowPx(24f, value).isFinite())
            assertTrue(glassMinimumGlowPx(value, value).isFinite())
            assertTrue(glassGlowPx(value, 24f).isFinite())
            assertTrue(glassGlowPx(24f, value).isFinite())
            assertTrue(glassGlowPx(value, value).isFinite())
        }
        assertTrue(glassGlowPx(Float.MAX_VALUE, Float.MAX_VALUE).isFinite())
    }

    @Test
    fun keepsTheDefaultShadowElevation() {
        assertEquals(4.dp, GlassDefaults.ShadowElevation)
    }

    private fun assertFinitePhase(value: Float) {
        assertTrue("phase must be finite: $value", value.isFinite())
        assertTrue("phase must be in 0..1: $value", value in 0f..1f)
    }
}
