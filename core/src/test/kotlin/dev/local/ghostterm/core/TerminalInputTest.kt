package dev.local.ghostterm.core

import dev.local.ghostterm.core.input.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalInputTest {
    @Test
    fun stickyCtrlEncodesOneLetterAndPreservesOtherInput() {
        val session = RecordingSession()
        val input = TerminalInput(session)

        input.toggleCtrl()
        input.type("c")
        input.type("c")
        input.toggleCtrl()
        input.type("Z")
        input.toggleCtrl()
        input.type("paste")
        input.type("x")

        assertEquals(listOf("\u0003", "c", "\u001a", "paste", "x"), session.text)
    }

    @Test
    fun aLiteralSendIgnoresALatchedCtrlAndConsumesIt() {
        val session = RecordingSession()
        val input = TerminalInput(session)

        input.toggleCtrl()
        input.sendLiteral("clear\n")
        input.type("c")

        assertEquals(listOf("clear\n", "c"), session.text)
    }

    @Test
    fun stickyCtrlAppliesToOneSpecialKeyAlongsidePhysicalModifiers() {
        val session = RecordingSession()
        val input = TerminalInput(session)

        input.toggleCtrl()
        input.key(TerminalKey.Left, KeyModifiers(shift = true))
        input.key(TerminalKey.Right)
        input.key(TerminalKey.Tab, KeyModifiers(ctrl = true))

        assertEquals(
            listOf(KeyModifiers(shift = true, ctrl = true), KeyModifiers(), KeyModifiers(ctrl = true)),
            session.modifiers,
        )
    }

    @Test
    fun onlyDeliveredInputMovesTheViewport() = runBlocking {
        val session = RecordingSession()
        val upload = CompletableDeferred<ImagePath>()
        val store = ImageStore { _, _ -> upload.await() }
        PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            session.gate.capturePaste(PasteTarget { true })
        }.use { queue ->
            var writes = 0
            val ordered = OrderedTerminal(session, queue) { writes++ }
            val input = TerminalInput(ordered)
            input.type("a")
            input.key(TerminalKey.Enter)
            ordered.paste("dictation")
            assertEquals(3, writes)

            queue.paste { PasteContent.Image { ImageSource({ OpenImage(byteArrayOf(1).inputStream(), "png") }) } }
            input.key(TerminalKey.Enter)
            input.type("deferred")
            ordered.paste("busy")
            assertEquals(3, writes)
            session.gate.close()
            input.type("offline")
            session.gate.reopen()
            upload.complete(ImagePath("/tmp/image.png"))
            while (queue.pending()) kotlinx.coroutines.yield()
            assertEquals(3, writes)
            assertEquals(listOf("a"), session.text)
            input.type("new")
            assertEquals(4, writes)
        }
    }

    private class RecordingSession : TerminalSession {
        val gate = InputGate()
        override fun captureEdit(write: () -> Unit) = gate.captureEdit(write)
        val text = mutableListOf<String>()
        val modifiers = mutableListOf<KeyModifiers>()
        override val frame = MutableStateFlow(Frame(emptyList(), 0, null))
        override val frames = 0L
        override fun send(bytes: ByteArray) { text += bytes.decodeToString() }
        override fun key(key: TerminalKey, modifiers: KeyModifiers) { this.modifiers += modifiers }
        override fun paste(text: String) = gate.isOpen
        override fun resize(grid: Grid) = error("Unexpected resize")
        override val selection: SessionSelection get() = error("Unexpected selection")
        override fun scroll(lines: Int) = error("Unexpected scroll")
        override fun scrollAt(lines: Int, x: Float, y: Float) = error("Unexpected scroll")
        override fun tap(x: Float, y: Float, modifiers: KeyModifiers): Boolean = error("Unexpected tap")
        override fun resync(): Resync = error("Unexpected resync")
    }
}
