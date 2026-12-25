package dev.local.ghostterm.core.dictation

import java.util.Random
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.regex.Matcher
import java.util.regex.Pattern
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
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
    fun externalTextUsesTheReviewDraftRules() {
        val aliases = listOf(DictationAlias("cube control", "kubectl"))
        assertEquals("kubectl get pods", normalizeDictation("  Cube\nCONTROL\tget pods\u001b ", aliases))
        assertEquals("cube controller", normalizeDictation("cube controller", aliases))
        assertEquals("", normalizeDictation("  \n", emptyList()))
    }

    @Test
    fun draftAndAliasTextRemainSingleLine() {
        assertEquals("printf hello world", "printf\r\nhello\tworld\u001b".dictationSingleLine())
        assertEquals("cube control", spokenPhrase("  Cube\tCONTROL\n"))
    }

    @Test
    fun overlappingPrefixesBacktrackWhenLongerMatchHitsWordBoundary() {
        val aliases = listOf(
            DictationAlias("git", "GIT"),
            DictationAlias("git push", "GIT_PUSH"),
            DictationAlias("git push force", "GIT_PUSH_F"),
        )
        assertEquals("GIT_PUSH_F now", applyDictationAliases("git push force now", aliases))
        assertEquals("GIT_PUSH forcing", applyDictationAliases("git push forcing", aliases))
        assertEquals("GIT pusher", applyDictationAliases("git pusher", aliases))
        assertEquals("github", applyDictationAliases("github", aliases))
    }

    @Test
    fun unicodeBoundariesSpacesCaseFoldingAndSurrogatePairsMatchExactSemantics() {
        val aliases = listOf(
            DictationAlias("café", "coffee"),
            DictationAlias("über cool", "super"),
            DictationAlias("e\u0301clair", "pastry"),
            DictationAlias("hello", "hi"),
            DictationAlias("🚀 launch", "go"),
            DictationAlias("i\u0307stanbul", "IST"),
            DictationAlias("𐐨", "deseret"),
        )
        assertEquals("coffee", applyDictationAliases("CAFÉ", aliases))
        assertEquals("super", applyDictationAliases("ÜBER\u00A0\u2009\u3000COOL", aliases))
        assertEquals("pastry", applyDictationAliases("E\u0301CLAIR", aliases))
        // Combining mark after word prevents match (\p{M} is a word character).
        assertEquals("hello\u0301", applyDictationAliases("hello\u0301", aliases))
        assertEquals("go!", applyDictationAliases("🚀\u00A0LAUNCH!", aliases))
        assertEquals("IST", applyDictationAliases("\u0130STANBUL", aliases))
        // Non-BMP uppercase U+10400 folds to U+10428 (𐐨).
        assertEquals("deseret", applyDictationAliases("\uD801\uDC00", aliases))
    }

    @Test
    fun punctuationAliasesRespectWordLookaroundAndLiteralReplacements() {
        val aliases = listOf(
            DictationAlias("c++", "C++"),
            DictationAlias("++", "PLUS2"),
            DictationAlias("hello,", "HI_COMMA"),
            DictationAlias(".env", "DOTENV"),
            DictationAlias("--force", "-f"),
            DictationAlias("dollar", "\$1\\n"),
        )
        assertEquals("use (C++), -f DOTENV \$1\\n", applyDictationAliases("use (c++), --force .env dollar", aliases))
        assertEquals("c++x foo.env", applyDictationAliases("c++x foo.env", aliases))
        assertEquals("C++PLUS2", applyDictationAliases("c++++", aliases))
        assertEquals("HI_COMMA world", applyDictationAliases("hello, world", aliases))
        assertEquals("hello,world", applyDictationAliases("hello,world", aliases))
    }

    @Test
    fun duplicateAliasesUnnormalizedKeysEmptyInputsAndNoMatchFastPath() {
        val aliases = listOf(
            DictationAlias("foo", "first"),
            DictationAlias("foo", "second"),
            DictationAlias("UNNORMALIZED", "ignored"),
            DictationAlias("", "ignored"),
        )
        assertEquals("second UNNORMALIZED", applyDictationAliases("foo UNNORMALIZED", aliases))
        assertEquals("", applyDictationAliases("", aliases))
        val untouched = "no alias appears here"
        assertSame(untouched, applyDictationAliases(untouched, aliases))
    }

    @Test
    fun cacheDetectsInPlaceMutationOfMutableAliasList() {
        val mutable = mutableListOf(DictationAlias("alpha", "ONE"))
        assertEquals("ONE", applyDictationAliases("alpha", mutable))
        mutable[0] = DictationAlias("alpha", "TWO")
        assertEquals("TWO", applyDictationAliases("alpha", mutable))
        mutable.add(DictationAlias("beta", "THREE"))
        assertEquals("TWO THREE", applyDictationAliases("alpha beta", mutable))
    }

    @Test
    fun differentialFuzzMatchesReferenceRegexAcrossUnicodeAndPunctuation() {
        val rng = Random(2026L)
        val poolAliases = listOf(
            DictationAlias("git", "GIT"),
            DictationAlias("git push", "GIT_PUSH"),
            DictationAlias("git push force", "GIT_PUSH_F"),
            DictationAlias("c++", "CPP"),
            DictationAlias("++", "PLUS2"),
            DictationAlias("hello,", "HI_COMMA"),
            DictationAlias("hello", "HI"),
            DictationAlias(".env", "DOTENV"),
            DictationAlias("--force", "FLAG_F"),
            DictationAlias("café", "COFFEE"),
            DictationAlias("über cool", "SUPER"),
            DictationAlias("e\u0301clair", "PASTRY"),
            DictationAlias("🚀 launch", "GO"),
            DictationAlias("home path", "\$HOME"),
            DictationAlias("4 on 2.5", "PHONON"),
            DictationAlias("a", "SINGLE_A"),
        )
        val tokens = arrayOf(
            "git", "GIT", "push", "PUSH", "force", "forcing", "c++", "C++", "++",
            "hello", "HELLO", "hello,", "hello!", ".env", "foo.env", "--force",
            "café", "CAFÉ", "über", "ÜBER", "cool", "e\u0301clair", "E\u0301CLAIR",
            "e\u0301", "🚀", "launch", "LAUNCH", "home", "path", "4", "on", "2.5",
            "a", "A", "a\u0301", "_git", "git_", "word", "123", "(", ")", ",", ".", "!",
        )
        val seps = arrayOf("", " ", "  ", "\u00A0", "\t", "\u2009", "\u3000", ",", ".", "!", "(", ")", "_")
        repeat(1_500) { caseIndex ->
            val subset = poolAliases.filter { rng.nextInt(3) != 0 }.ifEmpty { poolAliases.take(3) }
            val input = buildString {
                repeat(rng.nextInt(16)) {
                    append(seps[rng.nextInt(seps.size)])
                    append(tokens[rng.nextInt(tokens.size)])
                }
                if (rng.nextBoolean()) append(seps[rng.nextInt(seps.size)])
            }
            val expected = referenceRegexAliases(input, subset)
            val actual = applyDictationAliases(input, subset)
            assertEquals("Mismatch at case $caseIndex for input=[$input]", expected, actual)
        }
    }

    @Test
    fun hugeInputAndConcurrentCallsWithMultipleAliasListsRemainConsistent() {
        val largeAliases = (0 until 500).map { i -> DictationAlias("phrase alpha $i", "R$i") }
        val alternateAliases = (0 until 500).map { i -> DictationAlias("phrase alpha $i", "A$i") }
        val hugeInput = (0 until 2_000).joinToString(" ") { i ->
            if (i % 20 == 0) "PHRASE   ALPHA ${i % 500}" else "word$i"
        }
        val expectedLarge = referenceRegexAliases(hugeInput, largeAliases)
        val expectedAlternate = referenceRegexAliases(hugeInput, alternateAliases)
        assertEquals(expectedLarge, applyDictationAliases(hugeInput, largeAliases))
        assertEquals(expectedAlternate, applyDictationAliases(hugeInput, alternateAliases))

        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (0 until 4).map { tid ->
                Callable {
                    repeat(25) { iter ->
                        val useLarge = (tid + iter) % 2 == 0
                        val aliases = if (useLarge) largeAliases else alternateAliases
                        val expected = if (useLarge) expectedLarge else expectedAlternate
                        assertEquals(expected, applyDictationAliases(hugeInput, aliases))
                    }
                }
            }
            for (future in pool.invokeAll(tasks)) future.get()
        } finally {
            pool.shutdownNow()
        }
    }

    private fun referenceRegexAliases(text: String, aliases: List<DictationAlias>): String {
        if (aliases.isEmpty()) return text
        val replacements = aliases.associate { it.phrase to it.replacement }
        val phraseSpace = "[\\p{Z}\\s]+"
        val wordChar = "[\\p{L}\\p{M}\\p{N}_]"
        val phrases = replacements.keys.sortedByDescending(String::length).joinToString("|") { phrase ->
            phrase.split(' ').joinToString(phraseSpace, transform = Regex::escape)
        }
        val pattern = Pattern.compile(
            "(?<!$wordChar)(?:$phrases)(?!$wordChar)",
            Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE,
        )
        val matcher = pattern.matcher(text)
        val sb = StringBuffer()
        while (matcher.find()) {
            val matched = matcher.group()
            val replacement = replacements[spokenPhrase(matched)] ?: matched
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement))
        }
        matcher.appendTail(sb)
        return sb.toString()
    }
}
