package dev.local.ghostterm.runtime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
