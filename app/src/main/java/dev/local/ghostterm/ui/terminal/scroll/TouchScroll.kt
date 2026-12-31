package dev.local.ghostterm.ui.terminal.scroll

import android.view.MotionEvent
import android.view.View
import android.widget.OverScroller
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.io.appDispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlin.math.roundToInt

internal enum class ScrollDirection(val sign: Int) {
    Older(-1),
    Newer(1),
    ;

    companion object {
        fun fromDelta(dy: Float): ScrollDirection? = when {
            dy < 0f -> Older
            dy > 0f -> Newer
            else -> null
        }
    }
}

/**
 * Explicit routing and inertia state for [TouchScroll].
 *
 * ```
 * Stopped --[down(local=false)]--> Application(wheel, caughtFling) --[up / stop]--> Stopped
 *         --[down(local=true)]---> History(caughtFling) --[fling / snap up]--> Coasting(travelScale, lastY)
 *                                        ^   |                                     |
 *                                        |   +---[up aligned / stop]---------------+--> Stopped
 *                                        +---[down(local=true, caughtFling=true)]--+
 * Coasting --[down(local=false, caughtFling=true)]--> Application(0f, caughtFling=true)
 * ```
 */
internal sealed interface TouchScrollState {
    data object Stopped : TouchScrollState
    data class Application(val wheel: Float = 0f, val caughtFling: Boolean = false) : TouchScrollState {
        fun advance(dy: Float, rowHeight: Int): Pair<Application, Int> {
            val next = wheel + dy
            val lines = (next / rowHeight).toInt()
            return if (lines == 0) copy(wheel = next) to 0 else copy(wheel = next - lines * rowHeight) to lines
        }
    }
    data class History(val caughtFling: Boolean = false) : TouchScrollState
    data class Coasting(val travelScale: Float, val lastY: Float = 0f) : TouchScrollState

    val consumesTap: Boolean
        get() = when (this) {
            is Application -> caughtFling
            is History -> caughtFling
            Stopped, is Coasting -> false
        }
}

/**
 * Owns the display-clock callback. Only local history has inertia.
 *
 * ```
 * Stopped --[down]--> Application --[up]--> Stopped
 *         +---------> History --[fling / snap]--> Coasting --[edge / settle]--> Stopped
 *                        ^  |                       |
 *                        +--+ [local contact] <-----+
 * Any --[cancel, resize]--> Stopped
 * Any --[detach]--> Closed --[attach with fresh scope]--> Stopped
 * ```
 */
internal class TouchScroll(private val view: View, private val show: (Frame) -> Unit) : Runnable {
    private val io = view.context.appDispatchers.io
    private var scope = MainScope()
    private var camera = HistoryMotion(scope, io, show, view::invalidate)

    fun attach() {
        if (scope.isActive) return
        scope = MainScope()
        camera = HistoryMotion(scope, io, show, view::invalidate)
    }

    fun close() {
        stop()
        scope.cancel()
    }

    private val scroller = OverScroller(view.context)
    private var state: TouchScrollState = TouchScrollState.Stopped
    // Older history is the likelier first drag until the user has dragged once.
    private var toward = ScrollDirection.Older

    val inMotion get() = state is TouchScrollState.Coasting || camera.engaged
    val translationY get() = camera.translationY
    val edge get() = camera.edge
    val preview get() = camera.preview
    val consumesTap get() = state.consumesTap

    fun down(local: Boolean, history: HistoryScroll? = null, rowHeight: Int = 0) {
        if (!scope.isActive) return
        val caught = state is TouchScrollState.Coasting || !scroller.isFinished || camera.engaged
        stopInertia()
        if (local) camera.hold() else camera.cancel()
        if (local && history != null) camera.anticipate(history, rowHeight, toward.sign)
        state = if (local) TouchScrollState.History(caughtFling = caught) else TouchScrollState.Application(caughtFling = caught)
    }

    fun drag(dy: Float, height: Int, history: HistoryScroll?, start: MotionEvent, input: (Int, Float, Float) -> Unit) {
        when (val current = state) {
            is TouchScrollState.History -> {
                if (history == null) return stop()
                if (!camera.active) camera.start(history, height)
                ScrollDirection.fromDelta(dy)?.let { toward = it }
                camera.move(dy)
            }
            is TouchScrollState.Application -> {
                val (next, lines) = current.advance(dy, height)
                state = next
                if (lines != 0) input(lines, start.x, start.y)
            }
            TouchScrollState.Stopped, is TouchScrollState.Coasting -> Unit
        }
    }

    fun fling(velocityY: Float): Boolean {
        if (!camera.engaged || state !is TouchScrollState.History || !velocityY.isFinite()) return false
        scroller.fling(0, 0, 0, -velocityY.roundToInt(), 0, 0, Int.MIN_VALUE, Int.MAX_VALUE)
        val projected = scroller.finalY
        if (projected in -15..15) {
            scroller.forceFinished(true)
            return false
        }
        animate(camera.alignedTravel(projected) / projected)
        return true
    }

    private fun animate(scale: Float) {
        state = TouchScrollState.Coasting(travelScale = scale)
        view.postOnAnimation(this)
    }

    override fun run() {
        val coast = state as? TouchScrollState.Coasting ?: return
        if (scroller.isFinished || !camera.engaged || !scroller.computeScrollOffset()) return finish()
        val y = scroller.currY * coast.travelScale
        if (y != coast.lastY && !camera.move(y - coast.lastY)) return finish()
        state = coast.copy(lastY = y)
        if (scroller.isFinished) finish() else view.postOnAnimation(this)
    }

    fun up() {
        when (state) {
            TouchScrollState.Stopped, is TouchScrollState.Coasting -> return
            is TouchScrollState.Application -> {
                finish()
                return
            }
            is TouchScrollState.History -> Unit
        }
        val correction = camera.alignedTravel(0)
        val distance = correction.roundToInt()
        if (distance == 0) return finish()
        scroller.startScroll(0, 0, 0, distance, 90)
        animate(correction / distance)
    }

    private fun finish() {
        scroller.forceFinished(true)
        state = TouchScrollState.Stopped
        camera.settle()
    }

    private fun stopInertia() {
        view.removeCallbacks(this)
        scroller.forceFinished(true)
    }

    fun stop() {
        state = TouchScrollState.Stopped
        stopInertia()
        camera.cancel()
    }

    fun accept(source: HistoryScroll?, frame: Frame?): Boolean = camera.accept(source, frame)
}
