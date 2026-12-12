package dev.local.ghostterm.runtime

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ReduxVocabularyTest {
    private val vocab = ReduxVocabulary(
        JSONObject(
            """{
              "added_tokens": [{"id": 3, "special": true}],
              "model": {"vocab": {
                "<|endoftext|>": 3, "▁git": 518, "▁status": 567,
                "<0xC3>": 450, "<0xA9>": 424, "▁caf": 720
              }}
            }""",
        ),
    )

    @Test fun dropsControlTokensAndRestoresSpaces() {
        assertEquals("git status", vocab.decode(intArrayOf(518, 567, 3)))
        assertEquals("", vocab.decode(intArrayOf(3)))
    }

    @Test fun joinsByteFallbackTokensBeforeUtf8Decoding() {
        assertEquals("café", vocab.decode(intArrayOf(720, 450, 424)))
    }
}
