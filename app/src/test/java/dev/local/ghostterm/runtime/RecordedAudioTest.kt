package dev.local.ghostterm.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * An export writes a WAV only when it has both the file and the rate that file was captured at.
 * Pairing them means a recording that lost one of the two is skipped rather than exported broken.
 */
class RecordedAudioTest {
    @Test
    fun aFileWithItsRateIsExportable() {
        val file = File("take-1.pcm")

        assertEquals(file to 16_000, recordedAudio(file, 16_000))
    }

    @Test
    fun aRateWithoutAFileExportsNothing() {
        assertNull(recordedAudio(null, 16_000))
    }

    @Test
    fun aFileWithoutARateExportsNothing() {
        assertNull(recordedAudio(File("take-1.pcm"), null))
    }

    @Test
    fun aRecordingWithNeitherExportsNothing() {
        assertNull(recordedAudio(null, null))
    }
}
