package dev.local.ghostterm.runtime

import android.content.Context
import android.net.Uri
import android.os.Build
import dev.local.ghostterm.core.dictation.Transcriber
import dev.local.ghostterm.io.VerifiedCopy
import java.io.File
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

internal sealed interface ModelInstallation {
    data object Absent : ModelInstallation
    data class Installing(val stage: String, val bytes: Long = 0, val total: Long? = null) : ModelInstallation
    data object Installed : ModelInstallation
    data class Failed(val message: String) : ModelInstallation
}

internal interface DictationModel : Transcriber {
    val installation: StateFlow<ModelInstallation>
    fun install(source: Uri? = null)
    fun cancelInstall()
    fun dismissFailure()

    /**
     * Tells the model whether the terminal is on screen. A model closes its native engine when
     * the app goes to the background and may reopen it on the next take. Models that do not keep
     * a native engine open can leave this alone.
     */
    fun setVisible(visible: Boolean) = Unit
}

internal class PhononModel(
    context: Context,
    private val scope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
    private val englishOnly: () -> Boolean = { true },
) : DictationModel {
    private companion object {
        const val ARCHIVE_BYTES = 183_463_606L
        const val ARCHIVE_SHA256 = "ed622ca97bc4ec044c7ba5fb69c10985b1b3897e600dbf611840d9a0692b4cfe"
        const val ARCHIVE_URL = "https://huggingface.co/eschmidbauer/phonon-2.5-c/resolve/" +
            "d137463efa79e61f8eecd528fe3760f53af5a1f5/phonon-2.5-c-weights-v1.tar.gz"
    }

    private val modelFiles = mapOf("tokens.txt" to 54_086L, "weights.bin" to 255_253_016L, "weights.json" to 93_163L)
    private val inferenceLock = Mutex()
    private val modelDirectory = File(context.noBackupFilesDir, "phonon-2.5-c-v1")
    private val worker = PhononWorker.installed(context.applicationInfo.nativeLibraryDir, modelDirectory)
    @Volatile private var zigEnabled = false
    private val installer = ModelInstaller(
        context, scope, ioDispatcher, "Phonon 2.5",
        staging = File(context.noBackupFilesDir, "phonon-2.5-download"),
        fileName = "weights.tar.gz",
        url = ARCHIVE_URL,
        copy = VerifiedCopy(ARCHIVE_BYTES, ARCHIVE_SHA256),
        installed = ::isInstalled,
        activate = ::installArchive,
    )
    override val installation = installer.installation
    override fun install(source: Uri?) = installer.install(source)
    override fun cancelInstall() = installer.cancel()
    override fun dismissFailure() = installer.dismissFailure()

    @Volatile private var visible = false
    private var nativeHandle = 0L

    private fun isInstalled(): Boolean = modelFiles.all { (name, size) ->
        val file = File(modelDirectory, name)
        file.isFile && file.length() == size
    }

    private suspend fun installArchive(archive: File) {
        val unpacked = File(archive.parentFile, "model").also { check(it.mkdir()) }
        extract(archive, unpacked)
        currentCoroutineContext().ensureActive()
        if (modelDirectory.exists()) check(modelDirectory.deleteRecursively())
        check(unpacked.renameTo(modelDirectory)) { "Could not activate the model." }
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

    fun setZigEnabled(enabled: Boolean) {
        val useZig = enabled && Build.VERSION.SDK_INT >= 29
        if (zigEnabled == useZig) return
        zigEnabled = useZig
        scope.launch(Dispatchers.IO) {
            inferenceLock.withLock {
                if (!visible || !zigEnabled) worker.close()
                if (!visible || zigEnabled) closeNative()
            }
        }
    }

    override fun setVisible(visible: Boolean) {
        this.visible = visible
        if (visible) return
        scope.launch(Dispatchers.IO) {
            inferenceLock.withLock {
                if (!this@PhononModel.visible) {
                    worker.close()
                    closeNative()
                }
            }
        }
    }

    private fun closeNative() {
        if (nativeHandle != 0L) {
            PhononNative.closePhonon(nativeHandle)
            nativeHandle = 0L
        }
    }

    override fun preload() {
        scope.launch(Dispatchers.IO) {
            inferenceLock.withLock {
                if (!visible || !isInstalled()) return@withLock
                if (!zigEnabled || !worker.preload()) openEngineIfNeeded()
            }
        }
    }

    private fun openEngineIfNeeded() {
        if (nativeHandle == 0L && isInstalled()) nativeHandle = PhononNative.openPhonon(modelDirectory.absolutePath)
    }

    override suspend fun transcribe(pcm: ShortArray, sampleRate: Int): String = withContext(Dispatchers.IO) {
        inferenceLock.withLock {
            if (!visible) throw CancellationException("Dictation is no longer visible.")
            val english = englishOnly()
            val response = if (zigEnabled && isInstalled()) worker.transcribe(pcm, sampleRate, english) else null
            currentCoroutineContext().ensureActive()
            if (!visible) throw CancellationException("Dictation is no longer visible.")
            if (response != null) return@withLock response
            openEngineIfNeeded()
            currentCoroutineContext().ensureActive()
            check(nativeHandle != 0L) { "Could not load Phonon 2.5." }
            val text = PhononNative.transcribePcm(nativeHandle, pcm, sampleRate, english)
            checkNotNull(text) { "Phonon 2.5 could not transcribe the recording." }.decodeToString()
        }
    }
}
