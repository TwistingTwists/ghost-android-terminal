package dev.local.ghostterm.core

/**
 * How a session's child is meant to live.
 *
 * A mission's child runs once: it prints and exits on purpose, and `exit` in a login shell is the
 * user asking for the session to end. Both are [OneShot] — the session keeps its last frame and
 * records the exit code; nothing is started again.
 *
 * [Supervised] is for a child that is a *transport*: a connection going away is a drop to recover
 * from, not a request, so the session holds its frame, shuts its gate and runs the command again.
 * It is chosen by the command, never by the mission that opened the session.
 */
enum class SessionMode {
    /** Print, do the job, exit: the session ends with the child. */
    OneShot,

    /** Runs until the user closes the session: a child that leaves is started again. */
    Supervised,
}

/**
 * The command one session owns: what to run, in what environment, and whether it comes back.
 *
 * It is chosen once, when the session opens, and kept from then on. The pty's first child and every
 * respawn after it run this one value, so a session that is restored knows what to run without the
 * mission that opened it.
 *
 * [reportsEndedSession] is the one thing a supervised command can add: whether its own exit status
 * says the far end closed the session, rather than that the link failed. A transport can say it —
 * ssh leaves with the remote program's status when the session ends and 255 when the connection
 * breaks, so status 0 is the host confirming the session is over. A raw pipe cannot: `nc` leaves
 * with status 0 for a cut link just as readily as for a closed session (measured on emulator-5556,
 * 2026-12-12), so the default keeps every exit of such a command a drop to recover from.
 */
data class SessionCommand(
    val argv: List<String>,
    val variables: Map<String, String> = emptyMap(),
    val mode: SessionMode = SessionMode.OneShot,
    val reportsEndedSession: Boolean = false,
) {
    init {
        require(argv.isNotEmpty() && argv.none { it.isEmpty() }) { "A session command needs a program to run." }
        require(variables.keys.all { it.isNotEmpty() && '=' !in it }) {
            "Variable names cannot be empty or contain '='."
        }
        require(variables.values.none { '\u0000' in it }) { "A variable value cannot hold a NUL." }
    }
}
