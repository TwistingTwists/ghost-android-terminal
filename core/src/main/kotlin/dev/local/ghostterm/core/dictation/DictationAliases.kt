package dev.local.ghostterm.core.dictation

import java.util.Locale

data class DictationAlias(val phrase: String, val replacement: String)

private val phraseSpace = Regex("[\\p{Z}\\s]+")
private const val ALIAS_CACHE_LIMIT = 4
private const val ASCII_LIMIT = 128
private const val TURKISH_CAPITAL_I_DOT = 0x0130
private const val COMBINING_DOT_ABOVE = 0x0307

fun spokenPhrase(text: String): String =
    text.dictationSingleLine().trim().replace(phraseSpace, " ").lowercase(Locale.ROOT)

fun normalizeDictation(text: String, aliases: List<DictationAlias>): String =
    applyDictationAliases(text.dictationSingleLine().trim(), aliases)

internal fun applyDictationAliases(text: String, aliases: List<DictationAlias>): String {
    if (aliases.isEmpty() || text.isEmpty()) return text
    return AliasMatcherCache.forAliases(aliases).apply(text)
}

/**
 * Lock-free bounded cache of compiled [AliasMatcher] instances keyed by immutable alias snapshots.
 * Reads never block; callers mutating a list passed earlier still trigger recompilation because
 * entries retain a defensive copy.
 */
private object AliasMatcherCache {
    private class Entry(val aliases: List<DictationAlias>, val matcher: AliasMatcher)

    @Volatile
    private var entries: Array<Entry> = emptyArray()

    fun forAliases(aliases: List<DictationAlias>): AliasMatcher {
        for (entry in entries) {
            if (entry.aliases == aliases) return entry.matcher
        }
        val snapshot = aliases.toList()
        val matcher = AliasMatcher.compile(snapshot)
        synchronized(this) {
            val latest = entries
            for (entry in latest) {
                if (entry.aliases == snapshot) return entry.matcher
            }
            val keep = minOf(latest.size, ALIAS_CACHE_LIMIT - 1)
            entries = Array(keep + 1) { index ->
                if (index == 0) Entry(snapshot, matcher) else latest[index - 1]
            }
        }
        return matcher
    }
}

/**
 * Compiled code-point trie for whole-phrase alias substitution.
 *
 * Preserves Unicode word boundaries (`[\p{L}\p{M}\p{N}_]`), Unicode whitespace runs
 * (`[\p{Z}\s]+`), locale-independent case folding, longest-match preference for overlapping
 * prefixes, and non-BMP surrogate pairs without compiling a multi-branch regex per utterance.
 */
