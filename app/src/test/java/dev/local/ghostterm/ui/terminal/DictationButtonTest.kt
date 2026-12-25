package dev.local.ghostterm.ui.terminal

import dev.local.ghostterm.core.dictation.DictationCorrection
import dev.local.ghostterm.core.dictation.DictationDraft
import dev.local.ghostterm.core.dictation.DictationState
import dev.local.ghostterm.core.dictation.ReviewTail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure Kotlin checks for the dictation button label, enabled states, and docked overlay visibility.
 */
class DictationButtonTest {
    @Test
    fun theShippedButtonKeepsItsWords() {
        assertEquals("Dictate", dictationDescription(description = null, recording = false))
        assertEquals("Stop dictation", dictationDescription(description = null, recording = true))
    }

    @Test
    fun theFilesDescriptionWins() {
        assertEquals("Hold to talk", dictationDescription("Hold to talk", recording = false))
        assertEquals("Hold to talk", dictationDescription("Hold to talk", recording = true))
    }

    @Test
    fun dockVisibilityCoversDockedDictationStatesOnly() {
        val draft = DictationDraft("ls", "ls", "rec-1")
        val correction = DictationCorrection(draft, "ls")

        assertFalse(isDictationDockVisible(DictationState.Idle))
        assertFalse(isDictationDockVisible(DictationState.Starting))
        assertFalse(isDictationDockVisible(DictationState.PermissionDenied))
        assertFalse(isDictationDockVisible(DictationState.Recording("")))
        assertFalse(isDictationDockVisible(DictationState.Recording("   ")))
        assertTrue(isDictationDockVisible(DictationState.Recording("ls")))
        assertTrue(isDictationDockVisible(DictationState.Review(draft, tail = ReviewTail.Decoding)))
        assertTrue(isDictationDockVisible(DictationState.Review(draft, tail = ReviewTail.ArmedInsert)))
        assertTrue(isDictationDockVisible(DictationState.Review(draft, tail = ReviewTail.Ready)))
        assertTrue(isDictationDockVisible(DictationState.Inserted("rec-1", "ls")))
        assertTrue(isDictationDockVisible(DictationState.Failure.NoSpeech))
        assertTrue(isDictationDockVisible(DictationState.Failure.Transcription("boom")))
        assertFalse(isDictationDockVisible(DictationState.Saving(correction, failed = false)))
        assertTrue(isDictationDockVisible(DictationState.Saving(correction, failed = true)))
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
        assertFalse(isDictationButtonEnabled(DictationState.Failure.NoSpeech))
        assertFalse(isDictationButtonEnabled(DictationState.Saving(DictationCorrection(draft, "ls"), failed = true)))
    }
}
