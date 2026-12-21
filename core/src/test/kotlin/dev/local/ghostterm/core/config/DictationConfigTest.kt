package dev.local.ghostterm.core.config

import dev.local.ghostterm.core.dictation.DictationAlias
import dev.local.ghostterm.core.dictation.DictationLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationConfigTest {
    @Test
    fun parsesValidLanguageAndAliasesAndRoundTrips() {
        val input = """
            version = 1

            [dictation]
            language = "en"

            [dictation.aliases]
            "cube control" = "kubectl"
            "4 on 2.5" = "Phonon 2.5"
            "post gres" = "PostgreSQL"
        """.trimIndent()

        val result = parseDictationConfig(input)
        assertTrue(result.valid)
        assertEquals(DictationLanguage.English, result.config.language)
        assertEquals(
            listOf(
                DictationAlias("4 on 2.5", "Phonon 2.5"),
                DictationAlias("cube control", "kubectl"),
                DictationAlias("post gres", "PostgreSQL"),
            ),
            result.config.aliases,
        )

        val formatted = formatDictationConfig(result.config)
        val reparsed = parseDictationConfig(formatted)
        assertTrue(reparsed.valid)
        assertEquals(result.config, reparsed.config)
    }

    @Test
    fun rejectsDuplicateNormalizedPhrasesWithLineNumbers() {
        val input = """
            version = 1

            [dictation.aliases]
            "Cube Control" = "kubectl"
            "cube   control" = "kubectl"
        """.trimIndent()

        val result = parseDictationConfig(input)
        assertFalse(result.valid)
        assertEquals(1, result.errors.size)
        assertEquals(5, result.errors.first().line)
        assertTrue(result.errors.first().message.contains("line 4"))
    }

    @Test
    fun rejectsUnsupportedLanguageOrMissingVersion() {
        val missingVersion = parseDictationConfig("[dictation]\nlanguage = \"en\"\n")
        assertFalse(missingVersion.valid)

        val badLanguage = parseDictationConfig("version = 1\n[dictation]\nlanguage = \"fr\"\n")
        assertFalse(badLanguage.valid)
        assertEquals(3, badLanguage.errors.first().line)

        val dupVersion = parseDictationConfig("version = 1\nversion = 1\n")
        assertFalse(dupVersion.valid)
        assertEquals(2, dupVersion.errors.first().line)

        val dupLanguage = parseDictationConfig("version = 1\n[dictation]\nlanguage = \"en\"\nlanguage = \"auto\"\n")
        assertFalse(dupLanguage.valid)
        assertEquals(4, dupLanguage.errors.first().line)
    }

    @Test
    fun warnsOnUnknownFieldsAndEmptyUnknownSectionsWithoutBlockingActivation() {
        val input = """
            version = 1
            [unknown_empty]
            [dictation]
            language = "auto"
            future_flag = true
            [dictation.aliases]
            "tomal" = "TOML"
        """.trimIndent()

        val result = parseDictationConfig(input)
        assertTrue(result.valid)
        assertEquals(DictationLanguage.Auto, result.config.language)
        assertEquals(2, result.warnings.size)
        assertEquals(listOf(DictationAlias("tomal", "TOML")), result.config.aliases)
    }
}
