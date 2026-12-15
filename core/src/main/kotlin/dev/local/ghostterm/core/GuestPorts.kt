package dev.local.ghostterm.core

/**
 * The ports a guest listens on. They are part of the user-facing contract — the SSH command the app
 * prints, the docs and the Oxmgr service directories all read them from here — so each guest keeps
 * its own pair and neither can move without the other.
 */
object GuestPorts {
    /** The SSH listener each guest runs; Alpine keeps 2222, so an existing setup still connects. */
    fun ssh(environment: Environment): Int = when (environment) {
        Environment.Alpine -> 2222
        Environment.Ubuntu -> 2223
        Environment.Android -> throw IllegalArgumentException("${environment.label} has no SSH listener.")
    }

    /** The loopback port each guest's Oxmgr daemon serves its management API on. */
    fun services(environment: Environment): Int = when (environment) {
        Environment.Alpine -> 4750
        Environment.Ubuntu -> 4751
        Environment.Android -> throw IllegalArgumentException("${environment.label} has no Oxmgr daemon.")
    }

    /** App-private directory publishing the per-launch `ghost-rsh` socket name, bound into guests. */
    const val EXEC_DIR_NAME: String = "exec"
    const val EXEC_GUEST_DIR: String = "/run/ghost-terminal-exec"
}
