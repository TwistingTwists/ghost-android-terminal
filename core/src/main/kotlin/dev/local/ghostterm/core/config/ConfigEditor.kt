package dev.local.ghostterm.core.config

/**
 * Patches one dotted setting in the file's text and returns the new text, so `config.set` can
 * write it without regenerating the file.
 *
 * What survives a patch is everything the setting is not: comments (including the trailing
 * comment on the line being changed), unrelated sections, settings this release does not know,
 * blank lines and the order of the tables. A setting that is not in the file yet is inserted at
 * the end of its section, or with a new section header when the section does not exist. A value
 * that spans lines is replaced whole, so a comment inside the old value goes with it.
 *
 * [key] is dotted, `bar.visible` or `version`. [valueLiteral] is exactly one TOML value:
 * `"always"`, `true`, `1`, `["esc", "tab"]`, or an array spread over lines. A bare word such as
 * `always` is taken as a string, so an agent can pass the value it means without quoting it. A
 * newline that starts a second setting, a table header, or anything else after the value is
 * refused: a patch writes one setting and cannot smuggle in another. A trailing comment on the
 * value is dropped for the same reason.
 *
 * The text comes back unchanged when the file already has a syntax error, when the key names an
 * array-of-tables entry such as `bar.custom` (one element cannot be addressed by name), or when
 * the value is empty. Callers re-resolve with [loadConfig] to see what the patch produced.
 */
fun updateConfigSetting(text: String, key: String, valueLiteral: String): String {
    val segments = key.split('.').map { it.trim() }.filter { it.isNotEmpty() }
    if (segments.isEmpty()) return text
    return updateConfigEntry(text, segments.dropLast(1), segments.last(), valueLiteral)
}

/**
 * Patches one entry identified by explicit [section] path and exact [name] (without splitting
 * [name] on `.`, so device IDs containing dots stay intact). Quotes non-bare TOML keys and
 * deduplicates any pre-existing duplicate entries for the same key.
 */
fun updateConfigEntry(
    text: String,
    section: List<String>,
    name: String,
    valueLiteral: String,
): String {
    if (name.isEmpty()) return text
    val literal = tomlLiteral(valueLiteral) ?: return text
    val document = try {
        Toml.parse(text)
    } catch (error: TomlParseException) {
        return text
    }

    val segments = section + name
    val newline = if (text.contains("\r\n")) "\r\n" else "\n"
    val line = "${encodeTomlKey(name)} = $literal"

    // A section is a section, not a value: refuse to write `custom = ...` over `[[bar.custom]]`,
    // and refuse to reach inside an array-of-tables, where one element has no name of its own.
    if (document.tables.any { it.path == segments }) return text
    if (document.tables.any { it.array && it.path == section }) return text

    val matches = document.entries.filter { entry ->
        entry.key == name && (entry.table?.path ?: emptyList()) == section
    }
    if (matches.isNotEmpty()) {
        val last = matches.last()
        var patched = text.substring(0, last.valueStart) + literal + text.substring(last.valueEnd)
        for (duplicate in matches.dropLast(1).asReversed()) {
            patched = removeEntryLine(patched, duplicate)
        }
        return patched
    }

    if (section.isEmpty()) {
        val lastTopLevel = document.entries.lastOrNull { it.table == null }
        if (lastTopLevel != null) return insertLine(text, afterLine(lastTopLevel.lineEnd, text), line, newline)
        val firstTable = document.tables.firstOrNull()
        if (firstTable != null) {
            return insertLine(text, firstTable.start, line + newline, newline)
        }
        return appendAtEnd(text, line, newline)
    }

    val table = document.tables.lastOrNull { !it.array && it.path == section }
    if (table != null) {
        val lastEntry = document.entries.lastOrNull { it.table?.id == table.id }
        val offset = if (lastEntry != null) afterLine(lastEntry.lineEnd, text) else table.end
        return insertLine(text, offset, line, newline)
    }
    return appendSection(text, section, line, newline)
}

/**
 * Removes all entries matching [section] and exact [name] from the file's text, preserving
 * surrounding comments, blank lines, and unrelated sections. Returns [text] unchanged when the
 * file has a syntax error or [section] names an array-of-tables.
 */
