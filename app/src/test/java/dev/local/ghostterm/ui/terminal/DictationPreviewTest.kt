package dev.local.ghostterm.ui.terminal

import java.text.BreakIterator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure checks for the dictation transcript preview: direction resolution, bounded grapheme
 * snippets, slide reset/target math, and disabled mic-key styling.
 */
class DictationPreviewTest {
    private val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66"

    private fun graphemeCount(text: String): Int {
        val iterator = BreakIterator.getCharacterInstance()
        iterator.setText(text)
        var count = 0
        var index = iterator.first()
        while (index != BreakIterator.DONE) {
            val next = iterator.next()
            if (next == BreakIterator.DONE) break
            count += 1
            index = next
        }
        return count
    }

    @Test
    fun directionComesFromTheFirstStrongCharacterWithLayoutFallback() {
        assertTrue(dictationTextIsRtl("\u0645\u0631\u062D\u0628\u0627 \u0628\u0627\u0644\u0639\u0627\u0644\u0645", fallbackRtl = false))
        assertTrue(dictationTextIsRtl("\u05E9\u05DC\u05D5\u05DD \u05E2\u05D5\u05DC\u05DD", fallbackRtl = false))
        assertTrue(dictationTextIsRtl("123 - \u0645\u0631\u062D\u0628\u0627", fallbackRtl = false))
        assertFalse(dictationTextIsRtl("hello world", fallbackRtl = true))
        assertFalse(dictationTextIsRtl("123 hello \u0645\u0631\u062D\u0628\u0627", fallbackRtl = true))
        assertTrue(dictationTextIsRtl("123 456 ...", fallbackRtl = true))
        assertFalse(dictationTextIsRtl("123 456 ...", fallbackRtl = false))
        assertTrue(dictationTextIsRtl("\uD83D\uDC68\u200D\uD83D\uDC69", fallbackRtl = true))
        assertFalse(dictationTextIsRtl("", fallbackRtl = false))
        assertTrue(dictationTextIsRtl("", fallbackRtl = true))
    }

    @Test
    fun previewOffsetFollowsResolvedTextDirectionNotLayoutDirection() {
        val arabic = "\u0645\u0631\u062D\u0628\u0627 \u0628\u0627\u0644\u0639\u0627\u0644\u0645"
        val arabicRtl = dictationTextIsRtl(arabic, fallbackRtl = false)
        assertTrue(arabicRtl)
        assertEquals(120f, dictationPreviewTargetOffsetPx(520f, 400f, arabicRtl), 0.001f)

        val latinInRtl = dictationTextIsRtl("hello world", fallbackRtl = true)
        assertFalse(latinInRtl)
        assertEquals(-120f, dictationPreviewTargetOffsetPx(520f, 400f, latinInRtl), 0.001f)

        // Short snippets in either direction stay stationary.
        assertEquals(0f, dictationPreviewTargetOffsetPx(380f, 400f, arabicRtl), 0f)
        assertEquals(0f, dictationPreviewTargetOffsetPx(380f, 400f, latinInRtl), 0f)
    }

    @Test
    fun trailingWhitespaceNeverProducesAnEmptyOrMultilinePreview() {
        assertEquals("ls -la", dictationPreviewSnippet("ls -la "))
        assertEquals("ls -la", dictationPreviewSnippet("ls -la\t"))
        assertEquals("ls -la", dictationPreviewSnippet("ls -la\n"))
        assertEquals("ls -la", dictationPreviewSnippet("  ls -la \r\n"))
        assertEquals("echo hello world", dictationPreviewSnippet("echo   hello\t\nworld"))
        assertEquals("", dictationPreviewSnippet("   "))
        assertEquals("", dictationPreviewSnippet("\t\n\r\n  "))

        val trailing = "b".repeat(200) + " \n\t"
        val snippet = dictationPreviewSnippet(trailing)
        assertEquals("b".repeat(140), snippet)
        assertFalse(snippet.contains('\n'))
        assertFalse(snippet.contains('\t'))

        val multiline = "git status\n" + "word\t".repeat(100)
        val bounded = dictationPreviewSnippet(multiline)
        assertFalse(bounded.contains('\n'))
        assertFalse(bounded.contains('\t'))
        assertEquals(bounded.trim(), bounded)
        assertTrue(graphemeCount(bounded) <= LIVE_PREVIEW_LIMIT_FOR_TEST)
    }

