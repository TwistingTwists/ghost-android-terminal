package dev.local.ghostterm.ui.terminal

import dev.local.ghostterm.core.Cell
import org.junit.Assert.*
import org.junit.Test

class TextRunDrawerTest {
    private data class DrawCall(
        val slot: Int,
        val text: String,
        val x: Float,
        val baseline: Float,
        val color: Int,
        val bold: Boolean,
        val italic: Boolean,
        val underline: Boolean,
        val strikeThru: Boolean,
        val scaleX: Float,
    )

    private class FakePaintBackend(
        private val primaryGlyphs: Set<String> = emptySet(),
        private val symbolGlyphs: Set<String> = emptySet(),
        var primaryAdvance: Float = 17.4f,
        var cellWidth: Int = 18,
        private val customWidth: ((slot: Int, text: String, bold: Boolean, italic: Boolean) -> Float)? = null,
    ) : TextRunDrawer.PaintBackend {
        private fun widthFor(slot: Int, text: String, bold: Boolean, italic: Boolean): Float {
            customWidth?.let { return it(slot, text, bold, italic) }
            val base = when {
                slot == TextRunDrawer.SLOT_PRIMARY -> primaryAdvance
                text.length == 1 && text[0] in '\u4E00'..'\u9FFF' -> cellWidth * 2f
                else -> cellWidth.toFloat()
            }
            return if (bold) base * 1.05f else base
        }
        val color = IntArray(4)
        val bold = BooleanArray(4)
        val skewX = FloatArray(4)
        val underline = BooleanArray(4)
        val strikeThru = BooleanArray(4)
        val scaleX = FloatArray(4) { 1f }

        var hasGlyphCalls = 0
        var measureTextCalls = 0
        var setterCalls = 0
        var scaleSetterCalls = 0
        val draws = mutableListOf<DrawCall>()

        init {
            if (primaryAdvance > 0f) scaleX[TextRunDrawer.SLOT_PRIMARY_ASCII] = cellWidth / primaryAdvance
        }

        fun resetCounters() {
            hasGlyphCalls = 0
            measureTextCalls = 0
            setterCalls = 0
            scaleSetterCalls = 0
            draws.clear()
        }

        override fun hasGlyph(slot: Int, glyph: String): Boolean {
            hasGlyphCalls++
            return when (slot) {
                TextRunDrawer.SLOT_PRIMARY -> glyph in primaryGlyphs
                TextRunDrawer.SLOT_SYMBOLS -> glyph in symbolGlyphs
                TextRunDrawer.SLOT_SYSTEM -> glyph !in primaryGlyphs && glyph !in symbolGlyphs
                else -> false
            }
        }

        override fun measureText(slot: Int, text: String): Float {
            assertEquals("measureText must always run at textScaleX == 1f", 1f, scaleX[slot], 0.0001f)
            measureTextCalls++
            return widthFor(slot, text, bold[slot], skewX[slot] != 0f)
        }

        override fun setColor(slot: Int, color: Int) { setterCalls++; this.color[slot] = color }
        override fun setFakeBold(slot: Int, bold: Boolean) { setterCalls++; this.bold[slot] = bold }
        override fun setTextSkewX(slot: Int, skewX: Float) { setterCalls++; this.skewX[slot] = skewX }
        override fun setUnderline(slot: Int, underline: Boolean) { setterCalls++; this.underline[slot] = underline }
        override fun setStrikeThru(slot: Int, strikeThru: Boolean) { setterCalls++; this.strikeThru[slot] = strikeThru }
        override fun setTextScaleX(slot: Int, scaleX: Float) { scaleSetterCalls++; this.scaleX[slot] = scaleX }

        override fun drawText(slot: Int, text: CharSequence, start: Int, end: Int, x: Float, baseline: Float) {
            draws += DrawCall(
                slot, text.subSequence(start, end).toString(), x, baseline,
                color[slot], bold[slot], skewX[slot] != 0f, underline[slot], strikeThru[slot], scaleX[slot],
            )
        }

        override fun drawText(slot: Int, text: String, x: Float, baseline: Float) {
            draws += DrawCall(
                slot, text, x, baseline,
                color[slot], bold[slot], skewX[slot] != 0f, underline[slot], strikeThru[slot], scaleX[slot],
            )
        }
    }

