package dev.local.ghostterm.runtime

import android.content.Context
import android.net.Uri
import dev.local.ghostterm.core.Installation
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

internal class PhononModel(private val context: Context, private val scope: CoroutineScope) {
    private companion object {
        const val ARCHIVE_BYTES = 183_463_606L
        const val ARCHIVE_SHA256 = "ed622ca97bc4ec044c7ba5fb69c10985b1b3897e600dbf611840d9a0692b4cfe"
        const val ARCHIVE_URL = "https://huggingface.co/eschmidbauer/phonon-2.5-c/resolve/" +
            "d137463efa79e61f8eecd528fe3760f53af5a1f5/phonon-2.5-c-weights-v1.tar.gz"
    }

    private val modelFiles = mapOf("tokens.txt" to 54_086L, "weights.bin" to 255_253_016L, "weights.json" to 93_163L)
    private val inferenceLock = Mutex()
    private val modelDirectory = File(context.noBackupFilesDir, "phonon-2.5-c-v1")
    private val state = MutableStateFlow<Installation>(if (isInstalled()) Installation.Installed else Installation.Absent)
    val installation = state.asStateFlow()
    private var installJob: Job? = null
    @Volatile private var visible = false
    private var engine = 0L

    private fun isInstalled(): Boolean = modelFiles.all { (name, size) ->
        val file = File(modelDirectory, name)
        file.isFile && file.length() == size
    }

    @Synchronized
    fun install(source: Uri? = null) {
        if (installJob != null || state.value == Installation.Installed) return
        val stage = if (source == null) "Downloading Phonon 2.5" else "Reading model archive"
        state.value = Installation.Installing(stage, total = ARCHIVE_BYTES)
        var result: Installation = Installation.Absent
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                installArchive(source, stage)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                result = Installation.Failed(failure.message ?: "Could not install Phonon 2.5.")
            }
        }
        installJob = job
        job.invokeOnCompletion {
            synchronized(this) {
                installJob = null
                state.value = if (isInstalled()) Installation.Installed else result
            }
        }
        job.start()
    }

    @Synchronized
    fun cancelInstall() {
        installJob?.cancel()
    }

    @Synchronized
    fun dismissFailure() {
        if (state.value is Installation.Failed) state.value = Installation.Absent
    }

    private suspend fun installArchive(source: Uri?, stage: String) {
        val staging = File(context.noBackupFilesDir, "phonon-2.5-download")
        if (staging.exists()) check(staging.deleteRecursively()) { "Could not clear an interrupted model download." }
        Files.createDirectory(staging.toPath())
        try {
            val archive = File(staging, "weights.tar.gz")
            val onProgress: (Long) -> Unit = { state.value = Installation.Installing(stage, it, ARCHIVE_BYTES) }
            if (source == null) {
                download(archive, onProgress)
            } else {
                val input = checkNotNull(context.contentResolver.openInputStream(source)) { "Could not open the model archive." }
                input.use { copyVerified(it, archive, onProgress) }
            }
            state.value = Installation.Installing("Installing Phonon 2.5")
            val unpacked = File(staging, "model").also { check(it.mkdir()) }
            extract(archive, unpacked)
            currentCoroutineContext().ensureActive()
            if (modelDirectory.exists()) check(modelDirectory.deleteRecursively())
            check(unpacked.renameTo(modelDirectory)) { "Could not activate the model." }
        } finally {
            staging.deleteRecursively()
        }
    }

    private suspend fun download(archive: File, onProgress: (Long) -> Unit) {
        val connection = URI(ARCHIVE_URL).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        try {
            check(connection.responseCode == 200) { "Model download returned HTTP ${connection.responseCode}." }
            check(connection.url.protocol == "https") { "Model download requires HTTPS." }
            connection.inputStream.use { copyVerified(it, archive, onProgress) }
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun copyVerified(input: InputStream, archive: File, onProgress: (Long) -> Unit) {
        val hash = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        var lastUpdate = 0L
        archive.outputStream().use { output ->
            val buffer = ByteArray(65_536)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                bytes += count
                check(bytes <= ARCHIVE_BYTES) { "The model archive has the wrong size." }
                hash.update(buffer, 0, count)
                output.write(buffer, 0, count)
                if (bytes - lastUpdate >= 1024 * 1024) {
                    onProgress(bytes)
                    lastUpdate = bytes
                }
            }
        }
        val digest = hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        check(bytes == ARCHIVE_BYTES && digest == ARCHIVE_SHA256) { "The model archive failed verification." }
    }

    private suspend fun extract(archive: File, destination: File) {
        val remaining = modelFiles.toMutableMap()
        val buffer = ByteArray(65_536)
        TarArchiveInputStream(GZIPInputStream(archive.inputStream().buffered())).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (entry.isDirectory && entry.name == "c_weights/") continue
                val name = entry.name.removePrefix("c_weights/")
                check(entry.name == "c_weights/$name" && entry.isFile && remaining.remove(name) == entry.size) {
                    "The model archive contains an unexpected file."
                }
                File(destination, name).outputStream().use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
        }
        check(remaining.isEmpty()) { "The model archive is incomplete." }
    }

    fun setVisible(visible: Boolean) {
        this.visible = visible
        if (visible) return
        scope.launch {
            inferenceLock.withLock {
                if (!this@PhononModel.visible && engine != 0L) {
                    Native.closePhonon(engine)
                    engine = 0L
                }
            }
        }
    }

    fun preload() {
        scope.launch {
            inferenceLock.withLock {
                if (visible) openEngineIfNeeded()
            }
        }
    }

    private fun openEngineIfNeeded() {
        if (engine == 0L && isInstalled()) {
            markDictation("model_open_begin")
            engine = Native.openPhonon(modelDirectory.absolutePath)
            markDictation("model_open_end")
        }
    }

    suspend fun transcribe(pcm: ShortArray, sampleRate: Int): String = withContext(Dispatchers.Default) {
        markDictation("inference_worker")
        inferenceLock.withLock {
            markDictation("inference_lock")
            if (!visible) throw CancellationException("Dictation is no longer visible.")
            openEngineIfNeeded()
            currentCoroutineContext().ensureActive()
            check(engine != 0L) { "Could not load Phonon 2.5." }
            markDictation("native_begin")
            val text = Native.transcribePcm(engine, pcm, sampleRate)
            markDictation("native_end")
            checkNotNull(text) { "Phonon 2.5 could not transcribe the recording." }.decodeToString()
        }
    }
}
