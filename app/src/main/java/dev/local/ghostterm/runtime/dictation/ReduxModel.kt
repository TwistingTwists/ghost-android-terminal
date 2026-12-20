package dev.local.ghostterm.runtime

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

private const val MODEL_URL = "https://huggingface.co/d-s-b/cohere-nano-redux-1.58bit/resolve/" +
    "2631330c1dadf86fe153a32ca801e7b550dda504/cohere-nano-redux.bin"
private const val MODEL_HASH = "63585974246d9884d0b9a278f1b029e6545144af63441b7d3473ea9069ca532c"

internal object ReduxNative {
    init { System.loadLibrary("redux_dotprod") }
    external fun transcribe(path: String, pcm: FloatArray): IntArray
}

/** The pinned tokenizer uses SentencePiece space markers and UTF-8 byte fallback. */
internal class ReduxVocabulary(tokenizer: JSONObject) {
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

// CNRD v1 has the tokenizer immediately after the 906 tensor descriptors.
// These offsets apply only to the file verified against MODEL_HASH.
private fun vocabulary(file: File): ReduxVocabulary {
    val json = ByteArray(1_816_684)
    RandomAccessFile(file, "r").use {
        it.seek(108_992)
        it.readFully(json)
    }
    return ReduxVocabulary(JSONObject(json.decodeToString()))
}

internal class ReduxModel(
    context: Context,
    scope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
) : SingleFileModel(
    context, scope, ioDispatcher, "cohere-nano-redux", "Cohere Nano Redux", "cohere-nano-redux.bin",
    175_184_448L, MODEL_HASH, MODEL_URL,
) {
    private val lock = Mutex()
    private val tokenizer by lazy { vocabulary(weights) }

    override suspend fun validate(staged: File) {
        vocabulary(staged)
    }

    override suspend fun preloadWeights() {
        tokenizer
    }

    // Native weights are mapped only for the duration of a chunk.
    override suspend fun transcribe16k(samples: FloatArray): String = lock.withLock {
        if (!visible) throw CancellationException("Dictation is no longer visible.")
        tokenizer.decode(ReduxNative.transcribe(weights.absolutePath, samples))
    }
}
