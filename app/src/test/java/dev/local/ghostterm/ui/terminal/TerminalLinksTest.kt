package dev.local.ghostterm.ui.terminal

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame
import java.net.URI
import java.net.URISyntaxException
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies printed URL detection across normal taps, soft wraps, wide characters, trailing
 * punctuation/brackets, pathological inputs, and randomized differential equivalence against the
 * full-line reference algorithm.
 */
class TerminalLinksTest {
    private fun row(text: String): List<Cell> =
        text.map { ch -> Cell(if (ch == ' ') "" else ch.toString(), 0, 0, 0) }

    private fun frame(
        lines: List<String>,
        continuedRows: Set<Int> = emptySet(),
        lastRowWraps: Boolean = false,
    ): Frame = Frame(
        rows = lines.map(::row),
        background = 0,
        cursor = null,
        continuedRows = continuedRows,
        lastRowWraps = lastRowWraps,
    )

    @Test
    fun detectsPlainUrlAndRejectsWhitespaceOrOutOfBounds() {
        val screen = frame(listOf("visit https://example.com/path?a=1&b=2 now"))
        val expected = PrintedLinkMatch("https://example.com/path?a=1&b=2", CellRange(6 to 0, 37 to 0))
        assertEquals(expected, screen.printedLinkMatchAt(6, 0))
        assertEquals(expected, screen.printedLinkMatchAt(20, 0))
        assertEquals(expected, screen.printedLinkMatchAt(37, 0))
        assertNull(screen.printedLinkMatchAt(5, 0))
        assertNull(screen.printedLinkMatchAt(38, 0))
        assertNull(screen.printedLinkMatchAt(0, 0))
        assertNull(screen.printedLinkMatchAt(-1, 0))
        assertNull(screen.printedLinkMatchAt(0, 1))
    }

    @Test
    fun trimsTrailingPunctuationAndUnbalancedDelimitersOnly() {
        val balanced = frame(listOf("see (https://en.wikipedia.org/wiki/Foo_(bar))."))
        assertEquals(
            PrintedLinkMatch("https://en.wikipedia.org/wiki/Foo_(bar)", CellRange(5 to 0, 43 to 0)),
            balanced.printedLinkMatchAt(10, 0),
        )
        // Tapping the trimmed trailing ')' or '.' must return null.
        assertNull(balanced.printedLinkMatchAt(44, 0))
        assertNull(balanced.printedLinkMatchAt(45, 0))

        val nested = frame(listOf("[https://example.com/a]. {https://example.com/x};"))
        assertEquals(
            PrintedLinkMatch("https://example.com/a", CellRange(1 to 0, 21 to 0)),
            nested.printedLinkMatchAt(5, 0),
        )
        assertEquals(
            PrintedLinkMatch("https://example.com/x", CellRange(26 to 0, 46 to 0)),
            nested.printedLinkMatchAt(35, 0),
        )
        assertNull(nested.printedLinkMatchAt(22, 0))
        assertNull(nested.printedLinkMatchAt(47, 0))
    }

    @Test
    fun pathologicalFourThousandTrailingParensTrimsLinearly() {
        val url = "https://example.com/a"
        val line = url + ")".repeat(4_000)
        val screen = frame(listOf(line))
        val match = screen.printedLinkMatchAt(5, 0)
        assertEquals(PrintedLinkMatch(url, CellRange(0 to 0, url.lastIndex to 0)), match)
        assertNull(screen.printedLinkMatchAt(url.length, 0))
    }

