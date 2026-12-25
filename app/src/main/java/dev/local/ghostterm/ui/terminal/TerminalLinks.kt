package dev.local.ghostterm.ui.terminal

import android.net.Uri
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame
import java.net.URI
import java.net.URISyntaxException

internal data class PrintedLink(val uri: Uri, val range: CellRange)

internal data class PrintedLinkMatch(val url: String, val range: CellRange)

private val webUrl = Regex("(?i)(?<![\\p{L}\\p{N}_+.-])https?://[^\\s\\p{Z}\\p{Cntrl}<>\"`]+")

internal fun Frame.linkAt(column: Int, row: Int): Uri? {
    val cells = rows.getOrNull(row) ?: return null
    val cell = cells.getOrNull(column) ?: return null
    val startColumn = if (cell.columns == 0) column - 1 else column
    val target = cells.getOrNull(startColumn)?.hyperlink
    return if (target != null) target.toWebUri() else printedLinkAt(column, row)?.uri
}

internal fun Frame.printedLinkAt(column: Int, row: Int): PrintedLink? {
    val match = printedLinkMatchAt(column, row) ?: return null
    val uri = match.url.toWebUri() ?: return null
    return PrintedLink(uri, match.range)
}

private data class TokenStart(
    val row: Int,
    val col: Int,
    val charOffset: Int,
    val lineFirst: Int,
    val touchesLineStart: Boolean,
)

private data class TokenWindow(
    val text: StringBuilder,
    val hitOffset: Int,
    val endRow: Int,
    val touchesLineEnd: Boolean,
)

internal fun Frame.printedLinkMatchAt(column: Int, row: Int): PrintedLinkMatch? {
    val cells = rows.getOrNull(row) ?: return null
    val cell = cells.getOrNull(column) ?: return null
    val hitColumn = if (cell.columns == 0) column - 1 else column
    val hitCell = cells.getOrNull(hitColumn) ?: return null
    if (hitCell.columns == 0) return null
    val hitText = hitCell.text
    if (hitText.isEmpty() || isUrlDelimiter(hitText[0])) return null

    val origin = findTokenStart(hitColumn, row)
    val token = collectTokenWindow(origin, hitColumn, row)
    if (token.hitOffset < 0 || !token.text.contains("://")) return null

    val match = webUrl.find(token.text) ?: return null
    val start = match.range.first
    if (token.hitOffset < start) return null
    val trimmedEndExclusive = trimmedUrlEnd(token.text, start, match.range.last + 1)
    val end = trimmedEndExclusive - 1
    if (token.hitOffset > end ||
        (start == 0 && origin.touchesLineStart && origin.lineFirst in continuedRows) ||
        (end == token.text.lastIndex && token.touchesLineEnd && token.endRow == rows.lastIndex && lastRowWraps)
    ) return null

    val url = token.text.substring(start, trimmedEndExclusive)
    if (!url.isValidWebUriSyntax()) return null
    val range = cellRangeForOffsets(origin.row, origin.col, origin.charOffset, start, end) ?: return null
    return PrintedLinkMatch(url, range)
}

private fun Frame.findTokenStart(hitColumn: Int, row: Int): TokenStart {
    var startRow = row
    var startCol = hitColumn
    var startChar = 0
    var y = row
    var x = hitColumn - 1
    while (true) {
        while (x < 0) {
            if (y <= 0 || y !in continuedRows) {
                return TokenStart(startRow, startCol, startChar, lineFirst = y, touchesLineStart = true)
            }
            y--
            x = rows[y].lastIndex
        }
        val glyph = rows[y][x]
        if (glyph.columns != 0) {
            val display = glyph.text
            if (display.isEmpty()) return TokenStart(startRow, startCol, startChar, y, touchesLineStart = false)
            val delim = lastDelimiterIndex(display)
            if (delim >= 0) {
                if (delim < display.lastIndex) {
                    startRow = y
                    startCol = x
                    startChar = delim + 1
                }
                return TokenStart(startRow, startCol, startChar, y, touchesLineStart = false)
            }
            startRow = y
            startCol = x
            startChar = 0
        }
        x--
    }
}

