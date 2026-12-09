package dev.local.ghostterm.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DictationPreviewWindowsTest {
    @Test
    fun pausePreviewMatchesStopUntilSpeechResumes() {
        val feed = Feed()
        assertEquals(emptyList<DictationAudioSpan>(), feed.audio(1_200))
        assertEquals(emptyList<DictationAudioSpan>(), feed.audio(340, quiet = true))
        assertEquals(listOf(DictationAudioSpan(0, 1_440)), feed.audio(20, quiet = true))
        assertEquals(DictationAudioSpan(0, 1_440), feed.finalSpan)
        assertEquals(emptyList<DictationAudioSpan>(), feed.audio(200, quiet = true))
        assertEquals(DictationAudioSpan(0, 1_440), feed.finalSpan)
        assertEquals(emptyList<DictationAudioSpan>(), feed.audio(800))
        assertEquals(DictationAudioSpan(0, 2_560), feed.finalSpan)
        assertEquals(listOf(DictationAudioSpan(0, 2_800)), feed.audio(360, quiet = true))
        assertEquals(DictationAudioSpan(0, 2_800), feed.finalSpan)
    }

    @Test
    fun continuousSpeechRefreshesTheLastSixSecondsWithoutShrinkingTheFinalAudio() {
        val feed = Feed()
        assertEquals(
            listOf(
                DictationAudioSpan(0, 5_000),
                DictationAudioSpan(4_000, 10_000),
                DictationAudioSpan(9_000, 15_000),
            ),
            feed.audio(15_000),
        )
        assertEquals(DictationAudioSpan(0, 15_000), feed.finalSpan)
    }

    @Test
    fun pauseDoesNotRepeatAWindowThatAlreadyIncludesItsTail() {
        val feed = Feed()
        assertEquals(emptyList<DictationAudioSpan>(), feed.audio(4_660))
        assertEquals(listOf(DictationAudioSpan(0, 5_000)), feed.audio(340, quiet = true))
        assertEquals(emptyList<DictationAudioSpan>(), feed.audio(200, quiet = true))
        assertEquals(DictationAudioSpan(0, 5_000), feed.finalSpan)
    }

    @Test
    fun pausePreviewCanDetectRoomNoiseAboveTheFixedFloor() {
        val feed = Feed()
        assertEquals(emptyList<DictationAudioSpan>(), feed.audio(500, level = 220))
        assertEquals(emptyList<DictationAudioSpan>(), feed.audio(1_000))
        assertEquals(
            listOf(DictationAudioSpan(0, 1_740)),
            feed.audio(400, level = 220),
        )
        assertEquals(DictationAudioSpan(0, 1_740), feed.finalSpan)
    }

    @Test
    fun briefRoomNoiseDoesNotInvalidatePauseButResumedSpeechDoes() {
        val feed = Feed()
        feed.audio(500, level = 220)
        feed.audio(1_000)
        val previews = buildList {
            repeat(3) {
                addAll(feed.audio(140, level = 220))
                addAll(feed.audio(20, level = 800))
            }
        }
        assertEquals(listOf(DictationAudioSpan(0, 1_740)), previews)
        assertEquals(DictationAudioSpan(0, 1_740), feed.finalSpan)

        feed.audio(80, level = 1_000)
        assertEquals(DictationAudioSpan(0, 2_060), feed.finalSpan)
    }

    @Test
    fun silenceDoesNotStartPreviewWork() {
        val feed = Feed()
        assertNull(feed.audio(9_000, quiet = true).firstOrNull())
        assertEquals(DictationAudioSpan(0, 9_000), feed.finalSpan)
    }

    private class Feed {
        private val windows = DictationPreviewWindows(sampleRate = 1_000)
        private var captured = 0
        val finalSpan get() = windows.finalSpan(captured)

        fun audio(milliseconds: Int, quiet: Boolean = false, level: Short = 2_000): List<DictationAudioSpan> {
            val chunk = ShortArray(20) { if (quiet) 0 else level }
            return buildList {
                repeat(milliseconds / chunk.size) {
                    captured += chunk.size
                    windows.capture(chunk, chunk.size, captured)?.let(::add)
                }
            }
        }
    }
}
