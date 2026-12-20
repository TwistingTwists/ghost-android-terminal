package dev.local.ghostterm.ui.terminal

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.SelectionEdit
import kotlin.math.abs
import kotlin.math.min

internal data class HandlePoint(val x: Float, val y: Float)

/** Visible, gesture-safe portion of the terminal in grid pixels (including Reader pan). */
internal data class HandleArea(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    companion object {
        fun visible(view: View, panX: Int, panY: Int, location: IntArray): HandleArea {
            val types = WindowInsetsCompat.Type.systemGestures() or WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout()
            val inset = ViewCompat.getRootWindowInsets(view)?.getInsets(types)
                ?: return HandleArea(panX, panY, panX + view.width, panY + view.height)
            view.getLocationInWindow(location)
            val root = view.rootView
            val x = location[0]
            val y = location[1]
            return HandleArea(
                panX + (inset.left - x).coerceIn(0, view.width),
                panY + (inset.top - y).coerceIn(0, view.height),
                panX + (root.width - inset.right - x).coerceIn(0, view.width),
                panY + (root.height - inset.bottom - y).coerceIn(0, view.height),
            )
        }
    }

    /**
     * Writes the handle centre into `out[offset]` and `out[offset + 1]`, using
     * `out[offset + 2]`/`out[offset + 3]` as scratch for the other handle. No allocation, so
     * drawing can reuse one buffer for both handles.
     */
    fun positionInto(
        screen: Frame, edit: SelectionEdit, cellWidth: Int, cellHeight: Int, radius: Float,
        out: FloatArray, offset: Int = 0,
    ): Boolean {
        if (left >= right || top >= bottom) return false
        val start = edit == SelectionEdit.MoveStart
        if (!raw(screen, start, cellWidth, cellHeight, radius, out, offset)) return false
        if (!raw(screen, !start, cellWidth, cellHeight, radius, out, offset + 2)) return true
        if (abs(out[offset] - out[offset + 2]) >= 2 * radius ||
            abs(out[offset + 1] - out[offset + 3]) >= 2 * radius) return true
        // A short selection can put both handles on one centre. Separate them vertically within
        // whatever room the inset-safe rectangle still has, even when it is narrower than 4r.
        val dy = min(radius, (bottom - top) / 2f)
        val low = top + dy
        val high = bottom - dy
        val gap = min(radius, (high - low) / 2f)
        if (gap <= 0f) return true
        val middle = ((out[offset + 1] + out[offset + 3]) / 2f).coerceIn(low + gap, high - gap)
        out[offset + 1] = middle + if (start) -gap else gap
        return true
    }

    fun position(
        screen: Frame, edit: SelectionEdit, cellWidth: Int, cellHeight: Int, radius: Float,
    ): HandlePoint? {
        val out = FloatArray(4)
        if (!positionInto(screen, edit, cellWidth, cellHeight, radius, out)) return null
        return HandlePoint(out[0], out[1])
    }

    private fun raw(
        screen: Frame, start: Boolean, cellWidth: Int, cellHeight: Int, radius: Float,
        out: FloatArray, offset: Int,
    ): Boolean {
        val (column, row) = (if (start) screen.selectionStart else screen.selectionEnd) ?: return false
        val width = screen.rows.getOrNull(row)?.getOrNull(column)?.columns?.coerceAtLeast(1) ?: 1
        val x = if (start) column * cellWidth - radius else (column + width) * cellWidth + radius
        val dx = min(radius, (right - left) / 2f)
        val dy = min(radius, (bottom - top) / 2f)
        out[offset] = x.coerceIn(left + dx, right - dx)
        out[offset + 1] = ((row + 1) * cellHeight + radius).coerceIn(top + dy, bottom - dy)
        return true
    }
}
