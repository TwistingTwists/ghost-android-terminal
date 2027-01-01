package dev.local.ghostterm.link

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.link.transport.LinkRecorder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkEchoMatcherTest {
    private var now = 0L
    private val recorder = LinkRecorder { now }
    private val matcher = LinkEchoMatcher({ recorder }, { now })

    private fun frame(text: String, cursorColumn: Int, cursorRow: Int = 0): Frame {
        val rows = List(3) { row ->
            val line = if (row == cursorRow) text else ""
            List(20) { column -> Cell(line.getOrNull(column)?.toString() ?: " ", 0, 0, 0) }
        }
        return Frame(rows = rows, background = 0, cursor = cursorColumn to cursorRow)
    }

    private fun start() {
        recorder.start()
        now = 0L
    }

    private fun type(shown: Frame, bytes: ByteArray) = matcher.input({ shown }, bytes)

    @Test fun trueEchoOfBlankCellCompletesSample() {
        start()
        type(frame("$ ", 2), "a".encodeToByteArray())
        assertFalse(recorder.report().contains("Input to echo"))
        matcher.observe { frame("$ a", 3) }
        assertTrue(recorder.report().contains("Input to echo (n=1) p50=0ms p95=0ms max=0ms"))
    }

    @Test fun backgroundOutputOfSameCharacterIntoUnchangedCellDoesNotCompleteEcho() {
        start()
        // The expected cell already held 'a' before the keystroke, so writing 'a' there is not
        // a verified change and must not count as echo.
        type(frame("$ a", 2), "a".encodeToByteArray())
        matcher.observe { frame("$ a", 2) }
        matcher.observe { frame("$ a", 2) }
        assertFalse(recorder.report().contains("Input to echo"))

        // A later unrelated change never revives the abandoned ticket.
        matcher.observe { frame("$ x", 2) }
        matcher.observe { frame("$ a", 2) }
        assertFalse(recorder.report().contains("Input to echo"))
    }

    @Test fun backgroundOutputAtDifferentCellDoesNotCompleteEcho() {
        start()
        type(frame("$ ", 2), "a".encodeToByteArray())
        matcher.observe { frame("$  a", 4) }
        assertFalse(recorder.report().contains("Input to echo"))
        // The real echo still completes when the expected cell changes.
        matcher.observe { frame("$ a", 3) }
        assertTrue(recorder.report().contains("Input to echo (n=1)"))
    }

    @Test fun nonPrintableInputAbandonsPendingGroup() {
        val inputs = listOf(
            byteArrayOf(0x0d),
            byteArrayOf(0x7f),
            byteArrayOf(0x09),
            byteArrayOf(0x1b, 0x5b, 0x41),
            byteArrayOf(0x03),
            "é".encodeToByteArray(),
        )
        for (bytes in inputs) {
            val freshNow = 0L
            val freshRecorder = LinkRecorder { freshNow }
            val freshMatcher = LinkEchoMatcher({ freshRecorder }, { freshNow })
            freshRecorder.start()
            freshMatcher.input({ frame("$ ", 2) }, "a".encodeToByteArray())
            freshMatcher.input({ frame("$ ", 2) }, bytes)
            freshMatcher.observe { frame("$ a", 3) }
            assertFalse(
                "Non-printable input must abandon pending echo",
                freshRecorder.report().contains("Input to echo"),
            )
        }
    }

    @Test fun multiKeyGroupCompletesInOrderAsCellsChange() {
        start()
        type(frame("$ ", 2), "ab".encodeToByteArray())
        matcher.observe { frame("$ a", 3) }
        assertTrue(recorder.report().contains("Input to echo (n=1)"))
        matcher.observe { frame("$ ab", 4) }
        assertTrue(recorder.report().contains("Input to echo (n=2)"))
    }

    @Test fun detachedOrClearedGroupAbandonsTickets() {
        start()
        type(frame("$ ", 2), "ab".encodeToByteArray())
        matcher.clear()
        matcher.observe { frame("$ ab", 4) }
        assertFalse(recorder.report().contains("Input to echo"))
    }

    @Test fun staleInputTimesOutWithoutMatchingLateOutput() {
        start()
        type(frame("$ ", 2), "a".encodeToByteArray())
        now = 10_000_000_001L
        matcher.observe { frame("$ a", 3) }
        assertFalse(recorder.report().contains("Input to echo"))
    }

    @Test fun spaceOnBlankCellCompletesBothTickets() {
        start()
        // '$ ' leaves column 2 blank, so 'a' must change it while the space lands on blank column 3.
        type(frame("$ ", 2), "a ".encodeToByteArray())
        matcher.observe { frame("$ a", 3) }
        assertTrue(recorder.report().contains("Input to echo (n=2)"))
    }

    @Test fun spaceDoesNotResurrectClearedOrTimedOutGroup() {
        start()
        type(frame("$ ", 2), " ".encodeToByteArray())
        matcher.clear()
        matcher.observe { frame("$ ", 2) }
        assertFalse(recorder.report().contains("Input to echo"))

        var freshNow = 0L
        val freshRecorder = LinkRecorder { freshNow }
        val freshMatcher = LinkEchoMatcher({ freshRecorder }, { freshNow })
        freshRecorder.start()
        freshMatcher.input({ frame("$ ", 2) }, " ".encodeToByteArray())
        freshNow = 10_000_000_001L
        freshMatcher.observe { frame("$ ", 2) }
        assertFalse(freshRecorder.report().contains("Input to echo"))
    }

    @Test fun stopThenRestartDropsPendingEchoBeforeNewInput() {
        start()
        type(frame("$ ", 2), "a".encodeToByteArray())
        recorder.stop()
        recorder.start()

        // Cursor moved to column 5; stale column 2/3 expectations must not swallow the new key.
        now = 5L
        type(frame("$    ", 5), "b".encodeToByteArray())
        now = 25L
        matcher.observe { frame("$    b", 6) }
        val report = recorder.report()
        assertTrue("Restarted recording should measure new echo: $report", report.contains("Input to echo (n=1) p50=20ms"))
        assertFalse("Stale ticket must not record: $report", report.contains("n=2)"))
    }

    @Test fun clearThenRestartDropsPendingEchoBeforeNewInput() {
        start()
        type(frame("$ ", 2), "a".encodeToByteArray())
        recorder.clear()
        recorder.start()

        now = 5L
        type(frame("$    ", 5), "b".encodeToByteArray())
        now = 25L
        matcher.observe { frame("$    b", 6) }
        val report = recorder.report()
        assertTrue("Restarted recording should measure new echo: $report", report.contains("Input to echo (n=1) p50=20ms"))
        assertFalse("Stale ticket must not record: $report", report.contains("n=2)"))
    }

    @Test fun inputWhileStoppedClearsPendingAndNeverMatchesLaterOutput() {
        start()
        type(frame("$ ", 2), "a".encodeToByteArray())
        recorder.stop()
        matcher.input({ frame("$ ", 2) }, "b".encodeToByteArray())
        matcher.observe { frame("$ b", 3) }
        assertFalse(recorder.report().contains("Input to echo"))

        recorder.start()
        now = 5L
        type(frame("$ ", 2), "c".encodeToByteArray())
        now = 9L
        matcher.observe { frame("$ c", 3) }
        assertTrue(recorder.report().contains("Input to echo (n=1) p50=4ms"))
    }

    @Test fun replacedRecorderDropsPendingEchoBeforeNewOutput() {
        var current = recorder
        val replaced = LinkEchoMatcher({ current }, { now })
        start()
        replaced.input({ frame("$ ", 2) }, "a".encodeToByteArray())
        current = LinkRecorder { now }.also { it.start() }
        replaced.observe { frame("$ a", 3) }
        assertFalse(recorder.report().contains("Input to echo"))
        assertFalse(current.report().contains("Input to echo"))
    }

    @Test fun typedCharacterIntoDifferentPreExistingCellCountsAsChange() {
        start()
        type(frame("$ x", 2), "a".encodeToByteArray())
        matcher.observe { frame("$ a", 3) }
        assertTrue(recorder.report().contains("Input to echo (n=1)"))
    }
}
