package dev.local.ghostterm.runtime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WhistleAudioTest {
    @Test
    fun sixteenKhzSamplesBecomeNormalizedFloats() {
        val pcm = shortArrayOf(0, 16384, -32768)
        assertArrayEquals(floatArrayOf(0f, 0.5f, -1f), WhistleAudio.toFloat16k(pcm, 16_000), 0.0001f)
    }

    @Test
    fun fortyEightKhzDecimatesToOneThird() {
        val pcm = ShortArray(48_000) { 1_000 }
        val samples = WhistleAudio.toFloat16k(pcm, 48_000)
        assertEquals(16_000, samples.size)
        assertEquals(1_000 / 32768f, samples[samples.size / 2], 0.001f)
    }

    @Test
    fun fortyFourOneKeepsTheDuration() {
        val samples = WhistleAudio.toFloat16k(ShortArray(44_100), 44_100)
        assertEquals(16_000, samples.size)
    }

    @Test
    fun upsamplingKeepsTheDuration() {
        val samples = WhistleAudio.toFloat16k(ShortArray(8_000) { 2_000 }, 8_000)
        assertEquals(16_000, samples.size)
        assertEquals(2_000 / 32768f, samples[4_000], 0.001f)
    }

    @Test
    fun emptyInputAndImpossibleRatesStayEmpty() {
        assertEquals(0, WhistleAudio.toFloat16k(ShortArray(0), 16_000).size)
        assertEquals(0, WhistleAudio.toFloat16k(ShortArray(100), 0).size)
    }

    @Test
    fun theTranscriptIsReadFromTheRuntimeJson() {
        assertEquals(
            "Check the logs and show me the first error.",
            whistleTranscript("""{"text":"Check the logs and show me the first error.","language":"en"}"""),
        )
        assertEquals("", whistleTranscript("""{"text":"","language":""}"""))
    }

    @Test
    fun escapesAndUnicodeAreDecoded() {
        assertEquals(
            "a \"quote\", a \\ slash, a\nnewline and an é",
            whistleTranscript("""{"text":"a \"quote\", a \\ slash, a\nnewline and an \u00e9"}"""),
        )
        assertEquals("\uD83C\uDFA4", whistleTranscript("""{"text":"\uD83C\uDFA4"}"""))
    }

    @Test
    fun plainTextIsKeptAndMalformedJsonIsEmpty() {
        assertEquals("hello", whistleTranscript("hello"))
        assertEquals("", whistleTranscript("""{"language":"en"}"""))
        assertEquals("", whistleTranscript("""{"text":42}"""))
        assertEquals("", whistleTranscript("{not json"))
    }

    @Test
    fun silenceFromTheRuntimeIsAnEmptyTranscript() {
        assertTrue(whistleTranscript("""{"text":"","language":"","ttft_ms":0.0,"decode_tps":0.0}""").isEmpty())
    }
}
