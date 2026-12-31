package dev.local.ghostterm.runtime

import org.json.JSONArray

/** A commit consumes the previous hypothesis. A partial replaces only the uncommitted text. */
internal class TinyAsrPreview {
    private val committed = StringBuilder()
    private var last = ""

    fun update(bytes: ByteArray): String? {
        val events = JSONArray(bytes.decodeToString())
        var snapshot: String? = null
        for (index in 0 until events.length()) {
            val event = events.getJSONObject(index)
            when (event.getString("type")) {
                "commit", "replace" -> {
                    if (event.getString("type") == "replace") committed.clear()
                    committed.appendWords(event.getJSONArray("words"))
                    snapshot = committed.toString()
                }
                "partial" -> snapshot = buildString {
                    append(committed)
                    appendWords(event.getJSONArray("open"))
                    appendWords(event.getJSONArray("tail"))
                }
            }
        }
        return snapshot?.takeUnless { it == last }?.also { last = it }
    }
}

internal fun tinyAsrText(bytes: ByteArray): String = buildString {
    appendWords(JSONArray(bytes.decodeToString()))
}

private fun StringBuilder.appendWords(words: JSONArray) {
    for (index in 0 until words.length()) {
        val word = words.getJSONObject(index)
        val text = word.getString("text")
        if (text.isEmpty()) continue
        if (isNotEmpty() && !word.optBoolean("join")) append(' ')
        append(text)
    }
}
