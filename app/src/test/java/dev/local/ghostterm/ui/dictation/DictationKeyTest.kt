package dev.local.ghostterm.ui.dictation

import dev.local.ghostterm.core.dictation.DictationCorrection
import dev.local.ghostterm.core.dictation.DictationDraft
import dev.local.ghostterm.core.dictation.DictationState
import dev.local.ghostterm.core.dictation.ReviewTail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure Kotlin checks for what the mic key shows, says and accepts in each dictation state. */
class DictationKeyTest {
    @Test
    fun theShippedButtonKeepsItsWords() {
        assertEquals("Dictate", dictationDescription(description = null, recording = false))
        assertEquals("Insert dictation", dictationDescription(description = null, recording = true))
    }

    @Test
    fun theFilesDescriptionWins() {
        assertEquals("Hold to talk", dictationDescription("Hold to talk", recording = false))
        assertEquals("Hold to talk", dictationDescription("Hold to talk", recording = true))
    }

    @Test
    fun buttonIsEnabledInIdleInsertedAndRecordingOnly() {
        val draft = DictationDraft("ls", "ls", "rec-1")
        assertTrue(isDictationButtonEnabled(DictationState.Idle))
        assertTrue(isDictationButtonEnabled(DictationState.Inserted("rec-1", "ls")))
        assertTrue(isDictationButtonEnabled(DictationState.Recording("")))
        assertFalse(isDictationButtonEnabled(DictationState.Starting))
        assertFalse(isDictationButtonEnabled(DictationState.PermissionDenied))
        assertFalse(isDictationButtonEnabled(DictationState.Review(draft, tail = ReviewTail.Decoding)))
        assertFalse(isDictationButtonEnabled(DictationState.Review(draft, tail = ReviewTail.Ready)))
        assertFalse(isDictationButtonEnabled(DictationState.Review(draft, tail = ReviewTail.ArmedInsert)))
        assertFalse(isDictationButtonEnabled(DictationState.Failure.NoSpeech()))
        assertFalse(isDictationButtonEnabled(DictationState.Saving(DictationCorrection(draft, "ls"), failed = true)))
    }

    @Test
    fun keyFaceReportsEveryStateOnTheKeyItself() {
        val draft = DictationDraft("ls", "ls", "rec-1")
        val correction = DictationCorrection(draft, "ls")

        assertEquals(DictationKeyFace.Ready, dictationKeyFace(DictationState.Idle))
        // Starting already shows the recording face, so the tap is answered before the microphone opens.
        assertEquals(DictationKeyFace.Listening, dictationKeyFace(DictationState.Starting))
        assertEquals(DictationKeyFace.Listening, dictationKeyFace(DictationState.Recording("")))
        assertEquals(DictationKeyFace.Listening, dictationKeyFace(DictationState.Recording("ls")))
        assertEquals(
            DictationKeyFace.Inserting,
            dictationKeyFace(DictationState.Review(draft, tail = ReviewTail.ArmedInsert)),
        )
        assertEquals(DictationKeyFace.Inserted, dictationKeyFace(DictationState.Inserted("rec-1", "ls")))
        assertEquals(DictationKeyFace.Unavailable, dictationKeyFace(DictationState.Review(draft, tail = ReviewTail.Decoding)))
        assertEquals(DictationKeyFace.Unavailable, dictationKeyFace(DictationState.Review(draft, tail = ReviewTail.Ready)))
        assertEquals(DictationKeyFace.Unavailable, dictationKeyFace(DictationState.PermissionDenied))
        assertEquals(DictationKeyFace.Unavailable, dictationKeyFace(DictationState.Failure.NoSpeech()))
        assertEquals(DictationKeyFace.Unavailable, dictationKeyFace(DictationState.Failure.Transcription("boom")))
        assertEquals(DictationKeyFace.Unavailable, dictationKeyFace(DictationState.Saving(correction, failed = true)))
        assertEquals(DictationKeyFace.Unavailable, dictationKeyFace(DictationState.Saving(correction, failed = false)))
    }

    @Test
    fun keySpeaksTheStatesItShowsByColour() {
        assertEquals("Recording", dictationKeyStateDescription(DictationKeyFace.Listening))
        assertEquals("Inserting", dictationKeyStateDescription(DictationKeyFace.Inserting))
        assertEquals("Inserted", dictationKeyStateDescription(DictationKeyFace.Inserted))
        assertEquals(null, dictationKeyStateDescription(DictationKeyFace.Ready))
        assertEquals(null, dictationKeyStateDescription(DictationKeyFace.Unavailable))
    }