    @Test fun asciiRunsUsePreScaledPaintAndTrackStyleWithoutRedundantSetters() {
        val backend = FakePaintBackend()
        val drawer = TextRunDrawer(cellWidth = 18, advance = 17.4f, backend = backend)
        val white = 0xffffffff.toInt()
        val cyan = 0xff00ffff.toInt()
        val bg = 0xff000000.toInt()

        val row1 = "hello world".map { Cell(it.toString(), white, bg, 0, 1) }
        drawer.drawRow(row1, baseline = 20f)
        assertEquals(1, backend.draws.size)
        assertEquals("hello world", backend.draws[0].text)
        assertEquals(TextRunDrawer.SLOT_PRIMARY_ASCII, backend.draws[0].slot)
        assertEquals(18f / 17.4f, backend.draws[0].scaleX, 0.0001f)
        assertEquals(0, backend.scaleSetterCalls)
        assertEquals(5, backend.setterCalls) // initial 5 setters once

        // Second row with identical style: ZERO Paint setters, ZERO scale setters!
        backend.resetCounters()
        drawer.drawRow(row1, baseline = 40f)
        assertEquals(1, backend.draws.size)
        assertEquals(0, backend.setterCalls)
        assertEquals(0, backend.scaleSetterCalls)

        // Color-only change: ONLY 1 Paint setter (setColor), not 5!
        backend.resetCounters()
        val row2 = "abc".map { Cell(it.toString(), cyan, bg, 0, 1) } +
            "def".map { Cell(it.toString(), cyan, bg, TextRunDrawer.FAINT, 1) } +
            "ghi".map { Cell(it.toString(), cyan, bg, 0, 1) }
        drawer.drawRow(row2, baseline = 60f)
        assertEquals(3, backend.draws.size)
        assertEquals(3, backend.setterCalls) // cyan, faint-cyan (alpha 96), back to cyan
        assertEquals(cyan, backend.draws[0].color)
        assertEquals((cyan and 0x00ffffff) or (96 shl 24), backend.draws[1].color)
        assertEquals(cyan, backend.draws[2].color)
    }

    @Test fun monospaceBoxDrawingBatchesContiguouslyAndCachesWidthsPerStyle() {
        val boxGlyphs = setOf("┌", "─", "┐", "│", "├", "┤")
        val backend = FakePaintBackend(
            primaryGlyphs = boxGlyphs,
            customWidth = { slot, _, bold, _ ->
                if (slot == TextRunDrawer.SLOT_PRIMARY) (if (bold) 17.4f else 17.4f) else 18f
            },
        )
        val drawer = TextRunDrawer(cellWidth = 18, advance = 17.4f, backend = backend)
        val fg = 0xffe0e0e0.toInt()
        val bg = 0xff101214.toInt()

        // Mixed box-drawing + ASCII border with same style batches into ONE drawText call!
        val border = "┌─ Title " + "─".repeat(40) + "┐"
        val row = border.map { Cell(it.toString(), fg, bg, 0, 1) }
        drawer.drawRow(row, baseline = 20f)
        assertEquals(1, backend.draws.size)
        assertEquals(border, backend.draws[0].text)
        assertEquals(TextRunDrawer.SLOT_PRIMARY_ASCII, backend.draws[0].slot)
        // Only 3 unique non-ASCII glyphs measured ('┌', '─', '┐')!
        assertEquals(3, backend.measureTextCalls)
        assertEquals(3, backend.hasGlyphCalls)

        // Drawing 60 identical rows incurs ZERO additional measureText or hasGlyph calls!
        backend.resetCounters()
        repeat(60) { drawer.drawRow(row, baseline = 20f * (it + 1)) }
        assertEquals(60, backend.draws.size)
        assertEquals(0, backend.measureTextCalls)
        assertEquals(0, backend.hasGlyphCalls)
        assertEquals(0, backend.setterCalls)
        assertEquals(0, backend.scaleSetterCalls)

        // Same glyph in BOLD vs ITALIC uses distinct width cache keys and measures with matching style.
        backend.resetCounters()
        val boldRow = "───".map { Cell(it.toString(), fg, bg, TextRunDrawer.BOLD, 1) }
        val italicRow = "───".map { Cell(it.toString(), fg, bg, TextRunDrawer.ITALIC, 1) }
        val boldItalicRow = "───".map { Cell(it.toString(), fg, bg, TextRunDrawer.BOLD or TextRunDrawer.ITALIC, 1) }
        drawer.drawRow(boldRow, baseline = 20f)
        drawer.drawRow(italicRow, baseline = 40f)
        drawer.drawRow(boldItalicRow, baseline = 60f)
        assertEquals(3, backend.measureTextCalls) // once each for bold, italic, bold+italic
        assertEquals(3, backend.draws.size)
        assertTrue(backend.draws[0].bold && !backend.draws[0].italic)
        assertTrue(!backend.draws[1].bold && backend.draws[1].italic)
        assertTrue(backend.draws[2].bold && backend.draws[2].italic)
    }