private class AliasMatcher private constructor(
    private val rootAscii: Array<TrieNode?>,
    private val rootOther: TrieNode,
    private val hasPhrases: Boolean,
) {
    private class TrieNode {
        var space: TrieNode? = null
        var replacement: String? = null
        private var singleKey: Int = NO_KEY
        private var singleChild: TrieNode? = null
        private var keys: IntArray? = null
        private var children: Array<TrieNode?>? = null
        private var size: Int = 0

        fun child(codePoint: Int): TrieNode? {
            if (singleKey != NO_KEY) return if (codePoint == singleKey) singleChild else null
            val keyArray = keys ?: return null
            val childArray = children ?: return null
            val count = size
            if (count <= LINEAR_SCAN_LIMIT) {
                for (i in 0 until count) {
                    if (keyArray[i] == codePoint) return childArray[i]
                }
                return null
            }
            val index = binarySearch(keyArray, count, codePoint)
            return if (index >= 0) childArray[index] else null
        }

        fun getOrPut(codePoint: Int): TrieNode {
            if (singleKey == NO_KEY && keys == null) {
                val created = TrieNode()
                singleKey = codePoint
                singleChild = created
                size = 1
                return created
            }
            if (singleKey != NO_KEY) {
                val existingChild = requireNotNull(singleChild)
                if (codePoint == singleKey) return existingChild
                val existingKey = singleKey
                singleKey = NO_KEY
                singleChild = null
                val newKeys = IntArray(4)
                val newChildren = arrayOfNulls<TrieNode>(4)
                val created = TrieNode()
                if (codePoint < existingKey) {
                    newKeys[0] = codePoint
                    newChildren[0] = created
                    newKeys[1] = existingKey
                    newChildren[1] = existingChild
                } else {
                    newKeys[0] = existingKey
                    newChildren[0] = existingChild
                    newKeys[1] = codePoint
                    newChildren[1] = created
                }
                keys = newKeys
                children = newChildren
                size = 2
                return created
            }
            var keyArray = requireNotNull(keys)
            var childArray = requireNotNull(children)
            val index = binarySearch(keyArray, size, codePoint)
            if (index >= 0) return requireNotNull(childArray[index])
            val insertAt = -(index + 1)
            if (size == keyArray.size) {
                val nextCapacity = keyArray.size * 2
                keyArray = keyArray.copyOf(nextCapacity)
                childArray = childArray.copyOf(nextCapacity)
                keys = keyArray
                children = childArray
            }
            val tail = size - insertAt
            if (tail > 0) {
                System.arraycopy(keyArray, insertAt, keyArray, insertAt + 1, tail)
                System.arraycopy(childArray, insertAt, childArray, insertAt + 1, tail)
            }
            val created = TrieNode()
            keyArray[insertAt] = codePoint
            childArray[insertAt] = created
            size++
            return created
        }

        private companion object {
            const val NO_KEY = -1
            const val LINEAR_SCAN_LIMIT = 8

            fun binarySearch(array: IntArray, count: Int, target: Int): Int {
                var low = 0
                var high = count - 1
                while (low <= high) {
                    val mid = (low + high) ushr 1
                    val value = array[mid]
                    when {
                        value < target -> low = mid + 1
                        value > target -> high = mid - 1
                        else -> return mid
                    }
                }
                return -(low + 1)
            }
        }
    }

    private class Match(val end: Int, val replacement: String)

    fun apply(text: String): String {
        if (!hasPhrases || text.isEmpty()) return text
        val length = text.length
        var output: StringBuilder? = null
        var copyFrom = 0
        var i = 0
        var prevIsWord = false

        while (i < length) {
            val cp = text.codePointAt(i)
            val step = Character.charCount(cp)
            val match = if (!prevIsWord) matchAt(text, i + step, stepRoot(cp)) else null
            if (match != null) {
                val builder = output ?: StringBuilder(length).also { output = it }
                builder.append(text, copyFrom, i)
                builder.append(match.replacement)
                copyFrom = match.end
                prevIsWord = isWordCodePoint(text.codePointBefore(match.end))
                i = match.end
                continue
            }
            prevIsWord = isWordCodePoint(cp)
            i += step
        }

        val builder = output ?: return text
        if (copyFrom < length) builder.append(text, copyFrom, length)
        return builder.toString()
    }

    private fun matchAt(text: String, afterFirst: Int, firstNode: TrieNode?): Match? {
        var node = firstNode ?: return null
        val length = text.length
        var pos = afterFirst
        var bestEnd = -1
        var bestReplacement: String? = null

        while (true) {
            val replacement = node.replacement
            if (replacement != null && (pos == length || !isWordCodePoint(text.codePointAt(pos)))) {
                bestEnd = pos
                bestReplacement = replacement
            }
            if (pos >= length) break
            val nextCp = text.codePointAt(pos)
            val nextStep = Character.charCount(nextCp)
            if (isPhraseSpaceCodePoint(nextCp)) {
                node = node.space ?: break
                pos = skipPhraseSpaces(text, pos + nextStep)
            } else {
                node = stepChild(node, nextCp) ?: break
                pos += nextStep
            }
        }
        return bestReplacement?.let { Match(bestEnd, it) }
    }

    private fun skipPhraseSpaces(text: String, start: Int): Int {
        var pos = start
        val length = text.length
        while (pos < length) {
            val cp = text.codePointAt(pos)
            if (!isPhraseSpaceCodePoint(cp)) break
            pos += Character.charCount(cp)
        }
        return pos
    }

    private fun stepRoot(cp: Int): TrieNode? {
        if (cp < ASCII_LIMIT) {
            val folded = if (cp in 'A'.code..'Z'.code) cp or 0x20 else cp
            return rootAscii[folded]
        }
        if (cp == TURKISH_CAPITAL_I_DOT) {
            return rootAscii['i'.code]?.child(COMBINING_DOT_ABOVE)
        }
        val folded = Character.toLowerCase(cp)
        return if (folded < ASCII_LIMIT) rootAscii[folded] else rootOther.child(folded)
    }

    private fun stepChild(node: TrieNode, cp: Int): TrieNode? {
        if (cp < ASCII_LIMIT) {
            val folded = if (cp in 'A'.code..'Z'.code) cp or 0x20 else cp
            return node.child(folded)
        }
        if (cp == TURKISH_CAPITAL_I_DOT) {
            return node.child('i'.code)?.child(COMBINING_DOT_ABOVE)
        }
        return node.child(Character.toLowerCase(cp))
    }

    companion object {
        fun compile(aliases: List<DictationAlias>): AliasMatcher {
            val replacements = LinkedHashMap<String, String>(aliases.size)
            for (alias in aliases) {
                replacements[alias.phrase] = alias.replacement
            }
            val rootAscii = arrayOfNulls<TrieNode>(ASCII_LIMIT)
            val rootOther = TrieNode()
            var hasPhrases = false
            for ((phrase, replacement) in replacements) {
                if (phrase.isEmpty() || phrase != spokenPhrase(phrase)) continue
                var node: TrieNode? = null
                var i = 0
                while (i < phrase.length) {
                    val cp = phrase.codePointAt(i)
                    i += Character.charCount(cp)
                    node = when {
                        node == null -> if (cp < ASCII_LIMIT) {
                            rootAscii[cp] ?: TrieNode().also { rootAscii[cp] = it }
                        } else {
                            rootOther.getOrPut(cp)
                        }
                        cp == ' '.code -> node.space ?: TrieNode().also { node.space = it }
                        else -> node.getOrPut(cp)
                    }
                }
                if (node != null) {
                    node.replacement = replacement
                    hasPhrases = true
                }
            }
            return AliasMatcher(rootAscii, rootOther, hasPhrases)
        }
    }
}

