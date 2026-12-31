package dev.local.ghostterm.runtime

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.CursorStyle
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.ScrollBounds
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.vt.DetachedVt
import dev.local.ghostterm.vt.LiveVt
import dev.local.ghostterm.vt.VtBackend
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class FrameCodecTest {
    private data class WireRow(
        val cells: List<Cell>,
        val wraps: Boolean = false,
        val continued: Boolean = false,
        val dirty: Boolean = true,
        val reuseIndex: Int? = null,
    )

    private fun encodeWireFrame(
        columns: Int,
        rows: List<WireRow>,
        background: Int = 0xff101214.toInt(),
        cursor: Pair<Int, Int>? = 2 to 0,
        cursorStyle: CursorStyle = CursorStyle.Bar,
        cursorBlinking: Boolean = true,
        selectionStart: Pair<Int, Int>? = null,
        selectionEnd: Pair<Int, Int>? = null,
        hasSelection: Boolean = selectionStart != null || selectionEnd != null,
        selectionColumns: IntRange? = null,
        offset: Int = 100,
        maxOffset: Int = 100,
        generation: Long = 1L,
        origin: Long = 1L,
        displacement: Int = 0,
        flags: Int = 0,
    ): ByteArray {
        val out = ArrayList<Char>(64 + rows.size * columns * 9)
        fun put16(value: Int) { out.add((value and 0xffff).toChar()) }
        fun put32(value: Int) {
            put16(value ushr 16)
            put16(value and 0xffff)
        }
        fun put64(value: Long) {
            put32((value ushr 32).toInt())
            put32(value.toInt())
        }
        fun putColor(argb: Int) {
            val r = (argb ushr 16) and 0xff
            val g = (argb ushr 8) and 0xff
            val b = argb and 0xff
            put16((r shl 8) or g)
            put16(b)
        }

        val rowCount = rows.size
        put16(columns)
        put16(rowCount)
        put16(cursor?.first ?: 0xffff)
        put16(cursor?.second ?: 0xffff)
        put16(cursorStyle.ordinal)
        put16(if (cursorBlinking) 1 else 0)
        putColor(background)
        put16(selectionStart?.first ?: 0xffff)
        put16(selectionStart?.second ?: 0xffff)
        put16(selectionEnd?.first ?: 0xffff)
        put16(selectionEnd?.second ?: 0xffff)
        put16(if (hasSelection) 1 else 0)
        put16(selectionColumns?.first ?: 0xffff)
        put16(selectionColumns?.last ?: 0xffff)
        put32(offset)
        put32(maxOffset)
        put64(generation)
        put64(origin)
        put16(displacement)
        put16(flags)
        val linkOffsetIndex = out.size
        put32(0)

        if (flags and 2 == 0) {
            val dirtyDelta = flags and 1 != 0
            val linkIds = LinkedHashMap<String, Int>()
            val linkTable = ArrayList<Char>().apply { add(0.toChar()) }
            for (r in 0 until rowCount) {
                val row = rows[r]
                val source = r + displacement
                val reuseIdx = if (dirtyDelta && !row.dirty) row.reuseIndex else null
                val skip = if (dirtyDelta) {
                    !row.dirty
                } else {
                    displacement != 0 && source in 0 until rowCount
                }
                val meta = (if (row.wraps) 1 else 0) or
                    (if (row.continued) 2 else 0) or
                    (if (dirtyDelta && !skip) 4 else 0) or
                    (if (reuseIdx != null) 8 else 0)
                put16(meta)
                if (reuseIdx != null) {
                    put16(reuseIdx)
                    continue
                }
                if (skip) continue
                for (cell in row.cells) {
                    putColor(cell.foreground)
                    putColor(cell.background)
                    put16(cell.style)
                    put16(cell.columns)
                    val hyperlink = cell.hyperlink
                    val linkId = if (hyperlink == null) 0 else {
                        linkIds.getOrPut(hyperlink) {
                            val id = linkIds.size + 1
                            linkTable[0] = id.toChar()
                            val utf8 = hyperlink.encodeToByteArray()
                            linkTable.add(utf8.size.toChar())
                            for (b in utf8) linkTable.add((b.toInt() and 0xff).toChar())
                            id
                        }
                    }
                    put16(linkId)
                    put16(cell.text.length)
                    for (ch in cell.text) out.add(ch)
                }
            }
            if (linkTable[0].code > 0) {
                val linkOffset = out.size
                out[linkOffsetIndex] = ((linkOffset ushr 16) and 0xffff).toChar()
                out[linkOffsetIndex + 1] = (linkOffset and 0xffff).toChar()
                out.addAll(linkTable)
            }
        }

        val bytes = ByteArray(out.size * 2)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asCharBuffer()
        for (ch in out) buffer.put(ch)
        return bytes
    }

    private fun sampleRows(columns: Int, rowCount: Int, bg: Int = 0xff101214.toInt()): List<WireRow> {
        val fg = 0xffe0e0e0.toInt()
        return List(rowCount) { r ->
            val cells = List(columns) { c ->
                when {
                    c == 0 -> Cell(('A' + (r % 26)).toString(), fg, bg, 0, 1)
                    c == 1 && r % 3 == 0 -> Cell("界", 0xff80c0ff.toInt(), bg, 1, 2)
                    c == 2 && r % 3 == 0 -> Cell("", fg, bg, 0, 0)
                    c == 3 && r % 4 == 0 -> Cell("🙂", fg, bg, 0, 2, "https://example.invalid/$r")
                    c == 4 && r % 4 == 0 -> Cell("", fg, bg, 0, 0)
                    c == 5 && r % 5 == 0 -> Cell("e\u0301", fg, bg, 2, 1)
                    c < columns / 2 -> Cell(('a' + ((r + c) % 26)).toString(), fg, bg, 0, 1)
                    else -> Cell("", fg, bg, 0, 1)
                }
            }
            WireRow(cells, wraps = r == rowCount - 1, continued = r % 4 == 2, dirty = true)
        }
    }

    @Test fun fullFrameDecodesTailLinksWideCharsSurrogatesGraphemesAndInternsBlanks() {
        val rows = sampleRows(columns = 16, rowCount = 8)
        val bytes = encodeWireFrame(
            columns = 16,
            rows = rows,
            cursor = 5 to 7,
            cursorStyle = CursorStyle.Underline,
            cursorBlinking = false,
            selectionStart = 1 to 2,
            selectionEnd = 6 to 4,
            selectionColumns = 1..10,
            offset = 42,
            maxOffset = 100,
            generation = 99L,
            origin = 500L,
        )
        val frame = decodeTerminalFrame(bytes)
        assertEquals(8, frame.rows.size)
        assertEquals(16, frame.rows[0].size)
        assertEquals(5 to 7, frame.cursor)
        assertEquals(CursorStyle.Underline, frame.cursorStyle)
        assertFalse(frame.cursorBlinking)
        assertEquals(1 to 2, frame.selectionStart)
        assertEquals(6 to 4, frame.selectionEnd)
        assertTrue(frame.hasSelection)
        assertEquals(1..10, frame.selectionColumns)
        assertEquals(ScrollBounds(42, 100, 99L, 500L), frame.scrollBounds)
        assertEquals(setOf(2, 6), frame.continuedRows)
        assertTrue(frame.lastRowWraps)
        assertEquals("界", frame.rows[0][1].text)
        assertEquals(2, frame.rows[0][1].columns)
        assertEquals(0, frame.rows[0][2].columns)
        assertEquals("🙂", frame.rows[0][3].text)
        assertEquals("https://example.invalid/0", frame.rows[0][3].hyperlink)
        assertEquals("https://example.invalid/4", frame.rows[4][3].hyperlink)
        assertEquals("e\u0301", frame.rows[0][5].text)
        // Trailing default-styled blank cells share the interned Cell instance.
        assertSame(frame.rows[0][14], frame.rows[0][15])
    }

    @Test fun dirtyRowDeltaReusesExactCleanRowReferencesAndUpdatesDirtyRowsAndLinks() {
        val cols = 200
        val rowCount = 60
        val initialRows = sampleRows(cols, rowCount)
        val baseFrame = decodeTerminalFrame(encodeWireFrame(cols, initialRows, generation = 1L))

        // Mutate only rows 0, 29, and 59 (including a brand-new hyperlink on row 29).
        val updatedRows = initialRows.mapIndexed { idx, row ->
            if (idx == 0 || idx == 29 || idx == 59) {
                val mutated = row.cells.toMutableList()
                mutated[0] = Cell("Z", 0xffff0000.toInt(), 0xff202020.toInt(), 1, 1, "https://updated.invalid/$idx")
                row.copy(cells = mutated, wraps = idx == 59 && false, continued = idx == 29, dirty = true)
            } else {
                row.copy(dirty = false)
            }
        }
        val deltaBytes = encodeWireFrame(
            columns = cols,
            rows = updatedRows,
            cursor = 1 to 29,
            cursorStyle = CursorStyle.Block,
            generation = 2L,
            flags = 1, // FRAME_FLAG_DIRTY_DELTA
        )
        val deltaFrame = decodeTerminalFrame(deltaBytes, previous = baseFrame)

        // Exact pointer identity reuse on all 57 clean rows (O(1) RowRecordings hit).
        var reused = 0
        for (r in 0 until rowCount) {
            if (r == 0 || r == 29 || r == 59) {
                assertNotSame(baseFrame.rows[r], deltaFrame.rows[r])
                assertEquals("Z", deltaFrame.rows[r][0].text)
                assertEquals("https://updated.invalid/$r", deltaFrame.rows[r][0].hyperlink)
            } else {
                assertSame("Clean row $r must reuse previous List<Cell> instance", baseFrame.rows[r], deltaFrame.rows[r])
                reused++
            }
        }
        assertEquals(57, reused)
        // Hyperlink on clean row 4 survived intact even though delta link table only carried updated links.
        assertEquals("https://example.invalid/4", deltaFrame.rows[4][3].hyperlink)
        assertEquals(1 to 29, deltaFrame.cursor)
        assertEquals(CursorStyle.Block, deltaFrame.cursorStyle)
        assertFalse(deltaFrame.lastRowWraps)
        assertTrue(29 in deltaFrame.continuedRows)
    }

    @Test fun cleanFrameReusesExactRowListAndUpdatesMetadata() {
        val rows = sampleRows(columns = 80, rowCount = 24)
        val base = decodeTerminalFrame(encodeWireFrame(80, rows, cursor = 4 to 2, generation = 10L))

        val cleanBytes = encodeWireFrame(
            columns = 80,
            rows = rows,
            cursor = 12 to 18,
            cursorStyle = CursorStyle.Hollow,
            cursorBlinking = false,
            offset = 98,
            maxOffset = 102,
            generation = 11L,
            origin = 3L,
            flags = 2, // FRAME_FLAG_CLEAN
        )
        assertEquals(62, cleanBytes.size)
        val clean = decodeTerminalFrame(cleanBytes, previous = base)
        assertSame(base.rows, clean.rows)
        assertSame(base.continuedRows, clean.continuedRows)
        assertEquals(base.lastRowWraps, clean.lastRowWraps)
        assertEquals(12 to 18, clean.cursor)
        assertEquals(CursorStyle.Hollow, clean.cursorStyle)
        assertFalse(clean.cursorBlinking)
        assertEquals(ScrollBounds(98, 102, 11L, 3L), clean.scrollBounds)
    }

    @Test fun displacementDeltaReusesOverlappingRowsInBothDirections() {
        val rows = sampleRows(columns = 20, rowCount = 6)
        val base = decodeTerminalFrame(encodeWireFrame(20, rows, offset = 50, maxOffset = 100))

        // Scroll up by 2 rows (displacement = -2): new row 2..5 inherit old row 0..3.
        val upBytes = encodeWireFrame(20, rows, offset = 48, maxOffset = 100, displacement = -2)
        val up = decodeTerminalFrame(upBytes, previous = base)
        assertNotSame(base.rows[0], up.rows[0])
        assertNotSame(base.rows[1], up.rows[1])
        for (r in 2 until 6) assertSame(base.rows[r - 2], up.rows[r])

        // Scroll down by 2 rows (displacement = +2): new row 0..3 inherit old row 2..5.
        val downBytes = encodeWireFrame(20, rows, offset = 52, maxOffset = 100, displacement = 2)
        val down = decodeTerminalFrame(downBytes, previous = base)
        for (r in 0 until 4) assertSame(base.rows[r + 2], down.rows[r])
        assertNotSame(base.rows[4], down.rows[4])
        assertNotSame(base.rows[5], down.rows[5])
    }

    @Test fun fullFrameFallbackHandlesNullPreviousDimensionChangeAndPaletteChange() {
        val rowsA = sampleRows(columns = 40, rowCount = 12, bg = 0xff101214.toInt())
        val frameA = decodeTerminalFrame(encodeWireFrame(40, rowsA, background = 0xff101214.toInt()))

        // Dimension change on a full frame succeeds cleanly even when old previous is passed.
        val rowsB = sampleRows(columns = 80, rowCount = 24, bg = 0xff223344.toInt())
        val frameB = decodeTerminalFrame(encodeWireFrame(80, rowsB, background = 0xff223344.toInt()), previous = frameA)
        assertEquals(24, frameB.rows.size)
        assertEquals(80, frameB.rows[0].size)
        assertEquals(0xff223344.toInt(), frameB.background)

        // Bad condition: delta or clean packet without previous or with mismatched dimensions fails loudly.
        val deltaPacket = encodeWireFrame(80, rowsB, flags = 1)
        val cleanPacket = encodeWireFrame(80, rowsB, flags = 2)
        assertThrows(IllegalArgumentException::class.java) { decodeTerminalFrame(deltaPacket, previous = null) }
        assertThrows(IllegalArgumentException::class.java) { decodeTerminalFrame(cleanPacket, previous = null) }
        assertThrows(IllegalStateException::class.java) { decodeTerminalFrame(deltaPacket, previous = frameA) }
        assertThrows(IllegalStateException::class.java) { decodeTerminalFrame(cleanPacket, previous = frameA) }

        // Alt screen (-1) and mouse tracking (-2) sentinel offsets.
        val mouseBytes = encodeWireFrame(40, rowsA, offset = -2, maxOffset = 0)
        val mouseFrame = decodeTerminalFrame(mouseBytes)
        assertNull(mouseFrame.scrollBounds)
        assertTrue(mouseFrame.mouseTracking)
        val altBytes = encodeWireFrame(40, rowsA, offset = -1, maxOffset = 0)
        val altFrame = decodeTerminalFrame(altBytes)
        assertNull(altFrame.scrollBounds)
        assertFalse(altFrame.mouseTracking)
    }

    @Test fun liveAndDetachedVtForwardPreviousFrameAndClearOnTransitions() {
        val seenPrevious = mutableListOf<Frame?>()
        var seq = 0
        val backend = object : VtBackend {
            override fun create(fd: Int, columns: Int, rows: Int): Long = 1L
            override fun destroy(handle: Long) {}
            override fun attach(handle: Long, fd: Int) {}
            override fun consume(handle: Long): Int = 0
            override fun feed(handle: Long, bytes: ByteArray) {}
            override fun send(handle: Long, bytes: ByteArray) {}
            override fun key(handle: Long, key: TerminalKey, modifiers: KeyModifiers) {}
            override fun bracketedPaste(handle: Long): Boolean = false
            override fun resize(handle: Long, grid: Grid) {}
            override fun scroll(handle: Long, lines: Int) {}
            override fun moveHistory(handle: Long, expected: Frame, lines: Int, commit: Boolean): Frame =
                expected.copy(scrollBounds = expected.scrollBounds?.let { it.copy(offset = it.offset + lines) })
            override fun scrollInput(handle: Long, lines: Int, x: Float, y: Float): Boolean = false
            override fun tapInput(handle: Long, x: Float, y: Float, modifiers: KeyModifiers): Boolean = false
            override fun selectCell(handle: Long, column: Int, row: Int, edit: SelectionEdit): Boolean = false
            override fun selectRange(handle: Long, range: CellRange): Boolean = false
            override fun selectionText(handle: Long): String? = null
            override fun frame(handle: Long): Frame = frame(handle, null)
            override fun frame(handle: Long, previous: Frame?): Frame {
                seenPrevious += previous
                return Frame(
                    rows = listOf(listOf(Cell("${++seq}", 0, 0, 0, 1))),
                    background = 0,
                    cursor = null,
                    scrollBounds = ScrollBounds(10, 20, generation = seq.toLong(), origin = 1L),
                )
            }
            override fun events(handle: Long): Int = 0
            override fun resync(handle: Long): Int = 0
            override fun counters(handle: Long): LongArray = longArrayOf(0, 0)
            override fun primary(handle: Long): Boolean = true
            override fun history(handle: Long, before: Boolean): List<String> = emptyList()
            override fun redraw(handle: Long) {}
        }

        val detached = DetachedVt.create(80, 24, backend)
        val d1 = requireNotNull(detached.frame())
        val d2 = requireNotNull(detached.frame())
        assertNull(seenPrevious[0])
        assertSame(d1, seenPrevious[1])

        // attach clears lastFrame so LiveVt starts cleanly with full frame sync.
        val live = detached.attach(fd = 4)
        val l1 = requireNotNull(live.frame())
        val l2 = requireNotNull(live.frame())
        assertNull(seenPrevious[2])
        assertSame(l1, seenPrevious[3])

        // Non-committing previewHistory preserves lastFrame so the next live frame keeps delta sync.
        assertNotNull(live.moveHistory(l2, -1, commit = false))
        val l3 = requireNotNull(live.frame())
        assertSame(l2, seenPrevious[4])
        // Committed moveHistory clears lastFrame so the next live frame re-syncs with C++.
        assertNotNull(live.moveHistory(l3, -1, commit = true))
        val l4 = requireNotNull(live.frame())
        assertNull(seenPrevious[5])
        val l5 = requireNotNull(live.frame())
        assertSame(l4, seenPrevious[6])
        assertNotSame(d2, l5)

        val parked = live.park()
        assertNotNull(parked.frame())
        assertNull(seenPrevious[7])
        parked.close()
    }

    @Test fun streamingScrollDeltaReusesShiftedRowsByPointerIdentity() {
        val cols = 200
        val rowCount = 60
        val baseRows = sampleRows(cols, rowCount)
        val fullBytes = encodeWireFrame(cols, baseRows, offset = 100, maxOffset = 100, generation = 1L)
        val baseFrame = decodeTerminalFrame(fullBytes)

        for (delta in listOf(1, 3, 5)) {
            val scrolledRows = List(rowCount) { r ->
                val src = r + delta
                if (src < rowCount) {
                    baseRows[src].copy(dirty = false)
                } else {
                    val freshCells = List(cols) { c ->
                        Cell(if (c == 0) "N" else if (c < 40) ('0' + ((r + c) % 10)).toString() else "",
                            0xffe0e0e0.toInt(), 0xff101214.toInt(), 0, 1)
                    }
                    WireRow(freshCells, wraps = r == rowCount - 1, continued = false, dirty = true)
                }
            }
            val deltaBytes = encodeWireFrame(
                columns = cols,
                rows = scrolledRows,
                offset = 100 + delta,
                maxOffset = 100 + delta,
                generation = 1L + delta,
                displacement = delta,
                flags = 1, // FRAME_FLAG_DIRTY_DELTA
            )
            val decoded = decodeTerminalFrame(deltaBytes, previous = baseFrame)

            // Wire size drops dramatically vs full frame (e.g. +1 line is < 3% of full frame).
            assertTrue(
                "Scroll +$delta wire bytes (${deltaBytes.size}) should be much smaller than full (${fullBytes.size})",
                deltaBytes.size * (rowCount / (delta + 1)) < fullBytes.size * 2,
            )

            // Every shifted row reuses prev.rows[r + delta] by exact reference identity (O(1) RowRecordings hit).
            for (r in 0 until rowCount - delta) {
                assertSame(
                    "Scroll +$delta row $r must reuse baseFrame.rows[${r + delta}] by identity",
                    baseFrame.rows[r + delta],
                    decoded.rows[r],
                )
            }
            for (r in rowCount - delta until rowCount) {
                assertNotSame(baseFrame.rows[r], decoded.rows[r])
                assertEquals("N", decoded.rows[r][0].text)
            }
            assertEquals(100 + delta, decoded.scrollBounds?.offset)
        }
    }

    @Test fun midScrollEditAboveScrollRegionReencodesEditedRowWhileReusingUnchangedRows() {
        val cols = 80
        val rowCount = 24
        val baseRows = sampleRows(cols, rowCount)
        val baseFrame = decodeTerminalFrame(encodeWireFrame(cols, baseRows, offset = 50, maxOffset = 50, generation = 1L))

        // Screen scrolls +1 AND row 2 (above the scroll region) is edited mid-scroll,
        // while row 0 stays pinned as a fixed header (reuses baseFrame.rows[0] via ROW_FLAG_REUSE_INDEX).
        val editedCells = baseRows[2].cells.toMutableList().apply {
            this[0] = Cell("E", 0xffff4444.toInt(), 0xff202020.toInt(), 1, 1, "https://edited.invalid/row2")
        }
        val nextRows = List(rowCount) { r ->
            when (r) {
                0 -> baseRows[0].copy(dirty = false, reuseIndex = 0)
                2 -> WireRow(editedCells, wraps = false, continued = false, dirty = true)
                rowCount - 1 -> WireRow(
                    List(cols) { c -> Cell(if (c == 0) "!" else "", 0xffe0e0e0.toInt(), 0xff101214.toInt(), 0, 1) },
                    dirty = true,
                )
                else -> baseRows[r + 1].copy(dirty = false)
            }
        }
        val deltaBytes = encodeWireFrame(
            columns = cols,
            rows = nextRows,
            offset = 51,
            maxOffset = 51,
            generation = 2L,
            displacement = 1,
            flags = 1, // FRAME_FLAG_DIRTY_DELTA
        )
        val nextFrame = decodeTerminalFrame(deltaBytes, previous = baseFrame)

        assertSame("Fixed header row 0 must reuse baseFrame.rows[0] via reuseIndex", baseFrame.rows[0], nextFrame.rows[0])
        assertNotSame("Mid-scroll edited row 2 must not reuse baseFrame.rows[3]", baseFrame.rows[3], nextFrame.rows[2])
        assertNotSame("Mid-scroll edited row 2 must not reuse baseFrame.rows[2]", baseFrame.rows[2], nextFrame.rows[2])
        assertEquals("E", nextFrame.rows[2][0].text)
        assertEquals("https://edited.invalid/row2", nextFrame.rows[2][0].hyperlink)
        for (r in 1 until rowCount - 1) {
            if (r == 2) continue
            assertSame("Unchanged scrolled row $r must reuse baseFrame.rows[${r + 1}]", baseFrame.rows[r + 1], nextFrame.rows[r])
        }
        assertEquals("!", nextFrame.rows[rowCount - 1][0].text)
    }

    @Test fun decstbmAndAltScreenIndexedReuseAndBoundsChecks() {
        val cols = 40
        val rowCount = 10
        val baseRows = sampleRows(cols, rowCount)
        val baseFrame = decodeTerminalFrame(
            encodeWireFrame(cols, baseRows, offset = -1, maxOffset = 0, generation = 1L)
        )

        // Alt-screen scroll region (rows 1..7 scroll up by 1, rows 0 and 8..9 stay fixed, displacement = 0).
        val nextRows = List(rowCount) { r ->
            when (r) {
                0, 8, 9 -> baseRows[r].copy(dirty = false)
                in 1..6 -> baseRows[r + 1].copy(dirty = false, reuseIndex = r + 1)
                else -> WireRow(
                    List(cols) { c -> Cell(if (c == 0) "S" else "", 0xffe0e0e0.toInt(), 0xff101214.toInt(), 0, 1) },
                    dirty = true,
                )
            }
        }
        val bytes = encodeWireFrame(
            columns = cols,
            rows = nextRows,
            offset = -1,
            maxOffset = 0,
            generation = 2L,
            displacement = 0,
            flags = 1,
        )
        val nextFrame = decodeTerminalFrame(bytes, previous = baseFrame)
        assertSame(baseFrame.rows[0], nextFrame.rows[0])
        for (r in 1..6) assertSame(baseFrame.rows[r + 1], nextFrame.rows[r])
        assertEquals("S", nextFrame.rows[7][0].text)
        assertSame(baseFrame.rows[8], nextFrame.rows[8])
        assertSame(baseFrame.rows[9], nextFrame.rows[9])

        // Bad conditions: out-of-bounds reuseIndex or displaced source row must throw loudly.
        val badIndexed = encodeWireFrame(
            columns = cols,
            rows = List(rowCount) { r ->
                if (r == 0) baseRows[0].copy(dirty = false, reuseIndex = rowCount) else baseRows[r].copy(dirty = false)
            },
            flags = 1,
        )
        assertThrows(IllegalStateException::class.java) { decodeTerminalFrame(badIndexed, previous = baseFrame) }

        val badDisplaced = encodeWireFrame(
            columns = cols,
            rows = List(rowCount) { r -> baseRows[r].copy(dirty = false) }, // last row r=9 + disp=1 == 10 OOB
            displacement = 1,
            flags = 1,
        )
        assertThrows(IllegalStateException::class.java) { decodeTerminalFrame(badDisplaced, previous = baseFrame) }

        val badNegativeDisplaced = encodeWireFrame(
            columns = cols,
            rows = List(rowCount) { r -> baseRows[r].copy(dirty = false) }, // first row r=0 + disp=-1 == -1 OOB
            displacement = -1,
            flags = 1,
        )
        assertThrows(IllegalStateException::class.java) { decodeTerminalFrame(badNegativeDisplaced, previous = baseFrame) }
    }

    @Test fun selectionLinkThemeResizeAndAltScreenChangesEmitZeroStaleRows() {
        val cols = 30
        val rowCount = 8
        val darkBg = 0xff101214.toInt()
        val lightBg = 0xfff9f5d7.toInt()
        val baseRows = sampleRows(cols, rowCount, bg = darkBg)
        val baseFrame = decodeTerminalFrame(encodeWireFrame(cols, baseRows, background = darkBg, offset = 20, maxOffset = 20))

        // 1. Link change on row 4 while scrolling +1: row 3 (was row 4) must re-encode with new link.
        val relinkedCells = baseRows[4].cells.toMutableList().apply {
            this[3] = this[3].copy(hyperlink = "https://changed.invalid/4")
        }
        val relinkedRows = List(rowCount) { r ->
            when (r) {
                3 -> WireRow(relinkedCells, dirty = true)
                rowCount - 1 -> WireRow(List(cols) { Cell("", 0xffe0e0e0.toInt(), darkBg, 0, 1) }, dirty = true)
                else -> baseRows[r + 1].copy(dirty = false)
            }
        }
        val relinkedFrame = decodeTerminalFrame(
            encodeWireFrame(cols, relinkedRows, background = darkBg, offset = 21, maxOffset = 21, displacement = 1, flags = 1),
            previous = baseFrame,
        )
        assertNotSame(baseFrame.rows[4], relinkedFrame.rows[3])
        assertEquals("https://changed.invalid/4", relinkedFrame.rows[3][3].hyperlink)
        // Unchanged link on row 0 (was row 0 in base -> scrolled off; wait check row 0 -> was row 1)
        assertSame(baseFrame.rows[1], relinkedFrame.rows[0])

        // 2. Selection highlight change: full frame (flags = 0) replaces highlighted rows with zero stale cells.
        val selectedRows = baseRows.mapIndexed { r, row ->
            if (r == 2) {
                val highlighted = row.cells.mapIndexed { c, cell ->
                    if (c in 0..4) cell.copy(foreground = 0xffffffff.toInt(), background = 0xff326559.toInt()) else cell
                }
                row.copy(cells = highlighted, dirty = true)
            } else {
                row.copy(dirty = true)
            }
        }
        val selectedFrame = decodeTerminalFrame(
            encodeWireFrame(
                cols, selectedRows, background = darkBg,
                selectionStart = 0 to 2, selectionEnd = 4 to 2, hasSelection = true, flags = 0,
            ),
            previous = baseFrame,
        )
        assertTrue(selectedFrame.hasSelection)
        assertEquals(0xff326559.toInt(), selectedFrame.rows[2][0].background)
        assertNotSame(baseFrame.rows[2], selectedFrame.rows[2])

        // 3. Theme toggle (dark -> light): full frame updates background & all rows.
        val lightRows = sampleRows(cols, rowCount, bg = lightBg)
        val lightFrame = decodeTerminalFrame(
            encodeWireFrame(cols, lightRows, background = lightBg, flags = 0),
            previous = baseFrame,
        )
        assertEquals(lightBg, lightFrame.background)
        assertEquals(lightBg, lightFrame.rows[0][0].background)

        // 4. Alt-screen switch (offset 20 -> -1): full frame invalidates previous scroll bounds.
        val altFrame = decodeTerminalFrame(
            encodeWireFrame(cols, baseRows, background = darkBg, offset = -1, maxOffset = 0, flags = 0),
            previous = baseFrame,
        )
        assertNull(altFrame.scrollBounds)

        // 5. Resize (30x8 -> 50x12): full frame succeeds cleanly even with previous frame passed.
        val resizedRows = sampleRows(50, 12, bg = darkBg)
        val resizedFrame = decodeTerminalFrame(
            encodeWireFrame(50, resizedRows, background = darkBg, flags = 0),
            previous = baseFrame,
        )
        assertEquals(12, resizedFrame.rows.size)
        assertEquals(50, resizedFrame.rows[0].size)
    }

    @Test fun streamingScroll200x60WireSavingsIdentityHitsAndAllDirtyBadCondition() {
        val cols = 200
        val rowCount = 60
        val baseRows = sampleRows(cols, rowCount)
        val fullBytes = encodeWireFrame(cols, baseRows, offset = 500, maxOffset = 500, generation = 1L)
        val baseFrame = decodeTerminalFrame(fullBytes)

        fun freshRow(seed: Int): WireRow = WireRow(
            List(cols) { c ->
                when {
                    c == 0 -> Cell(('A' + (seed % 26)).toString(), 0xffe0e0e0.toInt(), 0xff101214.toInt(), 0, 1)
                    c < cols / 2 -> Cell(('a' + ((seed + c) % 26)).toString(), 0xffe0e0e0.toInt(), 0xff101214.toInt(), 0, 1)
                    else -> Cell("", 0xffe0e0e0.toInt(), 0xff101214.toInt(), 0, 1)
                }
            },
            dirty = true,
        )

        // Full frame fallback (before): 0/60 pointer-identity hits.
        val fullDecoded = decodeTerminalFrame(fullBytes, baseFrame)
        assertEquals(0, fullDecoded.rows.indices.count { r -> fullDecoded.rows[r] === baseFrame.rows[r] })

        // Streaming scroll +1, +3, +5 lines (after): >10x wire reduction and exact pointer-identity hits.
        for (delta in listOf(1, 3, 5)) {
            val scrolledRows = List(rowCount) { r ->
                val src = r + delta
                if (src < rowCount) baseRows[src].copy(dirty = false) else freshRow(1000 + r)
            }
            val deltaBytes = encodeWireFrame(
                columns = cols,
                rows = scrolledRows,
                offset = 500 + delta,
                maxOffset = 500 + delta,
                generation = 1L + delta,
                displacement = delta,
                flags = 1,
            )
            val decoded = decodeTerminalFrame(deltaBytes, baseFrame)
            var identityHits = 0
            for (r in 0 until rowCount - delta) {
                if (decoded.rows[r] === baseFrame.rows[r + delta]) identityHits++
            }
            assertEquals(rowCount - delta, identityHits)
            assertTrue(
                "Scroll +$delta wire bytes (${deltaBytes.size}) should be >10x smaller than full (${fullBytes.size})",
                deltaBytes.size * 10 < fullBytes.size,
            )
        }

        // Bad condition: 100% of rows mutated on a delta frame (zero reusable rows, zero wire bloat).
        val allDirtyRows = List(rowCount) { r -> freshRow(2000 + r) }
        val allDirtyBytes = encodeWireFrame(
            columns = cols,
            rows = allDirtyRows,
            offset = 501,
            maxOffset = 501,
            generation = 99L,
            displacement = 1,
            flags = 1,
        )
        val allDirtyDecoded = decodeTerminalFrame(allDirtyBytes, baseFrame)
        val badHits = allDirtyDecoded.rows.indices.count { r ->
            val src = r + 1
            src < rowCount && allDirtyDecoded.rows[r] === baseFrame.rows[src]
        }
        assertEquals(0, badHits)
        assertTrue(allDirtyBytes.size <= fullBytes.size)
        assertEquals(rowCount, allDirtyDecoded.rows.size)
        assertEquals(cols, allDirtyDecoded.rows[0].size)
    }
}
