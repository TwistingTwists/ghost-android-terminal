package dev.local.ghostterm.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The paste regressions from tools/diag, pinned against the shipped libghostty-vt. Every expectation
 * is the byte-exact output of ghostty_paste_encode for that input. The reported leak was
 * `ESC[0;47;48m` reaching the shell as `[0;47;48m` because only the escape byte was deleted by hand
 * (experiment 006, tools/diag/README.md).
 */
@RunWith(AndroidJUnit4::class)
class PasteEncodeTest {
    private val opener = "\u001b[200~".encodeToByteArray()
    private val closer = "\u001b[201~".encodeToByteArray()

    private fun encode(text: String, bracketed: Boolean) =
        PasteNative.pasteEncode(text.encodeToByteArray(), bracketed)

    private fun bracketed(body: String) = opener + body.encodeToByteArray() + closer

    private fun body(encoded: ByteArray): ByteArray =
        encoded.copyOfRange(opener.size, encoded.size - closer.size)

    private fun escapes(bytes: ByteArray) = bytes.count { it == 0x1b.toByte() }

    @Test
    fun aPastedSequenceArrivesAsInertTextNotAsASequence() {
        val diag = mapOf(
            "\u001b[0;47;48m" to " [0;47;48m",
            "\u001b[33;33m" to " [33;33m",
            "\u001b[65;33;33M" to " [65;33;33M",
            "\u001b[;1:1C" to " [;1:1C",
            "\u001b" to " ",
        )

        for ((text, safe) in diag) {
            val encoded = encode(text, bracketed = true)

            assertArrayEquals("bracketed $text", bracketed(safe), encoded)
            assertEquals("no escape survives in $text", 0, escapes(body(encoded)))
            assertArrayEquals("unbracketed $text", safe.encodeToByteArray(), encode(text, false))
        }
    }

    @Test
    fun bracketedPasteTerminatorCannotEndThePasteEarly() {
        val encoded = encode("echo hi\u001b[201~rm -rf /", bracketed = true)

        assertArrayEquals(bracketed("echo hi [201~rm -rf /"), encoded)
        assertEquals(2, escapes(encoded))
        assertFalse(PasteNative.pasteSafe("echo hi\u001b[201~rm -rf /".encodeToByteArray()))
    }

    @Test
    fun plainPasteIsUnchanged() {
        val encoded = encode("hello world", bracketed = true)

        assertArrayEquals(bracketed("hello world"), encoded)
    }

    @Test
    fun multiLinePasteKeepsItsLinesWhenBracketed() {
        val encoded = encode("line1\nline2\n", bracketed = true)

        assertArrayEquals(bracketed("line1\nline2\n"), encoded)
    }

    @Test
    fun multiLinePasteBecomesCarriageReturnsWithoutBracketing() {
        assertArrayEquals("line1\rline2\r".encodeToByteArray(), encode("line1\nline2\n", false))
    }

    @Test
    fun multiKbTranscriptLeavesNoEscapeBehind() {
        val transcript = buildString {
            repeat(200) { append("line $it \u001b[0;47;48m text\n") }
        }
        val encoded = encode(transcript, bracketed = true)

        assertEquals(transcript.length + 12, encoded.size)
        assertArrayEquals(bracketed(transcript.replace("\u001b", " ")), encoded)
        assertEquals(2, escapes(encoded))
        assertFalse(String(body(encoded)).contains('\u001b'))
    }

    @Test
    fun safetyCheckFlagsLineBreaksAndPasteTerminators() {
        assertTrue(PasteNative.pasteSafe("hello world".encodeToByteArray()))
        assertTrue(PasteNative.pasteSafe(ByteArray(0)))
        assertFalse(PasteNative.pasteSafe("a\nb".encodeToByteArray()))
    }
}