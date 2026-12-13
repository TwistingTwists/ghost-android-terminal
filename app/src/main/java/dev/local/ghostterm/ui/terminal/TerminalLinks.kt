package dev.local.ghostterm.ui.terminal

import android.net.Uri
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame
import java.net.URI
import java.net.URISyntaxException

internal data class PrintedLink(val uri: Uri, val range: CellRange)

private val webUrl = Regex("(?i)(?<![\\p{L}\\p{N}_+.-])https?://[^\\s\\p{Z}\\p{Cntrl}<>\"`]+")

internal fun Frame.linkAt(column: Int, row: Int): Uri? {
    val cells = rows.getOrNull(row) ?: return null
    val cell = cells.getOrNull(column) ?: return null
    val startColumn = if (cell.columns == 0) column - 1 else column
    val target = cells.getOrNull(startColumn)?.hyperlink
    return if (target != null) target.toWebUri() else printedLinkAt(column, row)?.uri
}

internal fun Frame.printedLinkAt(column: Int, row: Int): PrintedLink? {
    val cells = rows.getOrNull(row) ?: return null
    val cell = cells.getOrNull(column) ?: return null
    val hitColumn = if (cell.columns == 0) column - 1 else column
    var first = row
    while (first > 0 && first in continuedRows) first--
    var last = row
    while (last < rows.lastIndex && last + 1 in continuedRows) last++

    val text = StringBuilder()
    val positions = mutableListOf<Pair<Int, Int>>()
    var hit = -1
    for (y in first..last) {
        rows[y].forEachIndexed { x, glyph ->
            if (glyph.columns == 0) return@forEachIndexed
            if (x == hitColumn && y == row) hit = text.length
            val display = glyph.text.ifEmpty { " " }
            val position = x to y
            text.append(display)
            repeat(display.length) { positions.add(position) }
        }
    }
    val match = webUrl.findAll(text).firstOrNull { hit in it.range } ?: return null
    val url = match.value.withoutTrailingPunctuation()
    val start = match.range.first
    val end = start + url.length - 1
    if (hit > end || (start == 0 && first in continuedRows) ||
        (end == text.lastIndex && last == rows.lastIndex && lastRowWraps)) return null
    val uri = url.toWebUri() ?: return null
    return PrintedLink(uri, CellRange(positions[start], positions[end]))
}

private fun String.withoutTrailingPunctuation(): String {
    val punctuation = charArrayOf('.', ',', ';', ':', '!', '?', '\'')
    var url = trimEnd(*punctuation)
    while (true) {
        val close = url.lastOrNull()
        val open = when (close) {
            ')' -> '('
            ']' -> '['
            '}' -> '{'
            else -> return url
        }
        if (url.count { it == close } <= url.count { it == open }) return url
        url = url.dropLast(1).trimEnd(*punctuation)
    }
}

private fun String.toWebUri(): Uri? {
    val parsed = try {
        URI(this)
    } catch (_: URISyntaxException) {
        return null
    }
    if (!parsed.scheme.equals("http", ignoreCase = true) && !parsed.scheme.equals("https", ignoreCase = true)) return null
    return Uri.parse(this).normalizeScheme().takeIf { !it.host.isNullOrBlank() }
}
