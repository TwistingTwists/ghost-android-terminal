package dev.local.ghostterm.runtime

import android.content.Context
import android.net.Uri
import android.util.Log
import dev.local.ghostterm.core.httpConnection
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shared install and cancellation path for engines distributed as one pinned file. */
internal abstract class SingleFileModel(
    private val context: Context,
    private val scope: CoroutineScope,
    private val id: String,
    private val label: String,
    fileName: String,
    private val expectedBytes: Long,
    private val sha256: String,
    private val url: String,
) : DictationModel {
    protected val weights = File(File(context.noBackupFilesDir, "$id-v1"), fileName)
    protected abstract suspend fun validate(staged: File)
    protected open suspend fun activate(weights: File) = Unit

    private val state = MutableStateFlow<ModelInstallation>(
        if (isInstalled()) ModelInstallation.Installed else ModelInstallation.Absent,
    )
    override val installation: StateFlow<ModelInstallation> = state.asStateFlow()
    private var installJob: Job? = null
    @Volatile protected var visible = false
        private set

    private fun isInstalled(): Boolean = weights.isFile && weights.length() == expectedBytes

    @Synchronized
    override fun install(source: Uri?) {
        if (installJob != null || state.value == ModelInstallation.Installed) return
        val stage = if (source == null) "Downloading $label" else "Reading $label"
        state.value = ModelInstallation.Installing(stage, total = expectedBytes)
        var result: ModelInstallation = ModelInstallation.Absent
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                installWeights(source, stage)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                result = ModelInstallation.Failed(failure.message ?: "Could not install $label.")
            }
        }
        installJob = job
        job.invokeOnCompletion {
            synchronized(this) {
                installJob = null
                state.value = if (isInstalled()) ModelInstallation.Installed else result
            }
        }
        job.start()
    }

    @Synchronized
    override fun cancelInstall() {
        installJob?.cancel()
    }

    @Synchronized
    override fun dismissFailure() {
        if (state.value is ModelInstallation.Failed) state.value = ModelInstallation.Absent
    }

    private suspend fun installWeights(source: Uri?, stage: String) {
        val staging = File(context.noBackupFilesDir, "$id-download")
        if (staging.exists()) check(staging.deleteRecursively()) {
            "Could not clear an interrupted $label download."
        }
        check(staging.mkdirs()) { "Could not prepare the $label download." }
        try {
            val downloaded = File(staging, weights.name)
            val onProgress: (Long) -> Unit = {
                state.value = ModelInstallation.Installing(stage, it, expectedBytes)
            }
            if (source == null) {
                download(downloaded, onProgress)
            } else {
                val input = checkNotNull(context.contentResolver.openInputStream(source)) {
                    "Could not open the $label model."
                }
                input.use { copyVerified(it, downloaded, onProgress) }
            }
            currentCoroutineContext().ensureActive()
            state.value = ModelInstallation.Installing("Installing $label")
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
        } finally {
            staging.deleteRecursively()
        }
    }

    private suspend fun download(target: File, onProgress: (Long) -> Unit) {
        val connection = httpConnection(url)
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        try {
            check(connection.responseCode == 200) {
                "$label download returned HTTP ${connection.responseCode}."
            }
            check(connection.url.protocol == "https") { "$label download requires HTTPS." }
            connection.inputStream.use { copyVerified(it, target, onProgress) }
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun copyVerified(input: InputStream, target: File, onProgress: (Long) -> Unit) {
        val hash = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        var lastUpdate = 0L
        try {
            target.outputStream().use { output ->
                val buffer = ByteArray(65_536)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    bytes += count
                    check(bytes <= expectedBytes) { "The $label model has the wrong size." }
                    hash.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                    if (bytes - lastUpdate >= 1024 * 1024) {
                        onProgress(bytes)
                        lastUpdate = bytes
                    }
                }
            }
            val digest = hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            check(bytes == expectedBytes && digest == sha256) {
                "The $label model failed verification."
            }
        } catch (failure: Throwable) {
            target.delete()
            throw failure
        }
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
