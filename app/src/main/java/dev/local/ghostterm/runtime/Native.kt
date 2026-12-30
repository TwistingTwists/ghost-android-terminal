package dev.local.ghostterm.runtime

import android.os.Trace
import android.util.Log
import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.CursorStyle
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.ScrollBounds
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.vt.VtBackend
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object Native {
    init { System.loadLibrary("ghostterm") }

    external fun spawn(command: Array<String>, environment: Array<String>, columns: Int, rows: Int): IntArray
    external fun create(fd: Int, columns: Int, rows: Int): Long
    external fun destroy(handle: Long)

    /** Points the engine at the pty of a child just spawned on it: the session, not the pty, is
     * what lives. */
    external fun attach(handle: Long, fd: Int)
    external fun openWakeFd(): Int
    external fun wakePump(wakeFd: Int)
    external fun closeWakeFd(wakeFd: Int)
    external fun pump(master: Int, wakeFd: Int, timeoutMs: Int): Int
    external fun consume(handle: Long): Int
    external fun send(handle: Long, bytes: ByteArray)
    external fun key(handle: Long, key: Int, shift: Boolean, ctrl: Boolean, alt: Boolean)
    external fun resize(handle: Long, columns: Int, rows: Int, width: Int, height: Int)
    external fun selectCell(handle: Long, column: Int, row: Int, operation: Int): Boolean
    external fun adjustBounds(handle: Long, left: Int, right: Int): Boolean
    external fun selectRange(handle: Long, startColumn: Int, startRow: Int, endColumn: Int, endRow: Int): Boolean
    external fun selectionText(handle: Long): ByteArray?
    external fun scroll(handle: Long, lines: Int)
    external fun scrollInput(handle: Long, lines: Int, x: Float, y: Float): Boolean
    external fun tapInput(handle: Long, x: Float, y: Float, shift: Boolean, ctrl: Boolean, alt: Boolean): Boolean
    external fun frame(handle: Long): ByteArray?
    external fun frameDelta(handle: Long, allowDelta: Boolean): ByteArray?
    external fun reap(fd: Int, pid: Int, stop: Boolean): Int

    /** The milestones the scanner in consume() saw since the last call, one bit each. */
    external fun events(handle: Long): Int

    /** Cancel, soft reset, repaint: the reconnect boundary. Returns what it did and found. */
    external fun resync(handle: Long): Int

    /** Bytes the scanner saw and bytes the terminal got, in that order. */
    external fun counters(handle: Long): LongArray

    /** What `events` reports: a screen about to be painted from scratch, a hard reset, the modes
     * back to their defaults, and a shell prompt mark (OSC 133). */
    const val Clear = 1
    const val Reset = 2
    const val SoftReset = 4
    const val Prompt = 8

    /** What `resync` reports: which actions it took, and the parser state before the cancel. */
    const val Cancelled = 1
    const val ResetModes = 2
    const val Repainted = 4
    const val StateShift = 8

    // JNI looks up the exact names exported by phonon_android.cpp. Kotlin appends a module
    // suffix to internal members, so keep visibility on the enclosing object only.
    external fun supportsPhononDotprod(): Boolean
    external fun openPhononBaseline(directory: String): Long
    external fun openPhononDotprod(directory: String): Long
    external fun transcribePcmBaseline(engine: Long, pcm: ShortArray, sampleRate: Int, englishOnly: Boolean): ByteArray?
    external fun transcribePcmDotprod(engine: Long, pcm: ShortArray, sampleRate: Int, englishOnly: Boolean): ByteArray?
    external fun closePhononBaseline(engine: Long)
    external fun closePhononDotprod(engine: Long)
}

