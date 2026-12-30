package dev.local.ghostterm.runtime

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.vt.LiveVt
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end JNI tests exercising bridge.cpp + frame_delta.h + libghostty-vt + decodeTerminalFrame
 * against a full-frame differential oracle.
 */
@RunWith(AndroidJUnit4::class)
class FrameDeltaNativeTest {
    private data class Step(val delta: Frame, val ref: Frame, val deltaBytes: Int, val refBytes: Int)

    private inner class DifferentialTerminal(cols: Int, rows: Int) : AutoCloseable {
        val deltaHandle: Long = Native.create(-1, cols, rows)
        val refHandle: Long = Native.create(-1, cols, rows)
        var lastDelta: Frame? = null
            private set

        fun feed(text: String) {
            val bytes = text.encodeToByteArray()
            HistoryNative.feed(deltaHandle, bytes)
            HistoryNative.feed(refHandle, bytes)
        }

        fun resize(cols: Int, rows: Int) {
            Native.resize(deltaHandle, cols, rows, 8, 16)
            Native.resize(refHandle, cols, rows, 8, 16)
        }

        fun selectCell(col: Int, row: Int, edit: SelectionEdit): Boolean {
            val a = Native.selectCell(deltaHandle, col, row, edit.ordinal)
            val b = Native.selectCell(refHandle, col, row, edit.ordinal)
            assertEquals("selectCell result diverged", b, a)
            return a
        }

        fun step(): Step {
            val dBytes = requireNotNull(Native.frameDelta(deltaHandle, lastDelta != null))
            val rBytes = requireNotNull(Native.frame(refHandle))
            val deltaFrame = decodeTerminalFrame(dBytes, lastDelta)
            val refFrame = decodeTerminalFrame(rBytes)
            assertFramesMatch(refFrame, deltaFrame)
            lastDelta = deltaFrame
            return Step(deltaFrame, refFrame, dBytes.size, rBytes.size)
        }

        override fun close() {
            Native.destroy(deltaHandle)
            Native.destroy(refHandle)
        }
    }

    private fun assertFramesMatch(expected: Frame, actual: Frame) {
        assertEquals("row count", expected.rows.size, actual.rows.size)
        for (r in expected.rows.indices) {
            assertEquals("row $r cells diverged", expected.rows[r], actual.rows[r])
        }
        assertEquals("background", expected.background, actual.background)
        assertEquals("cursor", expected.cursor, actual.cursor)
        assertEquals("cursorStyle", expected.cursorStyle, actual.cursorStyle)
        assertEquals("cursorBlinking", expected.cursorBlinking, actual.cursorBlinking)
        assertEquals("continuedRows", expected.continuedRows, actual.continuedRows)
        assertEquals("lastRowWraps", expected.lastRowWraps, actual.lastRowWraps)
        assertEquals("hasSelection", expected.hasSelection, actual.hasSelection)
        assertEquals("selectionStart", expected.selectionStart, actual.selectionStart)
        assertEquals("selectionEnd", expected.selectionEnd, actual.selectionEnd)
        assertEquals("selectionColumns", expected.selectionColumns, actual.selectionColumns)
        assertEquals("mouseTracking", expected.mouseTracking, actual.mouseTracking)
        assertEquals("hasScrollBounds", expected.scrollBounds != null, actual.scrollBounds != null)
        if (expected.scrollBounds != null && actual.scrollBounds != null) {
            assertEquals("offset", expected.scrollBounds?.offset, actual.scrollBounds?.offset)
            assertEquals("maxOffset", expected.scrollBounds?.maxOffset, actual.scrollBounds?.maxOffset)
        }
    }

    private fun styledLine(n: Int): String =
        "\u001b[3${1 + (n % 6)}mLINE-$n\u001b[0m 界🙂 e\u0301 " +
            "\u001b]8;;https://stream.invalid/$n\u0007url$n\u001b]8;;\u0007 " +
            "payload-${(n * 31) % 997}\r\n"

