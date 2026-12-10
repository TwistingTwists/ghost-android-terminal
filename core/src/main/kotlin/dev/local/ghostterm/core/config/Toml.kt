package dev.local.ghostterm.core.config

/** A syntax error in the file, carrying the 1-based line where scanning stopped. */
internal class TomlParseException(val line: Int, message: String) : Exception(message)

internal sealed interface TomlValue {
    data class Text(val value: String) : TomlValue
    data class Flag(val value: Boolean) : TomlValue
    data class Number(val value: Long) : TomlValue
    data class Items(val values: List<TomlValue>) : TomlValue
    data class Inline(val entries: List<Pair<String, TomlValue>>) : TomlValue
}

internal data class TomlTable(
    val id: Int,
    val path: List<String>,
    val array: Boolean,
    val line: Int,
    val start: Int,
    val end: Int,
)

internal data class TomlEntry(
    val table: TomlTable?,
    val key: String,
    val value: TomlValue,
    val line: Int,
    val keyStart: Int,
    val valueStart: Int,
    val valueEnd: Int,
    val lineEnd: Int,
)

internal data class TomlDocument(val tables: List<TomlTable>, val entries: List<TomlEntry>)

/**
 * How deep arrays and inline tables may nest before the file is refused.
 *
 * The scanner is recursive descent, so the bound is what keeps a hostile file from exhausting the
 * stack and throwing something [parseConfig] is not allowed to throw.
 */
internal const val MAX_TOML_NESTING: Int = 32

/**
 * The deliberately small TOML subset from `docs/config.md`: comments, dotted table headers,
 * key/value pairs, basic and literal strings, booleans, integers, arrays, inline tables and
 * array-of-tables. Anything else is a [TomlParseException] with the line it failed on.
 */
internal object Toml {
    fun parse(text: String): TomlDocument = Scanner(text).document()
}

private class Scanner(private val text: String) {
    private var index = 0
    private var line = 1
    private var depth = 0
    private val tables = mutableListOf<TomlTable>()
    private val entries = mutableListOf<TomlEntry>()

    fun document(): TomlDocument {
        // A byte-order mark is not part of the file, and an editor on Android may leave one.
        if (text.startsWith('\uFEFF')) index++
        var table: TomlTable? = null
        while (true) {
            skipBlankLines()
            if (atEnd()) break
            if (peek() == '[') {
                table = readHeader()
            } else {
                readEntry(table)
            }
        }
        return TomlDocument(tables.toList(), entries.toList())
    }

    private fun readHeader(): TomlTable {
        val headerLine = line
        val start = index
        index++
        val array = !atEnd() && peek() == '['
        if (array) index++
        skipInlineSpace()
        val path = readDottedName()
        skipInlineSpace()
        expect(']', "`]` to close the table header")
        if (array) expect(']', "`]]` to close the array-of-tables header")
        finishLine()
        return TomlTable(tables.size, path, array, headerLine, start, index).also { tables += it }
    }

    private fun readEntry(table: TomlTable?): TomlEntry {
        val entryLine = line
        val keyStart = index
        val key = readKeyName()
        skipInlineSpace()
        expect('=', "`=` after `$key`")
        skipInlineSpace()
        val valueStart = index
        val value = readValue()
        val valueEnd = index
        val lineEnd = finishLine()
        return TomlEntry(table, key, value, entryLine, keyStart, valueStart, valueEnd, lineEnd)
            .also { entries += it }
    }

    private fun skipBlankLines() {
        while (!atEnd()) {
            when (peek()) {
                ' ', '\t', '\r' -> index++
                '\n' -> { index++; line++ }
                '#' -> skipComment()
                else -> return
            }
        }
    }

    private fun skipInlineSpace() {
        while (!atEnd() && (peek() == ' ' || peek() == '\t' || peek() == '\r')) index++
    }

    private fun skipComment() {
        while (!atEnd() && peek() != '\n') index++
    }

    /** Skips trailing spaces and a comment, consumes the newline, and returns where it started. */
    private fun finishLine(): Int {
        skipInlineSpace()
        if (!atEnd() && peek() == '#') skipComment()
        val end = index
        if (atEnd()) return end
        if (peek() != '\n') fail("unexpected text at the end of the line")
        index++
        line++
        return end
    }

    private fun readDottedName(): List<String> {
        val parts = mutableListOf<String>()
        while (true) {
            skipInlineSpace()
            parts += readKeyName()
            skipInlineSpace()
            if (atEnd() || peek() != '.') return parts
            index++
        }
    }

    private fun readKeyName(): String {
        if (atEnd()) fail("expected a key name")
        return when (peek()) {
            '"' -> readBasicString()
            '\'' -> readLiteralString()
            else -> {
                val start = index
                while (!atEnd() && isBareKeyChar(peek())) index++
                if (start == index) fail("expected a key name")
                text.substring(start, index)
            }
        }
    }