private fun Frame.collectTokenWindow(origin: TokenStart, hitColumn: Int, hitRow: Int): TokenWindow {
    val window = StringBuilder()
    var hitOffset = -1
    var y = origin.row
    var x = origin.col
    var charStart = origin.charOffset
    while (true) {
        val rowCells = rows[y]
        while (x < rowCells.size) {
            val glyph = rowCells[x++]
            if (glyph.columns == 0) continue
            if (x - 1 == hitColumn && y == hitRow) hitOffset = window.length
            val display = glyph.text
            if (display.isEmpty()) return TokenWindow(window, hitOffset, y, touchesLineEnd = false)
            val delim = firstDelimiterIndex(display, charStart)
            if (delim >= 0) {
                if (delim > charStart) window.append(display, charStart, delim)
                return TokenWindow(window, hitOffset, y, touchesLineEnd = false)
            }
            window.append(display, charStart, display.length)
            charStart = 0
        }
        if (y >= rows.lastIndex || (y + 1) !in continuedRows) {
            return TokenWindow(window, hitOffset, y, touchesLineEnd = true)
        }
        y++
        x = 0
    }
}

private fun Frame.cellRangeForOffsets(
    winRow: Int,
    winCol: Int,
    winCharStart: Int,
    targetStart: Int,
    targetEnd: Int,
): CellRange? {
    var y = winRow
    var x = winCol
    var charStart = winCharStart
    var offset = 0
    var startX = -1
    var startY = -1
    while (y < rows.size) {
        val rowCells = rows[y]
        while (x < rowCells.size) {
            val glyph = rowCells[x++]
            if (glyph.columns == 0) continue
            val col = x - 1
            val nextOffset = offset + (glyph.text.length - charStart)
            if (startX < 0 && targetStart < nextOffset) {
                startX = col
                startY = y
            }
            if (targetEnd < nextOffset) {
                return if (startX >= 0) CellRange(startX to startY, col to y) else null
            }
            offset = nextOffset
            charStart = 0
        }
        if (y >= rows.lastIndex || (y + 1) !in continuedRows) break
        y++
        x = 0
    }
    return null
}

private fun lastDelimiterIndex(text: String): Int {
    for (i in text.lastIndex downTo 0) {
        if (isUrlDelimiter(text[i])) return i
    }
    return -1
}

private fun firstDelimiterIndex(text: String, fromIndex: Int): Int {
    for (i in fromIndex until text.length) {
        if (isUrlDelimiter(text[i])) return i
    }
    return -1
}

private fun isUrlDelimiter(ch: Char): Boolean {
    if (ch <= ' ') return true
    if (ch < '\u007f') return ch == '<' || ch == '>' || ch == '"' || ch == '`'
    if (ch == '\u007f') return true
    return when (Character.getType(ch)) {
        Character.SPACE_SEPARATOR.toInt(),
        Character.LINE_SEPARATOR.toInt(),
        Character.PARAGRAPH_SEPARATOR.toInt(),
        -> true
        else -> false
    }
}

private fun isTrailingPunctuation(ch: Char): Boolean =
    ch == '.' || ch == ',' || ch == ';' || ch == ':' || ch == '!' || ch == '?' || ch == '\''

private fun trimmedUrlEnd(text: CharSequence, start: Int, endExclusive: Int): Int {
    var end = endExclusive
    while (end > start && isTrailingPunctuation(text[end - 1])) end--
    if (end <= start) return end
    val tail = text[end - 1]
    if (tail != ')' && tail != ']' && tail != '}') return end

    var openParen = 0
    var closeParen = 0
    var openBracket = 0
    var closeBracket = 0
    var openBrace = 0
    var closeBrace = 0
    for (i in start until end) {
        when (text[i]) {
            '(' -> openParen++
            ')' -> closeParen++
            '[' -> openBracket++
            ']' -> closeBracket++
            '{' -> openBrace++
            '}' -> closeBrace++
        }
    }
    while (end > start) {
        when (text[end - 1]) {
            ')' -> {
                if (closeParen <= openParen) break
                closeParen--
                end--
            }
            ']' -> {
                if (closeBracket <= openBracket) break
                closeBracket--
                end--
            }
            '}' -> {
                if (closeBrace <= openBrace) break
                closeBrace--
                end--
            }
            else -> break
        }
        while (end > start && isTrailingPunctuation(text[end - 1])) end--
    }
    return end
}

private fun String.isValidWebUriSyntax(): Boolean {
    val parsed = try {
        URI(this)
    } catch (_: URISyntaxException) {
        return false
    }
    return parsed.scheme.equals("http", ignoreCase = true) || parsed.scheme.equals("https", ignoreCase = true)
}

private fun String.toWebUri(): Uri? {
    if (!isValidWebUriSyntax()) return null
    return Uri.parse(this).normalizeScheme().takeIf { !it.host.isNullOrBlank() }
}