fun removeConfigEntry(text: String, section: List<String>, name: String): String {
    if (name.isEmpty()) return text
    val document = try {
        Toml.parse(text)
    } catch (error: TomlParseException) {
        return text
    }
    if (document.tables.any { it.array && it.path == section }) return text
    val matches = document.entries.filter { entry ->
        entry.key == name && (entry.table?.path ?: emptyList()) == section
    }
    if (matches.isEmpty()) return text
    var patched = text
    for (entry in matches.asReversed()) {
        patched = removeEntryLine(patched, entry)
    }
    return patched
}

/** Encodes a plain string as a TOML basic string literal so it never parses as a bool/number. */
fun quoteTomlStringLiteral(value: String): String = quoteLiteral(value)

private fun encodeTomlKey(name: String): String =
    if (name.isNotEmpty() && name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' }) {
        name
    } else {
        quoteLiteral(name)
    }

private fun removeEntryLine(text: String, entry: TomlEntry): String {
    val lineStart = lineStartFor(text, entry.keyStart)
    val lineEnd = afterLine(entry.lineEnd, text)
    return text.substring(0, lineStart) + text.substring(lineEnd)
}

private fun lineStartFor(text: String, offset: Int): Int {
    val previousNewline = text.lastIndexOf('\n', (offset - 1).coerceAtLeast(0))
    if (previousNewline >= 0) return previousNewline + 1
    return if (text.startsWith('\uFEFF') && offset > 0) 1 else 0
}

/** The offset of the line after [lineEnd], which points at the newline or at the end of the file. */
private fun afterLine(lineEnd: Int, text: String): Int =
    if (lineEnd < text.length) lineEnd + 1 else text.length

private fun insertLine(text: String, offset: Int, line: String, newline: String): String {
    val head = text.substring(0, offset)
    val tail = text.substring(offset)
    val prefix = if (head.isEmpty() || head.endsWith("\n")) "" else newline
    return head + prefix + line + newline + tail
}

private fun appendAtEnd(text: String, line: String, newline: String): String {
    if (text.isEmpty()) return line + newline
    val out = StringBuilder(text)
    if (!text.endsWith("\n")) out.append(newline)
    out.append(line).append(newline)
    return out.toString()
}

private fun appendSection(text: String, section: List<String>, line: String, newline: String): String {
    val out = StringBuilder(text)
    if (out.isNotEmpty() && !out.endsWith("\n")) out.append(newline)
    if (out.isNotEmpty() && !out.endsWith(newline + newline)) out.append(newline)
    out.append('[').append(section.joinToString(".")).append(']').append(newline)
    out.append(line).append(newline)
    return out.toString()
}

/**
 * The value as a single TOML literal, quoting a bare word so `always` becomes the string it means.
 *
 * The literal has to be exactly one value: a newline that starts a second setting, a table header,
 * or anything else after the value is refused rather than pasted into the file, so `config.set`
 * cannot leak a second edit through its value. A value that spans lines, such as a long array, is
 * kept whole. Null means the literal is unusable.
 */
private fun tomlLiteral(valueLiteral: String): String? {
    val trimmed = valueLiteral.trim()
    if (trimmed.isEmpty()) return null
    val prefix = "setting = "
    val source = prefix + trimmed
    val document = try {
        Toml.parse(source)
    } catch (error: TomlParseException) {
        return quoteLiteral(trimmed)
    }
    if (document.tables.isNotEmpty() || document.entries.size != 1) return null
    val entry = document.entries.single()
    if (!isTrivia(source, entry.valueEnd)) return null
    return trimmed.substring(entry.valueStart - prefix.length, entry.valueEnd - prefix.length)
}

/** Whether only spaces, newlines and comments follow [from]. */
private fun isTrivia(text: String, from: Int): Boolean {
    var index = from
    while (index < text.length) {
        when (text[index]) {
            ' ', '\t', '\r', '\n' -> index++
            '#' -> while (index < text.length && text[index] != '\n') index++
            else -> return false
        }
    }
    return true
}

private fun quoteLiteral(value: String): String = buildString {
    append('"')
    for (character in value) {
        when (character) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            else -> if (character < ' ') append("\\u%04x".format(character.code)) else append(character)
        }
    }
    append('"')
}
