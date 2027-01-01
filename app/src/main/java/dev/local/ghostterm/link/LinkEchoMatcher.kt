package dev.local.ghostterm.link

import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.link.transport.LinkRecorder

/**
 * Heuristically matches locally typed printable input against the terminal frame so only output
 * that changed the expected cells to the typed characters completes a recorder echo sample.
 *
 * The match is heuristic: it compares only the pre-input cell contents with the post-output cell
 * contents, so background output that writes the same character into an unchanged blank cell at
 * the exact expected position is indistinguishable from a real echo. Typed text and expected
 * cells live here only in memory; they are never logged, persisted or sent to [LinkRecorder].
 */
internal class LinkEchoMatcher(
    private val recorder: () -> LinkRecorder?,
    private val clockNanos: () -> Long = System::nanoTime,
) {
    private class Pending(
        val ticket: Long,
        val row: Int,
        val column: Int,
        val expected: Char,
        val before: String,
    )

    private val pending = ArrayDeque<Pending>()
    private var owner: LinkRecorder? = null
    private var ownerEpoch = 0L
    private var row = 0
    private var nextColumn = 0
    private var startedAtNanos = 0L

    /**
     * Records the trackable printable input bytes with their expected cells and the cell
     * contents before the input. Non-printable or control bytes (Enter, Backspace, Tab, escape
     * sequences, ctrl combinations) abandon any pending group instead of leaving stale cells.
     */
    fun input(frame: () -> Frame?, bytes: ByteArray) {
        val activeRecorder = recorder()
        if (activeRecorder == null || !activeRecorder.recording) {
            clear()
            return
        }
        if (bytes.isEmpty()) return
        if (bytes.any { it < PRINTABLE_FIRST || it > PRINTABLE_LAST }) {
            clear()
            return
        }
        expireIfStale()
        if (pending.isNotEmpty() && !ownedBy(activeRecorder)) clear()
        val currentFrame = frame()
        if (currentFrame == null) {
            clear()
            return
        }
        if (pending.isEmpty()) {
            val cursor = currentFrame.cursor ?: return
            row = cursor.second
            nextColumn = cursor.first
            startedAtNanos = clockNanos()
            owner = activeRecorder
            ownerEpoch = activeRecorder.epoch
        }
        val cells = currentFrame.rows.getOrNull(row)
        if (cells == null) {
            clear()
            return
        }
        for (byte in bytes) {
            val cell = cells.getOrNull(nextColumn) ?: break
            val ticket = activeRecorder.input() ?: break
            pending.addLast(
                Pending(
                    ticket = ticket,
                    row = row,
                    column = nextColumn,
                    expected = byte.toInt().toChar(),
                    before = cell.text.ifEmpty { " " },
                ),
            )
            nextColumn++
        }
        if (pending.isEmpty()) owner = null
    }

    /** Completes echo samples for queued characters whose target cells changed to them in order. */
    fun observe(frame: () -> Frame?) {
        if (pending.isEmpty()) return
        val activeRecorder = recorder()
        if (activeRecorder == null || !activeRecorder.recording || !ownedBy(activeRecorder)) {
            clear()
            return
        }
        if (expireIfStale()) return
        val currentFrame = frame() ?: return
        while (pending.isNotEmpty()) {
            val head = pending.first()
            val cell = currentFrame.rows.getOrNull(head.row)?.getOrNull(head.column)
            val text = cell?.text?.ifEmpty { " " }
            val expected = head.expected.toString()
            // A blank cell renders as a space, so typing a space into one can only be verified
            // by the expected cell still showing a space; non-space characters require a change.
            val verified = text == expected && (head.expected == ' ' || text != head.before)
            if (verified) {
                activeRecorder.echo(head.ticket)
                pending.removeFirst()
                continue
            }
            // A cell that still shows the character it already had before input cannot verify
            // an echo; abandon so a later unrelated change cannot complete a stale ticket.
            if (text == expected) clear()
            break
        }
        if (pending.isEmpty()) owner = null
    }

    /** Drops any pending input without recording samples (drop, close, retry, snapshot, key). */
    fun clear() {
        val activeRecorder = owner
        while (pending.isNotEmpty()) {
            val entry = pending.removeFirst()
            activeRecorder?.abandon(entry.ticket)
        }
        owner = null
        ownerEpoch = 0L
    }

    private fun ownedBy(activeRecorder: LinkRecorder): Boolean =
        owner === activeRecorder && ownerEpoch == activeRecorder.epoch

    private fun expireIfStale(): Boolean {
        if (pending.isEmpty()) return false
        if (clockNanos() - startedAtNanos <= ECHO_TIMEOUT_NANOS) return false
        clear()
        return true
    }
}

private const val PRINTABLE_FIRST = ' '.code.toByte()
private const val PRINTABLE_LAST = '~'.code.toByte()
private const val ECHO_TIMEOUT_NANOS = 10_000_000_000L
