package dev.local.ghostterm.runtime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Kotlin half of paste: the text reaches the encoder byte for byte and the encoder's result is
 * the payload, with nothing added or removed on this side. Deleting the escape byte here is what
 * left the rest of a sequence behind as shell input (experiment 006); what the encoder does with
 * control bytes is pinned on device by the instrumentation tests.
 */
class PtyShellPasteTest {
    private val handled = mutableListOf<ByteArray>()
    private val modes = mutableListOf<Boolean>()
    private val marker = byteArrayOf(0x7f, 0x7e)
    private var calls = 0

    private fun payload(text: String, bracketed: Boolean): ByteArray =
        PtyShell.pastePayload(text, bracketed) { bytes, mode ->
            calls += 1
            handled += bytes
            modes += mode
            marker
        }

    @Test
    fun pasteHandsTheTextToTheEncoderUntouched() {
        val text = "\u001b[0;47;48m\u0000line\n\u001b]0;t\u0007 ünïcode"

        payload(text, bracketed = false)

        assertEquals(1, handled.size)
        assertArrayEquals(text.encodeToByteArray(), handled.single())
    }

    @Test
    fun pasteForwardsTheTerminalsBracketedPasteMode() {
        payload("ls\n", bracketed = true)
        payload("ls\n", bracketed = false)

        assertEquals(listOf(true, false), modes)
    }

    @Test
    fun pasteSendsTheEncodedBytesAsThePayload() {
        val encoded = payload("\u001b[33;33m", bracketed = true)

        assertEquals(1, calls)
        assertArrayEquals(marker, encoded)
    }

    @Test
    fun emptyPasteStillGoesThroughTheEncoder() {
        payload("", bracketed = true)

        assertEquals(1, calls)
        assertEquals(0, handled.single().size)
    }
}
