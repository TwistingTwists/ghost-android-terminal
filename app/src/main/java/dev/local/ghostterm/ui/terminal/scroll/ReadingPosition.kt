package dev.local.ghostterm.ui.terminal.scroll

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.config.ScrollOnInput
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One bookmark per input binding. Only the attached UI supplies navigation, never the PTY.
 *
 * ```
 * Free --[app scroll up]--> Browsing --[scroll down to start]--> Free
 * Free (in history) or Browsing --[input, Stay]--> Holding
 * Free (in history), Browsing or Holding --[input, Back]--> Away
 * Away --[return]--> Restoring --[validated move or fallback]--> Holding
 * Restoring --[a taller screen already shows the row]--> Free
 * Restoring --[detach]--> Away
 * Any --[manual history drag, live, mode change]--> Free
 * ```
 *
 * A mouse-driven application owns its scroll position. Track the user's intent, never
 * synthesize reverse wheel events. If the app repaints or history expires, keep one
 * screen visible with input still enabled. No keyboard text or renderer is stored.
 */
internal class ReadingPosition {
    private sealed interface State {
        data object Free : State
        class Browsing(val ticks: Long) : State
        class Away(val bookmark: Frame) : State
        class Restoring(val away: Away, val job: Job) : State
        class Holding(val bookmark: Frame) : State {
            val snapshot = bookmark.copy(scrollBounds = null, cursor = null)
        }
    }
    enum class Action { Live, Snapshot, Back }

    private sealed interface Binding {
        val mode: ScrollOnInput

        data class Detached(override val mode: ScrollOnInput = ScrollOnInput.Stay) : Binding
        data class Attached(
            val history: HistoryScroll,
            override val mode: ScrollOnInput,
            val follow: () -> Unit,
            val displayed: Frame? = null,
        ) : Binding
    }

    private var state by mutableStateOf<State>(State.Free)
    private var binding: Binding = Binding.Detached()

    fun attach(history: HistoryScroll, policy: ScrollOnInput, live: () -> Unit) {
        if (binding.mode != policy) release()
        val preserved = (binding as? Binding.Attached)?.takeIf { it.history === history }?.displayed
        binding = Binding.Attached(history, policy, live, preserved)
    }

    fun detach(history: HistoryScroll) {
        val attached = binding as? Binding.Attached ?: return
        if (attached.history !== history) return
        (state as? State.Restoring)?.let {
            it.job.cancel()
            state = it.away
        }
        binding = Binding.Detached(attached.mode)
    }

    fun release() {
        (state as? State.Restoring)?.job?.cancel()
        state = State.Free
    }

    fun live() {
        release()
        val attached = binding as? Binding.Attached ?: return
        binding = attached.copy(displayed = null)
        if (attached.history.current().scrollBounds != null) attached.follow()
    }

    /** Only called for a real user scroll routed to the foreground program. */
    fun applicationScroll(lines: Int) {
        val attached = binding as? Binding.Attached ?: return
        val frame = attached.displayed ?: return
        if (attached.mode == ScrollOnInput.Follow || !frame.mouseTracking || lines == 0) return
        val previous = (state as? State.Browsing)?.ticks ?: 0L
        val limit = frame.rows.size
        val ticks = previous - lines.coerceIn(-limit, limit)
        release()
        if (ticks > 0) state = State.Browsing(ticks)
    }

    /** Called on the main thread after an accepted input, including an asynchronous paste. */
    fun input() {
        val attached = binding as? Binding.Attached ?: return
        val current = attached.history.current()
        val previous = state
        if (previous is State.Away || previous is State.Restoring) return
        val frame = (previous as? State.Holding)?.bookmark ?: attached.displayed ?: current
        if (previous is State.Free && !frame.inHistory()) return
        when (attached.mode) {
            ScrollOnInput.Stay -> if (previous !is State.Holding) state = State.Holding(frame)
            ScrollOnInput.Follow -> live()
            ScrollOnInput.Back -> {
                state = State.Away(frame)
                if (current.scrollBounds != null) attached.follow()
            }
        }
    }

    fun display(frame: Frame): Frame {
        (binding as? Binding.Attached)?.let { binding = it.copy(displayed = frame) }
        if (!frame.mouseTracking && when (val current = state) {
                is State.Browsing -> true
                is State.Holding -> current.bookmark.mouseTracking
                is State.Away -> current.bookmark.mouseTracking
                else -> false
            }
        ) release()
        val held = state as? State.Holding ?: return frame
        return if (held.bookmark.matches(frame)) frame else held.snapshot
    }

    fun action(frame: Frame): Action? = when (val current = state) {
        is State.Away -> Action.Back
        is State.Restoring -> null
        is State.Holding -> if (current.bookmark.matches(frame)) Action.Live else Action.Snapshot
        is State.Browsing -> Action.Live
        State.Free -> if (frame.inHistory()) Action.Live else null
    }

    /** reportGrid runs after every bind. Suppress IME reflow until we present live output. */
    fun deferResize(frame: Frame): Boolean = binding.mode != ScrollOnInput.Follow &&
        (frame.inHistory() || state is State.Holding || state is State.Browsing)

    fun restore(scope: CoroutineScope, worker: CoroutineDispatcher) {
        val away = state as? State.Away ?: return
        val attached = binding as? Binding.Attached ?: return
        val history = attached.history
        val target = away.bookmark.scrollBounds?.position
        if (target == null) {
            state = State.Holding(away.bookmark)
            return
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val onScreen = withContext(worker) {
                // Streaming can change the generation between sampling and taking the VT lock.
                for (attempt in 0..1) {
                    val before = history.current()
                    val bounds = before.scrollBounds ?: break
                    if (target > bounds.origin + bounds.maxOffset) return@withContext true
                    if (target < bounds.origin) break
                    val lines = (target - bounds.position).toInt()
                    if (lines == 0) break
                    val result = history.move(before, lines) { isActive }
                    if (!isActive || result != null || history.current() === before) break
                }
                false
            }
            if ((binding as? Binding.Attached)?.history === history && (state as? State.Restoring)?.away === away) {
                state = if (onScreen) State.Free else State.Holding(away.bookmark)
            }
        }
        state = State.Restoring(away, job)
        job.start()
    }

    private fun Frame.inHistory() = scrollBounds?.let { it.offset < it.maxOffset } == true

    // A TUI can repaint its bottom rows without disturbing the text being read at the top.
    private fun Frame.matches(other: Frame) = scrollBounds != null &&
        scrollBounds?.position == other.scrollBounds?.position && rows.firstOrNull() == other.rows.firstOrNull()
}