    @Test fun streamingScrollAndScrollbackPruningReuseRowsByIdentityAndMatchFullFrame() {
        val cols = 80
        val rows = 24
        DifferentialTerminal(cols, rows).use { term ->
            var seq = 1
            term.feed(buildString { repeat(rows + 5) { append(styledLine(seq++)) } })
            var prev = term.step().delta

            // Streaming scroll +1, +3, +5 lines in normal scrollback growth.
            // Because each line ends with \r\n, prev.rows[rows - 1] is the blank cursor line that
            // receives the first new line before scrolling, so rows 0 .. rows - delta - 2 shift unchanged.
            for (delta in listOf(1, 3, 5, 1)) {
                term.feed(buildString { repeat(delta) { append(styledLine(seq++)) } })
                val step = term.step()
                for (r in 0 until rows - delta - 1) {
                    assertSame(
                        "Scroll +$delta row $r must reuse prev.rows[${r + delta}] by identity",
                        prev.rows[r + delta],
                        step.delta.rows[r],
                    )
                }
                assertTrue(
                    "Scroll +$delta wire bytes (${step.deltaBytes}) should be much smaller than full (${step.refBytes})",
                    step.deltaBytes * (rows / (delta + 2)) < step.refBytes,
                )
                prev = step.delta
            }

            // Push short lines in bursts until Ghostty's scrollback cap triggers pruning (origin grows).
            val initialOrigin = requireNotNull(prev.scrollBounds).origin
            var sawPrune = false
            for (burst in 0 until 200) {
                term.feed(buildString { repeat(100) { append("${seq++}\r\n") } })
                prev = term.step().delta
                if (requireNotNull(prev.scrollBounds).origin > initialOrigin) {
                    sawPrune = true
                    break
                }
            }
            assertTrue("expected scrollback pruning to advance origin", sawPrune)
            val beforePruneBounds = requireNotNull(prev.scrollBounds)

            for (delta in listOf(1, 3)) {
                term.feed(buildString { repeat(delta) { append(styledLine(seq++)) } })
                val step = term.step()
                val afterBounds = requireNotNull(step.delta.scrollBounds)
                assertEquals(
                    "position must advance by exact scroll delta during pruning",
                    beforePruneBounds.position + (if (delta == 1) 1 else 4),
                    afterBounds.position,
                )
                for (r in 0 until rows - delta - 1) {
                    assertSame(
                        "Pruned scroll +$delta row $r must reuse prev.rows[${r + delta}] by identity",
                        prev.rows[r + delta],
                        step.delta.rows[r],
                    )
                }
                assertTrue(
                    "Pruned scroll +$delta wire bytes (${step.deltaBytes}) should be much smaller than full (${step.refBytes})",
                    step.deltaBytes * 4 < step.refBytes,
                )
                prev = step.delta
            }
        }
    }

    @Test fun midScrollEditAboveScrollRegionAndLinkChangeReencodeDirtyRowOnly() {
        val cols = 80
        val rows = 20
        DifferentialTerminal(cols, rows).use { term ->
            term.feed(buildString {
                for (i in 0 until rows + 4) {
                    append("ROW-$i ")
                    if (i == 9) append("\u001b]8;;https://old-link.invalid/target\u0007click\u001b]8;;\u0007")
                    append("\r\n")
                }
            })
            val prev = term.step().delta
            // Verify which viewport row currently holds the OSC 8 link.
            val linkRowBefore = prev.rows.indexOfFirst { row -> row.any { it.hyperlink == "https://old-link.invalid/target" } }
            assertTrue("expected link row >= 4, got $linkRowBefore", linkRowBefore in 4 until rows - 2)

            // In a single VT burst:
            // 1. Scroll up by 1 line at the bottom,
            // 2. Edit row 2 above the scroll bottom,
            // 3. Rewrite the scrolled link row (now at linkRowBefore - 1) with the SAME visible text
            //    but a DIFFERENT hyperlink URI.
            val targetLinkRowAfter = linkRowBefore - 1
            term.feed(buildString {
                append("\u001b[${rows};1H\r\nBOTTOM_SCROLLED_LINE")
                append("\u001b[3;1H\u001b[2KEDITED_MID_SCROLL_ROW_2")
                append("\u001b[${targetLinkRowAfter + 1};1H\u001b[2KROW-9 ")
                append("\u001b]8;;https://new-link.invalid/updated\u0007click\u001b]8;;\u0007")
            })
            val step = term.step()

            assertNotSame("edited row 2 must re-encode", prev.rows[3], step.delta.rows[2])
            assertTrue(step.delta.rows[2].joinToString("") { it.text }.startsWith("EDITED_MID_SCROLL_ROW_2"))
            assertNotSame("relinked row must re-encode", prev.rows[linkRowBefore], step.delta.rows[targetLinkRowAfter])
            assertTrue(step.delta.rows[targetLinkRowAfter].any { it.hyperlink == "https://new-link.invalid/updated" })
            assertFalse(step.delta.rows[targetLinkRowAfter].any { it.hyperlink == "https://old-link.invalid/target" })

            // Every other unchanged shifted row must still reuse prev.rows[r + 1] by pointer identity.
            for (r in 0 until rows - 2) {
                if (r == 2 || r == targetLinkRowAfter) continue
                assertSame(
                    "unchanged scrolled row $r must reuse prev.rows[${r + 1}]",
                    prev.rows[r + 1],
                    step.delta.rows[r],
                )
            }
        }
    }

