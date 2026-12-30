package dev.local.ghostterm.runtime

import java.io.ByteArrayOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ReduxVocabularyTest {
    private val sampleJson = """{
      "added_tokens": [{"id": 3, "special": true}],
      "model": {"vocab": {
        "<|endoftext|>": 3, "▁git": 518, "▁status": 567,
        "<0xC3>": 450, "<0xA9>": 424, "▁caf": 720
      }}
    }"""

    private val vocab = ReduxVocabulary(sampleJson)

    @Test
    fun dropsControlTokensAndRestoresSpaces() {
        assertEquals("git status", vocab.decode(intArrayOf(518, 567, 3)))
        assertEquals("", vocab.decode(intArrayOf(3)))
    }

    @Test
    fun joinsByteFallbackTokensBeforeUtf8Decoding() {
        assertEquals("café", vocab.decode(intArrayOf(720, 450, 424)))
    }

    @Test
    fun matchesReferenceJsonObjectAcrossEscapesByteTokensMergesAndKeyOrder() {
        val fixture = buildString {
            append('{')
            append("\"version\":\"1.0\",")
            append("\"normalizer\":{\"type\":\"Sequence\",\"normalizers\":[{\"type\":\"NFKC\"},null,true,false,-12.5e+2]},")
            append("\"model\":{")
            append("\"type\":\"BPE\",")
            append("\"merges\":[")
            repeat(500) { i ->
                if (i > 0) append(',')
                append("[\"a\\t$i\",\"b\\\"$i\"]")
            }
            append("],")
            append("\"vocab\":{")
            append("\"<|bos|>\":0,")
            append("\"<|eos|>\":1,")
            append("\"<|pad|>\":2,")
            append("\"▁quote\\\"slash\\\\fwd\\/\":10,")
            append("\"▁ctrl\\b\\f\\n\\r\\t\":11,")
            append("\"▁unicode\\u00e9\\u2581space\":12,")
            append("\"▁emoji\\uD83D\\uDE00raw😀\":13,")
            append("\"▁café日本語العربية\":14,")
            append("\"<0x00>\":20,")
            append("\"<0x0a>\":21,")
            append("\"<0xc3>\":22,")
            append("\"<0xA9>\":23,")
            append("\"<0xFF>\":24,")
            // Near-misses that must NOT match <0xHH>
            append("\"<0xGG>\":30,")
            append("\"<0x1>\":31,")
            append("\"<0x123>\":32,")
            append("\"<0XFF>\":33")
            append("},")
            append("\"dropout\":null")
            append("},")
            // Place added_tokens AFTER model to verify order-independence
            append("\"added_tokens\":[")
            append("{\"id\":0,\"content\":\"<|bos|>\",\"special\":true,\"single_word\":false},")
            append("{\"id\":1,\"content\":\"<|eos|>\",\"special\":true},")
            append("{\"id\":2,\"content\":\"<|pad|>\",\"special\":false},")
            append("{\"id\":10,\"content\":\"not-special\",\"special\":false}")
            append("]")
            append('}')
        }

        val reference = ReferenceReduxVocabulary(JSONObject(fixture))
        val scanned = ReduxVocabulary(fixture.encodeToByteArray())

        val allIds = intArrayOf(0, 1, 2, 10, 11, 12, 13, 14, 20, 21, 22, 23, 24, 30, 31, 32, 33)
        for (id in allIds) {
            assertEquals("Mismatch on single token $id", reference.decode(intArrayOf(id)), scanned.decode(intArrayOf(id)))
        }
        val combined = intArrayOf(0, 10, 11, 12, 13, 14, 22, 23, 30, 31, 32, 33, 2, 1)
        assertEquals(reference.decode(combined), scanned.decode(combined))
    }

    @Test
    fun rejectsMalformedOrIncompleteTokenizerJson() {
        val badInputs = listOf(
            "",
            "{}",
            """{"added_tokens":[]}""",
            """{"model":{"vocab":{}}}""",
            """{"added_tokens":[],"model":{}}""",
            """{"added_tokens":[{"id":1}],"model":{"vocab":{}}}""",
            """{"added_tokens":[{"special":true}],"model":{"vocab":{}}}""",
            """{"added_tokens":[{"id":"1","special":true}],"model":{"vocab":{}}}""",
            """{"added_tokens":[],"model":{"vocab":{"a":16384}}}""",
            """{"added_tokens":[],"model":{"vocab":{"a":-1}}}""",
            """{"added_tokens":[],"model":{"vocab":{"a":1,}}}""",
            """{"added_tokens":[],"model":{"vocab":{"a":1}}} trailing""",
            """{"added_tokens":[],"model":{"vocab":{"bad\escape":1}}}""",
            "{\"added_tokens\":[],\"model\":{\"vocab\":{\"raw\nnewline\":1}}}",
            """{"added_tokens":[],"model":{"vocab":{"\u123":1}}}""",
            """{"added_tokens":[],"model":{"vocab":{"a":1""",
            """{"added_tokens":[],"extra":${"[".repeat(140)}${"]".repeat(140)},"model":{"vocab":{}}}""",
        )
        for (bad in badInputs) {
            assertThrows("Expected rejection for: $bad", IllegalArgumentException::class.java) {
                ReduxVocabulary(bad)
            }
        }
    }

    private class ReferenceReduxVocabulary(tokenizer: JSONObject) {
        private val pieces = arrayOfNulls<ByteArray>(16_384)

        init {
            val vocab = tokenizer.getJSONObject("model").getJSONObject("vocab")
            val added = tokenizer.getJSONArray("added_tokens")
            val special = (0 until added.length()).mapNotNull { index ->
                val entry = added.getJSONObject(index)
                entry.getInt("id").takeIf { entry.getBoolean("special") }
            }.toSet()
            val byteToken = Regex("<0x([0-9A-Fa-f]{2})>")
            for (piece in vocab.keys()) {
                val id = vocab.getInt(piece)
                val hex = byteToken.matchEntire(piece)?.groupValues?.get(1)
                pieces[id] = when {
                    id in special -> byteArrayOf()
                    hex != null -> byteArrayOf(hex.toInt(16).toByte())
                    else -> piece.replace('▁', ' ').encodeToByteArray()
                }
            }
        }

        fun decode(tokens: IntArray): String {
            val text = ByteArrayOutputStream()
            for (token in tokens) text.write(checkNotNull(pieces[token]))
            return text.toByteArray().decodeToString().trim()
        }
    }
}
