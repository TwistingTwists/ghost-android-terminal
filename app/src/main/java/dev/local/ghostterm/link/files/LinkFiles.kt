package dev.local.ghostterm.link

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import dev.local.ghostterm.ui.input.terminalIo
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import org.json.JSONObject

internal data class FileOffer(val json: String, val sending: Boolean) {
    private val meta = JSONObject(json)
    val name = meta.getString("name")
    val size = meta.getLong("size")
    val hash = meta.getString("hash")
    init {
        require(hash.matches(Regex("[0-9a-f]{64}")))
        require(name.matches(Regex("[a-zA-Z0-9_ -][a-zA-Z0-9._ -]{0,119}")))
        require(size in 0L..268435456L)
    }
}

/** Only app-private paths cross JNI. Providers never need to support seek. */
internal class LinkFiles(private val access: LinkAccess, private val host: Host, home: File) {
    private val dir = File(home, "transfers/${host.id}")
    private val upload = File(dir, "source")
    private val manifest = File(dir, "pending")
    private val received = File(dir, "received")
    private val partial = File(dir, "received.part")

    init { require(host.id.matches(Regex("[a-f0-9]{64}"))) }

    fun pending(): FileOffer? {
        if (!manifest.isFile) return null
        val text = manifest.readText()
        return FileOffer(text.drop(1), text.first() == '+')
    }

    fun ready(offer: FileOffer): Boolean =
        !offer.sending && received.isFile && received.length() == offer.size

    fun offered(): FileOffer? = access.call(host.ticket, "file-list", "")
        .takeIf { it.isNotEmpty() }?.let { FileOffer(it, false) }

    suspend fun prepare(resolver: ContentResolver, uri: Uri): FileOffer {
        val raw = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }.orEmpty()
        val name = raw.replace(Regex("[^a-zA-Z0-9._ -]"), "_").trimStart('.', ' ').take(120).ifBlank { "file" }
        dir.mkdirs()
        try {
            requireNotNull(resolver.openInputStream(uri)).use { input ->
                upload.outputStream().use { out ->
                    val buf = ByteArray(65536)
                    var size = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        size += n
                        if (size > 268435456L) throw IOException("File exceeds 256 MiB")
                        out.write(buf, 0, n)
                    }
                }
            }
            return FileOffer(access.call(host.ticket, "file-inspect", "$upload\n$name"), true).also { save(it) }
        } catch (error: Exception) {
            upload.delete()
            throw error
        }
    }

    private fun save(offer: FileOffer) {
        dir.mkdirs()
        val tmp = File(dir, "next")
        tmp.writeText((if (offer.sending) "+" else "-") + offer.json)
        check(tmp.renameTo(manifest))
    }

    suspend fun transfer(offer: FileOffer, progress: (Long) -> Unit) = withContext(terminalIo) {
        if (pending() == null) {
            if (!offer.sending) {
                check(!received.exists() || received.delete())
                check(!partial.exists() || partial.delete())
            }
            save(offer)
        }
        check(pending() == offer)
        val op = if (offer.sending) "file-put" else "file-get"
        val path = if (offer.sending) upload else received
        check(transferBytes(access, host, op, "$path\n${offer.json}", progress) == "saved")
        if (offer.sending) clear()
    }

    fun export(resolver: ContentResolver, uri: Uri) {
        check(ready(requireNotNull(pending())))
        requireNotNull(resolver.openOutputStream(uri, "wt")).use { out ->
            received.inputStream().use { it.copyTo(out) }
        }
        clear()
    }

    fun discard(offer: FileOffer) {
        if (offer.sending) access.call(host.ticket, "file-cancel", offer.json)
        clear()
    }

    private fun clear() {
        listOf(upload, received, partial, manifest).forEach { it.delete() }
    }
}

internal suspend fun transferBytes(
    access: LinkAccess, host: Host, op: String, argument: String, progress: (Long) -> Unit,
): String = coroutineScope {
    val pair = ParcelFileDescriptor.createSocketPair()
    val stop = ParcelFileDescriptor.createSocketPair()
    try {
        val reader = launch {
            DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(pair[0])).use { input ->
                try {
                    while (true) progress(input.readLong())
                } catch (_: java.io.EOFException) {
                    // The native worker reports success or the reason for stopping.
                }
            }
        }
        val cancel = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { stop[0].close() }
        }
        try {
            val response = pair[1].use {
                access.call(host.ticket, op, argument, it.fd, stop[1].fd)
            }
            reader.join()
            response
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            throw error
        } finally {
            cancel.cancel()
        }
    } finally {
        pair[1].close()
        stop[1].close()
    }
}
