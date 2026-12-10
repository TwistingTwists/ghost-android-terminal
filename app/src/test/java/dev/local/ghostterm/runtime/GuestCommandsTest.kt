package dev.local.ghostterm.runtime

import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.GuestPorts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The commands a guest shell starts with. Both distros run the same bundled scripts, but each keeps
 * its own SSH port, so that number has to be in the command rather than in the script's default.
 */
class GuestCommandsTest {
    @Test
    fun setupAndServiceCommandsAreTheBundledScripts() {
        assertEquals(listOf("/bin/sh", "/usr/local/bin/ghost-guest-bootstrap"), GuestCommands.setup())
        assertEquals(listOf("/usr/local/bin/oxmgr", "--ghost-terminal-service"), GuestCommands.manageServices())
        assertEquals(listOf("/bin/sh", "-l"), GuestCommands.login())
    }

    @Test
    fun eachGuestStartsItsOwnSshListenerOnItsOwnPort() {
        val alpine = GuestCommands.ssh(Environment.Alpine)[2]
        val ubuntu = GuestCommands.ssh(Environment.Ubuntu)[2]

        assertTrue("Alpine keeps 2222: $alpine", alpine.endsWith("ghost-ssh --background --port 2222"))
        assertTrue("Ubuntu listens on 2223: $ubuntu", ubuntu.endsWith("ghost-ssh --background --port 2223"))
        assertEquals(2222, GuestPorts.ssh(Environment.Alpine))
        assertEquals(2223, GuestPorts.ssh(Environment.Ubuntu))
        assertEquals(4750, GuestPorts.services(Environment.Alpine))
        assertEquals(4751, GuestPorts.services(Environment.Ubuntu))
    }

    @Test
    fun theHelpLineCarriesThePhonesAddressWithoutChangingTheCommand() {
        val command = GuestCommands.ssh(Environment.Ubuntu, "192.0.2.10")

        assertEquals("/usr/bin/env", command.first())
        assertEquals("GHOST_SSH_DISPLAY_ADDRESS=192.0.2.10", command[1])
        assertEquals(GuestCommands.ssh(Environment.Ubuntu), command.drop(2))
    }
}
