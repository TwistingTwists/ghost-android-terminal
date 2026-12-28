package dev.local.ghostterm.ui.terminal

import androidx.compose.ui.unit.Density
import dev.local.ghostterm.core.dictation.DictationCorrection
import dev.local.ghostterm.core.dictation.DictationDraft
import dev.local.ghostterm.core.dictation.DictationState
import dev.local.ghostterm.core.dictation.InsertFailure
import dev.local.ghostterm.core.dictation.ReviewTail
import dev.local.ghostterm.ui.theme.GlassRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Pure geometry and motion helpers for the liquid-glass dictation capsule: bounded grapheme
 * preview, overflow offset targets, exit/reduced-motion behavior, and capsule morph progress.
 */
class DictationMotionTest {
    private val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66"

    @Test
    fun waveformAndGapStayOutsideTheSlidingTextInBothDirections() {
        val viewport = Density(1.25f).transcriptViewportPx(400)
        // Start 23, end 28, wave 28 and gap 15 are measured independently.
        assertEquals(306f, viewport, 0f)
        assertEquals(-34f, dictationPreviewTargetOffsetPx(340f, viewport, rtl = false), 0f)
        assertEquals(34f, dictationPreviewTargetOffsetPx(340f, viewport, rtl = true), 0f)
        assertEquals(0f, Density(2f).transcriptViewportPx(50), 0f)
    }

    @Test
    fun shortTranscriptIsReturnedUnchanged() {
        assertEquals("ls -la", dictationPreviewSnippet("ls -la"))
        assertEquals("", dictationPreviewSnippet(""))
        assertEquals("", dictationPreviewSnippet("ls", limit = 0))
    }

    @Test
    fun longTranscriptIsBoundedAndDropsTheLeadingPartialWord() {
        val transcript = "start " + "word ".repeat(40)
        val snippet = dictationPreviewSnippet(transcript)
        assertEquals("word ".repeat(28).trimEnd(), snippet)
        assertTrue(snippet.length <= 140)
        assertTrue(transcript.trimEnd().endsWith(snippet))

        val unbroken = "alpha " + "b".repeat(200)
        assertEquals("b".repeat(140), dictationPreviewSnippet(unbroken))
    }

    @Test
    fun previewNeverSplitsGraphemeClusters() {
        val whole = dictationPreviewSnippet("x" + family.repeat(30))
        assertEquals("x" + family.repeat(30), whole)

        val huge = dictationPreviewSnippet("x" + family.repeat(150))
        assertEquals(family.repeat(140), huge)

        val combining = dictationPreviewSnippet("e\u0301".repeat(145))
        assertEquals("e\u0301".repeat(140), combining)
        assertEquals('e', combining.first())
    }

    @Test
    fun previewWindowBoundsRapidRewritesIndependentlyOfTheDraft() {
        val longAscii = "git " + "status ".repeat(30)
        val command = "git log --oneline --since=\"last week\" --author=\"Sam\" -- app/src/main"
        val emojiTail = "git " + "diff ".repeat(80) + family.repeat(30)

        assertEquals("ls", dictationPreviewSnippet("ls"))
        assertEquals(command, dictationPreviewSnippet(command))
        val asciiSnippet = dictationPreviewSnippet(longAscii)
        assertTrue(asciiSnippet.length <= 140)
        assertTrue(longAscii.trimEnd().endsWith(asciiSnippet))
        val emojiSnippet = dictationPreviewSnippet(emojiTail)
        assertTrue(emojiSnippet.endsWith(family.repeat(30)))
        assertTrue(emojiSnippet.length < emojiTail.length)
        assertEquals(family.repeat(140), dictationPreviewSnippet("x" + family.repeat(150)))
    }

    @Test
    fun overflowGrowsWithTranscriptAndMirrorsInRtl() {
        assertEquals(0f, dictationPreviewOverflowPx(380f, 400f), 0f)
        assertEquals(120f, dictationPreviewOverflowPx(520f, 400f), 0f)
        assertEquals(-120f, dictationPreviewTargetOffsetPx(520f, 400f, rtl = false), 0.001f)
        assertEquals(120f, dictationPreviewTargetOffsetPx(520f, 400f, rtl = true), 0.001f)
        assertEquals(0f, dictationPreviewTargetOffsetPx(400f, 400f, rtl = true), 0f)

        val first = dictationPreviewTargetOffsetPx(520f, 400f, rtl = false)
        val grown = dictationPreviewTargetOffsetPx(700f, 400f, rtl = false)
        assertTrue(grown < first)
        assertEquals(-300f, grown, 0.001f)
    }

