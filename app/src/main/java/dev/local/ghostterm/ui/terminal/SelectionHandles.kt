package dev.local.ghostterm.ui.terminal

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.SelectionEdit

/** Visible, gesture-safe portion of the terminal in grid pixels (including Reader pan). */
internal data class HandleArea(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    companion object {
        fun visible(view: View, panX: Int, panY: Int): HandleArea {
            val types = WindowInsetsCompat.Type.systemGestures() or WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout()
            val inset = ViewCompat.getRootWindowInsets(view)?.getInsets(types)
                ?: return HandleArea(panX, panY, panX + view.width, panY + view.height)
            val location = IntArray(2)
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

    private fun center(x: Float, y: Float, radius: Float): HandlePoint {
        val dx = minOf(radius, (right - left) / 2f)
        val dy = minOf(radius, (bottom - top) / 2f)
        return HandlePoint(x.coerceIn(left + dx, right - dx), y.coerceIn(top + dy, bottom - dy))
    }

    fun position(
        screen: Frame, edit: SelectionEdit, cellWidth: Int, cellHeight: Int, radius: Float,
    ): HandlePoint? {
        if (left >= right || top >= bottom) return null
        fun point(start: Boolean): HandlePoint? {
            val (column, row) = (if (start) screen.selectionStart else screen.selectionEnd) ?: return null
            val width = screen.rows.getOrNull(row)?.getOrNull(column)?.columns?.coerceAtLeast(1) ?: 1
            val x = if (start) column * cellWidth - radius else (column + width) * cellWidth + radius
            return center(x, (row + 1) * cellHeight + radius, radius)
        }
        val start = edit == SelectionEdit.MoveStart
        val current = point(start) ?: return null
        val other = point(!start) ?: return current
        if (kotlin.math.abs(current.x - other.x) >= 2 * radius ||
            kotlin.math.abs(current.y - other.y) >= 2 * radius) return current
        // A short selection against an edge can put both handles at the same centre.
        if (bottom - top < 4 * radius) return current
        val middle = ((current.y + other.y) / 2).coerceIn(top + 2 * radius, bottom - 2 * radius)
        return HandlePoint(current.x, middle + if (start) -radius else radius)
    }
}
