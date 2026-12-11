package dev.local.ghostterm.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The gate in front of a pty: while a session has no child there is nothing to type at, so input
 * is dropped. Nothing is queued, so nothing can arrive at the wrong shell later.
 */
class InputGateTest {
    @Test
    fun inputReachesThePtyWhileTheGateIsOpen() {
        val gate = InputGate()
        val pty = mutableListOf<String>()

        gate.write { pty += "uptime\r" }

        assertTrue(gate.isOpen)
        assertEquals(listOf("uptime\r"), pty)
    }

    @Test
    fun inputTypedWhileShutNeverReachesThePty() {
        val gate = InputGate()
        val pty = mutableListOf<String>()

        gate.close()
        gate.write { pty += "rm -rf ~\r" }
        gate.write { pty += "\u0003" }

        assertFalse(gate.isOpen)
        assertTrue(pty.isEmpty())
    }

    @Test
    fun reopeningTheGateDoesNotReplayWhatWasTypedWhileShut() {
        // A keystroke held for the shell that has gone would answer a question the user never saw.
        val gate = InputGate()
        val pty = mutableListOf<String>()

        gate.close()
        gate.write { pty += "y\r" }
        gate.reopen()
        gate.write { pty += "next\r" }

        assertEquals(listOf("next\r"), pty)
    }
}
