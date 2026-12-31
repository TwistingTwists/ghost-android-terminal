package dev.local.ghostterm.link

import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.link.transport.LinkRecorder

/**
 * Matches locally typed printable input against the terminal frame so only a real echoed
 * keystroke completes a recorder echo sample. Typed text lives here only in memory until its
 * echo appears or is cleared; it is never logged, persisted or sent to [LinkRecorder].
 */
internal class LinkEchoMatcher(
    private val recorder: () -> LinkRecorder?,
    private val clockNanos: () -> Long = System::nanoTime,
) {
    private class Group(
        val recorder: LinkRecorder,
        val row: Int,
        var column: Int,
        val startedAtNanos: Long,
    ) {
        val chars = ArrayDeque<Char>()
        val tickets = ArrayDeque<Long>()
    }

    private var group: Group? = null

    /** Records the trackable printable input bytes; [frame] is read only when starting a group. */
    fun input(frame: () -> Frame?, bytes: ByteArray) {
        val activeRecorder = recorder() ?: return
        val text = bytes.decodeToString().filter { it in ' '..'~' }
        if (text.isEmpty()) return
        val current = group ?: run {
            val (column, row) = frame()?.cursor ?: return
            Group(activeRecorder, row, column, clockNanos()).also { group = it }
        }
        for (character in text) {
            val ticket = activeRecorder.input() ?: break
            current.chars.addLast(character)
            current.tickets.addLast(ticket)
        }
        if (current.chars.isEmpty()) group = null
    }

    /** Completes echo samples for the leading characters now present at the input cursor. */
    fun observe(frame: () -> Frame?) {
        val current = group ?: return
        if (clockNanos() - current.startedAtNanos > ECHO_TIMEOUT_NANOS) {
            clear()
            return
        }
        val row = frame()?.rows?.getOrNull(current.row) ?: return
        while (current.chars.isNotEmpty()) {
            val cell = row.getOrNull(current.column) ?: break
            if (cell.text.ifEmpty { " " } != current.chars.first().toString()) break
            current.recorder.echo(current.tickets.removeFirst())
            current.chars.removeFirst()
            current.column++
        }
        if (current.chars.isEmpty()) group = null
    }

    /** Drops any pending input without recording samples (drop, close, retry, snapshot). */
    fun clear() {
        val current = group ?: return
        group = null
        while (current.tickets.isNotEmpty()) current.recorder.abandon(current.tickets.removeFirst())
        current.chars.clear()
    }
}

private const val ECHO_TIMEOUT_NANOS = 10_000_000_000L