    @Test
    fun shorterCorrectionRetargetsTheOffsetTowardZero() {
        val long = dictationPreviewTargetOffsetPx(900f, 400f, rtl = false)
        val corrected = dictationPreviewTargetOffsetPx(560f, 400f, rtl = false)
        val fits = dictationPreviewTargetOffsetPx(380f, 400f, rtl = false)
        assertEquals(-500f, long, 0.001f)
        assertEquals(-160f, corrected, 0.001f)
        assertEquals(0f, fits, 0f)
        assertTrue(abs(corrected) < abs(long))

        val longRtl = dictationPreviewTargetOffsetPx(900f, 400f, rtl = true)
        val correctedRtl = dictationPreviewTargetOffsetPx(560f, 400f, rtl = true)
        assertEquals(500f, longRtl, 0.001f)
        assertEquals(160f, correctedRtl, 0.001f)
        assertTrue(correctedRtl < longRtl)
    }

    @Test
    fun slideModeAnimatesSnapsAndHoldsOnExit() {
        assertEquals(DictationSlideMode.Animate, dictationSlideMode(active = true, motionEnabled = true))
        assertEquals(DictationSlideMode.Snap, dictationSlideMode(active = true, motionEnabled = false))
        assertEquals(DictationSlideMode.Hold, dictationSlideMode(active = false, motionEnabled = true))
        assertEquals(DictationSlideMode.Hold, dictationSlideMode(active = false, motionEnabled = false))
    }

    @Test
    fun morphEaseIsTheProductionEasingPathAndTotal() {
        // Production drives the 240 ms LinearEasing Animatable and applies dictationMorphEase to
        // its progress before geometry; halfway through is 1 - 0.5^3 = 0.875.
        assertEquals(0f, dictationMorphEase(0f), 0f)
        assertEquals(0.875f, dictationMorphEase(0.5f), 0.0001f)
        assertEquals(1f, dictationMorphEase(1f), 0f)
        assertEquals(0f, dictationMorphEase(-1f), 0f)
        assertEquals(1f, dictationMorphEase(2f), 0f)
        assertEquals(0f, dictationMorphEase(Float.NaN), 0f)
        assertEquals(1f, dictationMorphEase(Float.POSITIVE_INFINITY), 0f)
        assertEquals(0f, dictationMorphEase(Float.NEGATIVE_INFINITY), 0f)
        assertEquals(240, DICTATION_MORPH_MS)
    }

