package dev.local.ghostterm.core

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

    private class RecordingSession : TerminalSession {
        val text = mutableListOf<String>()
        val modifiers = mutableListOf<KeyModifiers>()
        override val frame = MutableStateFlow(Frame(emptyList(), 0, null))
        override val frames = 0L
        override fun send(bytes: ByteArray) { text += bytes.decodeToString() }
        override fun key(key: TerminalKey, modifiers: KeyModifiers) { this.modifiers += modifiers }
        override fun paste(text: String) = error("Unexpected paste")
        override fun resize(grid: Grid) = error("Unexpected resize")
        override fun selectCell(column: Int, row: Int, edit: SelectionEdit): Boolean = error("Unexpected selection")
        override fun selectRange(frame: Frame, range: CellRange): Boolean = error("Unexpected selection")
        override fun selectionText(): String? = error("Unexpected selection")
        override fun scroll(lines: Int) = error("Unexpected scroll")
        override fun scrollAt(lines: Int, x: Float, y: Float) = error("Unexpected scroll")
        override fun tap(x: Float, y: Float, modifiers: KeyModifiers): Boolean = error("Unexpected tap")
        override fun resync(): Resync = error("Unexpected resync")
    }
}
