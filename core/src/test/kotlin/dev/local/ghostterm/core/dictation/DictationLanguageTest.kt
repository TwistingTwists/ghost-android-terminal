package dev.local.ghostterm.core.dictation

import org.junit.Assert.assertEquals
import org.junit.Test

class DictationLanguageTest {
    @Test
    fun defaultsToEnglishWhenUnsetOrUnknown() {
        assertEquals(DictationLanguage.English, resolveDictationLanguage(null))
        assertEquals(DictationLanguage.English, resolveDictationLanguage(""))
        assertEquals(DictationLanguage.English, resolveDictationLanguage("fr"))
    }

    @Test
    fun resolvesSavedEnglishAndAutoCaseInsensitively() {
        assertEquals(DictationLanguage.English, resolveDictationLanguage("en"))
        assertEquals(DictationLanguage.English, resolveDictationLanguage(" EN "))
        assertEquals(DictationLanguage.Auto, resolveDictationLanguage("auto"))
        assertEquals(DictationLanguage.Auto, resolveDictationLanguage(" AUTO "))
    }
}
