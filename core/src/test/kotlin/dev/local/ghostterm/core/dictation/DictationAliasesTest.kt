package dev.local.ghostterm.core.dictation

import org.junit.Assert.assertEquals
import org.junit.Test

class DictationAliasesTest {
    @Test
    fun aliasesMatchWholePhrasesAndKeepTerminalSpelling() {
        val aliases = listOf(
            DictationAlias("cube control", "kubectl"),
            DictationAlias("cube control get", "kubectl get"),
            DictationAlias("kubectl", "replacement"),
            DictationAlias("home path", "\$HOME"),
        )
        assertEquals(
            "kubectl get pods. cube controller. kubectl, \$HOME.",
            applyDictationAliases("Cube   Control get pods. cube controller. cube control, home path.", aliases),
        )
    }

    @Test
    fun draftAndAliasTextRemainSingleLine() {
        assertEquals("printf hello world", "printf\r\nhello\tworld\u001b".dictationSingleLine())
        assertEquals("cube control", spokenPhrase("  Cube\tCONTROL\n"))
    }
}