    @Test fun invalidateFontCachesClearsWidthPaintAndStyleCaches() {
        val backend = FakePaintBackend(primaryGlyphs = setOf("─"))
        val drawer = TextRunDrawer(cellWidth = 18, advance = 17.4f, backend = backend)
        val row = listOf(Cell("─", 0xffffffff.toInt(), 0, 0, 1))
        drawer.drawRow(row, baseline = 20f)
        assertEquals(1, backend.measureTextCalls)
        assertEquals(1, backend.hasGlyphCalls)

        // Cached hit before invalidation
        backend.resetCounters()
        drawer.drawRow(row, baseline = 20f)
        assertEquals(0, backend.measureTextCalls)
        assertEquals(0, backend.hasGlyphCalls)

        // Simulate font size change (18px -> 24px cellWidth, 23.2f advance)
        backend.primaryAdvance = 23.2f
        backend.cellWidth = 24
        backend.resetCounters()
        drawer.invalidateFontCaches(newCellWidth = 24, newAdvance = 23.2f)
        assertEquals(24f / 23.2f, backend.scaleX[TextRunDrawer.SLOT_PRIMARY_ASCII], 0.0001f)

        drawer.drawRow(row, baseline = 30f)
        assertEquals(1, backend.measureTextCalls)
        assertEquals(1, backend.hasGlyphCalls)
        assertEquals(24f / 23.2f, backend.draws[0].scaleX, 0.0001f)
    }

