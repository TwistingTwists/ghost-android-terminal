package dev.local.ghostterm.link

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.Frame
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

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
        fun sample(selected: Int, direct: Int) = ByteBuffer.allocate(43)
            .put(selected.toByte()).putLong(80).putLong(4).putLong(10)
            .put(direct.toByte()).put(1).putLong(123).putLong(2).array()
        val relay = LinkMetrics().update(sample(2, 0))
        assertEquals("Relay", relay.route)
        assertEquals(0, relay.direct)
        assertEquals(123L, relay.packets)
        assertEquals(2L, relay.lost)
        val both = relay.update(sample(2, 1))
        assertEquals(1, both.direct)
        assertEquals(0, both.switches)
        assertEquals(1, both.update(sample(1, 1)).switches)
    }
}
