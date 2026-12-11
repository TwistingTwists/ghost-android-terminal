package dev.local.ghostterm.core

sealed interface Mission {
    val grid: Grid

    data object LoginShell : Mission { override val grid = Grid(80, 24) }
    data object ServeSsh : Mission { override val grid = Grid(80, 24) }
    data object ManageServices : Mission { override val grid = Grid(120, 12) }
    data object SetupTools : Mission { override val grid = Grid(120, 24) }
}

/**
 * A shell is one session's pty: the frame, the input it accepts, and the boundary work a
 * reconnection needs. The pty implements [TerminalSession.resync] against the engine.
 */
interface Shell : TerminalSession {
    fun start(onExit: (Int) -> Unit)

    /**
     * Runs the session's command again on the engine the last child left, so the frame the user was
     * reading stays on screen until the new child paints over it.
     *
     * The parser cancel that has to precede the new child's first byte happens here, not in the
     * caller's [resync], so no byte of the reattached stream can be parsed against the sequence a
     * cut left half-read. Throws when the child cannot be started, which the caller reports as the
     * session's last error.
     */
    fun restart(onExit: (Int) -> Unit)

    /**
     * Freezes the frame until a [TerminalSession.resync] reveals a repainted one. Bytes that arrive
     * meanwhile are parsed and not drawn: a dropped transport's child writes its own failure into
     * the pty, and that text must not land on the screen the user is still reading.
     */
    fun hold()

    fun close()
}

interface Shells {
    /** The command a session on [environment] runs for [mission]: chosen once, then kept. */
    fun command(environment: Environment, mission: Mission): SessionCommand

    /** Spawns [command]'s child on a fresh engine sized to [grid]. */
    fun open(command: SessionCommand, grid: Grid): Shell

    /** The same, for a mission's command: no supervisor unless the command asks for one. */
    fun open(environment: Environment, mission: Mission, grid: Grid = mission.grid): Shell =
        open(command(environment, mission), grid)
}
