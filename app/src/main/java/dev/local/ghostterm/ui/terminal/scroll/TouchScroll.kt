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

/**
 * Owns the display-clock callback. Only local history has inertia.
 *
 * ```
 * Stopped --[down]--> Application --[up]--> Stopped
 *         +---------> History --[up]--> Stopped
 *                        ^  |
 *                        +--+ [fling ticks until edge or new contact]
 * History --[local contact]--> History (inertia stopped, camera held or resting)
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
    private var lastY = 0f
    private var travelScale = 1f
    private var wheel = 0f
    private var route = Route.Stopped
    private var caughtFling = false
    // Older history is the likelier first drag until the user has dragged once.
    private var toward = -1

    private enum class Route { Stopped, History, Application }

    val translationY get() = camera.translationY
    val edge get() = camera.edge
    val preview get() = camera.preview
    val consumesTap get() = caughtFling

    fun down(local: Boolean, history: HistoryScroll? = null, rowHeight: Int = 0) {
        if (!scope.isActive) return
        caughtFling = !scroller.isFinished || camera.engaged
        stopInertia()
        if (local) camera.hold() else camera.cancel()
        if (local && history != null) camera.anticipate(history, rowHeight, toward)
        route = if (local) Route.History else Route.Application
        wheel = 0f
    }

    fun drag(dy: Float, height: Int, history: HistoryScroll?, start: MotionEvent, input: (Int, Float, Float) -> Unit) {
        when (route) {
            Route.History -> {
                if (history == null) return stop()
                if (!camera.active) camera.start(history, height)
                if (dy != 0f) toward = if (dy < 0) -1 else 1
                camera.move(dy)
            }
            Route.Application -> {
                wheel += dy
                val lines = (wheel / height).toInt()
                if (lines == 0) return
                wheel -= lines * height
                input(lines, start.x, start.y)
            }
            Route.Stopped -> Unit
        }
    }

    fun fling(velocityY: Float): Boolean {
        if (!camera.engaged || route != Route.History || !velocityY.isFinite()) return false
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
        travelScale = scale
        lastY = 0f
        view.postOnAnimation(this)
    }

    override fun run() {
        if (route != Route.History || scroller.isFinished) return
        if (!camera.engaged || !scroller.computeScrollOffset()) return finish()
        val y = scroller.currY * travelScale
        if (y != lastY && !camera.move(y - lastY)) return finish()
        lastY = y
        if (scroller.isFinished) finish() else view.postOnAnimation(this)
    }

    fun up() {
        if (!scroller.isFinished) return
        val correction = camera.alignedTravel(0)
        val distance = correction.roundToInt()
        if (distance == 0) return finish()
        scroller.startScroll(0, 0, 0, distance, 90)
        animate(correction / distance)
    }

    private fun finish() {
        scroller.forceFinished(true)
        route = Route.Stopped
        camera.settle()
    }

    private fun stopInertia() {
        view.removeCallbacks(this)
        scroller.forceFinished(true)
    }

    fun stop() {
        route = Route.Stopped
        stopInertia()
        camera.cancel()
    }

    fun accept(source: HistoryScroll?, frame: Frame?): Boolean = camera.accept(source, frame)
}
