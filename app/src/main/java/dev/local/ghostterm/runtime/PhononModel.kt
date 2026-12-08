package dev.local.ghostterm.runtime

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

internal object PhononModel {
    private const val ARCHIVE_BYTES = 183_463_606L
    private const val ARCHIVE_SHA256 = "ed622ca97bc4ec044c7ba5fb69c10985b1b3897e600dbf611840d9a0692b4cfe"
    private const val ARCHIVE_URL = "https://huggingface.co/eschmidbauer/phonon-2.5-c/resolve/" +
        "d137463efa79e61f8eecd528fe3760f53af5a1f5/phonon-2.5-c-weights-v1.tar.gz"
    private val modelFiles = mapOf("tokens.txt" to 54_086L, "weights.bin" to 255_253_016L, "weights.json" to 93_163L)
    private val installLock = Mutex()
    private val inferenceLock = Mutex()

    private fun modelDirectory(context: Context) = File(context.noBackupFilesDir, "phonon-2.5-c-v1")

    fun isInstalled(context: Context): Boolean = modelFiles.all { (name, size) ->
        val file = File(modelDirectory(context), name)
        file.isFile && file.length() == size
    }

    suspend fun install(context: Context, onProgress: (Int) -> Unit) = withContext(Dispatchers.IO) {
        installLock.withLock {
            if (isInstalled(context)) return@withLock
            val downloads = File(context.noBackupFilesDir, "phonon-2.5-download")
            if (downloads.exists()) check(downloads.deleteRecursively()) { "Could not clear an interrupted model download." }
            val staging = Files.createDirectory(downloads.toPath()).toFile()
            try {
                val archive = File(staging, "weights.tar.gz")
                download(archive, onProgress)
                val unpacked = File(staging, "model").also { check(it.mkdir()) }
                extract(archive, unpacked)
                currentCoroutineContext().ensureActive()
                val destination = modelDirectory(context)
                if (destination.exists()) check(destination.deleteRecursively())
                check(unpacked.renameTo(destination)) { "Could not activate the model." }
            } finally {
                staging.deleteRecursively()
            }
        }
    }

    private suspend fun download(archive: File, onProgress: (Int) -> Unit) {
        val connection = URI(ARCHIVE_URL).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        val hash = MessageDigest.getInstance("SHA-256")
        try {
            check(connection.responseCode == 200) { "Model download returned HTTP ${connection.responseCode}." }
            check(connection.url.protocol == "https") { "Model download requires HTTPS." }
            var bytes = 0L
            var percent = 0
            connection.inputStream.use { input ->
                archive.outputStream().use { output ->
                    val buffer = ByteArray(65_536)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        bytes += count
                        check(bytes <= ARCHIVE_BYTES) { "The model download has the wrong size." }
                        hash.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        val nextPercent = (100 * bytes / ARCHIVE_BYTES).toInt()
                        if (nextPercent != percent) {
                            percent = nextPercent
                            withContext(Dispatchers.Main) { onProgress(percent) }
                        }
                    }
                }
            }
            val digest = hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            check(bytes == ARCHIVE_BYTES && digest == ARCHIVE_SHA256) { "The model download failed verification." }
        } finally {
            connection.disconnect()
        }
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

    suspend fun transcribe(context: Context, pcm: ShortArray, sampleRate: Int): String = withContext(Dispatchers.Default) {
        inferenceLock.withLock {
            check(isInstalled(context)) { "Download Phonon 2.5 before dictating." }
            val text = Native.transcribePcm(modelDirectory(context).absolutePath, pcm, sampleRate)
            checkNotNull(text) { "Phonon 2.5 could not transcribe the recording." }.decodeToString()
        }
    }
}
