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

data class SessionInfo(
    val id: SessionId, val environment: Environment, val title: String, val exitCode: Int? = null,
)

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
    fun open(environment: Environment, title: String? = null, grid: Grid = Grid(80, 24)): SessionId
    fun attach(id: SessionId): TerminalSession
    fun rename(id: SessionId, title: String)
    fun close(id: SessionId)
}

sealed interface Installation {
    data object Absent : Installation
    data class Installing(val stage: String, val bytes: Long = 0, val total: Long? = null) : Installation
    data object Installed : Installation
    data class Failed(val message: String) : Installation
}

interface Distros {
    val installations: StateFlow<Map<Environment, Installation>>
    fun install(environment: Environment)
    fun cancel(environment: Environment)
}