    @Test
    fun morphOpensFromCircleToCapsuleAtEveryTextScale() {
        assertEquals(50f, dictationCircleDiameterDp(1f), 0.001f)
        assertEquals(100f, dictationCircleDiameterDp(2f), 0.001f)
        assertEquals(50f, dictationCircleDiameterDp(0.85f), 0.001f)
        assertEquals(50f, dictationCircleDiameterDp(Float.NaN), 0.001f)
        assertEquals(50f, dictationCircleDiameterDp(Float.POSITIVE_INFINITY), 0.001f)
        assertEquals(50f, dictationCircleDiameterDp(Float.MAX_VALUE), 0.001f)

        val start = dictationMorphGeometry(progress = 0f, maxWidthDp = 300f, circleDiameterDp = 50f)
        assertEquals(50f, start.widthDp, 0.001f)
        assertEquals(25f, start.cornerRadiusDp, 0.001f)

        val full = dictationMorphGeometry(progress = 1f, maxWidthDp = 300f, circleDiameterDp = 50f)
        assertEquals(300f, full.widthDp, 0.001f)
        assertEquals(25f, full.cornerRadiusDp, 0.001f)

        val quarter = dictationMorphGeometry(progress = 0.25f, maxWidthDp = 300f, circleDiameterDp = 50f)
        assertEquals(112.5f, quarter.widthDp, 0.001f)
        assertEquals(25f, quarter.cornerRadiusDp, 0.001f)

        // At 2x text scale the dock is 100 dp tall, so the final capsule ends use a 50 dp radius
        // instead of staying a 25 dp rounded rectangle.
        val largeStart = dictationMorphGeometry(0f, 300f, dictationCircleDiameterDp(2f))
        assertEquals(100f, largeStart.widthDp, 0.001f)
        assertEquals(50f, largeStart.cornerRadiusDp, 0.001f)
        val largeHalf = dictationMorphGeometry(0.5f, 300f, dictationCircleDiameterDp(2f))
        assertEquals(200f, largeHalf.widthDp, 0.001f)
        assertEquals(50f, largeHalf.cornerRadiusDp, 0.001f)
        val largeFull = dictationMorphGeometry(1f, 300f, dictationCircleDiameterDp(2f))
        assertEquals(300f, largeFull.widthDp, 0.001f)
        assertEquals(50f, largeFull.cornerRadiusDp, 0.001f)

        // A content-driven height taller than the start circle scales the capsule radius to height/2.
        val taller = dictationMorphGeometry(1f, 300f, 50f, heightDp = 90f)
        assertEquals(45f, taller.cornerRadiusDp, 0.001f)
        val tallerMid = dictationMorphGeometry(0.5f, 300f, 50f, heightDp = 90f)
        assertEquals(35f, tallerMid.cornerRadiusDp, 0.001f)

        // Narrow containers clamp the start shape to width x width, a real circle.
        val narrow = dictationMorphGeometry(0f, 40f, 50f)
        assertEquals(40f, narrow.widthDp, 0.001f)
        assertEquals(20f, narrow.cornerRadiusDp, 0.001f)
        val narrowFull = dictationMorphGeometry(1f, 40f, 50f)
        assertEquals(40f, narrowFull.widthDp, 0.001f)
        assertEquals(20f, narrowFull.cornerRadiusDp, 0.001f)
    }

    @Test
    fun morphGeometryIsTotalForNonFiniteInputs() {
        val nanProgress = dictationMorphGeometry(Float.NaN, 300f, 50f)
        assertEquals(50f, nanProgress.widthDp, 0.001f)
        assertEquals(25f, nanProgress.cornerRadiusDp, 0.001f)

        val infiniteProgress = dictationMorphGeometry(Float.POSITIVE_INFINITY, 300f, 50f)
        assertEquals(300f, infiniteProgress.widthDp, 0.001f)
        assertEquals(25f, infiniteProgress.cornerRadiusDp, 0.001f)
        assertEquals(50f, dictationMorphGeometry(Float.NEGATIVE_INFINITY, 300f, 50f).widthDp, 0.001f)

        val noWidth = dictationMorphGeometry(0.5f, Float.NaN, 50f)
        assertEquals(0f, noWidth.widthDp, 0f)
        assertEquals(0f, noWidth.cornerRadiusDp, 0f)

        val infiniteWidth = dictationMorphGeometry(0.5f, Float.POSITIVE_INFINITY, 50f)
        assertTrue(infiniteWidth.widthDp.isFinite())
        assertTrue(infiniteWidth.cornerRadiusDp.isFinite())

        val infiniteCircle = dictationMorphGeometry(0.5f, 300f, Float.POSITIVE_INFINITY)
        assertTrue(infiniteCircle.widthDp.isFinite())
        assertTrue(infiniteCircle.cornerRadiusDp.isFinite())

        val infiniteHeight = dictationMorphGeometry(1f, 300f, 50f, heightDp = Float.POSITIVE_INFINITY)
        assertEquals(25f, infiniteHeight.cornerRadiusDp, 0.001f)
        assertEquals(25f, dictationMorphGeometry(1f, 300f, 50f, heightDp = Float.NaN).cornerRadiusDp, 0.001f)
    }

