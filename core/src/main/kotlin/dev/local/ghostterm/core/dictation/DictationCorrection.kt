package dev.local.ghostterm.core.dictation

import java.util.UUID

data class DictationDraft(
    val heard: String,
    val shown: String,
    val id: String = UUID.randomUUID().toString(),
)

data class DictationCorrection(
    val draft: DictationDraft,
    val inserted: String,
)

fun String.dictationSingleLine(): String = buildString(length) {
    for (character in this@dictationSingleLine.replace("\r\n", "\n")) {
        when (character) {
            '\r', '\n', '\t', '\u0085', '\u2028', '\u2029' -> append(' ')
            else -> if (!character.isISOControl()) append(character)
        }
    }
}
