package dev.local.ghostterm.core.input

import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.core.TerminalSession

/**
 * Only interactive input goes through this adapter. Rendering, resizing and the transport keep
 * running. Keep ordinary edits in arrival order, but never replay Enter into a later prompt.
 */
class OrderedTerminal(
    private val session: TerminalSession,
    private val paste: PasteController,
) : TerminalSession by session {
    override fun send(bytes: ByteArray) {
        if (!paste.pending()) return session.send(bytes)
        if (bytes.singleOrNull() == 3.toByte()) {
            paste.interrupt()
            return session.send(bytes)
        }
        if (bytes.any { it == 13.toByte() || it == 10.toByte() }) return paste.blockedEnter()
        val saved = bytes.copyOf()
        paste.defer(session.captureEdit { session.send(saved) })
    }

    override fun key(key: TerminalKey, modifiers: KeyModifiers) {
        if (!paste.pending()) return session.key(key, modifiers)
        if (key == TerminalKey.Enter) return paste.blockedEnter()
        paste.defer(session.captureEdit { session.key(key, modifiers) })
    }

    // Dictation needs a synchronous acknowledgement to retain the draft when insertion fails.
    override fun paste(text: String): Boolean = !paste.pending() && session.paste(text)

    override fun tap(x: Float, y: Float, modifiers: KeyModifiers): Boolean =
        !paste.pending() && session.tap(x, y, modifiers)
}