private fun isWordCodePoint(cp: Int): Boolean {
    if (cp < ASCII_LIMIT) {
        return cp in 'a'.code..'z'.code ||
            cp in 'A'.code..'Z'.code ||
            cp in '0'.code..'9'.code ||
            cp == '_'.code
    }
    return when (Character.getType(cp)) {
        Character.UPPERCASE_LETTER.toInt(),
        Character.LOWERCASE_LETTER.toInt(),
        Character.TITLECASE_LETTER.toInt(),
        Character.MODIFIER_LETTER.toInt(),
        Character.OTHER_LETTER.toInt(),
        Character.NON_SPACING_MARK.toInt(),
        Character.ENCLOSING_MARK.toInt(),
        Character.COMBINING_SPACING_MARK.toInt(),
        Character.DECIMAL_DIGIT_NUMBER.toInt(),
        Character.LETTER_NUMBER.toInt(),
        Character.OTHER_NUMBER.toInt() -> true
        else -> false
    }
}

private fun isPhraseSpaceCodePoint(cp: Int): Boolean {
    if (cp < ASCII_LIMIT) {
        return cp == ' '.code ||
            cp == '\t'.code ||
            cp == '\n'.code ||
            cp == '\r'.code ||
            cp == '\u000B'.code ||
            cp == '\u000C'.code
    }
    val type = Character.getType(cp)
    return type == Character.SPACE_SEPARATOR.toInt() ||
        type == Character.LINE_SEPARATOR.toInt() ||
        type == Character.PARAGRAPH_SEPARATOR.toInt()
}
