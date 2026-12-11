package dev.local.ghostterm.core

sealed interface Mission {
    val grid: Grid

    data object LoginShell : Mission { override val grid = Grid(80, 24) }
    data object ServeSsh : Mission { override val grid = Grid(80, 24) }
    data object ManageServices : Mission { override val grid = Grid(120, 12) }
    data object SetupTools : Mission { override val grid = Grid(120, 24) }
}

/**
 * Whether a mission's session comes back when its child leaves.
 *
 * A login shell is the session the user keeps, so its child leaving is a drop to recover from. The
 * missions print their output and exit on purpose, so their exit is the end of the session.
 */
val Mission.mode: SessionMode
    get() = when (this) {
        Mission.LoginShell -> SessionMode.Supervised
        Mission.ServeSsh, Mission.ManageServices, Mission.SetupTools -> SessionMode.OneShot
    }

/**
 * The reconnect boundary as a supervisor needs it: get the parser out of whatever escape sequence
 * the cut left half-read, make the screen repaint, and wait until the repaint has landed.
 *
 * The pty implements it against the engine. The defaults are for a shell with no screen to resync:
 * it is ready as soon as it runs, so the overlay never waits on a signal that cannot come.
 */
interface Resync {
    fun resync()

    /** Suspends until the screen is ready to reveal, or [timeoutMs] passes. False means it is not. */
    suspend fun awaitReady(timeoutMs: Long): Boolean
}

interface Shell : TerminalSession, Resync {
    fun start(onExit: (Int) -> Unit)

    /**
     * Runs the session's command again on the engine the last child left, so the frame the user was
     * reading stays on screen until the new child paints over it. Throws when the child cannot be
     * started, which the caller reports as the session's last error.
     */
    fun restart(onExit: (Int) -> Unit)

    fun close()

    override fun resync() {}

    override suspend fun awaitReady(timeoutMs: Long): Boolean = true
}

interface Shells {
    /** The command a session on [environment] runs for [mission]: chosen once, then kept. */
    fun command(environment: Environment, mission: Mission): SessionCommand

    /** Spawns [command]'s child on a fresh engine sized to [grid]. */
    fun open(command: SessionCommand, grid: Grid): Shell

    /** One child and no supervisor: for the missions that print and exit. */
    fun open(environment: Environment, mission: Mission, grid: Grid = mission.grid): Shell =
        open(command(environment, mission), grid)
}
