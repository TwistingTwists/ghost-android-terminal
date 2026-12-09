package dev.local.ghostterm.core.dictation

import java.util.UUID

data class DictationDraft(
    val heard: String,
    val shown: String,
    val id: String = UUID.randomUUID().toString(),
)

enum class DictationAction { Insert, Discard }

/** One finished recording: what it heard, what it inserted, and where its audio is kept. */
data class DictationCorrection(
    val draft: DictationDraft,
    val inserted: String?,
    val action: DictationAction = DictationAction.Insert,
    val audio: AudioCapture? = null,
)

fun String.dictationSingleLine(): String = buildString(length) {
    for (character in this@dictationSingleLine.replace("\r\n", "\n")) {
        when (character) {
            '\r', '\n', '\t', '\u0085', '\u2028', '\u2029' -> append(' ')
            else -> if (!character.isISOControl()) append(character)
        }
    }
}
