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
import android.util.TypedValue
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.toArgb
import dev.local.ghostterm.R
import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.CursorStyle
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.lightBackground
import dev.local.ghostterm.ui.theme.terminalMark
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

internal class TerminalRenderer(context: Context, fontSizeSp: Float) {
    private val size = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSizeSp, context.resources.displayMetrics)
    private val primaryFont = context.resources.getFont(R.font.jetbrains_mono_regular)
    private val primary = textPaint(primaryFont)
    private val system = textPaint(Typeface.DEFAULT)
    private val symbols = textPaint(context.resources.getFont(R.font.noto_sans_symbols2_regular))
    private val backgroundPaint = Paint()
    private var bgColorInitialized = false
    private var lastBgColor = 0
    private val cursorPaint = Paint()
    private val advance = primary.measureText("M")
    private val metrics = primary.fontMetrics
    private val cellWidth = ceil(advance).toInt().coerceAtLeast(1)
    private val cellHeight = ceil(metrics.descent - metrics.ascent).toInt().coerceAtLeast(1)
    private val baselineOffset = (cellHeight - (metrics.descent - metrics.ascent)) / 2 - metrics.ascent
    private val primaryAscii = textPaint(primaryFont).apply {
        if (advance > 0f) textScaleX = cellWidth / advance
    }
    private val paints = arrayOf(primaryAscii, primary, system, symbols)
    private var activeCanvas: Canvas? = null
    private val textRuns = TextRunDrawer(cellWidth, advance, object : TextRunDrawer.PaintBackend {
        override fun hasGlyph(slot: Int, glyph: String): Boolean = paints[slot].hasGlyph(glyph)
        override fun measureText(slot: Int, text: String): Float = paints[slot].measureText(text)
        override fun setColor(slot: Int, color: Int) { paints[slot].color = color }
        override fun setFakeBold(slot: Int, bold: Boolean) { paints[slot].isFakeBoldText = bold }
        override fun setTextSkewX(slot: Int, skewX: Float) { paints[slot].textSkewX = skewX }
        override fun setUnderline(slot: Int, underline: Boolean) { paints[slot].isUnderlineText = underline }
        override fun setStrikeThru(slot: Int, strikeThru: Boolean) { paints[slot].isStrikeThruText = strikeThru }
        override fun setTextScaleX(slot: Int, scaleX: Float) { paints[slot].textScaleX = scaleX }
        override fun drawText(slot: Int, text: CharSequence, start: Int, end: Int, x: Float, baseline: Float) {
            activeCanvas?.drawText(text, start, end, x, baseline, paints[slot])
        }
        override fun drawText(slot: Int, text: String, x: Float, baseline: Float) {
            activeCanvas?.drawText(text, x, baseline, paints[slot])
        }
    })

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
            // Before the first real frame the backing behind the view shows the chosen theme.
            if (frame.rows.isNotEmpty()) canvas.drawColor(frame.background)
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
                cursorPaint.color = terminalMark(frame.lightBackground).toArgb()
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
            val count = rowRecordingSlotCount(height)
            if (slots.size == count) return
            clear()
            slots = Array(count) { Recording() }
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
                if (!bgColorInitialized || lastBgColor != background) {
                    backgroundPaint.color = background
                    lastBgColor = background
                    bgColorInitialized = true
                }
                canvas.drawRect(start * cellWidth.toFloat(), top, end * cellWidth.toFloat(), top + cellHeight, backgroundPaint)
            }
            start = end
        }
    }

    private fun drawTextRuns(canvas: Canvas, row: List<Cell>, baseline: Float) {
        val previous = activeCanvas
        activeCanvas = canvas
        try {
            textRuns.drawRow(row, baseline)
        } finally {
            activeCanvas = previous
        }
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
}

// Matches HistoryMotion's max preview stride (3 rows) plus 1 fractional boundary row.
internal const val ROW_RECORDING_EXTRA_SLOTS = 4

internal fun rowRecordingSlotCount(height: Int): Int = height + ROW_RECORDING_EXTRA_SLOTS

private const val SLOT_COUNT = 4
private const val DRAW_STYLE_MASK =
    TextRunDrawer.BOLD or TextRunDrawer.ITALIC or TextRunDrawer.UNDERLINE or TextRunDrawer.STRIKETHROUGH
