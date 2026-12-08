package dev.local.ghostterm.runtime

internal object Native {
    init { System.loadLibrary("ghostterm") }

    external fun spawn(command: Array<String>, environment: Array<String>, columns: Int, rows: Int): IntArray
    external fun create(fd: Int, columns: Int, rows: Int): Long
    external fun destroy(handle: Long)
    external fun pump(handle: Long): Int
    external fun consume(handle: Long): Int
    external fun send(handle: Long, bytes: ByteArray)
    external fun key(handle: Long, key: Int, shift: Boolean, ctrl: Boolean, alt: Boolean)
    external fun bracketedPaste(handle: Long): Boolean
    external fun resize(handle: Long, columns: Int, rows: Int, width: Int, height: Int)
    external fun selectCell(handle: Long, column: Int, row: Int, operation: Int): Boolean
    external fun selectRange(handle: Long, startColumn: Int, startRow: Int, endColumn: Int, endRow: Int): Boolean
    external fun selectionText(handle: Long): ByteArray?
    external fun scroll(handle: Long, lines: Int)
    external fun scrollInput(handle: Long, lines: Int, x: Float, y: Float): Boolean
    external fun tapInput(handle: Long, x: Float, y: Float, shift: Boolean, ctrl: Boolean, alt: Boolean): Boolean
    external fun frame(handle: Long): ByteArray?
    external fun reap(fd: Int, pid: Int, stop: Boolean): Int

    private val usePhononDotprod by lazy {
        if (!supportsPhononDotprod()) false
        else try {
            System.loadLibrary("phonon25_dotprod")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    fun transcribePcm(modelDirectory: String, pcm: ShortArray, sampleRate: Int): ByteArray? =
        if (usePhononDotprod) transcribePcmDotprod(modelDirectory, pcm, sampleRate)
        else transcribePcmBaseline(modelDirectory, pcm, sampleRate)

    private external fun supportsPhononDotprod(): Boolean
    private external fun transcribePcmBaseline(modelDirectory: String, pcm: ShortArray, sampleRate: Int): ByteArray?
    private external fun transcribePcmDotprod(modelDirectory: String, pcm: ShortArray, sampleRate: Int): ByteArray?
}
