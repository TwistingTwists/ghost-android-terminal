package dev.local.ghostterm.core

sealed interface Mission {
    val grid: Grid

    data object LoginShell : Mission { override val grid = Grid(80, 24) }
    data object ServeSsh : Mission { override val grid = Grid(80, 24) }
    data object ManageServices : Mission { override val grid = Grid(120, 12) }
    data object SetupTools : Mission { override val grid = Grid(120, 24) }
}

interface Shell : TerminalSession {
    fun start(onExit: (Int) -> Unit)
    fun close()
}

interface Shells {
    fun open(environment: Environment, mission: Mission, grid: Grid = mission.grid): Shell
}