private const val KNOWN_COLOR = 1
private const val KNOWN_BOLD = 2
private const val KNOWN_ITALIC = 4
private const val KNOWN_UNDERLINE = 8
private const val KNOWN_STRIKE = 16
private const val KNOWN_ALL = KNOWN_COLOR or KNOWN_BOLD or KNOWN_ITALIC or KNOWN_UNDERLINE or KNOWN_STRIKE
private const val CACHE_WAYS = 4
private const val CACHE_WAY_SHIFT = 2
private const val CACHE_WAY_MASK = CACHE_WAYS - 1
private const val PAINT_CACHE_SET_BITS = 9
private const val PAINT_CACHE_SETS = 1 shl PAINT_CACHE_SET_BITS // 512 sets x 4 ways = 2,048 entries
private const val PAINT_CACHE_SET_MASK = PAINT_CACHE_SETS - 1
private const val PAINT_CACHE_CAPACITY = PAINT_CACHE_SETS * CACHE_WAYS
private const val WIDTH_CACHE_SET_BITS = 10
private const val WIDTH_CACHE_SETS = 1 shl WIDTH_CACHE_SET_BITS // 1,024 sets x 4 ways = 4,096 entries
private const val WIDTH_CACHE_SET_MASK = WIDTH_CACHE_SETS - 1
private const val WIDTH_CACHE_CAPACITY = WIDTH_CACHE_SETS * CACHE_WAYS
private const val GOLDEN_RATIO_32 = 0x9E3779B9.toInt()
private const val PITCH_EPSILON = 0.002f

private fun isBatchableSingleChar(ch: Char): Boolean {
    if (ch in ' '..'~') return true
    if (ch.isSurrogate()) return false
    if (ch in '\u2500'..'\u25FF' || ch in '\u2800'..'\u28FF') return true
    val type = Character.getType(ch)
    if (type == Character.NON_SPACING_MARK.toInt() ||
        type == Character.COMBINING_SPACING_MARK.toInt() ||
        type == Character.ENCLOSING_MARK.toInt() ||
        type == Character.FORMAT.toInt() ||
        type == Character.CONTROL.toInt() ||
        type == Character.SURROGATE.toInt() ||
        type == Character.UNASSIGNED.toInt() ||
        type == Character.PRIVATE_USE.toInt()
    ) return false
    val dir = Character.getDirectionality(ch)
    if (dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT ||
        dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC ||
        dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_EMBEDDING ||
        dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_OVERRIDE ||
        dir == Character.DIRECTIONALITY_ARABIC_NUMBER
    ) return false
    val code = ch.code
    if (code in 0x0900..0x109F || code in 0x1780..0x17FF || code in 0x1900..0x1AFF) return false
    return true
}

/**
 * Single-threaded text-run batcher with unsynchronized glyph paint/width caches and per-paint
 * style dirty tracking. Keeps ASCII runs on [SLOT_PRIMARY_ASCII] with a pre-applied textScaleX,
 * caches measured widths per `(paintSlot, bold, italic, glyph)`, and batches contiguous single-cell
 * monospace non-ASCII glyphs (e.g. box-drawing borders) without merging wide, combining, RTL, or
 * off-pitch glyphs.
 */