    @Test
    fun capsuleOpensOnlyOnTheUpdateThatBringsItsFirstWords() {
        val draft = DictationDraft("ls", "ls", "rec-1")
        val listening = DictationState.Recording("")
        val recording = DictationState.Recording("ls")
        val more = DictationState.Recording("ls -la")
        val review = DictationState.Review(draft, tail = ReviewTail.Ready)

        // The usual path: the listening circle is already on screen when the first words arrive.
        assertTrue(dictationDockOpensCapsule(DockSlot.Active(DictationState.Starting), DockSlot.Active(recording)))
        assertTrue(dictationDockOpensCapsule(DockSlot.Active(listening), DockSlot.Active(recording)))
        assertTrue(dictationDockOpensCapsule(DockSlot.Hidden, DockSlot.Active(recording)))
        assertTrue(dictationDockOpensCapsule(DockSlot.Exiting(more), DockSlot.Active(recording)))
        assertTrue(dictationDockOpensCapsule(DockSlot.Exiting(review), DockSlot.Active(recording)))

        // Later words, the circle itself, sheets and exits never open it again.
        assertFalse(dictationDockOpensCapsule(DockSlot.Active(recording), DockSlot.Active(more)))
        assertFalse(dictationDockOpensCapsule(DockSlot.Active(recording), DockSlot.Exiting(recording)))
        assertFalse(dictationDockOpensCapsule(DockSlot.Hidden, DockSlot.Active(DictationState.Starting)))
        assertFalse(dictationDockOpensCapsule(DockSlot.Hidden, DockSlot.Active(listening)))
        assertFalse(dictationDockOpensCapsule(DockSlot.Hidden, DockSlot.Active(DictationState.Recording("   "))))
        assertFalse(dictationDockOpensCapsule(DockSlot.Hidden, DockSlot.Active(review)))
        assertFalse(dictationDockOpensCapsule(DockSlot.Exiting(review), DockSlot.Active(review)))
        assertFalse(dictationDockOpensCapsule(DockSlot.Exiting(recording), DockSlot.Active(DictationState.Recording("   "))))

        // Stop then restart through the real slot transitions: circle first, then a fresh opening.
        val active = advanceDockSlot(DockSlot.Hidden, recording)
        val exiting = advanceDockSlot(active, DictationState.Idle)
        assertTrue(exiting is DockSlot.Exiting)
        val restarted = advanceDockSlot(exiting, DictationState.Starting)
        assertFalse(dictationDockOpensCapsule(exiting, restarted))
        val reopened = advanceDockSlot(restarted, more)
        assertTrue(dictationDockOpensCapsule(restarted, reopened))
    }

    @Test
    fun listeningCoversStartingAndRecordingAndOnlyWordsExpandTheCapsule() {
        val draft = DictationDraft("ls", "ls", "rec-1")

        assertTrue(isDictationListening(DictationState.Starting))
        assertTrue(isDictationListening(DictationState.Recording("")))
        assertTrue(isDictationListening(DictationState.Recording("ls")))
        assertFalse(isDictationListening(DictationState.Idle))
        assertFalse(isDictationListening(DictationState.Review(draft, tail = ReviewTail.ArmedInsert)))
        assertFalse(isDictationListening(DictationState.Inserted("rec-1", "ls")))
        assertFalse(isDictationListening(DictationState.Failure.NoSpeech()))

        assertFalse(isDictationCapsuleExpanded(DictationState.Starting))
        assertFalse(isDictationCapsuleExpanded(DictationState.Recording("")))
        assertFalse(isDictationCapsuleExpanded(DictationState.Recording("  ")))
        assertTrue(isDictationCapsuleExpanded(DictationState.Recording("ls")))
        assertFalse(isDictationCapsuleExpanded(DictationState.Review(draft, tail = ReviewTail.Ready)))
    }

    @Test
    fun onlyTheFirstWordsAnimateTheCapsuleOpen() {
        fun step(listening: Boolean, expanded: Boolean, active: Boolean = true, motion: Boolean = true) =
            dictationMorphStep(listening, expanded, active, motion)

        assertEquals(DictationMorphStep.AnimateOpen, step(listening = true, expanded = true))
        assertEquals(DictationMorphStep.SnapOpen, step(listening = true, expanded = true, motion = false))
        // A capsule without words is the circle, reached without an animation in either motion mode.
        assertEquals(DictationMorphStep.SnapClosed, step(listening = true, expanded = false))
        assertEquals(DictationMorphStep.SnapClosed, step(listening = true, expanded = false, motion = false))
        // A leaving capsule keeps the shape it had.
        assertEquals(DictationMorphStep.Hold, step(listening = true, expanded = true, active = false))
        assertEquals(DictationMorphStep.Hold, step(listening = true, expanded = false, active = false))
        // Sheets and failures are full width whether or not they are leaving.
        assertEquals(DictationMorphStep.SnapOpen, step(listening = false, expanded = false))
        assertEquals(DictationMorphStep.SnapOpen, step(listening = false, expanded = false, active = false))
        assertEquals(DictationMorphStep.SnapOpen, step(listening = false, expanded = false, motion = false))
    }

