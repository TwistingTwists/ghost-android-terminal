package dev.local.ghostterm.runtime

import android.content.Context
import android.net.Uri
import android.util.Log
import dev.local.ghostterm.io.VerifiedCopy
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Turns captured 16-bit PCM at any microphone rate into the 16 kHz float samples single-file
 * speech engines expect. Captures at 16 kHz, the preferred rate, are only converted; other rates
 * get a fourth-order low-pass before linear interpolation when they are being decimated.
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

/** Shared install and cancellation path for engines distributed as one pinned file. */
internal abstract class SingleFileModel(
    context: Context,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val computeDispatcher: CoroutineDispatcher,
    id: String,
    private val label: String,
    fileName: String,
    private val expectedBytes: Long,
    sha256: String,
    url: String,
) : DictationModel {
    protected val weights = File(File(context.noBackupFilesDir, "$id-v1"), fileName)
    protected abstract suspend fun validate(staged: File)
    protected open suspend fun activate(weights: File) = Unit

    private val installer = ModelInstaller(
        context, scope, ioDispatcher, label,
        staging = File(context.noBackupFilesDir, "$id-download"),
        fileName = fileName,
        url = url,
        copy = VerifiedCopy(expectedBytes, sha256),
        installed = ::isInstalled,
        activate = ::installWeights,
    )
    override val installation = installer.installation
    override fun install(source: Uri?) = installer.install(source)
    override fun cancelInstall() = installer.cancel()
    override fun dismissFailure() = installer.dismissFailure()

    @Volatile protected var visible = false
        private set

    private fun isInstalled(): Boolean = weights.isFile && weights.length() == expectedBytes

    private suspend fun installWeights(downloaded: File) {
        validate(downloaded)
        currentCoroutineContext().ensureActive()
        val directory = weights.parentFile ?: error("$label has no model directory.")
        if (directory.exists()) check(directory.deleteRecursively()) {
            "Could not replace the old $label model."
        }
        check(directory.mkdirs()) { "Could not create the $label model directory." }
        if (!downloaded.renameTo(weights)) {
            directory.delete()
            error("Could not activate the $label model.")
        }
        activate(weights)
    }

    protected abstract suspend fun transcribe16k(samples: FloatArray): String

    override suspend fun transcribe(pcm: ShortArray, sampleRate: Int): String =
        withContext(computeDispatcher) {
            if (!visible) throw CancellationException("Dictation is no longer visible.")
            transcribe16k(WhistleAudio.toFloat16k(pcm, sampleRate))
        }

    protected abstract suspend fun preloadWeights()

    override fun preload() {
        if (!visible || !isInstalled()) return
        scope.launch(ioDispatcher) {
            try {
                if (visible) preloadWeights()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Transcription retries the load and reports any error to the user.
                Log.w("GhostDictation", "Could not preload $label", failure)
            }
        }
    }

    override fun setVisible(visible: Boolean) {
        this.visible = visible
    }
}
