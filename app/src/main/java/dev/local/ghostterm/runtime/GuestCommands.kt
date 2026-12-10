package dev.local.ghostterm.runtime

import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.GuestPorts

/**
 * The command each guest mission runs. Both PRoot guests use the same bundled scripts, so the only
 * thing the environment decides is the SSH port; keeping that here means the commands can be
 * asserted in a unit test, which an Android `Context` would otherwise stop.
 */
internal object GuestCommands {
    fun login(): List<String> = listOf("/bin/sh", "-l")

    fun setup(): List<String> = listOf("/bin/sh", "/usr/local/bin/ghost-guest-bootstrap")

    fun manageServices(): List<String> = listOf("/usr/local/bin/oxmgr", "--ghost-terminal-service")

    /**
     * Enables the guest's background service, then runs the SSH listener as an Oxmgr app so it
     * survives the setup tab closing. [displayAddress] is only used in the printed help line.
     */
    fun ssh(environment: Environment, displayAddress: String? = null): List<String> {
        val command = listOf(
            "/bin/sh",
            "-c",
            "oxmgr enable && exec ghost-ssh --background --port ${GuestPorts.ssh(environment)}",
            "ghost-ssh",
        )
        return if (displayAddress == null) command
        else listOf("/usr/bin/env", "GHOST_SSH_DISPLAY_ADDRESS=$displayAddress") + command
    }
}
