package dev.local.ghostterm.core

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A child leaving is not a session ending. A login shell keeps its session, its engine and its
 * last frame, and takes no input until a reconnect; only the user's own close tears it down.
 */
class SessionStoreTest {
    private class FakeShell : Shell {
        val sent = mutableListOf<String>()
        var closed = false
        private var exit: ((Int) -> Unit)? = null
        override val frame = MutableStateFlow(Frame(emptyList(), 0, null))
        override val frames = 0L
        var resynced = 0

        override fun start(onExit: (Int) -> Unit) {
            exit = onExit
        }

        fun exit(code: Int) = exit!!.invoke(code)

        override fun close() {
            closed = true
        }

        override fun send(bytes: ByteArray) {
            sent += bytes.decodeToString()
        }

        override fun key(key: TerminalKey, modifiers: KeyModifiers) {
            sent += key.name
        }

        override fun paste(text: String) {
            sent += text
        }

        override fun resize(grid: Grid) = error("Unexpected resize")
        override fun selectCell(column: Int, row: Int, edit: SelectionEdit) = error("Unexpected selection")
        override fun selectRange(frame: Frame, range: CellRange) = error("Unexpected selection")
        override fun selectionText(): String? = error("Unexpected selection")
        override fun scroll(lines: Int) = error("Unexpected scroll")
        override fun scrollAt(lines: Int, x: Float, y: Float) = error("Unexpected scroll")
        override fun tap(x: Float, y: Float, modifiers: KeyModifiers) = error("Unexpected tap")

        override fun resync() = Resync(ready = Readiness.Idle).also { resynced += 1 }
    }

    private class FakeShells : Shells {
        val opened = mutableListOf<FakeShell>()
        override fun open(environment: Environment, mission: Mission, grid: Grid): Shell =
            FakeShell().also { opened += it }
    }

    private val shells = FakeShells()
    private val store = SessionStore(shells)

    @Test
    fun aLoginShellSurvivesItsChildAsDisconnected() {
        val id = store.open(Environment.Alpine, Mission.LoginShell)
        val shell = shells.opened.single()

        shell.exit(255)

        val session = store.list.value.single()
        assertEquals(id, session.id)
        assertTrue(session.disconnected)
        assertFalse(session.connected)
        assertNull(session.exitCode)
        assertEquals(0, session.attempt)
        assertNull(session.lastError)
        assertFalse(shell.closed)
    }

    @Test
    fun inputTypedWhileDisconnectedNeverReachesTheShell() {
        val id = store.open(Environment.Alpine, Mission.LoginShell)
        val shell = shells.opened.single()
        val session = store.attach(id)

        session.send("uptime\r".toByteArray())
        shell.exit(255)
        session.send("rm -rf ~\r".toByteArray())
        session.key(TerminalKey.Enter)
        session.paste("y")

        assertEquals(listOf("uptime\r"), shell.sent)
    }

    @Test
    fun resyncReachesTheShellEvenWhileTheGateIsShut() {
        // A resync is not input: it is the boundary work for the screen, so a disconnected
        // session can still be resynced before whatever comes back parses into its parser.
        val id = store.open(Environment.Alpine, Mission.LoginShell)
        val shell = shells.opened.single()
        val session = store.attach(id)

        shell.exit(255)
        session.resync()

        assertEquals(1, shell.resynced)
    }

    @Test
    fun theOneShotMissionsEndRatherThanDisconnect() {
        // The mission shells print and exit by design, so their child leaving is the end of the
        // session and its exit code stays part of the record.
        store.open(Environment.Alpine, Mission.ServeSsh)

        shells.opened.single().exit(0)

        val session = store.list.value.single()
        assertEquals(0, session.exitCode)
        assertFalse(session.disconnected)
        assertFalse(session.connected)
    }

    @Test
    fun theUsersOwnCloseRemovesTheSessionAndClosesTheShell() {
        val id = store.open(Environment.Alpine, Mission.LoginShell)
        val shell = shells.opened.single()

        store.close(id)

        assertTrue(store.list.value.isEmpty())
        assertTrue(shell.closed)
        assertThrows(NoSuchElementException::class.java) { store.attach(id) }
    }

    @Test
    fun aClosedSessionTakesNoMoreInput() {
        val id = store.open(Environment.Alpine, Mission.LoginShell)
        val shell = shells.opened.single()
        val session = store.attach(id)

        store.close(id)
        session.send("late\r".toByteArray())

        assertTrue(shell.sent.isEmpty())
    }
}
