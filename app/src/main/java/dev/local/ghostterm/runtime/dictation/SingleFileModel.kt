package dev.local.ghostterm.runtime

import android.content.Context
import android.net.Uri
import android.util.Log
import dev.local.ghostterm.io.VerifiedCopy
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shared install and cancellation path for engines distributed as one pinned file. */
internal abstract class SingleFileModel(
    context: Context,
    private val scope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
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
        withContext(Dispatchers.Default) {
            if (!visible) throw CancellationException("Dictation is no longer visible.")
            transcribe16k(WhistleAudio.toFloat16k(pcm, sampleRate))
        }

    protected abstract suspend fun preloadWeights()

    override fun preload() {
        if (!visible || !isInstalled()) return
        scope.launch(Dispatchers.IO) {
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
