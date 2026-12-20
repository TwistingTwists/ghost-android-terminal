package dev.local.ghostterm.link

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.link.transport.LinkMetrics
import dev.local.ghostterm.link.transport.LinkProgress
import dev.local.ghostterm.link.transport.LinkRecorder
import dev.local.ghostterm.link.transport.SelectedPath
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class TravelTest {
    private fun frame(text: String) = Frame(listOf(
        text.padEnd(40).map { Cell(it.toString(), 0, 0, 0) }
    ), 0, text.length to 0)

    @Test fun previewIsOptionalAndOnlyPaintsUntilTheHostCatchesUp() {
        val preview = TypingPreview()
        val prompt = frame("$ ")
        val first = frame("$ e")
        preview.input(prompt, "e".toByteArray())
        preview.reconcile(first)
        preview.input(first, "c".toByteArray())
        assertNull(preview.observePaint().value)
        preview.toggle()
        preview.input(prompt, "e".toByteArray())
        assertNull(preview.observePaint().value)
        preview.reconcile(first)
        preview.input(first, "c".toByteArray())
        val projected = requireNotNull(preview.observePaint().value)
        assertEquals("$ e", projected.base.text())
        assertEquals("$ ec", projected.display.text())
        preview.reconcile(frame("$ ec"))
        assertNull(preview.observePaint().value)
        preview.input(frame("$ ec"), "h".toByteArray())
        preview.reconcile(frame("Password: "))
        preview.input(frame("Password: "), "x".toByteArray())
        assertNull(preview.observePaint().value)
    }

    @Test fun noPredictionWithoutEchoOrAcrossControlInput() {
        val preview = TypingPreview()
        preview.toggle()
        for (ch in "secret") preview.input(frame("# "), byteArrayOf(ch.code.toByte()))
        assertNull(preview.observePaint().value)
        preview.input(frame("# "), "\r".toByteArray())
        preview.reconcile(frame("# secret"))
        assertNull(preview.observePaint().value)
    }

    @Test fun insertingADraftCannotIncludeEnterOrEscape() {
        assertTrue(validDraft("git log --oneline"))
        for (s in listOf("", "a\r", "a\nb", "\u001bc", "\u0085", "x\u2028y", "a".repeat(4097))) {
            assertFalse(validDraft(s))
        }
    }

    @Test fun trackSelectedRouteIndependentlyOfAvailablePaths() {
        val progress = LinkProgress(null)
        fun sample(selected: Int, direct: Int): LinkMetrics {
            val frame = ByteBuffer.allocate(43)
                .put(selected.toByte()).putLong(80).putLong(4).putLong(10)
                .put(direct.toByte()).put(1).putLong(123).putLong(2).array()
            progress.sample(13, frame)
            return progress.observeMetrics().value
        }
        val relay = sample(2, 0)
        assertEquals(SelectedPath.Relay, relay.route)
        assertEquals(0, relay.direct)
        assertEquals(123L, relay.packets)
        assertEquals(2L, relay.lost)
        val both = sample(2, 1)
        assertEquals(1, both.direct)
        assertEquals(0, both.switches)
        val direct = sample(1, 1)
        assertEquals(1, direct.switches)
        val privatePath = sample(3, 1)
        assertEquals("Direct · private IP", privatePath.route.label)
        assertEquals(80L, privatePath.ms)
        assertEquals(2, privatePath.switches)
        val recorder = LinkRecorder { 0L }
        recorder.start()
        recorder.path(privatePath)
        assertTrue(recorder.report().contains("DirectPrivate rtt=80ms"))
        val unknown = sample(99, 1)
        assertNull(unknown.ms)
        assertEquals(SelectedPath.Unknown, unknown.route)
        assertEquals(2, unknown.switches)
    }
}
