package dev.local.ghostterm.runtime

/**
 * The paste half of the pty bridge: whether the remote asked for bracketed paste, whether a text
 * can be sent as it is, and what bytes carrying it should look like.
 *
 * The declarations live here rather than in [Native] so paste owns its own symbol names:
 * `Java_dev_local_ghostterm_runtime_PasteNative_*`. Both bridges end up in the same
 * `libghostterm.so`, loaded once by the process, which is why each object loads it itself instead
 * of relying on the other having been touched first.
 *
 * The file sits in `paste/` for the same reason `runtime/dictation/` exists: the package stays
 * `dev.local.ghostterm.runtime`, so the symbol names and every import stay put, while `runtime/`
 * stays inside deslop's 15-entry wide-directory limit.
 */
internal object PasteNative {
    init { System.loadLibrary("ghostterm") }

    /** Whether the remote enabled mode 2004, so a paste has to be wrapped in its markers. */
    external fun bracketedPaste(handle: Long): Boolean

    /** Whether [bytes] can be pasted safely: no newline and no bracketed paste terminator in it. */
    external fun pasteSafe(bytes: ByteArray): Boolean

    /** Encodes a paste the way the terminal does: unsafe control bytes (NUL, ESC, DEL) become
     * spaces and, with [bracketed], the text is wrapped in mode 2004 markers. */
    external fun pasteEncode(bytes: ByteArray, bracketed: Boolean): ByteArray
}
