package dev.local.ghostterm.runtime

import android.content.Context
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

/** Pinned Whistle weights released by Cactus Compute with the pinned runtime revision. */
private const val WHISTLE_WEIGHTS_BYTES = 16_919_407L
private const val WHISTLE_WEIGHTS_SHA256 = "b6e02f048568ac5d01a2042556c658061e699acbc0aa2a1439f52f3d461dffeb"
private const val WHISTLE_WEIGHTS_URL = "https://huggingface.co/Cactus-Compute/whistle/resolve/" +
    "88cb00eeb8928ddbcd410b491584f938ba030b07/whistle.cact"

/**
 * The JNI surface of the pinned Cactus runtime (cactus.h, revision d5ad8824).
 *
 * The declarations live here rather than in [Native] so the Whistle bridge owns its own symbol
 * names: `Java_dev_local_ghostterm_runtime_WhistleNative_*`. Both bridges end up in the same
 * `libghostterm.so`, loaded once by the process.
 */
internal object WhistleNative {
    init { System.loadLibrary("ghostterm") }

    /** Loads a `.cact` file. The runtime keeps the model in process-global state. */
    external fun open(path: String)

    /**
     * Transcribes mono 16 kHz float PCM and returns the runtime's JSON result. The C API
     * writes `{"text":...,"language":...}`; parsing belongs to [whistleTranscript].
     */
    external fun transcribe(pcm: FloatArray, samples: Int): ByteArray
}

/**
 * One process-global Cactus model.
 *
 * `cactus_load` has no matching unload in the pinned public API, and loading again would replace
 * the weights in place. The engine therefore opens once per process and stays resident after the
 * first take; [WhistleModel.setVisible] only prevents new inference. That keeps the background
 * path free of a reopen cost the C API cannot pay back with released memory.
 */
private object WhistleEngine {
    private val lock = Mutex()
    private var loadedPath: String? = null

    suspend fun preload(weights: File, ioDispatcher: CoroutineDispatcher, visible: () -> Boolean) {
        lock.withLock {
            if (visible()) openLocked(weights, ioDispatcher)
        }
    }

    suspend fun transcribe(
        weights: File,
        pcm: FloatArray,
        ioDispatcher: CoroutineDispatcher,
        visible: () -> Boolean,
    ): String = lock.withLock {
        if (!visible()) throw CancellationException("Dictation is no longer visible.")
        openLocked(weights, ioDispatcher)
        if (pcm.isEmpty()) return ""
        whistleTranscript(WhistleNative.transcribe(pcm, pcm.size).decodeToString())
    }

    /**
     * Loads a verified staging file. Installation calls this before the atomic rename, so a file
     * whose hash matches but which the runtime rejects never becomes a selectable model.
     */
    suspend fun validate(staged: File, ioDispatcher: CoroutineDispatcher) {
        // Always reload: a retry reuses the same staging path for different bytes.
        lock.withLock { load(staged, ioDispatcher) }
    }

    /** Records that the model just validated now lives at its activated path; no second read. */
    suspend fun activate(weights: File) {
        lock.withLock { loadedPath = weights.absolutePath }
    }

    private suspend fun openLocked(weights: File, ioDispatcher: CoroutineDispatcher) {
        if (loadedPath == weights.absolutePath) return
        load(weights, ioDispatcher)
    }

    private suspend fun load(weights: File, ioDispatcher: CoroutineDispatcher) {
        check(weights.isFile && weights.length() == WHISTLE_WEIGHTS_BYTES) {
            "Whistle is not installed."
        }
        withContext(ioDispatcher) { WhistleNative.open(weights.absolutePath) }
        loadedPath = weights.absolutePath
    }
}

/**
 * Reads the transcript out of the runtime's `{"text":"..."}` result. Older revisions may write
 * plain text, which is kept as-is; a malformed object yields no text rather than leaking JSON
 * into the terminal.
 */
internal fun whistleTranscript(json: String): String {
    val trimmed = json.trim()
    if (trimmed.isEmpty()) return ""
    if (!trimmed.startsWith("{")) return trimmed
    return try {
        val text = JSONObject(trimmed).opt("text")
        if (text is String) text else ""
    } catch (_: JSONException) {
        ""
    }
}

/**
 * Whistle is an optional second speech engine: a 16.9 MB `.cact` model run by the pinned Cactus
 * runtime compiled into `libghostterm.so`. The weights are the only download; the runtime is
 * verified at build time by `tools/prepare-native.py`.
 */
internal class WhistleModel(
    context: Context,
    scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    computeDispatcher: CoroutineDispatcher = ioDispatcher,
) : SingleFileModel(
    context, scope, ioDispatcher, computeDispatcher, "whistle", "Whistle", "whistle.cact",
    WHISTLE_WEIGHTS_BYTES, WHISTLE_WEIGHTS_SHA256, WHISTLE_WEIGHTS_URL,
) {
    override suspend fun validate(staged: File) = WhistleEngine.validate(staged, ioDispatcher)
    override suspend fun activate(weights: File) = WhistleEngine.activate(weights)

    override suspend fun preloadWeights() {
        WhistleEngine.preload(weights, ioDispatcher) { visible }
    }

    override suspend fun transcribe16k(samples: FloatArray): String =
        WhistleEngine.transcribe(weights, samples, ioDispatcher) { visible }
}
