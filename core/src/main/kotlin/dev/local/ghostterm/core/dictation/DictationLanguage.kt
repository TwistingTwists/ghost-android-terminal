package dev.local.ghostterm.core.dictation

import java.util.Locale

/** Decoding language mode for Phonon 2.5. */
enum class DictationLanguage(val configName: String) {
    English("en"),
    Auto("auto"),
}

/** Resolves a saved language value, defaulting to [DictationLanguage.English]. */
fun resolveDictationLanguage(saved: String?): DictationLanguage =
    when (saved?.trim()?.lowercase(Locale.ROOT)) {
        DictationLanguage.Auto.configName -> DictationLanguage.Auto
        else -> DictationLanguage.English
    }
