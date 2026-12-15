package dev.local.ghostterm.runtime

internal object Native {
    init { System.loadLibrary("ghostterm") }

    external fun spawn(command: Array<String>, environment: Array<String>, columns: Int, rows: Int): IntArray
    external fun create(fd: Int, columns: Int, rows: Int): Long
    external fun destroy(handle: Long)

    /** Points the engine at the pty of a child just spawned on it: the session, not the pty, is
     * what lives. */
    external fun attach(handle: Long, fd: Int)
    external fun pump(handle: Long): Int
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

    private val usePhononDotprod by lazy {
        if (!supportsPhononDotprod()) false
        else try {
            System.loadLibrary("phonon25_dotprod")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    fun openPhonon(directory: String): Long =
        if (usePhononDotprod) openPhononDotprod(directory) else openPhononBaseline(directory)

    fun transcribePcm(engine: Long, pcm: ShortArray, sampleRate: Int, englishOnly: Boolean = true): ByteArray? =
        if (usePhononDotprod) transcribePcmDotprod(engine, pcm, sampleRate, englishOnly)
        else transcribePcmBaseline(engine, pcm, sampleRate, englishOnly)

    fun closePhonon(engine: Long) {
        if (usePhononDotprod) closePhononDotprod(engine) else closePhononBaseline(engine)
    }

    external fun supportsPhononDotprod(): Boolean
    private external fun openPhononBaseline(directory: String): Long
    private external fun openPhononDotprod(directory: String): Long
    private external fun transcribePcmBaseline(engine: Long, pcm: ShortArray, sampleRate: Int, englishOnly: Boolean): ByteArray?
    private external fun transcribePcmDotprod(engine: Long, pcm: ShortArray, sampleRate: Int, englishOnly: Boolean): ByteArray?
    private external fun closePhononBaseline(engine: Long)
    private external fun closePhononDotprod(engine: Long)
}

internal object HistoryNative {
    init { System.loadLibrary("ghostterm") }

    external fun primary(handle: Long): Boolean
    external fun history(handle: Long, before: Boolean): ByteArray
    external fun redraw(handle: Long)
    external fun feed(handle: Long, bytes: ByteArray)
}
