package dev.local.ghostterm.ui.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The dictation button keeps the shipped mic icon and its shipped words unless the config file
 * names or describes the key. Its label is rendered by [DictationButton]; the accessible name is
 * decided here, without Compose.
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
}