    @Test
    fun wrappedUrlsAndViewportClipGuards() {
        val wrapped = frame(
            lines = listOf("go https://exam", "ple.com/long/pa", "th/end done"),
            continuedRows = setOf(1, 2),
        )
        val expected = PrintedLinkMatch("https://example.com/long/path/end", CellRange(3 to 0, 5 to 2))
        assertEquals(expected, wrapped.printedLinkMatchAt(4, 0))
        assertEquals(expected, wrapped.printedLinkMatchAt(0, 1))
        assertEquals(expected, wrapped.printedLinkMatchAt(5, 2))
        assertNull(wrapped.printedLinkMatchAt(6, 2))

        // Clipped at top: row 0 is continued from above and URL starts at col 0.
        val topClipped = frame(listOf("https://example.com ok"), continuedRows = setOf(0))
        assertNull(topClipped.printedLinkMatchAt(5, 0))

        // Not clipped at top if preceded by whitespace on row 0.
        val notTopClipped = frame(listOf(" https://example.com"), continuedRows = setOf(0))
        assertEquals(
            PrintedLinkMatch("https://example.com", CellRange(1 to 0, 19 to 0)),
            notTopClipped.printedLinkMatchAt(5, 0),
        )

        // Clipped at bottom: lastRowWraps = true and URL reaches end of last row.
        val bottomClipped = frame(listOf("go https://example.com"), lastRowWraps = true)
        assertNull(bottomClipped.printedLinkMatchAt(5, 0))

        // Not clipped at bottom if trailing punctuation trimmed before last cell.
        val trimmedBeforeEdge = frame(listOf("go https://example.com."), lastRowWraps = true)
        assertEquals(
            PrintedLinkMatch("https://example.com", CellRange(3 to 0, 21 to 0)),
            trimmedBeforeEdge.printedLinkMatchAt(5, 0),
        )
    }

    @Test
    fun wideCharactersAndNegativeLookbehindAndUnicodeSeparators() {
        val cells = listOf(
            Cell("界", 0, 0, 0, columns = 2),
            Cell("", 0, 0, 0, columns = 0),
            Cell("\u3000", 0, 0, 0, columns = 1),
        ) + "https://example.com/x".map { Cell(it.toString(), 0, 0, 0) } + listOf(
            Cell("中", 0, 0, 0, columns = 2),
            Cell("", 0, 0, 0, columns = 0),
            Cell(" ", 0, 0, 0),
        )
        val screen = Frame(listOf(cells), 0, null)
        val expected = PrintedLinkMatch("https://example.com/x中", CellRange(3 to 0, 24 to 0))
        // Tapping the spacer tail (col 25) of '中' (col 24) resolves to col 24.
        assertEquals(expected, screen.printedLinkMatchAt(25, 0))
        assertEquals(expected, screen.printedLinkMatchAt(24, 0))
        assertNull(screen.printedLinkMatchAt(1, 0))
        assertNull(screen.printedLinkMatchAt(2, 0))

        // Negative lookbehind rejects letter/digit/_/+/./- immediately before http(s)://.
        val lookbehind = frame(listOf("ahttps://x.com _https://x.com =https://x.com"))
        assertNull(lookbehind.printedLinkMatchAt(3, 0))
        assertNull(lookbehind.printedLinkMatchAt(18, 0))
        assertEquals(
            PrintedLinkMatch("https://x.com", CellRange(31 to 0, 43 to 0)),
            lookbehind.printedLinkMatchAt(35, 0),
        )

        // Orphan spacer tail at column 0 never crashes.
        val orphanSpacer = Frame(listOf(listOf(Cell("", 0, 0, 0, columns = 0))), 0, null)
        assertNull(orphanSpacer.printedLinkMatchAt(0, 0))
    }