    private fun readValue(): TomlValue {
        if (atEnd()) fail("expected a value")
        return when (peek()) {
            '"' -> TomlValue.Text(readBasicString())
            '\'' -> TomlValue.Text(readLiteralString())
            '[' -> readArray()
            '{' -> readInlineTable()
            else -> readScalar()
        }
    }

    private fun readScalar(): TomlValue {
        val start = index
        while (!atEnd() && peek() !in " \t\r\n,]}#") index++
        val token = text.substring(start, index)
        if (token.isEmpty()) fail("expected a value")
        return when (token) {
            "true" -> TomlValue.Flag(true)
            "false" -> TomlValue.Flag(false)
            else -> {
                val digits = token.removePrefix("+").removePrefix("-")
                if (digits.isEmpty() || !digits.all { it.isDigit() || it == '_' }) {
                    fail("unsupported value `$token`")
                }
                val number = token.replace("_", "").toLongOrNull() ?: fail("integer `$token` is out of range")
                TomlValue.Number(number)
            }
        }
    }

    private fun readArray(): TomlValue {
        enter()
        index++
        val values = mutableListOf<TomlValue>()
        while (!atEnd()) {
            skipArraySpace()
            if (atEnd()) break
            if (peek() == ']') { index++; leave(); return TomlValue.Items(values) }
            values += readValue()
            skipArraySpace()
            if (atEnd()) break
            when (peek()) {
                ',' -> index++
                ']' -> { index++; leave(); return TomlValue.Items(values) }
                else -> fail("expected `,` or `]` in the array")
            }
        }
        fail("unterminated array")
    }

    private fun readInlineTable(): TomlValue {
        enter()
        index++
        val members = mutableListOf<Pair<String, TomlValue>>()
        while (!atEnd()) {
            skipArraySpace()
            if (atEnd()) break
            if (peek() == '}') { index++; leave(); return TomlValue.Inline(members) }
            val key = readKeyName()
            skipInlineSpace()
            expect('=', "`=` after `$key` in the inline table")
            skipInlineSpace()
            members += key to readValue()
            skipArraySpace()
            if (atEnd()) break
            when (peek()) {
                ',' -> index++
                '}' -> { index++; leave(); return TomlValue.Inline(members) }
                else -> fail("expected `,` or `}` in the inline table")
            }
        }
        fail("unterminated inline table")
    }

    private fun enter() {
        depth++
        if (depth > MAX_TOML_NESTING) fail("arrays and inline tables nest deeper than $MAX_TOML_NESTING levels")
    }

    private fun leave() {
        depth--
    }

    private fun skipArraySpace() {
        while (!atEnd()) {
            when (peek()) {
                ' ', '\t', '\r' -> index++
                '\n' -> { index++; line++ }
                '#' -> skipComment()
                else -> return
            }
        }
    }

    private fun readBasicString(): String {
        index++
        val out = StringBuilder()
        while (true) {
            if (atEnd() || peek() == '\n') fail("unterminated string")
            when (val c = peek()) {
                '"' -> { index++; return out.toString() }
                '\\' -> {
                    index++
                    if (atEnd()) fail("unterminated string")
                    when (val escape = peek()) {
                        '"' -> { out.append('"'); index++ }
                        '\\' -> { out.append('\\'); index++ }
                        '/' -> { out.append('/'); index++ }
                        'n' -> { out.append('\n'); index++ }
                        't' -> { out.append('\t'); index++ }
                        'r' -> { out.append('\r'); index++ }
                        'b' -> { out.append('\b'); index++ }
                        'f' -> { out.append('\u000C'); index++ }
                        'u' -> { index++; out.append(readUnicode(4)) }
                        'U' -> { index++; out.append(readUnicode(8)) }
                        else -> fail("unsupported string escape `\\$escape`")
                    }
                }
                else -> { out.append(c); index++ }
            }
        }
    }

    private fun readLiteralString(): String {
        index++
        val start = index
        while (true) {
            if (atEnd() || peek() == '\n') fail("unterminated string")
            if (peek() == '\'') {
                val value = text.substring(start, index)
                index++
                return value
            }
            index++
        }
    }

    private fun readUnicode(digits: Int): String {
        if (index + digits > text.length) fail("truncated unicode escape")
        val hex = text.substring(index, index + digits)
        val code = hex.toIntOrNull(16) ?: fail("bad unicode escape `$hex`")
        if (code > 0x10FFFF || code in 0xD800..0xDFFF) fail("bad unicode escape `$hex`")
        index += digits
        return String(Character.toChars(code))
    }

    private fun expect(expected: Char, what: String) {
        if (atEnd() || peek() != expected) fail("expected $what")
        index++
    }

    private fun isBareKeyChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '-'

    private fun atEnd(): Boolean = index >= text.length

    private fun peek(): Char = text[index]

    private fun fail(message: String): Nothing = throw TomlParseException(line, message)
}