internal class TextRunDrawer(
    cellWidth: Int,
    advance: Float,
    private val backend: PaintBackend,
) {
    interface PaintBackend {
        fun hasGlyph(slot: Int, glyph: String): Boolean
        fun measureText(slot: Int, text: String): Float
        fun setColor(slot: Int, color: Int)
        fun setFakeBold(slot: Int, bold: Boolean)
        fun setTextSkewX(slot: Int, skewX: Float)
        fun setUnderline(slot: Int, underline: Boolean)
        fun setStrikeThru(slot: Int, strikeThru: Boolean)
        fun setTextScaleX(slot: Int, scaleX: Float)
        fun drawText(slot: Int, text: CharSequence, start: Int, end: Int, x: Float, baseline: Float)
        fun drawText(slot: Int, text: String, x: Float, baseline: Float)
    }

    private var cellWidth = cellWidth.coerceAtLeast(1)
    private var advance = advance
    private val run = StringBuilder()

    // 4-way set-associative cache (512 sets x 4 ways): glyph -> paint slot.
    private val paintKeys = arrayOfNulls<String>(PAINT_CACHE_CAPACITY)
    private val paintSlots = ByteArray(PAINT_CACHE_CAPACITY)
    private val paintNextWay = ByteArray(PAINT_CACHE_SETS)

    // 4-way set-associative cache (1,024 sets x 4 ways): (paintSlot, bold, italic, glyph) -> width.
    private val widthKeys = arrayOfNulls<String>(WIDTH_CACHE_CAPACITY)
    private val widthBuckets = ByteArray(WIDTH_CACHE_CAPACITY)
    private val widthValues = FloatArray(WIDTH_CACHE_CAPACITY)
    private val widthNextWay = ByteArray(WIDTH_CACHE_SETS)

    // Per-slot applied style tracking to skip redundant native Paint setters.
    private val slotKnownMask = IntArray(SLOT_COUNT)
    private val slotColor = IntArray(SLOT_COUNT)
    private val slotStyle = IntArray(SLOT_COUNT)

    /** Call when font size or typeface changes to clear cached glyph slots, widths, and paint states. */
    fun invalidateFontCaches(newCellWidth: Int = cellWidth, newAdvance: Float = advance) {
        cellWidth = newCellWidth.coerceAtLeast(1)
        advance = newAdvance
        paintKeys.fill(null)
        paintNextWay.fill(0)
        widthKeys.fill(null)
        widthNextWay.fill(0)
        slotKnownMask.fill(0)
        if (advance > 0f) backend.setTextScaleX(SLOT_PRIMARY_ASCII, cellWidth / advance)
        else backend.setTextScaleX(SLOT_PRIMARY_ASCII, 1f)
    }

    fun drawRow(row: List<Cell>, baseline: Float) {
        var start = 0
        val count = row.size
        while (start < count) {
            val cell = row[start]
            if (cell.columns == 0 || cell.text.isEmpty() || cell.style and INVISIBLE != 0) {
                start++
                continue
            }
            val left = start * cellWidth.toFloat()
            val batchSlot = batchableSlotFor(cell)
            if (batchSlot >= 0) {
                val firstChar = cell.text[0]
                run.setLength(0)
                run.append(firstChar)
                var lastNonAscii = if (firstChar in ' '..'~') '\u0000' else firstChar
                var end = start + 1
                while (end < count) {
                    val next = row[end]
                    if (next.style != cell.style || next.foreground != cell.foreground ||
                        next.columns != 1 || next.text.length != 1) break
                    val nextChar = next.text[0]
                    if (batchSlot == SLOT_PRIMARY_ASCII && nextChar in ' '..'~') {
                        run.append(nextChar)
                        end++
                        continue
                    }
                    if (nextChar == lastNonAscii && lastNonAscii != '\u0000') {
                        run.append(nextChar)
                        end++
                        continue
                    }
                    if (batchableSlotFor(next) != batchSlot) break
                    lastNonAscii = nextChar
                    run.append(nextChar)
                    end++
                }
                ensureDrawStyle(batchSlot, cell.foreground, cell.style)
                backend.drawText(batchSlot, run, 0, run.length, left, baseline)
                start = end
                continue
            }
            val slot = paintSlotFor(cell.text)
            val measured = measuredWidth(slot, cell.style, cell.text)
            ensureDrawStyle(slot, cell.foreground, cell.style)
            val available = cellWidth * cell.columns.toFloat()
            val scaled = measured > available && measured > 0f
            if (scaled) backend.setTextScaleX(slot, available / measured)
            backend.drawText(slot, cell.text, left, baseline)
            if (scaled) backend.setTextScaleX(slot, 1f)
            start++
        }
    }

    private fun batchableSlotFor(cell: Cell): Int {
        if (cell.columns != 1 || cell.text.length != 1) return -1
        val ch = cell.text[0]
        if (ch in ' '..'~') return SLOT_PRIMARY_ASCII
        if (!isBatchableSingleChar(ch)) return -1
        val slot = paintSlotFor(cell.text)
        val measured = measuredWidth(slot, cell.style, cell.text)
        return when (slot) {
            SLOT_PRIMARY -> when {
                advance > 0f && abs(measured - advance) <= PITCH_EPSILON -> SLOT_PRIMARY_ASCII
                advance <= 0f && abs(measured - cellWidth) <= PITCH_EPSILON -> SLOT_PRIMARY
                else -> -1
            }
            else -> if (abs(measured - cellWidth) <= PITCH_EPSILON) slot else -1
        }
    }

    private fun paintSlotFor(glyph: String): Int {
        if (glyph.length == 1 && glyph[0] in ' '..'~') return SLOT_PRIMARY
        val h = glyph.hashCode()
        val mix = ((h ushr PAINT_CACHE_SET_BITS) * GOLDEN_RATIO_32) ushr (32 - PAINT_CACHE_SET_BITS)
        val set = (h xor mix) and PAINT_CACHE_SET_MASK
        val base = set shl CACHE_WAY_SHIFT
        var emptyWay = -1
        for (way in 0 until CACHE_WAYS) {
            val existing = paintKeys[base + way]
            if (existing == null) {
                emptyWay = way
                break
            }
            if (existing == glyph) return paintSlots[base + way].toInt()
        }
        val resolved = when {
            backend.hasGlyph(SLOT_PRIMARY, glyph) -> SLOT_PRIMARY
            backend.hasGlyph(SLOT_SYSTEM, glyph) -> SLOT_SYSTEM
            backend.hasGlyph(SLOT_SYMBOLS, glyph) -> SLOT_SYMBOLS
            else -> SLOT_SYSTEM
        }
        val victim = if (emptyWay >= 0) {
            emptyWay
        } else {
            val next = paintNextWay[set].toInt() and CACHE_WAY_MASK
            paintNextWay[set] = ((next + 1) and CACHE_WAY_MASK).toByte()
            next
        }
        paintKeys[base + victim] = glyph
        paintSlots[base + victim] = resolved.toByte()
        return resolved
    }

    private fun measuredWidth(slot: Int, style: Int, glyph: String): Float {
        val bucket = ((slot shl 2) or (if (style and BOLD != 0) 2 else 0) or (if (style and ITALIC != 0) 1 else 0)).toByte()
        val h = glyph.hashCode()
        val mix = ((h ushr WIDTH_CACHE_SET_BITS) * GOLDEN_RATIO_32) ushr (32 - WIDTH_CACHE_SET_BITS)
        val set = (h xor mix xor (bucket.toInt() * 61)) and WIDTH_CACHE_SET_MASK
        val base = set shl CACHE_WAY_SHIFT
        var emptyWay = -1
        for (way in 0 until CACHE_WAYS) {
            val existing = widthKeys[base + way]
            if (existing == null) {
                emptyWay = way
                break
            }
            if (widthBuckets[base + way] == bucket && existing == glyph) return widthValues[base + way]
        }
        ensureMeasureStyle(slot, style)
        val measured = backend.measureText(slot, glyph)
        val victim = if (emptyWay >= 0) {
            emptyWay
        } else {
            val next = widthNextWay[set].toInt() and CACHE_WAY_MASK
            widthNextWay[set] = ((next + 1) and CACHE_WAY_MASK).toByte()
            next
        }
        widthKeys[base + victim] = glyph
        widthBuckets[base + victim] = bucket
        widthValues[base + victim] = measured
        return measured
    }

    private fun ensureMeasureStyle(slot: Int, style: Int) {
        val known = slotKnownMask[slot]
        val cur = slotStyle[slot]
        val wantBold = style and BOLD
        val wantItalic = style and ITALIC
        if (known and KNOWN_BOLD == 0 || (cur and BOLD) != wantBold) {
            backend.setFakeBold(slot, wantBold != 0)
            slotStyle[slot] = (slotStyle[slot] and BOLD.inv()) or wantBold
            slotKnownMask[slot] = slotKnownMask[slot] or KNOWN_BOLD
        }
        if (known and KNOWN_ITALIC == 0 || (cur and ITALIC) != wantItalic) {
            backend.setTextSkewX(slot, if (wantItalic != 0) -0.25f else 0f)
            slotStyle[slot] = (slotStyle[slot] and ITALIC.inv()) or wantItalic
            slotKnownMask[slot] = slotKnownMask[slot] or KNOWN_ITALIC
        }
    }

    private fun ensureDrawStyle(slot: Int, foreground: Int, style: Int) {
        val effectiveColor = if (style and FAINT != 0) (foreground and 0x00ffffff) or (96 shl 24) else foreground
        val wantStyle = style and DRAW_STYLE_MASK
        val known = slotKnownMask[slot]
        if (known == KNOWN_ALL && slotColor[slot] == effectiveColor && slotStyle[slot] == wantStyle) return
        val cur = slotStyle[slot]
        if (known and KNOWN_COLOR == 0 || slotColor[slot] != effectiveColor) {
            backend.setColor(slot, effectiveColor)
            slotColor[slot] = effectiveColor
        }
        if (known and KNOWN_BOLD == 0 || (cur and BOLD) != (wantStyle and BOLD)) {
            backend.setFakeBold(slot, wantStyle and BOLD != 0)
        }
        if (known and KNOWN_ITALIC == 0 || (cur and ITALIC) != (wantStyle and ITALIC)) {
            backend.setTextSkewX(slot, if (wantStyle and ITALIC != 0) -0.25f else 0f)
        }
        if (known and KNOWN_UNDERLINE == 0 || (cur and UNDERLINE) != (wantStyle and UNDERLINE)) {
            backend.setUnderline(slot, wantStyle and UNDERLINE != 0)
        }
        if (known and KNOWN_STRIKE == 0 || (cur and STRIKETHROUGH) != (wantStyle and STRIKETHROUGH)) {
            backend.setStrikeThru(slot, wantStyle and STRIKETHROUGH != 0)
        }
        slotStyle[slot] = wantStyle
        slotKnownMask[slot] = KNOWN_ALL
    }

    companion object {
        const val SLOT_PRIMARY_ASCII = 0
        const val SLOT_PRIMARY = 1
        const val SLOT_SYSTEM = 2
        const val SLOT_SYMBOLS = 3

        const val BOLD = 1
        const val ITALIC = 2
        const val UNDERLINE = 4
        const val STRIKETHROUGH = 8
        const val INVISIBLE = 16
        const val FAINT = 32
    }
}
