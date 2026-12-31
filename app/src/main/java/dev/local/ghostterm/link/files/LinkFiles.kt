package dev.local.ghostterm.link

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import dev.local.ghostterm.io.TransferChannel
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkError
import dev.local.ghostterm.link.transport.LinkFailure
import dev.local.ghostterm.link.transport.LinkOp
import java.io.EOFException
import java.io.File
import java.io.OutputStream
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

internal class FileOffer(rawJson: String, val sending: Boolean) {
    private val meta = JSONObject(rawJson)
    val name: String = meta.getString("name")
    val size: Long = meta.getLong("size")
    val hash: String = meta.getString("hash")
    val json: String

    init {
        require(hash.matches(Regex("[0-9a-f]{64}")))
        require(name.matches(Regex("[a-zA-Z0-9_ ()-][a-zA-Z0-9._ ()-]{0,119}")))
        require(size in 0L..268435456L)
        json = """{"name":"$name","size":$size,"hash":"$hash"}"""
    }

    fun copy(json: String = this.json, sending: Boolean = this.sending): FileOffer =
        FileOffer(json, sending)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FileOffer) return false
        return name == other.name &&
            size == other.size &&
            hash == other.hash &&
            sending == other.sending
    }

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + size.hashCode()
        result = 31 * result + hash.hashCode()
        result = 31 * result + sending.hashCode()
        return result
    }

    override fun toString(): String =
        "FileOffer(name=$name, size=$size, hash=${hash.take(12)}, sending=$sending)"
}

/**
 * Parses an incoming offer payload from `file-list-all`, `file-watch-all`, `file-list`, or
 * `file-watch`. Supports empty strings, JSON arrays `[...]` (deduplicated preserving order),
 * and legacy single JSON objects `{...}`.
 */
internal fun parseFileOffers(raw: String): List<FileOffer> {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return emptyList()
    if (trimmed.startsWith("[")) {
        val array = JSONArray(trimmed)
        val result = LinkedHashSet<FileOffer>(array.length())
        for (i in 0 until array.length()) {
            result.add(FileOffer(array.getJSONObject(i).toString(), sending = false))
        }
        return result.toList()
    }
    return listOf(FileOffer(trimmed, sending = false))
}

/** Only app-private paths cross JNI. Providers never need to support seek. */
internal class LinkFiles(private val access: LinkAccess, private val currentHost: () -> Host, home: File) {
    constructor(access: LinkAccess, host: Host, home: File) : this(access, { host }, home)

    private val host: Host get() = currentHost()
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

    fun offered(): FileOffer? = access.call(host.ticket, LinkOp.FileList, "")
        .takeIf { it.isNotEmpty() }?.let { FileOffer(it, false) }

    fun offeredAll(): List<FileOffer> = try {
        parseFileOffers(access.call(host.ticket, LinkOp.FileListAll, ""))
    } catch (error: LinkFailure) {
        if (error.error == LinkError.Unsupported) listOfNotNull(offered()) else throw error
    }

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
                        if (size > 268435456L) throw LinkFailure(LinkError.TooLarge, "File exceeds 256 MiB")
                        out.write(buf, 0, n)
                    }
                }
            }
            return FileOffer(access.call(host.ticket, LinkOp.FileInspect, "$upload\n$name"), true).also { save(it) }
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

    suspend fun transfer(offer: FileOffer, progress: (Long) -> Unit) = withContext(access.io) {
        if (pending() == null) {
            if (!offer.sending) {
                check(!received.exists() || received.delete())
                check(!partial.exists() || partial.delete())
            }
            save(offer)
        }
        check(pending() == offer)
        val op = if (offer.sending) LinkOp.FilePut else LinkOp.FileGet
        val path = if (offer.sending) upload else received
        check(transferBytes(access, host, op, "$path\n${offer.json}", progress) == "saved")
        if (offer.sending) clear()
    }

    fun export(resolver: ContentResolver, uri: Uri) {
        check(ready(requireNotNull(pending())))
        requireNotNull(resolver.openOutputStream(uri, "wt")).use { out ->
            copyReceivedTo(out)
        }
        clear()
    }

    fun exportToDownloads(resolver: ContentResolver, offer: FileOffer): AutoSaveResult {
        check(pending() == offer && ready(offer))
        val result = exportReceivedToDownloads(resolver, offer, ::copyReceivedTo)
        if (result is AutoSaveResult.Saved) clear()
        return result
    }

    internal fun copyReceivedTo(out: OutputStream) {
        received.inputStream().use { it.copyTo(out, EXPORT_BUFFER_BYTES) }
    }

    fun discard(offer: FileOffer) {
        val stored = pending()
        check(stored == offer || (stored == null && !offer.sending))
        clear()
    }

    fun notifyDiscard(offer: FileOffer) {
        access.call(host.ticket, if (offer.sending) LinkOp.FileCancel else LinkOp.FileDecline, offer.json)
    }

    private fun clear() {
        listOf(upload, received, partial, manifest).forEach { check(!it.exists() || it.delete()) }
    }
}

internal const val EXPORT_BUFFER_BYTES = 256 * 1024

internal suspend fun transferBytes(
    access: LinkAccess, host: Host, op: LinkOp, argument: String, progress: (Long) -> Unit,
): String = TransferChannel(io = access.io) { data, cancel ->
    access.call(host.ticket, op, argument, data, cancel)
}.receive { input ->
    while (true) {
        // The native reply determines success. EOF only ends the progress stream.
        val bytes = try { input.readLong() } catch (_: EOFException) { break }
        progress(bytes)
    }
}
