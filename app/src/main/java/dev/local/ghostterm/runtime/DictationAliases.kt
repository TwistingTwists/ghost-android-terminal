package dev.local.ghostterm.runtime

import java.util.Locale

internal data class DictationAlias(val phrase: String, val replacement: String)

private val phraseSpace = Regex("[\\p{Z}\\s]+")
private const val WORD_CHARACTER = "[\\p{L}\\p{M}\\p{N}_]"

internal fun spokenPhrase(text: String): String =
    text.dictationSingleLine().trim().replace(phraseSpace, " ").lowercase(Locale.ROOT)

internal fun applyDictationAliases(text: String, aliases: List<DictationAlias>): String {
    if (aliases.isEmpty()) return text
    val replacements = aliases.associate { it.phrase to it.replacement }
    val phrases = replacements.keys.sortedByDescending(String::length).joinToString("|") { phrase ->
        phrase.split(' ').joinToString(phraseSpace.pattern, transform = Regex::escape)
    }
    val pattern = Regex("(?<!$WORD_CHARACTER)(?:$phrases)(?!$WORD_CHARACTER)", RegexOption.IGNORE_CASE)
    return pattern.replace(text) { match -> replacements[spokenPhrase(match.value)] ?: match.value }
}
