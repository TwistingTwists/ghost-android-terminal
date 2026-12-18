package dev.local.ghostterm.runtime

import android.util.Log
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.vt.VtBackend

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
    external fun pump(master: Int, wakeFd: Int, revealing: Boolean): Int
    external fun consume(handle: Long): Int
    external fun send(handle: Long, bytes: ByteArray)
    external fun key(handle: Long, key: Int, shift: Boolean, ctrl: Boolean, alt: Boolean)
    external fun resize(handle: Long, columns: Int, rows: Int, width: Int, height: Int)
    external fun selectCell(handle: Long, column: Int, row: Int, operation: Int): Boolean
    external fun selectRange(handle: Long, startColumn: Int, startRow: Int, endColumn: Int, endRow: Int): Boolean
    external fun selectionText(handle: Long): ByteArray?
    external fun scroll(handle: Long, lines: Int)
    external fun scrollInput(handle: Long, lines: Int, x: Float, y: Float): Boolean
    external fun tapInput(handle: Long, x: Float, y: Float, shift: Boolean, ctrl: Boolean, alt: Boolean): Boolean
    external fun frame(handle: Long): ByteArray?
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
    external fun history(handle: Long, before: Boolean): ByteArray
    external fun redraw(handle: Long)
    external fun feed(handle: Long, bytes: ByteArray)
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
    override fun selectRange(handle: Long, range: CellRange): Boolean =
        Native.selectRange(handle, range.start.first, range.start.second, range.end.first, range.end.second)
    override fun selectionText(handle: Long): String? = Native.selectionText(handle)?.decodeToString()
    override fun frame(handle: Long): Frame? = Native.frame(handle)?.let(::decodeTerminalFrame)
    override fun events(handle: Long): Int = Native.events(handle)
    override fun resync(handle: Long): Int = Native.resync(handle)
    override fun counters(handle: Long): LongArray = Native.counters(handle)
    override fun primary(handle: Long): Boolean = HistoryNative.primary(handle)
    override fun history(handle: Long, before: Boolean): List<String> =
        HistoryNative.history(handle, before).decodeToString().takeIf { it.isNotEmpty() }?.lines().orEmpty()
    override fun redraw(handle: Long) = HistoryNative.redraw(handle)
}
