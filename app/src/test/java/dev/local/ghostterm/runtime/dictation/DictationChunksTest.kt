package dev.local.ghostterm.runtime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationChunksTest {
    @Test
    fun aCompletedPhraseIsNotDecodedAgainWhenStoppingInThePause() {
        val input = ShortArray(2_500) { if (it < 1_800) 2_000 else 0 }
        val chunks = DictationChunks(sampleRate = 1_000)
        val completed = feed(chunks, input)
        assertEquals(1, completed.size)
        assertArrayEquals(input.copyOf(2_040), completed.single())
        assertNull(chunks.finish())
    }

    @Test
    fun stoppingSoonAfterResumingKeepsTheUndecodedWords() {
        val input = ShortArray(2_430) {
            when {
                it < 1_800 -> 2_000
                it < 2_200 -> 0
                else -> 1_850
            }
        }
        val chunks = DictationChunks(sampleRate = 1_000)
        val completed = feed(chunks, input)
        assertEquals(1, completed.size)
        assertArrayEquals(input.copyOf(2_040), completed.single())
        assertArrayEquals(input.copyOfRange(2_040, input.size), chunks.finish())
    }

    @Test
    fun continuousAudioAndTheFinalTailAreEachDeliveredOnce() {
        val input = ShortArray(22_430) { (2_000 + it % 250).toShort() }
        val chunks = DictationChunks(sampleRate = 1_000)
        val completed = feed(chunks, input)
        assertEquals(3, completed.size)
        val all = completed + listOf(checkNotNull(chunks.finish()))
        assertArrayEquals(input, all.flatMap { it.asList() }.toShortArray())
        assertNull(chunks.finish())
    }

    @Test
    fun shortCapturesCanBeDecodedEvenWhenTheyNeverCrossTheSpeechThreshold() {
        val input = ShortArray(350) { 75 }
        val chunks = DictationChunks(sampleRate = 1_000)
        assertEquals(emptyList<ShortArray>(), feed(chunks, input))
        assertArrayEquals(input, chunks.finish())
    }

    @Test
    fun initialPhaseIsBeforeCutWithNoPendingAudio() {
        val chunks = DictationChunks(sampleRate = 1_000)
        assertEquals(ChunkPhase.BeforeCut(null), chunks.phase)
        assertFalse(chunks.hasPendingAudio)
        assertNull(chunks.finish())
        assertEquals(ChunkPhase.BeforeCut(null), chunks.phase)
        assertFalse(chunks.hasPendingAudio)
    }

    @Test
    fun belowThresholdShortAudioStaysBeforeCutNullAndFinishResets() {
        val chunks = DictationChunks(sampleRate = 1_000)
        val input = ShortArray(350) { 75 }
        assertEquals(emptyList<ShortArray>(), feed(chunks, input))
        assertEquals(ChunkPhase.BeforeCut(null), chunks.phase)
        assertTrue(chunks.hasPendingAudio)

        assertArrayEquals(input, chunks.finish())
        assertEquals(ChunkPhase.BeforeCut(null), chunks.phase)
        assertFalse(chunks.hasPendingAudio)
        assertNull(chunks.finish())
    }

    @Test
    fun speechFollowedByPauseCutTransitionsToCutAtPauseAndSilenceStaysCutAtPause() {
        val chunks = DictationChunks(sampleRate = 1_000)
        val speech = ShortArray(1_800) { 2_000 }
        assertEquals(emptyList<ShortArray>(), feed(chunks, speech))
        assertEquals(ChunkPhase.BeforeCut(lastVoiceEnd = 1_800), chunks.phase)
        assertTrue(chunks.hasPendingAudio)

        val pauseCutChunks = feed(chunks, ShortArray(400) { 0 })
        assertEquals(1, pauseCutChunks.size)
        assertEquals(2_040, pauseCutChunks.single().size)
        assertEquals(ChunkPhase.CutAtPause, chunks.phase)
        assertFalse(chunks.hasPendingAudio)

        assertEquals(emptyList<ShortArray>(), feed(chunks, ShortArray(1_000) { 0 }))
        assertEquals(ChunkPhase.CutAtPause, chunks.phase)
        assertFalse(chunks.hasPendingAudio)
        assertNull(chunks.finish())
        assertEquals(ChunkPhase.CutAtPause, chunks.phase)
        assertFalse(chunks.hasPendingAudio)
    }

    @Test
    fun newSpeechAfterCutAtPauseTransitionsToResumedAfterCutAndFinishResets() {
        val chunks = DictationChunks(sampleRate = 1_000)
        val firstPhrase = ShortArray(2_200) { if (it < 1_800) 2_000 else 0 }
        val completed = feed(chunks, firstPhrase)
        assertEquals(1, completed.size)
        assertEquals(ChunkPhase.CutAtPause, chunks.phase)
        assertFalse(chunks.hasPendingAudio)

        val resumedSpeech = ShortArray(230) { 1_850 }
        assertEquals(emptyList<ShortArray>(), feed(chunks, resumedSpeech))
        assertEquals(ChunkPhase.ResumedAfterCut(lastVoiceEnd = 2_430), chunks.phase)
        assertTrue(chunks.hasPendingAudio)

        val expectedTail = ShortArray(160) { 0 } + resumedSpeech
        assertArrayEquals(expectedTail, chunks.finish())
        assertEquals(ChunkPhase.BeforeCut(null), chunks.phase)
        assertFalse(chunks.hasPendingAudio)
        assertNull(chunks.finish())
    }

    @Test
    fun sixSecondsOfSilenceInCutAtPauseHitsQuietCutAndTransitionsToBeforeCutNull() {
        val chunks = DictationChunks(sampleRate = 1_000)
        val firstPhrase = ShortArray(2_200) { if (it < 1_800) 2_000 else 0 }
        assertEquals(1, feed(chunks, firstPhrase).size)
        assertEquals(ChunkPhase.CutAtPause, chunks.phase)
        assertFalse(chunks.hasPendingAudio)

        val quietCutChunks = feed(chunks, ShortArray(6_000) { 0 })
        assertEquals(1, quietCutChunks.size)
        assertEquals(ChunkPhase.BeforeCut(null), chunks.phase)
        assertTrue(chunks.hasPendingAudio)
    }

    @Test
    fun continuousLoudAudioHittingQuietCutPreservesBeforeCutVoiceEnd() {
        val chunks = DictationChunks(sampleRate = 1_000)
        val input = ShortArray(6_000) { (2_000 + it % 250).toShort() }
        val completed = feed(chunks, input)
        assertEquals(1, completed.size)
        assertEquals(ChunkPhase.BeforeCut(lastVoiceEnd = 6_000), chunks.phase)
        assertTrue(chunks.hasPendingAudio)

        val tail = checkNotNull(chunks.finish())
        assertArrayEquals(input, completed.single() + tail)
        assertEquals(ChunkPhase.BeforeCut(null), chunks.phase)
        assertFalse(chunks.hasPendingAudio)
    }

    @Test
    fun resumedAfterCutCanPauseCutAgainIntoCutAtPause() {
        val chunks = DictationChunks(sampleRate = 1_000)
        val firstPhrase = ShortArray(2_200) { if (it < 1_800) 2_000 else 0 }
        assertEquals(1, feed(chunks, firstPhrase).size)
        assertEquals(ChunkPhase.CutAtPause, chunks.phase)

        assertEquals(emptyList<ShortArray>(), feed(chunks, ShortArray(1_500) { 2_000 }))
        assertEquals(ChunkPhase.ResumedAfterCut(lastVoiceEnd = 3_700), chunks.phase)
        assertTrue(chunks.hasPendingAudio)

        val secondCut = feed(chunks, ShortArray(400) { 0 })
        assertEquals(1, secondCut.size)
        assertEquals(1_900, secondCut.single().size)
        assertEquals(ChunkPhase.CutAtPause, chunks.phase)
        assertFalse(chunks.hasPendingAudio)
        assertNull(chunks.finish())
    }

    @Test
    fun quietCutClearsStaleVoiceEndBeforeCutPoint() {
        val chunks = DictationChunks(sampleRate = 1_000)
        assertEquals(emptyList<ShortArray>(), feed(chunks, ShortArray(500) { 2_000 }))
        assertEquals(ChunkPhase.BeforeCut(lastVoiceEnd = 500), chunks.phase)

        val quietCutChunks = feed(chunks, ShortArray(5_500) { 0 })
        assertEquals(1, quietCutChunks.size)
        assertEquals(ChunkPhase.BeforeCut(null), chunks.phase)
        assertTrue(chunks.hasPendingAudio)
    }

    private fun feed(chunks: DictationChunks, input: ShortArray): List<ShortArray> = buildList {
        var offset = 0
        while (offset < input.size) {
            val count = minOf(20, chunks.remaining, input.size - offset)
            val block = input.copyOfRange(offset, offset + count)
            chunks.append(block, count)?.let(::add)
            offset += count
        }
    }
}
