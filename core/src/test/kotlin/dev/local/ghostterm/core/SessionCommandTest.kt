package dev.local.ghostterm.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * What a session keeps to know how to run itself again: the argv, the environment it runs in, and
 * whether a child that leaves is a drop to recover from or the end of the session.
 */
class SessionCommandTest {
    @Test
    fun theLoginShellComesBackAndTheMissionsDoNot() {
        assertEquals(SessionMode.Supervised, Mission.LoginShell.mode)
        assertEquals(SessionMode.OneShot, Mission.ServeSsh.mode)
        assertEquals(SessionMode.OneShot, Mission.ManageServices.mode)
        assertEquals(SessionMode.OneShot, Mission.SetupTools.mode)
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
    fun aCommandWithNothingToRunIsRefused() {
        assertThrows(IllegalArgumentException::class.java) { SessionCommand(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { SessionCommand(listOf("")) }
        assertThrows(IllegalArgumentException::class.java) { SessionCommand(listOf("sh"), mapOf("TERM" to "a\u0000b")) }
        assertThrows(IllegalArgumentException::class.java) { SessionCommand(listOf("sh"), mapOf("A=B" to "x")) }
    }
}
