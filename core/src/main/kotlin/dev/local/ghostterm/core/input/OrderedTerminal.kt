package dev.local.ghostterm.core.input

import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.core.TerminalSession

/**
 * Only interactive input goes through this adapter. Rendering, resizing and the transport keep
 * running. Keep ordinary edits in arrival order, but never replay Enter into a later prompt.
 * Notify the viewport only after the attachment accepts a write and releases its lock.
 */
class OrderedTerminal(
    private val session: TerminalSession,
    private val paste: PasteController,
    private val onWritten: () -> Unit = {},
) : TerminalSession by session {
    override fun send(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        if (paste.pending()) {
            if (bytes.singleOrNull() == 3.toByte()) paste.interrupt()
            else if (bytes.any { it == 13.toByte() || it == 10.toByte() }) return paste.blockedEnter()
            else {
                val saved = bytes.copyOf()
                return paste.defer(edit { session.send(saved) })
            }
        }
        edit { session.send(bytes) }()
    }

    override fun key(key: TerminalKey, modifiers: KeyModifiers) {
        if (paste.pending() && key == TerminalKey.Enter) return paste.blockedEnter()
        val write = edit { session.key(key, modifiers) }
        if (paste.pending()) paste.defer(write) else write()
    }

    private fun edit(write: () -> Unit): () -> Boolean {
        val deliver = session.captureEdit(write)
        return { deliver().also { if (it) onWritten() } }
    }

    // Dictation needs a synchronous acknowledgement to retain the draft when insertion fails.
    override fun paste(text: String): Boolean =
        !paste.pending() && session.paste(text).also { if (it) onWritten() }

    override fun tap(x: Float, y: Float, modifiers: KeyModifiers): Boolean =
        !paste.pending() && session.tap(x, y, modifiers)
}
