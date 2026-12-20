// Adapted from Chuchu's TerminalCanvas.kt at d224458331894c7741b6e1d8fb3c75d7b6729e94.
// Copyright (c) 2026 jossephus. MIT license in assets/licenses/chuchu.txt.
package dev.local.ghostterm.ui.terminal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RenderNode
import android.graphics.Typeface
import android.os.Build
import android.os.Trace
import android.util.LruCache
import android.util.TypedValue
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.toArgb
import dev.local.ghostterm.R
import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.CursorStyle
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.ui.theme.Champagne
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

internal class TerminalRenderer(context: Context, fontSizeSp: Float) {
    private val size = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSizeSp, context.resources.displayMetrics)
    private val primary = textPaint(context.resources.getFont(R.font.jetbrains_mono_regular))
    private val system = textPaint(Typeface.DEFAULT)
    private val symbols = textPaint(context.resources.getFont(R.font.noto_sans_symbols2_regular))
    private val backgroundPaint = Paint()
    private val cursorPaint = Paint().apply { color = Champagne.toArgb() }
    private val glyphPaints = LruCache<String, Paint>(512)
    private val run = StringBuilder()
    private val advance = primary.measureText("M")
    private val metrics = primary.fontMetrics
    private val cellWidth = ceil(advance).toInt().coerceAtLeast(1)
    private val cellHeight = ceil(metrics.descent - metrics.ascent).toInt().coerceAtLeast(1)
    private val baselineOffset = (cellHeight - (metrics.descent - metrics.ascent)) / 2 - metrics.ascent

    private val recordings = if (Build.VERSION.SDK_INT >= 29) RowRecordings() else null
    private val timings = ScrollTimings.create(context)
    val rowHeight get() = cellHeight

    fun cellSize(): Pair<Int, Int> = cellWidth to cellHeight

    fun gridFor(width: Int, height: Int): Grid = Grid(
        (width / cellWidth).coerceIn(2, 300),
        (height / cellHeight).coerceIn(2, 150),
        cellWidth.coerceAtMost(200),
        cellHeight.coerceAtMost(200),
    )

    fun draw(
        canvas: Canvas, frame: Frame, cursorVisible: Boolean,
        translationY: Float = 0f, edge: List<Cell>? = null, preview: Frame? = null,
    ): Int {
        Trace.beginSection("Ghost.draw")
        var drawn = 0
        var hits = 0
        val checkpoint = canvas.save()
        try {
            timings?.start()
            canvas.drawColor(frame.background)
            val rows = frame.rows
            val shift = if (edge == null && preview == null) 0f else translationY
            if (shift != 0f) {
                canvas.clipRect(0, 0, canvas.width, rows.size * cellHeight)
                canvas.translate(0f, shift)
            }
            val first = floor(-shift / cellHeight).toInt()
            val end = rows.size + ceil(-shift / cellHeight).toInt()
            val offset = frame.scrollBounds?.offset ?: 0
            val position = frame.scrollBounds?.position ?: 0L
            val predicted = preview?.scrollBounds?.offset ?: offset
            val hardware = canvas.isHardwareAccelerated && Build.VERSION.SDK_INT >= 29
            var reused = 0
            if (hardware) recordings?.prepare(rows.size)
            for (index in first until end) {
                val row = rows.getOrNull(index)
                    ?: preview?.rows?.getOrNull(index + offset - predicted)
                    ?: edge ?: continue
                val top = (index * cellHeight).toFloat()
                if (hardware && recordings != null) {
                    if (recordings.draw(canvas, row, frame.background, position + index, top)) reused++
                } else {
                    paintRow(canvas, row, frame.background, top)
                }
            }
            if (cursorVisible) frame.cursor?.let { (x, y) ->
                drawCursor(canvas, x, y, rows[y][x].columns.coerceAtLeast(1), frame.cursorStyle)
            }
            if (Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()) {
                Trace.setCounter("Ghost.rowsPainted", (end - first - reused).toLong())
                Trace.setCounter("Ghost.scrollPx", offset.toLong() * cellHeight - shift.roundToInt())
            }
            drawn = end - first
            hits = reused
            return reused
        } finally {
            canvas.restoreToCount(checkpoint)
            timings?.finish(canvas, hits, drawn)
            Trace.endSection()
        }
    }

    fun release() {
        if (Build.VERSION.SDK_INT >= 29) recordings?.clear()
    }

    private fun paintRow(canvas: Canvas, row: List<Cell>, background: Int, top: Float) {
        drawBackgroundRuns(canvas, row, top, background)
        drawTextRuns(canvas, row, top + baselineOffset)
    }

    // The ring follows absolute row positions, which survive pruning. A changed row, even at an
    // identical position after an epoch break or resize, must match in full before reuse. Record
    // drawing commands only, never allocate a bitmap or a hardware layer per row.
    @RequiresApi(29)
    private inner class RowRecordings {
        private var slots = emptyArray<Recording>()

        fun prepare(height: Int) {
            if (slots.size == height + 1) return
            clear()
            slots = Array(height + 1) { Recording() }
        }

        fun clear() {
            for (slot in slots) slot.node.discardDisplayList()
            slots = emptyArray()
        }

        fun draw(canvas: Canvas, row: List<Cell>, background: Int, position: Long, top: Float): Boolean {
            val slot = slots[position.mod(slots.size)]
            val node = slot.node
            val cached = node.hasDisplayList() && slot.background == background &&
                (slot.cells === row || slot.cells == row)
            if (!cached) {
                node.setPosition(0, 0, row.size * cellWidth, cellHeight)
                val target = node.beginRecording()
                try {
                    paintRow(target, row, background, 0f)
                } finally {
                    node.endRecording()
                }
                slot.background = background
            }
            slot.cells = row
            canvas.save()
            canvas.translate(0f, top)
            canvas.drawRenderNode(node)
            canvas.restore()
            return cached
        }
    }

    @RequiresApi(29)
    private class Recording {
        val node = RenderNode("Terminal row").apply { setClipToBounds(false) }
        var cells: List<Cell>? = null
        var background = 0
    }

    private fun drawBackgroundRuns(canvas: Canvas, row: List<Cell>, top: Float, defaultBackground: Int) {
        var start = 0
        while (start < row.size) {
            val background = row[start].background
            var end = start + 1
            while (end < row.size && row[end].background == background) end++
            if (background != defaultBackground) {
                backgroundPaint.color = background
                canvas.drawRect(start * cellWidth.toFloat(), top, end * cellWidth.toFloat(), top + cellHeight, backgroundPaint)
            }
            start = end
        }
    }

    private fun drawTextRuns(canvas: Canvas, row: List<Cell>, baseline: Float) {
        var start = 0
        while (start < row.size) {
            val cell = row[start]
            if (cell.columns == 0 || cell.text.isEmpty() || cell.style and INVISIBLE != 0) {
                start++
                continue
            }
            val paint = paintFor(cell.text)
            applyStyle(paint, cell)
            var end = start + 1
            val left = start * cellWidth.toFloat()
            if (isAsciiCell(cell)) {
                run.setLength(0)
                run.append(cell.text)
                while (end < row.size) {
                    val next = row[end]
                    if (!isAsciiCell(next) || next.style != cell.style || next.foreground != cell.foreground) break
                    run.append(next.text)
                    end++
                }
                if (advance > 0) paint.textScaleX = cellWidth / advance
                canvas.drawText(run, 0, run.length, left, baseline, paint)
                paint.textScaleX = 1f
            } else {
                val available = cellWidth * cell.columns.toFloat()
                val measured = paint.measureText(cell.text)
                if (measured > available) paint.textScaleX = available / measured
                canvas.drawText(cell.text, left, baseline, paint)
                paint.textScaleX = 1f
            }
            start = end
        }
    }

    private fun isAsciiCell(cell: Cell) =
        cell.columns == 1 && cell.text.length == 1 && cell.text[0] in ' '..'~'

    private fun paintFor(glyph: String): Paint {
        if (glyph.length == 1 && glyph[0] in ' '..'~') return primary
        glyphPaints.get(glyph)?.let { return it }
        val paint = when {
            primary.hasGlyph(glyph) -> primary
            system.hasGlyph(glyph) -> system
            symbols.hasGlyph(glyph) -> symbols
            else -> system
        }
        glyphPaints.put(glyph, paint)
        return paint
    }

    private fun applyStyle(paint: Paint, cell: Cell) {
        paint.color = cell.foreground
        paint.isFakeBoldText = cell.style and BOLD != 0
        paint.textSkewX = if (cell.style and ITALIC != 0) -0.25f else 0f
        paint.isUnderlineText = cell.style and UNDERLINE != 0
        paint.isStrikeThruText = cell.style and STRIKETHROUGH != 0
        if (cell.style and FAINT != 0) paint.alpha = 96
    }

    private fun drawCursor(canvas: Canvas, x: Int, y: Int, columns: Int, style: CursorStyle) {
        val left = x * cellWidth.toFloat()
        val top = y * cellHeight.toFloat()
        val right = left + cellWidth * columns
        val bottom = top + cellHeight
        val thickness = (cellWidth * 0.12f).roundToInt().coerceAtLeast(1)
        val barWidth = thickness.toFloat()
        when (style) {
            CursorStyle.Bar -> {
                val edge = (left - (thickness + 1) / 2).coerceAtLeast(0f)
                canvas.drawRect(edge, top, edge + barWidth, bottom, cursorPaint)
            }
            CursorStyle.Block -> {
                cursorPaint.alpha = 96
                canvas.drawRect(left, top, right, bottom, cursorPaint)
                cursorPaint.alpha = 255
            }
            CursorStyle.Underline ->
                canvas.drawRect(left, bottom - (cellHeight * 0.15f).coerceAtLeast(1f), right, bottom, cursorPaint)
            CursorStyle.Hollow -> {
                cursorPaint.style = Paint.Style.STROKE
                cursorPaint.strokeWidth = barWidth
                val inset = barWidth / 2
                canvas.drawRect(left + inset, top + inset, right - inset, bottom - inset, cursorPaint)
                cursorPaint.style = Paint.Style.FILL
            }
        }
    }

    private fun textPaint(font: Typeface) = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = font
        textSize = size
    }

    companion object {
        private const val BOLD = 1
        private const val ITALIC = 2
        private const val UNDERLINE = 4
        private const val STRIKETHROUGH = 8
        private const val INVISIBLE = 16
        private const val FAINT = 32
    }
}
