package dev.local.ghostterm.link

import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.lightBackground
import kotlinx.coroutines.flow.MutableStateFlow

private sealed interface TrackState {
    data object Idle : TrackState
    data class Tracking(
        val start: Int,
        val row: Int,
        val prefix: String,
        val typed: String,
        val confirmed: Int = 0,
    ) : TrackState {
        init {
            require(typed.isNotEmpty())
        }
    }
}

/** A tentative line is paint only. The parser, clipboard and history always
 * use the real frame. Require a prompt AND a confirmed echo before painting. */
internal class TypingPreview {
    data class Paint(val base: Frame, val display: Frame)
    private val paint = MutableStateFlow<Paint?>(null)
    private val enabled = MutableStateFlow(false)
    fun observePaint(): kotlinx.coroutines.flow.StateFlow<Paint?> = paint
    fun observeEnabled(): kotlinx.coroutines.flow.StateFlow<Boolean> = enabled
    private var track: TrackState = TrackState.Idle

    @Synchronized fun hasPending(): Boolean = track is TrackState.Tracking

    @Synchronized fun clear() {
        track = TrackState.Idle
        paint.value = null
    }

    @Synchronized fun toggle() {
        clear()
        enabled.value = !enabled.value
    }

    @Synchronized fun input(frame: Frame, bytes: ByteArray) {
        if (!enabled.value) return
        val (x, y) = frame.cursor ?: return clear()
        val cells = frame.rows.getOrNull(y) ?: return clear()
        val byte = bytes.singleOrNull()?.toInt() ?: return clear()
        if (byte !in 32..126 || frame.selectionStart != null) return clear()
        val next = when (val current = track) {
            TrackState.Idle -> {
                val text = cells.take(x).joinToString("") { it.text.ifEmpty { " " } }
                if (!text.endsWith(' ') || text.trimEnd().lastOrNull() !in listOf('$', '#', '%', '❯', '➜')) return
                if (x + 1 >= cells.size) return clear()
                TrackState.Tracking(start = x, row = y, prefix = text, typed = byte.toChar().toString())
            }
            is TrackState.Tracking -> {
                // Do not accumulate unacknowledged input at a silent prompt.
                if (current.confirmed == 0) return clear()
                if (current.start + current.typed.length + 1 >= cells.size || current.typed.length >= 128) return clear()
                current.copy(typed = current.typed + byte.toChar())
            }
        }
        track = next
        reconcile(frame)
    }

    @Synchronized fun reconcile(frame: Frame) {
        val current = track as? TrackState.Tracking ?: return
        val (x, y) = frame.cursor ?: return clear()
        val cells = frame.rows.getOrNull(y) ?: return clear()
        val count = x - current.start
        if (y != current.row || count !in current.confirmed..current.typed.length || frame.selectionStart != null ||
            current.start + current.typed.length >= cells.size ||
            cells.drop(x).any { it.columns != 1 || it.text.isNotBlank() }
        ) return clear()
        val actual = cells.take(x).joinToString("") { it.text.ifEmpty { " " } }
        if (actual != current.prefix + current.typed.take(count)) return clear()
        track = current.copy(confirmed = count)
        if (count == 0 || count == current.typed.length) {
            paint.value = null
            return
        }
        val ink = if (frame.lightBackground) 0xff2f6b55.toInt() else 0xff86c6b1.toInt()
        val line = cells.toMutableList()
        for (i in count until current.typed.length) {
            line[current.start + i] = line[current.start + i].copy(text = current.typed[i].toString(), foreground = ink)
        }
        val rows = frame.rows.toMutableList()
        rows[y] = line
        paint.value = Paint(frame, frame.copy(rows = rows, cursor = current.start + current.typed.length to y))
    }
}