internal object PhononNative {
    private val usePhononDotprod by lazy {
        if (!Native.supportsPhononDotprod()) false
        else try {
            System.loadLibrary("phonon25_dotprod")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    // Preload and close run outside the controller's coroutine. Keep linkage failures
    // inside the adapter and return the same failure values as the native engine.
    private inline fun <T> linked(fallback: T, call: () -> T): T = try {
        call()
    } catch (failure: UnsatisfiedLinkError) {
        Log.e("GhostDictation", "Could not link Phonon", failure)
        fallback
    }

    fun openPhonon(directory: String): Long = linked(0L) {
        if (usePhononDotprod) Native.openPhononDotprod(directory) else Native.openPhononBaseline(directory)
    }

    fun transcribePcm(engine: Long, pcm: ShortArray, sampleRate: Int, englishOnly: Boolean = true): ByteArray? = linked(null) {
        if (usePhononDotprod) Native.transcribePcmDotprod(engine, pcm, sampleRate, englishOnly)
        else Native.transcribePcmBaseline(engine, pcm, sampleRate, englishOnly)
    }

    fun closePhonon(engine: Long) = linked(Unit) {
        if (usePhononDotprod) Native.closePhononDotprod(engine) else Native.closePhononBaseline(engine)
    }
}

internal object HistoryNative {
    init { System.loadLibrary("ghostterm") }

    external fun primary(handle: Long): Boolean
    external fun move(handle: Long, generation: Long, offset: Int, lines: Int, commit: Boolean = true): ByteArray?
    external fun history(handle: Long, before: Boolean): ByteArray
    external fun redraw(handle: Long)
    external fun feed(handle: Long, bytes: ByteArray)
}

internal object ThemeNative {
    init { System.loadLibrary("ghostterm") }

    /** Light or dark terminal colours for every engine, present and future. */
    external fun setLight(light: Boolean)
}

internal object PtyNative {
    init { System.loadLibrary("ghostterm") }

    external fun writeFd(fd: Int, bytes: ByteArray)
    external fun stopProcess(pid: Int)
}

internal object NativeVtBackend : VtBackend {
    override fun create(fd: Int, columns: Int, rows: Int): Long = Native.create(fd, columns, rows)
    override fun destroy(handle: Long) = Native.destroy(handle)
    override fun attach(handle: Long, fd: Int) = Native.attach(handle, fd)
    override fun consume(handle: Long): Int = Native.consume(handle)
    override fun feed(handle: Long, bytes: ByteArray) = HistoryNative.feed(handle, bytes)
    override fun send(handle: Long, bytes: ByteArray) = Native.send(handle, bytes)
    override fun key(handle: Long, key: TerminalKey, modifiers: KeyModifiers) =
        Native.key(handle, key.ordinal, modifiers.shift, modifiers.ctrl, modifiers.alt)
    override fun bracketedPaste(handle: Long): Boolean = PasteNative.bracketedPaste(handle)
    override fun resize(handle: Long, grid: Grid) =
        Native.resize(handle, grid.columns, grid.rows, grid.cellWidth, grid.cellHeight)
    override fun scroll(handle: Long, lines: Int) = Native.scroll(handle, lines)
    override fun scrollInput(handle: Long, lines: Int, x: Float, y: Float): Boolean =
        Native.scrollInput(handle, lines, x, y)
    override fun tapInput(handle: Long, x: Float, y: Float, modifiers: KeyModifiers): Boolean =
        Native.tapInput(handle, x, y, modifiers.shift, modifiers.ctrl, modifiers.alt)
    override fun selectCell(handle: Long, column: Int, row: Int, edit: SelectionEdit): Boolean =
        Native.selectCell(handle, column, row, edit.ordinal)
    override fun adjustBounds(handle: Long, left: Int, right: Int) = Native.adjustBounds(handle, left, right)
    override fun selectRange(handle: Long, range: CellRange): Boolean =
        Native.selectRange(handle, range.start.first, range.start.second, range.end.first, range.end.second)
    override fun selectionText(handle: Long): String? = Native.selectionText(handle)?.decodeToString()
    override fun frame(handle: Long): Frame? = Native.frame(handle)?.let { decodeTerminalFrame(it) }
    override fun frame(handle: Long, previous: Frame?): Frame? =
        Native.frameDelta(handle, previous != null)?.let { decodeTerminalFrame(it, previous) }

    override fun moveHistory(handle: Long, expected: Frame, lines: Int, commit: Boolean): Frame? {
        val bounds = expected.scrollBounds ?: return null
        Trace.beginSection(if (commit) "Ghost.history.extract" else "Ghost.history.preview")
        val data = try {
            HistoryNative.move(handle, bounds.generation, bounds.offset, lines, commit) ?: return null
        } finally {
            Trace.endSection()
        }
        Trace.beginSection("Ghost.history.decode")
        return try {
            decodeTerminalFrame(data, expected)
        } finally {
            Trace.endSection()
        }
    }
    override fun events(handle: Long): Int = Native.events(handle)
    override fun resync(handle: Long): Int = Native.resync(handle)
    override fun counters(handle: Long): LongArray = Native.counters(handle)
    override fun primary(handle: Long): Boolean = HistoryNative.primary(handle)
    override fun history(handle: Long, before: Boolean): List<String> =
        HistoryNative.history(handle, before).decodeToString().takeIf { it.isNotEmpty() }?.lines().orEmpty()
    override fun redraw(handle: Long) = HistoryNative.redraw(handle)
}

private val ascii = Array(128) { it.toChar().toString() }

private const val FRAME_FLAG_DIRTY_DELTA = 1
private const val FRAME_FLAG_CLEAN = 2
private const val ROW_FLAG_DIRTY = 4
private const val ROW_FLAG_REUSE_INDEX = 8

/** Mirrors encode_frame. Full, displaced, dirty-delta, or clean frames reuse unchanged row lists by identity. */
internal fun decodeTerminalFrame(data: ByteArray, previous: Frame? = null): Frame {
    val chars = ByteBuffer.wrap(data).order(ByteOrder.nativeOrder()).asCharBuffer()
    fun number() = chars.get().code
    fun number32() = (number() shl 16) or number()
    fun color(): Int = 0xff000000.toInt() or (number() shl 8) or number()
    val columns = number()
    val rows = number()
    val x = number()
    val y = number()
    val cursorStyle = CursorStyle.entries.getOrElse(number()) { CursorStyle.Bar }
    val cursorBlinking = number() != 0
    val background = color()
    fun endpoint(): Pair<Int, Int>? {
        val column = number()
        val row = number()
        return if (column < columns && row < rows) column to row else null
    }
    val selectionStart = endpoint()
    val selectionEnd = endpoint()
    val hasSelection = number() != 0
    val left = number()
    val right = number()
    val selectionColumns = if (hasSelection && left <= right && right < columns) left..right else null
    val offset = number32() // -2 for mouse reporting, -1 for other application screens.
    val maxOffset = number32()
    fun number64() = (number32().toLong() shl 32) or (number32().toLong() and 0xffffffffL)
    val generation = number64()
    val origin = number64()
    val bounds = if (offset >= 0) ScrollBounds(offset, maxOffset, generation, origin) else null
    val displacement = number().toShort().toInt()
    val flags = number()
    val linkTableOffset = number32()
    val cursor = if (x < columns && y < rows) x to y else null

    if (flags and FRAME_FLAG_CLEAN != 0) {
        val prev = requireNotNull(previous) { "Clean frame requires a previous frame." }
        check(prev.rows.size == rows && (rows == 0 || prev.rows[0].size == columns)) {
            "Clean frame dimensions (${columns}x$rows) do not match previous (${prev.rows.firstOrNull()?.size ?: 0}x${prev.rows.size})."
        }
        return Frame(prev.rows, background, cursor, cursorStyle, cursorBlinking,
            selectionStart, selectionEnd, prev.continuedRows, prev.lastRowWraps, bounds,
            hasSelection = hasSelection, selectionColumns = selectionColumns, mouseTracking = offset == -2)
    }

    val links = if (linkTableOffset == 0) emptyList() else {
        val rowsStart = chars.position()
        chars.position(linkTableOffset)
        val count = number()
        val table = List(count) {
            val length = number()
            ByteArray(length) { number().toByte() }.decodeToString()
        }
        chars.position(rowsStart)
        table
    }

    val dirtyDelta = flags and FRAME_FLAG_DIRTY_DELTA != 0
    val source = when {
        dirtyDelta -> requireNotNull(previous) { "Dirty-delta frame requires a previous frame." }.rows.also {
            check(it.size == rows && (rows == 0 || it[0].size == columns)) {
                "Dirty-delta frame dimensions (${columns}x$rows) do not match previous (${it.firstOrNull()?.size ?: 0}x${it.size})."
            }
        }
        displacement != 0 -> requireNotNull(previous) { "Displaced frame requires a previous frame." }.rows
        else -> null
    }

    val continuedRows = mutableSetOf<Int>()
    var lastRowWraps = false
    var blank: Cell? = null
    val cells = ArrayList<List<Cell>>(rows)
    for (row in 0 until rows) {
        val wrap = chars.get().code
        if (wrap and 2 != 0) continuedRows.add(row)
        if (row == rows - 1) lastRowWraps = wrap and 1 != 0
        val reused = when {
            dirtyDelta && source != null -> when {
                wrap and ROW_FLAG_DIRTY != 0 -> null
                wrap and ROW_FLAG_REUSE_INDEX != 0 -> {
                    val src = chars.get().code
                    check(src in source.indices) {
                        "Indexed delta row source $src out of bounds for ${source.size} rows."
                    }
                    source[src]
                }
                else -> {
                    val src = row + displacement
                    check(src in source.indices) {
                        "Displaced delta row source $src out of bounds for ${source.size} rows."
                    }
                    source[src]
                }
            }
            displacement != 0 -> source?.getOrNull(row + displacement)
            else -> null
        }
        if (reused != null) {
            cells.add(reused)
            continue
        }
        val rowCells = ArrayList<Cell>(columns)
        for (column in 0 until columns) {
            val fg = 0xff000000.toInt() or (chars.get().code shl 8) or chars.get().code
            val bg = 0xff000000.toInt() or (chars.get().code shl 8) or chars.get().code
            val style = chars.get().code
            val span = chars.get().code
            val linkIndex = chars.get().code
            val link = if (linkIndex == 0) null else links.getOrNull(linkIndex - 1)
            val length = chars.get().code
            val text = when (length) {
                0 -> ""
                1 -> chars.get().let { ascii.getOrNull(it.code) ?: it.toString() }
                else -> CharArray(length).also { chars.get(it) }.concatToString()
            }
            val empty = blank
            if (text.isEmpty() && link == null && span == 1 && style == 0 && bg == background) {
                rowCells.add(
                    if (empty != null && empty.foreground == fg) empty
                    else Cell("", fg, bg, 0, 1).also { blank = it }
                )
            } else {
                rowCells.add(Cell(text, fg, bg, style, span, link))
            }
        }
        cells.add(rowCells)
    }
    return Frame(cells, background, cursor, cursorStyle, cursorBlinking,
        selectionStart, selectionEnd, continuedRows, lastRowWraps, bounds,
        hasSelection = hasSelection, selectionColumns = selectionColumns, mouseTracking = offset == -2)
}
