package dev.local.ghostterm.core

import kotlinx.coroutines.flow.StateFlow

enum class Environment(val label: String) { Android("Android"), Alpine("Alpine"), Ubuntu("Ubuntu LTS") }

@JvmInline
value class SessionId(val value: String)

data class Grid(val columns: Int, val rows: Int, val cellWidth: Int = 0, val cellHeight: Int = 0) {
    init {
        require(columns in 2..300 && rows in 2..150) { "Grid must be 2–300 columns by 2–150 rows." }
        require(cellWidth in 0..200 && cellHeight in 0..200) { "Invalid cell size." }
    }
}

data class Cell(
    val text: String, val foreground: Int, val background: Int, val style: Int, val columns: Int = 1,
    val hyperlink: String? = null,
)

data class CellRange(val start: Pair<Int, Int>, val end: Pair<Int, Int>)

enum class SelectionEdit { Begin, MoveStart, MoveEnd, Clear }

enum class CursorStyle { Bar, Block, Underline, Hollow }
data class Frame(
    val rows: List<List<Cell>>,
    val background: Int,
    val cursor: Pair<Int, Int>?,
    val cursorStyle: CursorStyle = CursorStyle.Bar,
    val cursorBlinking: Boolean = true,
    val selectionStart: Pair<Int, Int>? = null,
    val selectionEnd: Pair<Int, Int>? = null,
    val continuedRows: Set<Int> = emptySet(),
    val lastRowWraps: Boolean = false,
) {
    fun text(): String = rows.joinToString("\n") { row ->
        row.joinToString("") { if (it.columns == 0) "" else it.text.ifEmpty { " " } }.trimEnd()
    }.trimEnd()
}

/**
 * One session as the drawer and the control API see it.
 *
 * A session outlives the process behind it. While [disconnected] the child is gone but the engine
 * still holds the last frame, so the session stays open and takes no input: [attempt] counts the
 * reconnect tries and [lastError] says why the link went down, when that is known. A session whose
 * child left and will not be started again records its [exitCode] instead.
 *
 * [command] is what the session runs, kept so a respawn — or a restore after the app is gone — runs
 * the same thing without asking the mission again.
 */
data class SessionInfo(
    val id: SessionId, val environment: Environment, val title: String, val exitCode: Int? = null,
    val disconnected: Boolean = false, val attempt: Int = 0, val lastError: String? = null,
    val command: SessionCommand? = null,
) {
    /** True while there is a child to take input: neither ended nor disconnected. */
    val connected: Boolean get() = exitCode == null && !disconnected
}

enum class TerminalKey {
    Escape, Tab, Enter, Backspace, Up, Down, Left, Right, Home, End, PageUp, PageDown, Delete,
}

data class KeyModifiers(val shift: Boolean = false, val ctrl: Boolean = false, val alt: Boolean = false)

interface TerminalSession {
    val frame: StateFlow<Frame>
    fun send(bytes: ByteArray)
    fun key(key: TerminalKey, modifiers: KeyModifiers = KeyModifiers())
    fun paste(text: String)
    fun resize(grid: Grid)
    fun selectCell(column: Int, row: Int, edit: SelectionEdit): Boolean
    fun selectRange(frame: Frame, range: CellRange): Boolean
    fun selectionText(): String?
    fun scroll(lines: Int)
    fun scrollAt(lines: Int, x: Float, y: Float)
    fun tap(x: Float, y: Float, modifiers: KeyModifiers): Boolean
}

interface Sessions {
    val list: StateFlow<List<SessionInfo>>
    fun open(
        environment: Environment,
        mission: Mission = Mission.LoginShell,
        title: String? = null,
        grid: Grid = mission.grid,
    ): SessionId
    fun attach(id: SessionId): TerminalSession
    fun rename(id: SessionId, title: String)
    fun close(id: SessionId)
}