    @Test fun pendingRowLinkRewindDoesNotPolluteDirtyRowLinksInSameFrame() {
        val cols = 60
        val rows = 10
        DifferentialTerminal(cols, rows).use { term ->
            term.feed(buildString {
                for (i in 0 until rows + 2) {
                    append("L$i ")
                    if (i == 4) append("\u001b]8;;https://kept.invalid/unchanged\u0007kept\u001b]8;;\u0007")
                    append("\r\n")
                }
            })
            val prev = term.step().delta
            val keptBefore = prev.rows.indexOfFirst { row -> row.any { it.hyperlink == "https://kept.invalid/unchanged" } }
            assertTrue("expected kept link row in viewport, got $keptBefore", keptBefore in 1 until rows - 1)

            // Scroll up by 1 line: kept link row moves to keptBefore - 1 (reuses prev row and rewinds
            // PendingRowLink!), while the newly entered bottom row carries a brand-new OSC 8 link.
            term.feed("\u001b[${rows};1H\r\nNEW \u001b]8;;https://fresh.invalid/bottom\u0007fresh\u001b]8;;\u0007")
            val step = term.step()

            assertSame(
                "unchanged link row must reuse prev row after rewinding pending links",
                prev.rows[keptBefore],
                step.delta.rows[keptBefore - 1],
            )
            assertTrue(step.delta.rows[keptBefore - 1].any { it.hyperlink == "https://kept.invalid/unchanged" })
            assertTrue(step.delta.rows[rows - 1].any { it.hyperlink == "https://fresh.invalid/bottom" })
            assertFalse(step.delta.rows[rows - 1].any { it.hyperlink == "https://kept.invalid/unchanged" })
        }
    }

    @Test fun decstbmScrollRegionAndAltScreenUseIndexedReuseAndMatchFullFrame() {
        val cols = 60
        val rows = 10
        DifferentialTerminal(cols, rows).use { term ->
            // Part A: DECSTBM scroll region rows 2..8 (1-based) -> 0-based rows 1..7, fixed header 0 & footers 8..9.
            term.feed(buildString {
                append("\u001b[2J\u001b[H")
                append("HEADER_FIXED_0")
                for (r in 1..7) append("\u001b[${r + 1};1HREGION_LINE_$r")
                append("\u001b[9;1HFOOTER_FIXED_8")
                append("\u001b[10;1HFOOTER_FIXED_9")
                append("\u001b[2;8r")
            })
            val prevPrimary = term.step().delta

            // Scroll inside DECSTBM region by 1 line (position unchanged -> displacement = 0, indexed reuse!).
            term.feed("\u001b[8;1H\r\nREGION_NEW_LINE")
            val stepPrimary = term.step()
            assertSame("header row 0 must reuse", prevPrimary.rows[0], stepPrimary.delta.rows[0])
            for (r in 1..6) {
                assertSame("DECSTBM row $r must reuse prev[${r + 1}]", prevPrimary.rows[r + 1], stepPrimary.delta.rows[r])
            }
            assertTrue(stepPrimary.delta.rows[7].joinToString("") { it.text }.startsWith("REGION_NEW_LINE"))
            assertSame("footer row 8 must reuse", prevPrimary.rows[8], stepPrimary.delta.rows[8])
            assertSame("footer row 9 must reuse", prevPrimary.rows[9], stepPrimary.delta.rows[9])

            // Part B: Switch to alt-screen (resetting full-screen scroll margins) and scroll inside alt-screen.
            term.feed("\u001b[r\u001b[?1049h\u001b[r\u001b[2J\u001b[H" + (0 until rows).joinToString("\r\n") { "ALT_ROW_$it" })
            val prevAlt = term.step().delta
            assertNull(prevAlt.scrollBounds)

            term.feed("\r\nALT_SCROLLED_IN")
            val stepAlt = term.step()
            assertNull(stepAlt.delta.scrollBounds)
            for (r in 0 until rows - 1) {
                assertSame("alt-screen row $r must reuse prev[${r + 1}]", prevAlt.rows[r + 1], stepAlt.delta.rows[r])
            }
            assertTrue(stepAlt.delta.rows[rows - 1].joinToString("") { it.text }.startsWith("ALT_SCROLLED_IN"))
        }
    }

