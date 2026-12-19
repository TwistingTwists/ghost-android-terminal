// Adapted from Chuchu's TerminalCanvas.kt at d224458331894c7741b6e1d8fb3c75d7b6729e94.
// Copyright (c) 2026 jossephus. MIT license in assets/licenses/chuchu.txt.
package dev.local.ghostterm.ui.terminal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.LruCache
import android.util.TypedValue
import androidx.compose.ui.graphics.toArgb
import dev.local.ghostterm.R
import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.CursorStyle
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.ui.theme.Champagne
import kotlin.math.ceil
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

    fun cellSize(): Pair<Int, Int> = cellWidth to cellHeight

    fun gridFor(width: Int, height: Int): Grid = Grid(
        (width / cellWidth).coerceIn(2, 300),
        (height / cellHeight).coerceIn(2, 150),
        cellWidth.coerceAtMost(200),
        cellHeight.coerceAtMost(200),
    )

    fun draw(canvas: Canvas, frame: Frame, cursorVisible: Boolean) {
        canvas.drawColor(frame.background)
        frame.rows.forEachIndexed { y, row ->
            val top = (y * cellHeight).toFloat()
            drawBackgroundRuns(canvas, row, top, frame.background)
            drawTextRuns(canvas, row, top + baselineOffset)
        }
        if (cursorVisible) frame.cursor?.let { (x, y) ->
            drawCursor(canvas, x, y, frame.rows[y][x].columns.coerceAtLeast(1), frame.cursorStyle)
        }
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