    @Test
    fun matchesReferenceImplementationAcrossRandomizedFuzzFrames() {
        val rng = Random(20261225L)
        val pieces = arrayOf(
            "https://example.com/a",
            "HTTP://sub.test.org:8080/p_(1)",
            "https://x.io/q?a=1&b=2",
            " ",
            "   ",
            "\t",
            "\u00A0",
            "\u3000",
            "<",
            ">",
            "\"",
            "`",
            "(",
            ")",
            "[",
            "]",
            "{",
            "}",
            ".",
            ",",
            ";",
            ":",
            "!",
            "?",
            "'",
            "=",
            "a",
            "_",
            "-",
            "+",
            "word",
            "{\"k\":\"v\"}",
        )
        var matchedCount = 0
        repeat(400) {
            val cols = 12 + rng.nextInt(32)
            val rowCount = 1 + rng.nextInt(5)
            val continued = mutableSetOf<Int>()
            for (r in 0 until rowCount) {
                if (rng.nextInt(10) < 7) continued.add(r)
            }
            val lastWraps = rng.nextBoolean()
            val builtRows = List(rowCount) {
                val cells = mutableListOf<Cell>()
                while (cells.size < cols) {
                    val roll = rng.nextInt(20)
                    if (roll == 0 && cells.size + 1 < cols) {
                        // Wide char + spacer tail
                        cells.add(Cell("界", 0, 0, 0, columns = 2))
                        cells.add(Cell("", 0, 0, 0, columns = 0))
                    } else if (roll == 1) {
                        // Multi-char grapheme cell
                        val text = if (rng.nextBoolean()) "a\u0301" else "x y"
                        cells.add(Cell(text, 0, 0, 0, columns = 1))
                    } else {
                        val piece = pieces[rng.nextInt(pieces.size)]
                        for (ch in piece) {
                            if (cells.size >= cols) break
                            cells.add(Cell(if (ch == ' ' && rng.nextBoolean()) "" else ch.toString(), 0, 0, 0))
                        }
                    }
                }
                cells
            }
            val screen = Frame(builtRows, 0, null, continuedRows = continued, lastRowWraps = lastWraps)
            for (y in 0 until rowCount) {
                for (x in 0 until cols) {
                    val expected = referencePrintedLinkMatchAt(screen, x, y)
                    val actual = screen.printedLinkMatchAt(x, y)
                    if (expected != null) matchedCount++
                    assertEquals("mismatch at ($x,$y)", expected, actual)
                }
            }
        }
        assertTrue("fuzz exercised real URL matches ($matchedCount)", matchedCount > 2_000)
    }

    // Exact copy of the pre-optimization full-line algorithm for differential testing.
    private fun referencePrintedLinkMatchAt(frame: Frame, column: Int, row: Int): PrintedLinkMatch? {
        val webUrl = Regex("(?i)(?<![\\p{L}\\p{N}_+.-])https?://[^\\s\\p{Z}\\p{Cntrl}<>\"`]+")
        val cells = frame.rows.getOrNull(row) ?: return null
        val cell = cells.getOrNull(column) ?: return null
        val hitColumn = if (cell.columns == 0) column - 1 else column
        var first = row
        while (first > 0 && first in frame.continuedRows) first--
        var last = row
        while (last < frame.rows.lastIndex && last + 1 in frame.continuedRows) last++

        val text = StringBuilder()
        val positions = mutableListOf<Pair<Int, Int>>()
        var hit = -1
        for (y in first..last) {
            frame.rows[y].forEachIndexed { x, glyph ->
                if (glyph.columns == 0) return@forEachIndexed
                if (x == hitColumn && y == row) hit = text.length
                val display = glyph.text.ifEmpty { " " }
                val position = x to y
                text.append(display)
                repeat(display.length) { positions.add(position) }
            }
        }
        val match = webUrl.findAll(text).firstOrNull { hit in it.range } ?: return null
        val url = referenceTrim(match.value)
        val start = match.range.first
        val end = start + url.length - 1
        if (hit > end || (start == 0 && first in frame.continuedRows) ||
            (end == text.lastIndex && last == frame.rows.lastIndex && frame.lastRowWraps)) return null
        val parsed = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return null
        }
        if (!parsed.scheme.equals("http", ignoreCase = true) &&
            !parsed.scheme.equals("https", ignoreCase = true)) return null
        return PrintedLinkMatch(url, CellRange(positions[start], positions[end]))
    }

    private fun referenceTrim(input: String): String {
        val punctuation = charArrayOf('.', ',', ';', ':', '!', '?', '\'')
        var url = input.trimEnd(*punctuation)
        while (true) {
            val close = url.lastOrNull()
            val open = when (close) {
                ')' -> '('
                ']' -> '['
                '}' -> '{'
                else -> return url
            }
            if (url.count { it == close } <= url.count { it == open }) return url
            url = url.dropLast(1).trimEnd(*punctuation)
        }
    }
}