    @Test fun selectionThemeToggleAltScreenSwitchAndResizeEmitZeroStaleRows() {
        val cols = 60
        val rows = 10
        try {
            DifferentialTerminal(cols, rows).use { term ->
                term.feed(buildString {
                    for (i in 0 until rows + 4) append("\u001b[32mITEM-$i\u001b[0m sample text $i\r\n")
                })
                term.step()

                // 1. Selection begin, extend, scroll while selected, clear.
                assertTrue(term.selectCell(2, 1, SelectionEdit.Begin))
                term.step()
                assertTrue(term.selectCell(10, 4, SelectionEdit.MoveEnd))
                term.step()
                term.feed("WHILE_SELECTED_1\r\n")
                term.step()
                assertTrue(term.selectCell(0, 0, SelectionEdit.Clear))
                term.step()

                // 2. Theme toggle dark -> light -> dark.
                ThemeNative.setLight(true)
                val lightStep = term.step()
                assertEquals(0xfff9f5d7.toInt(), lightStep.delta.background)
                term.feed("LIGHT_SCROLL\r\n")
                term.step()

                ThemeNative.setLight(false)
                val darkStep = term.step()
                assertNotEquals(0xfff9f5d7.toInt(), darkStep.delta.background)

                // 3. Alt-screen switch round-trip.
                term.feed("\u001b[?1049h\u001b[HALT_CONTENT\r\n")
                term.step()
                term.feed("\u001b[?1049l")
                term.step()

                // 4. Resize down and back up.
                term.resize(40, 12)
                val resized = term.step()
                assertEquals(12, resized.delta.rows.size)
                assertEquals(40, resized.delta.rows[0].size)
                term.resize(cols, rows)
                term.step()
            }
        } finally {
            ThemeNative.setLight(false)
        }
    }

    @Test fun previewHistoryPreservesLiveDeltaSyncAndNeverLeaksPreviewRows() {
        ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_WRITE_ONLY).use { fd ->
            LiveVt.open(fd.fd, Grid(80, 20), NativeVtBackend).use { vt ->
                vt.feed(buildString {
                    for (i in 1..60) append("HIST-$i ${"content-".repeat(4)}$i\r\n")
                }.encodeToByteArray())
                val live1 = requireNotNull(vt.frame())
                val bounds1 = requireNotNull(live1.scrollBounds)
                assertEquals(bounds1.maxOffset, bounds1.offset)

                // Non-committing preview scrolls back 3 lines, then restores the VT viewport.
                val preview = requireNotNull(vt.moveHistory(live1, -3, commit = false))
                assertNotEquals(live1.rows.first(), preview.rows.first())

                // Next live frame() must return live rows (not stale preview) and keep identity reuse.
                val live2 = requireNotNull(vt.frame())
                assertEquals(live1.rows, live2.rows)
                assertEquals(bounds1.offset, requireNotNull(live2.scrollBounds).offset)
                for (r in live1.rows.indices) {
                    assertSame("Row $r must reuse live1 after previewHistory", live1.rows[r], live2.rows[r])
                }

                // Preview again, then stream +1 live line: live delta sync must remain intact!
                assertNotNull(vt.moveHistory(live2, -3, commit = false))
                vt.feed("AFTER_PREVIEW_STREAM\r\n".encodeToByteArray())
                val live3 = requireNotNull(vt.frame())
                val bounds3 = requireNotNull(live3.scrollBounds)
                assertEquals(bounds3.maxOffset, bounds3.offset)
                assertTrue(live3.text().contains("AFTER_PREVIEW_STREAM"))
                for (r in 0 until live2.rows.size - 2) {
                    assertSame(
                        "Row $r must reuse live2.rows[${r + 1}] by identity after previewHistory + stream",
                        live2.rows[r + 1],
                        live3.rows[r],
                    )
                }
            }
        }
    }
}
