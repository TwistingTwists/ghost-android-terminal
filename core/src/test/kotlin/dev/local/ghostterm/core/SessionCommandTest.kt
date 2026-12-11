package dev.local.ghostterm.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a session keeps to know how to run itself again: the argv, the environment it runs in, and
 * whether a child that leaves is a drop to recover from or the end of the session.
 */
class SessionCommandTest {
    @Test
    fun onlyACommandThatAsksToBeSupervisedComesBack() {
        // `exit` is a request, not a drop: a mission's child leaving ends its session, whatever
        // the mission was. A transport opts in with the mode on its own command.
        assertEquals(SessionMode.OneShot, SessionCommand(listOf("/bin/sh", "-l")).mode)
        assertEquals(
            SessionMode.Supervised,
            SessionCommand(listOf("nc", "10.0.2.2", "4757"), mode = SessionMode.Supervised).mode,
        )
    }

    @Test
    fun aCommandCarriesTheArgvAndTheEnvironmentItRunsIn() {
        val command = SessionCommand(
            argv = listOf("/bin/sh", "-l"),
            variables = mapOf("TERM" to "xterm-256color", "LANG" to "C.UTF-8"),
        )

        assertEquals(listOf("/bin/sh", "-l"), command.argv)
        assertEquals("xterm-256color", command.variables["TERM"])
        assertEquals(SessionMode.OneShot, command.mode)
        assertEquals(command, SessionCommand(listOf("/bin/sh", "-l"), command.variables))
    }

    @Test
    fun onlyACommandThatSaysSoReadsItsCleanExitAsTheFarEndEndingTheSession() {
        // A raw pipe cannot tell a closed session from a cut link, so its clean exit stays a drop
        // unless the command opts in the way a real transport does.
        assertFalse(SessionCommand(listOf("nc", "10.0.2.2", "4757"), mode = SessionMode.Supervised).reportsEndedSession)
        assertTrue(
            SessionCommand(listOf("ssh", "example"), mode = SessionMode.Supervised, reportsEndedSession = true)
                .reportsEndedSession,
        )
    }

    @Test
    fun aCommandWithNothingToRunIsRefused() {
        assertThrows(IllegalArgumentException::class.java) { SessionCommand(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { SessionCommand(listOf("")) }
        assertThrows(IllegalArgumentException::class.java) { SessionCommand(listOf("sh"), mapOf("TERM" to "a\u0000b")) }
        assertThrows(IllegalArgumentException::class.java) { SessionCommand(listOf("sh"), mapOf("A=B" to "x")) }
    }
}