    @Test
    fun pendingInsertIsNamedByItsTakeOnlyWhileArmed() {
        val first = DictationDraft("ls", "ls", "rec-1")
        val grown = DictationDraft("ls -la", "ls -la", "rec-1")

        assertEquals("rec-1", dictationPendingInsertId(DictationState.Review(first, tail = ReviewTail.ArmedInsert)))
        // A tail chunk republishes the armed state; the cue must keep its key and not restart its grace.
        assertEquals("rec-1", dictationPendingInsertId(DictationState.Review(grown, tail = ReviewTail.ArmedInsert)))
        assertEquals(null, dictationPendingInsertId(DictationState.Review(first, tail = ReviewTail.Decoding)))
        assertEquals(null, dictationPendingInsertId(DictationState.Review(first, tail = ReviewTail.Ready)))
        assertEquals(null, dictationPendingInsertId(DictationState.Recording("ls")))
        assertEquals(null, dictationPendingInsertId(DictationState.Inserted("rec-1", "ls")))
        assertEquals(null, dictationPendingInsertId(DictationState.Idle))
    }

    @Test
    fun aStartRightAfterTheInsertTapIsTheSecondHalfOfADoubleTap() {
        assertTrue(dictationStartAllowed(nowMs = 5_000, lastInsertTapMs = null))
        assertFalse(dictationStartAllowed(nowMs = 5_000, lastInsertTapMs = 5_000))
        assertFalse(dictationStartAllowed(nowMs = 5_399, lastInsertTapMs = 5_000))
        assertTrue(dictationStartAllowed(nowMs = 5_400, lastInsertTapMs = 5_000))
        assertTrue(dictationStartAllowed(nowMs = 60_000, lastInsertTapMs = 5_000))
        // A clock that reads earlier than the remembered tap must not lock the key.
        assertTrue(dictationStartAllowed(nowMs = 100, lastInsertTapMs = 5_000))
    }

    @Test
    fun aTapInsertsWhileRecordingStartsAtRestAndIsIgnoredInBetween() {
        val draft = DictationDraft("ls", "ls", "rec-1")
        fun tap(state: DictationState, startAllowed: Boolean = true, installed: Boolean = true) =
            dictationTap(state, startAllowed, installed)

        // Recording always inserts, whatever the guard or the model say.
        assertEquals(DictationTap.Insert, tap(DictationState.Recording("")))
        assertEquals(DictationTap.Insert, tap(DictationState.Recording("ls"), startAllowed = false, installed = false))

        assertEquals(DictationTap.Start, tap(DictationState.Idle))
        assertEquals(DictationTap.Start, tap(DictationState.Inserted("rec-1", "ls")))
        assertEquals(DictationTap.Ignore, tap(DictationState.Inserted("rec-1", "ls"), startAllowed = false))
        assertEquals(DictationTap.Ignore, tap(DictationState.Idle, startAllowed = false))
        assertEquals(DictationTap.OfferSetup, tap(DictationState.Idle, installed = false))
        // The guard wins over the setup prompt: a double tap must not open a dialog either.
        assertEquals(DictationTap.Ignore, tap(DictationState.Idle, startAllowed = false, installed = false))

        for (busy in listOf(
            DictationState.Starting,
            DictationState.PermissionDenied,
            DictationState.Review(draft, tail = ReviewTail.Decoding),
            DictationState.Review(draft, tail = ReviewTail.ArmedInsert),
            DictationState.Review(draft, tail = ReviewTail.Ready),
            DictationState.Failure.NoSpeech(),
            DictationState.Saving(DictationCorrection(draft, "ls"), failed = true),
        )) {
            assertEquals(busy.toString(), DictationTap.Ignore, tap(busy))
        }
    }

    @Test
    fun decodingCuePhaseTransitionsAcrossTailsAndGraceTimer() {
        assertEquals(DecodingCuePhase.GraceWaiting, decodingCueOnTail(ReviewTail.Decoding))
        assertEquals(DecodingCuePhase.Hidden, decodingCueOnTail(ReviewTail.ArmedInsert))
        assertEquals(DecodingCuePhase.Hidden, decodingCueOnTail(ReviewTail.Ready))

        // The mic key waits on the armed tail with the same grace.
        assertEquals(DecodingCuePhase.GraceWaiting, decodingCueOnTail(ReviewTail.ArmedInsert, waited = ReviewTail.ArmedInsert))
        assertEquals(DecodingCuePhase.Hidden, decodingCueOnTail(ReviewTail.Decoding, waited = ReviewTail.ArmedInsert))
        assertEquals(DecodingCuePhase.Hidden, decodingCueOnTail(ReviewTail.Ready, waited = ReviewTail.ArmedInsert))

        assertEquals(DecodingCuePhase.Visible, decodingCueOnGraceElapsed(DecodingCuePhase.GraceWaiting))
        assertEquals(DecodingCuePhase.Hidden, decodingCueOnGraceElapsed(DecodingCuePhase.Hidden))
        assertEquals(DecodingCuePhase.Visible, decodingCueOnGraceElapsed(DecodingCuePhase.Visible))
    }

    @Test
    fun disabledDictationKeyDimsItsFaceAndInk() {
        assertEquals(1f, dictationButtonFaceAlpha(available = true), 0.0001f)
        assertEquals(0.55f, dictationButtonFaceAlpha(available = false), 0.0001f)
        assertEquals(1f, dictationButtonInkAlpha(available = true), 0.0001f)
        assertEquals(0.38f, dictationButtonInkAlpha(available = false), 0.0001f)
    }
}