    @Test fun wideCjkCombiningEmojiOffPitchAndRtlGlyphsAreNeverBatched() {
        val backend = FakePaintBackend(
            primaryGlyphs = setOf("─"),
            symbolGlyphs = setOf("★", "◆"),
            customWidth = { slot, text, _, _ ->
                when (text) {
                    "─" -> 17.4f
                    "★" -> 18f     // exact cellWidth in symbols -> batchable!
                    "◆" -> 22f     // oversized in symbols -> NOT batchable, must scale!
                    "界", "中" -> 36f // 2-cell CJK -> NOT batchable, fits in 36px (no scale)
                    "龍" -> 42f    // oversized 2-cell CJK -> NOT batchable, scales 36/42
                    else -> if (slot == TextRunDrawer.SLOT_PRIMARY) 17.4f else 15f // off-pitch -> NOT batchable
                }
            },
        )
        val drawer = TextRunDrawer(cellWidth = 18, advance = 17.4f, backend = backend)
        val fg = 0xffffffff.toInt()
        val bg = 0xff000000.toInt()

        val row = listOf(
            Cell("界", fg, bg, 0, 2),       // col 0..1: CJK wide, fits
            Cell("", fg, bg, 0, 0),        // col 1: spacer tail
            Cell("龍", fg, bg, 0, 2),       // col 2..3: CJK wide, oversized (42 > 36)
            Cell("", fg, bg, 0, 0),        // col 3: spacer tail
            Cell("e\u0301", fg, bg, 0, 1), // col 4: combining cluster
            Cell("🙂", fg, bg, 0, 2),      // col 5..6: surrogate pair emoji
            Cell("", fg, bg, 0, 0),        // col 6: spacer tail
            Cell("★", fg, bg, 0, 1),       // col 7: symbols exact pitch
            Cell("★", fg, bg, 0, 1),       // col 8: symbols exact pitch -> batched with col 7!
            Cell("◆", fg, bg, 0, 1),       // col 9: symbols off-pitch oversized -> individual + scaled
            Cell("◆", fg, bg, 0, 1),       // col 10: individual + scaled
            Cell("\u0627", fg, bg, 0, 1),  // col 11: Arabic RTL -> never batched
            Cell("\u0628", fg, bg, 0, 1),  // col 12: Arabic RTL -> never batched
            Cell("X", fg, bg, TextRunDrawer.INVISIBLE, 1), // col 13: invisible -> skipped
            Cell("A", fg, bg, 0, 1),       // col 14: ASCII after invisible
        )

        drawer.drawRow(row, baseline = 20f)

        // Expected draw calls: CJK(0), wide-CJK(36), combining(72), emoji(90), symbols(126), off-pitch(162, 180), RTL(198, 216), ASCII(252) = 10 calls
        assertEquals(10, backend.draws.size)
        assertEquals("界", backend.draws[0].text)
        assertEquals(0f, backend.draws[0].x, 0.001f)
        assertEquals(1f, backend.draws[0].scaleX, 0.001f)

        assertEquals("龍", backend.draws[1].text)
        assertEquals(36f, backend.draws[1].x, 0.001f)
        assertEquals(36f / 42f, backend.draws[1].scaleX, 0.001f)
        // Paint scaleX must be restored to 1f after scaled draw!
        assertEquals(1f, backend.scaleX[TextRunDrawer.SLOT_SYSTEM], 0.0001f)

        assertEquals("e\u0301", backend.draws[2].text)
        assertEquals(72f, backend.draws[2].x, 0.001f)

        assertEquals("🙂", backend.draws[3].text)
        assertEquals(90f, backend.draws[3].x, 0.001f)

        assertEquals("★★", backend.draws[4].text)
        assertEquals(TextRunDrawer.SLOT_SYMBOLS, backend.draws[4].slot)
        assertEquals(126f, backend.draws[4].x, 0.001f)

        assertEquals("◆", backend.draws[5].text)
        assertEquals(162f, backend.draws[5].x, 0.001f)
        assertEquals(18f / 22f, backend.draws[5].scaleX, 0.001f)

        assertEquals("◆", backend.draws[6].text)
        assertEquals(180f, backend.draws[6].x, 0.001f)

        assertEquals("\u0627", backend.draws[7].text)
        assertEquals(198f, backend.draws[7].x, 0.001f)
        assertEquals("\u0628", backend.draws[8].text)
        assertEquals(216f, backend.draws[8].x, 0.001f)

        assertEquals("A", backend.draws[9].text)
        assertEquals(252f, backend.draws[9].x, 0.001f)
    }

    @Test fun cacheHandlesThousandsOfUniqueGlyphsWithoutOverflowOrStaleState() {
        val backend = FakePaintBackend()
        val drawer = TextRunDrawer(cellWidth = 18, advance = 17.4f, backend = backend)
        val fg = 0xffffffff.toInt()
        val bg = 0xff000000.toInt()

        // Stream 5,000 unique CJK glyphs across 50 rows of 100 wide chars (exceeds both 1024 and 2048 caches).
        var drawnCount = 0
        for (r in 0 until 50) {
            val row = ArrayList<Cell>(200)
            for (c in 0 until 100) {
                val cp = 0x4E00 + r * 100 + c
                row.add(Cell(cp.toChar().toString(), fg, bg, 0, 2))
                row.add(Cell("", fg, bg, 0, 0))
            }
            backend.draws.clear()
            drawer.drawRow(row, baseline = 20f)
            assertEquals(100, backend.draws.size)
            drawnCount += backend.draws.size
        }
        assertEquals(5000, drawnCount)
    }
}
