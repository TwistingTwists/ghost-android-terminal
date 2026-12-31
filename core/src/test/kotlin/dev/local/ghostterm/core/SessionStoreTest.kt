package dev.local.ghostterm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionStoreTest {
    @Test
    fun defaultNamesSkipRenamedSessionsAndReuseFreeNumbers() {
        val first = store.open(Environment.Alpine, Mission.LoginShell)
        val second = store.open(Environment.Alpine, Mission.LoginShell)
        store.rename(first, "Alpine 3")
        store.open(Environment.Alpine, Mission.LoginShell)
        store.open(Environment.Alpine, Mission.LoginShell)
        assertEquals(listOf("Alpine 3", "Alpine 2", "Alpine", "Alpine 4"), store.list.value.map { it.title })
        store.close(second)
        store.open(Environment.Alpine, Mission.LoginShell)
        assertEquals("Alpine 2", store.list.value.last().title)
    }

    @Test
    fun inFlightOpenReservesTheLastSlotAndFailureReturnsIt() {
        var beforeOpen: () -> Unit = {}
        val launcher = object : Shells by shells {
            override fun open(command: SessionCommand, grid: Grid): Shell {
                beforeOpen()
                return shells.open(command, grid)
            }
        }
        val registry = SessionStore(launcher, timers, CoroutineScope(Dispatchers.Unconfined))
        fun open() = registry.open(Environment.Alpine, Mission.LoginShell)
        repeat(23) { open() }
        beforeOpen = {
            beforeOpen = {}
            assertEquals(23, registry.list.value.size)
            assertThrows(IllegalStateException::class.java) { open() }
            throw java.io.IOException("launch failed")
        }
        assertThrows(java.io.IOException::class.java) { open() }
        registry.attach(open())
        assertEquals(24, registry.list.value.size)
        assertEquals(24, shells.opened.size)
    }

    private class FakeShell : Shell {
        val sent = mutableListOf<String>()
        var closed = false
        var restarts = 0
        private var exit: ((Int) -> Unit)? = null
        override val frame = MutableStateFlow(Frame(emptyList(), 0, null))
        override val frames = 0L
        var resynced = 0

        override fun start(onExit: (Int) -> Unit) {
            exit = onExit
        }

        /** When set, the child a restart spawns leaves at once with this status. */
        var failOnRestart: Int? = null

        override fun restart(onExit: (Int) -> Unit) {
            restarts++
            exit = onExit
            failOnRestart?.let(onExit)
        }

        fun exit(code: Int) = requireNotNull(exit).invoke(code)

        override fun close() {
            closed = true
        }

        override fun send(bytes: ByteArray) {
            sent += bytes.decodeToString()
        }

        override fun key(key: TerminalKey, modifiers: KeyModifiers) {
            sent += key.name
        }

        override fun paste(text: String): Boolean {
            sent += text
            return true
        }

        override fun resize(grid: Grid) = error("Unexpected resize")
        override val selection: SessionSelection get() = error("Unexpected selection")
        override fun scroll(lines: Int) = error("Unexpected scroll")
        override fun scrollAt(lines: Int, x: Float, y: Float) = error("Unexpected scroll")
        override fun tap(x: Float, y: Float, modifiers: KeyModifiers) = error("Unexpected tap")

        override fun hold() = Unit

        override fun resync() = Resync(ready = Readiness.Idle).also { resynced += 1 }
    }

    private class FakeTimers : Scheduler {
        private inner class Job(val action: () -> Unit) : Timer {
            var cancelled = false
            override fun cancel() {
                cancelled = true
            }
        }

        private val pending = mutableListOf<Job>()

        override fun after(delayMs: Long, action: () -> Unit): Timer = Job(action).also { pending += it }

        fun fire(): Boolean {
            while (true) {
                val job = pending.removeFirstOrNull() ?: return false
                if (job.cancelled) continue
                job.action()
                return true
            }
        }
    }

    private class FakeShells : Shells {
        val opened = mutableListOf<FakeShell>()
        val openedWith = mutableListOf<SessionCommand>()
        val commands = mutableListOf<SessionCommand>()

        override fun command(environment: Environment, mission: Mission): SessionCommand =
            SessionCommand(listOf("/bin/sh", "-l"), mapOf("TERM" to "xterm-256color")).also {
                commands += it
            }

        override fun open(command: SessionCommand, grid: Grid): Shell =
            FakeShell().also {
                opened += it
                openedWith += command
            }
    }

    private val shells = FakeShells()
    private val timers = FakeTimers()
    private val store = SessionStore(shells, timers, CoroutineScope(Dispatchers.Unconfined))

    /** A session whose child is a transport: a child that leaves is a drop to recover from. */
    private fun supervised(): SessionId = store.open(
        Environment.Alpine,
        Mission.LoginShell,
        command = SessionCommand(listOf("nc", "10.0.2.2", "4757"), mode = SessionMode.Supervised),
    )

    @Test
    fun aSessionKeepsTheCommandItWasOpenedWith() {
        val id = store.open(Environment.Alpine, Mission.LoginShell)

        val command = shells.commands.single()
        assertEquals(command, shells.openedWith.single())
        assertEquals(command, store.list.value.single().command)
        assertEquals(id, store.list.value.single().id)
    }

    @Test
    fun aSupervisedCommandComesBackWhenItsChildLeaves() {
        supervised()
        val shell = shells.opened.single()

        shell.exit(255)

        val down = store.list.value.single()
        assertTrue(down.disconnected)
        assertFalse(down.connected)
        assertNull(down.exitCode)
        assertEquals(0, down.attempt)
        assertEquals("exited (255)", down.lastError)

        timers.fire()

        val back = store.list.value.single()
        assertTrue(back.connected)
        assertEquals(0, back.attempt)
        assertNull(back.lastError)
        assertEquals(1, shell.restarts)
        assertFalse(shell.closed)
    }

    @Test
    fun theAttemptCounterClimbsThroughAnOutageAndResetsOnTheReconnect() {
        supervised()
        val shell = shells.opened.single()
        // Every try's child leaves at once, as a transport that cannot connect does.
        shell.failOnRestart = 255

        shell.exit(255)
        assertEquals(0, store.list.value.single().attempt)

        timers.fire()
        assertEquals(1, store.list.value.single().attempt)

        timers.fire()
        assertEquals(2, store.list.value.single().attempt)

        shell.failOnRestart = null
        timers.fire()

        val back = store.list.value.single()
        assertTrue(back.connected)
        assertEquals(0, back.attempt)
    }

    @Test
    fun aTransportThatReportsTheFarEndClosedEndsTheSession() {
        val id = store.open(
            Environment.Alpine,
            Mission.LoginShell,
            command = SessionCommand(
                listOf("ssh", "example"),
                mode = SessionMode.Supervised,
                reportsEndedSession = true,
            ),
        )
        val shell = shells.opened.single()

        shell.exit(0)

        assertTrue(store.list.value.isEmpty())
        assertTrue(shell.closed)
        assertThrows(NoSuchElementException::class.java) { store.attach(id) }
        assertFalse(timers.fire())
        assertEquals(0, shell.restarts)
    }

    @Test
    fun inputTypedWhileDisconnectedNeverReachesTheShell() {
        val id = supervised()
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
    fun pendingPasteCannotCrossARespawn() {
        val session = store.attach(supervised())
        val shell = shells.opened.single()
        val before = checkNotNull(session.capturePaste())
        val typing = session.captureEdit { session.send("after".toByteArray()) }
        shell.exit(255)
        assertTrue(session.capturePaste() == null)
        val disconnected = session.captureEdit { session.key(TerminalKey.Delete) }
        timers.fire()
        assertFalse(before.submit("old"))
        assertFalse(typing())
        assertFalse(disconnected())
        assertTrue(session.paste("new"))
        assertEquals(listOf("new"), shell.sent)
    }

    @Test
    fun aRespawnDoesNotReplayWhatWasTypedWhileItWasDown() {
        val id = supervised()
        val shell = shells.opened.single()
        val session = store.attach(id)
        shell.exit(255)

        session.send("rm -rf ~\r".toByteArray())
        timers.fire()
        session.send("uptime\r".toByteArray())

        assertEquals(listOf("uptime\r"), shell.sent)
    }

    @Test
    fun resyncReachesTheShellEvenWhileTheGateIsShut() {
        // A resync is not input: it is the boundary work for the screen, so a disconnected
        // session can still be resynced before whatever comes back parses into its parser.
        val id = supervised()
        val shell = shells.opened.single()
        val session = store.attach(id)

        shell.exit(255)
        session.resync()

        assertEquals(1, shell.resynced)
    }

    @Test
    fun finalExitsReleaseSlotsAndLeaveOtherShellsRunning() {
        val live = store.open(Environment.Alpine, Mission.LoginShell)
        repeat(30) { i ->
            val id = store.open(Environment.Alpine, Mission.LoginShell)
            val child = shells.opened.last()
            val attached = store.attach(id)
            child.exit(if (i % 2 == 0) 0 else 137)
            attached.send("late".toByteArray())
            assertTrue(child.sent.isEmpty())
            assertTrue(child.closed)
            assertThrows(NoSuchElementException::class.java) { store.attach(id) }
            assertEquals(live, store.list.value.single().id)
        }
        assertFalse(shells.opened.first().closed)
        assertFalse(timers.fire())
    }

    @Test
    fun onlyExplicitCloseDiscardsSavedHistoryAndLateExitsAreHarmless() {
        val discarded = mutableListOf<SessionId>()
        val sessions = SessionStore(shells, scope = CoroutineScope(Dispatchers.Unconfined)) { discarded.add(it) }
        val ended = sessions.open(Environment.Alpine, Mission.ServeSsh)
        shells.opened.first().exit(0)
        sessions.close(ended)
        val closed = sessions.open(Environment.Alpine, Mission.LoginShell)
        sessions.close(closed)
        shells.opened.last().exit(137)
        assertEquals(listOf(closed), discarded)
        assertTrue(sessions.list.value.isEmpty())
        assertTrue(shells.opened.all { it.closed })
    }

    @Test
    fun aSessionTheFarEndClosedTakesNoMoreInput() {
        val id = store.open(
            Environment.Alpine,
            Mission.LoginShell,
            command = SessionCommand(
                listOf("ssh", "example"),
                mode = SessionMode.Supervised,
                reportsEndedSession = true,
            ),
        )
        val shell = shells.opened.single()
        val session = store.attach(id)

        session.send("uptime\r".toByteArray())
        shell.exit(Supervisor.ENDED_STATUS)
        session.send("rm -rf ~\r".toByteArray())
        session.key(TerminalKey.Enter)
        session.paste("y")

        assertEquals(listOf("uptime\r"), shell.sent)
        assertTrue(store.list.value.isEmpty())
        assertFalse(timers.fire())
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
    fun closingASessionWhileItIsDownStartsNothingElse() {
        val id = supervised()
        val shell = shells.opened.single()
        shell.exit(255)

        store.close(id)
        shell.exit(255)

        assertFalse(timers.fire())
        assertEquals(0, shell.restarts)
        assertTrue(store.list.value.isEmpty())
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