    @Test
    fun waveformIsCentredInTheListeningCircleAndRestsAtTheCapsulePadding() {
        // 50 dp circle, 22 dp waveform: 14 dp on each side.
        assertEquals(14f, dictationPillStartPaddingDp(progress = 0f, circleDiameterDp = 50f), 0.001f)
        assertEquals(18f, dictationPillStartPaddingDp(progress = 1f, circleDiameterDp = 50f), 0.001f)
        assertEquals(16f, dictationPillStartPaddingDp(progress = 0.5f, circleDiameterDp = 50f), 0.001f)
        // A larger text scale grows the circle; the waveform stays centred in it.
        assertEquals(21.5f, dictationPillStartPaddingDp(progress = 0f, circleDiameterDp = 65f), 0.001f)
        assertEquals(18f, dictationPillStartPaddingDp(progress = 1f, circleDiameterDp = 65f), 0.001f)
        // Total for hostile inputs.
        assertEquals(0f, dictationPillStartPaddingDp(progress = 0f, circleDiameterDp = 10f), 0.001f)
        assertEquals(0f, dictationPillStartPaddingDp(progress = Float.NaN, circleDiameterDp = Float.NaN), 0.001f)
        assertEquals(18f, dictationPillStartPaddingDp(progress = 7f, circleDiameterDp = Float.POSITIVE_INFINITY), 0.001f)
    }

    @Test
    fun aTapThatWobblesIsNotADragButTravelPastTheSlopIs() {
        assertFalse(dockPressIsDrag(travelPx = 0f, touchSlopPx = 16f))
        assertFalse(dockPressIsDrag(travelPx = 1.4f, touchSlopPx = 16f))
        assertFalse(dockPressIsDrag(travelPx = 16f, touchSlopPx = 16f))
        assertTrue(dockPressIsDrag(travelPx = 16.5f, touchSlopPx = 16f))
        // A move from a pointer the dock never saw land is treated as a drag and kept from the terminal.
        assertTrue(dockPressIsDrag(travelPx = Float.POSITIVE_INFINITY, touchSlopPx = 16f))
        assertTrue(dockPressIsDrag(travelPx = Float.NaN, touchSlopPx = 16f))
    }

    @Test
    fun dockRoleMapsStatesToGlassRoles() {
        val draft = DictationDraft("ls", "ls", "rec-1")
        val failure = InsertFailure("Terminal busy")
        val correction = DictationCorrection(draft, "ls")

        assertEquals(GlassRole.RecordingCapsule, dictationDockRole(DictationState.Recording("ls")))
        assertEquals(GlassRole.RecordingCapsule, dictationDockRole(DictationState.Recording("")))
        assertEquals(GlassRole.RecordingCapsule, dictationDockRole(DictationState.Starting))
        assertEquals(GlassRole.Panel, dictationDockRole(DictationState.Inserted("rec-1", "ls")))
        assertEquals(GlassRole.Panel, dictationDockRole(DictationState.Review(draft, tail = ReviewTail.Decoding)))
        assertEquals(GlassRole.Panel, dictationDockRole(DictationState.Review(draft, tail = ReviewTail.Ready)))
        assertEquals(GlassRole.Panel, dictationDockRole(DictationState.Review(draft, tail = ReviewTail.ArmedInsert)))
        assertEquals(GlassRole.Error, dictationDockRole(DictationState.Review(draft, tail = ReviewTail.Ready, error = failure)))
        assertEquals(GlassRole.Error, dictationDockRole(DictationState.Review(draft, tail = ReviewTail.ArmedInsert, error = failure)))
        assertEquals(GlassRole.Error, dictationDockRole(DictationState.Failure.NoSpeech()))
        assertEquals(GlassRole.Error, dictationDockRole(DictationState.Failure.Transcription("boom")))
        assertEquals(GlassRole.Error, dictationDockRole(DictationState.Saving(correction, failed = true)))
        assertEquals(GlassRole.Panel, dictationDockRole(DictationState.Saving(correction, failed = false)))
    }
}
