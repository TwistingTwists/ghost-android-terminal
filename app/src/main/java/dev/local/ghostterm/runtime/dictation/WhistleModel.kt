package dev.local.ghostterm.runtime

import android.content.Context
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

    suspend fun preload(weights: File, visible: () -> Boolean) {
        lock.withLock {
            if (visible()) openLocked(weights)
        }
    }

    suspend fun transcribe(weights: File, pcm: FloatArray, visible: () -> Boolean): String =
        lock.withLock {
            if (!visible()) throw CancellationException("Dictation is no longer visible.")
            openLocked(weights)
            if (pcm.isEmpty()) return ""
            whistleTranscript(WhistleNative.transcribe(pcm, pcm.size).decodeToString())
        }

    /**
     * Loads a verified staging file. Installation calls this before the atomic rename, so a file
     * whose hash matches but which the runtime rejects never becomes a selectable model.
     */
    suspend fun validate(staged: File) {
        // Always reload: a retry reuses the same staging path for different bytes.
        lock.withLock { load(staged) }
    }

    /** Records that the model just validated now lives at its activated path; no second read. */
    suspend fun activate(weights: File) {
        lock.withLock { loadedPath = weights.absolutePath }
    }

    private suspend fun openLocked(weights: File) {
        if (loadedPath == weights.absolutePath) return
        load(weights)
    }

    private suspend fun load(weights: File) {
        check(weights.isFile && weights.length() == WHISTLE_WEIGHTS_BYTES) {
            "Whistle is not installed."
        }
        withContext(Dispatchers.IO) { WhistleNative.open(weights.absolutePath) }
        loadedPath = weights.absolutePath
    }
}

/**
 * Turns captured 16-bit PCM at any microphone rate into the 16 kHz float samples the model
 * expects. Captures at 16 kHz, the preferred rate, are only converted; other rates get a
 * fourth-order low-pass before linear interpolation when they are being decimated.
 */
internal object WhistleAudio {
    const val SampleRate = 16_000
    private const val LowPassCutoff = 7_500.0

    fun toFloat16k(pcm: ShortArray, sampleRate: Int): FloatArray {
        if (pcm.isEmpty() || sampleRate <= 0) return FloatArray(0)
        if (sampleRate == SampleRate) return FloatArray(pcm.size) { pcm[it] / 32768.0f }

        val input = FloatArray(pcm.size) { pcm[it] / 32768.0f }
        val filtered = if (sampleRate > SampleRate) lowPass(input, sampleRate) else input
        val step = sampleRate.toDouble() / SampleRate
        val count = (pcm.size / step).toInt().coerceAtLeast(1)
        return FloatArray(count) { index ->
            val position = index * step
            val left = position.toInt()
            val fraction = (position - left).toFloat()
            val first = filtered[left.coerceAtMost(filtered.lastIndex)]
            val second = filtered[(left + 1).coerceAtMost(filtered.lastIndex)]
            first + (second - first) * fraction
        }
    }

    /** Two cascaded Butterworth sections give 24 dB/octave of anti-alias roll-off. */
    private fun lowPass(input: FloatArray, sampleRate: Int): FloatArray {
        val cutoff = min(LowPassCutoff, sampleRate * 0.45)
        val first = Biquad(sampleRate, cutoff, 0.54119610)
        val second = Biquad(sampleRate, cutoff, 1.30656296)
        val output = FloatArray(input.size)
        for (index in input.indices) {
            output[index] = second.step(first.step(input[index].toDouble())).toFloat()
        }
        return output
    }

    private class Biquad(rate: Int, cutoff: Double, q: Double) {
        private val b0: Double
        private val b1: Double
        private val b2: Double
        private val a1: Double
        private val a2: Double
        private var z1 = 0.0
        private var z2 = 0.0

        init {
            val w0 = 2.0 * PI * cutoff / rate
            val cosine = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            b0 = (1.0 - cosine) / 2.0 / a0
            b1 = (1.0 - cosine) / a0
            b2 = b0
            a1 = -2.0 * cosine / a0
            a2 = (1.0 - alpha) / a0
        }

        fun step(input: Double): Double {
            val output = b0 * input + z1
            z1 = b1 * input - a1 * output + z2
            z2 = b2 * input - a2 * output
            return output
        }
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
    ioDispatcher: CoroutineDispatcher,
) : SingleFileModel(
    context, scope, ioDispatcher, "whistle", "Whistle", "whistle.cact",
    WHISTLE_WEIGHTS_BYTES, WHISTLE_WEIGHTS_SHA256, WHISTLE_WEIGHTS_URL,
) {
    override suspend fun validate(staged: File) = WhistleEngine.validate(staged)
    override suspend fun activate(weights: File) = WhistleEngine.activate(weights)

    override suspend fun preloadWeights() {
        WhistleEngine.preload(weights) { visible }
    }

    override suspend fun transcribe16k(samples: FloatArray): String =
        WhistleEngine.transcribe(weights, samples) { visible }
}