    @Test
    fun limitBoundariesAndNonPositiveLimits() {
        assertEquals("", dictationPreviewSnippet("ls", limit = 0))
        assertEquals("", dictationPreviewSnippet("ls", limit = -1))
        assertEquals("", dictationPreviewSnippet("ls", limit = Int.MIN_VALUE))
        assertEquals("c", dictationPreviewSnippet("abc", limit = 1))
        assertEquals("bc", dictationPreviewSnippet("abc", limit = 2))
        assertEquals("abc", dictationPreviewSnippet("abc", limit = 3))
        assertEquals("bcd", dictationPreviewSnippet("abcd", limit = 3))
        assertEquals("a b", dictationPreviewSnippet("a b", limit = 3))
        assertEquals("a bc", dictationPreviewSnippet("a bc", limit = 4))
        assertEquals("c", dictationPreviewSnippet("a b c", limit = 3))
        assertEquals("hello world", dictationPreviewSnippet("hello world", limit = Int.MAX_VALUE))
        assertEquals(
            "word ".repeat(100).trimEnd(),
            dictationPreviewSnippet("word ".repeat(100), limit = Int.MAX_VALUE),
        )
    }

    @Test
    fun previewIsBoundedByGraphemesNotCodeUnits() {
        val whole = dictationPreviewSnippet("x" + family.repeat(30))
        assertEquals(31, graphemeCount(whole))
        assertEquals("x" + family.repeat(30), whole)

        val families = dictationPreviewSnippet("x" + family.repeat(150))
        assertEquals(140, graphemeCount(families))
        assertEquals(family.repeat(140), families)
        assertTrue(families.length > 140)

        val combining = dictationPreviewSnippet("e\u0301".repeat(145))
        assertEquals(140, graphemeCount(combining))
        assertEquals("e\u0301".repeat(140), combining)
        assertEquals('e', combining.first())
    }

    @Test
    fun hugeSingleClusterFinishesBoundedAndGraphemeSafe() {
        val huge = "a" + "\u0301".repeat(200_000)
        val snippet = dictationPreviewSnippet(huge)
        assertEquals("", snippet)
        assertTrue(graphemeCount(snippet) <= 140)

        val hugeWithTail = "$huge done"
        val tailSnippet = dictationPreviewSnippet(hugeWithTail)
        assertEquals("done", tailSnippet)
        assertTrue(graphemeCount(tailSnippet) <= 140)

        val hugeAscii = "x".repeat(500_000)
        val ascii = dictationPreviewSnippet(hugeAscii)
        assertEquals("x".repeat(140), ascii)
        assertEquals(140, graphemeCount(ascii))
    }

    @Test
    fun overflowAndOffsetHelpersAreTotalForNonFiniteInputs() {
        assertEquals(0f, dictationPreviewOverflowPx(Float.NaN, 400f), 0f)
        assertEquals(0f, dictationPreviewOverflowPx(400f, Float.NaN), 0f)
        assertEquals(0f, dictationPreviewOverflowPx(Float.POSITIVE_INFINITY, 400f), 0f)
        assertEquals(0f, dictationPreviewOverflowPx(400f, Float.POSITIVE_INFINITY), 0f)
        assertEquals(0f, dictationPreviewOverflowPx(-10f, -5f), 0f)
        assertEquals(0f, dictationPreviewOverflowPx(300f, 400f), 0f)
        assertEquals(120f, dictationPreviewOverflowPx(520f, 400f), 0f)

        assertEquals(0f, dictationPreviewOffsetPx(Float.NaN, rtl = false), 0f)
        assertEquals(0f, dictationPreviewOffsetPx(Float.POSITIVE_INFINITY, rtl = true), 0f)
        assertEquals(0f, dictationPreviewOffsetPx(-10f, rtl = false), 0f)
        assertTrue(dictationPreviewOffsetPx(120f, rtl = false).isFinite())
        assertEquals(120f, dictationPreviewOffsetPx(120f, rtl = true), 0f)

        assertEquals(0f, dictationPreviewTargetOffsetPx(Float.NaN, 400f, rtl = true), 0f)
        assertEquals(0f, dictationPreviewTargetOffsetPx(Float.POSITIVE_INFINITY, 400f, rtl = false), 0f)
        assertEquals(0f, dictationPreviewTargetOffsetPx(520f, Float.POSITIVE_INFINITY, rtl = true), 0f)
    }

    @Test
    fun slideResetsOnlyWhenANewRecordingOpenKeyAdvances() {
        assertFalse(dictationSlideResets(openKey = 0, seenOpenKey = 0))
        assertFalse(dictationSlideResets(openKey = 3, seenOpenKey = 3))
        assertTrue(dictationSlideResets(openKey = 1, seenOpenKey = 0))
        assertTrue(dictationSlideResets(openKey = 3, seenOpenKey = 2))
    }

    @Test
    fun disabledDictationKeyDimsItsFaceAndInk() {
        assertEquals(1f, dictationButtonFaceAlpha(enabled = true), 0.0001f)
        assertEquals(0.55f, dictationButtonFaceAlpha(enabled = false), 0.0001f)
        assertEquals(1f, dictationButtonInkAlpha(enabled = true), 0.0001f)
        assertEquals(0.38f, dictationButtonInkAlpha(enabled = false), 0.0001f)
    }

    private companion object {
        const val LIVE_PREVIEW_LIMIT_FOR_TEST = 140
    }
}
