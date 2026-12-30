package dev.local.ghostterm.link

import android.content.Context
import dev.local.ghostterm.core.ReadingPage
import dev.local.ghostterm.core.config.DevicesConfig
import dev.local.ghostterm.io.AppDispatchers
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.reader.HistoryCheckpoints
import dev.local.ghostterm.reader.HistoryPrivacy
import dev.local.ghostterm.reader.HistoryStore
import dev.local.ghostterm.reader.PageSummary
import dev.local.ghostterm.reader.ReaderPrivacy
import dev.local.ghostterm.reader.SavedPage
import dev.local.ghostterm.storage.AndroidAtomicFileStore
import dev.local.ghostterm.storage.AndroidKeyStoreProvider
import dev.local.ghostterm.storage.EncryptedBox
import dev.local.ghostterm.storage.EntryFileStore
import dev.local.ghostterm.storage.FileStat
import dev.local.ghostterm.storage.KeyProvider
import dev.local.ghostterm.storage.SecretBlob
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Cached encrypted address book ("book") validated against file stat. Caller holds Vault monitor. */
private class AddressBook(private val box: EncryptedBox) {
    private class Snapshot(
        val rawJson: String,
        val stat: FileStat?,
        val hosts: List<Host>,
        val remotes: List<Remote>,
        val privateIds: List<String>,
    )

    private var cache: Snapshot? = null

    private fun snapshot(): Snapshot {
        val currentStat = box.stat(ENTRY)
        cache?.let { cached -> if (cached.stat == currentStat) return cached }
        val raw = box.read(ENTRY)?.decodeToString() ?: "{}"
        return parse(raw, currentStat).also { cache = it }
    }

    fun hosts(): List<Host> = snapshot().hosts

    fun remotes(onPrivate: (String) -> Unit, isPrivate: (String) -> Boolean): List<Remote> {
        val current = snapshot()
        current.privateIds.forEach(onPrivate)
        return current.remotes.map { it.copy(privateHistory = isPrivate(it.id)) }
    }

    fun mutableEntries(): JSONObject = JSONObject(snapshot().rawJson)

    fun write(entries: JSONObject) {
        val raw = entries.toString()
        box.write(ENTRY, raw.encodeToByteArray())
        cache = parse(raw, box.stat(ENTRY))
    }

    fun update(id: String, item: JSONObject?) {
        val entries = mutableEntries()
        if (item == null) entries.remove(id) else entries.put(id, item)
        write(entries)
    }

    fun delete() {
        box.delete(ENTRY)
        cache = null
    }

    fun exists(): Boolean = box.exists(ENTRY)

    fun clearCache() {
        cache = null
    }

    private fun parse(raw: String, stat: FileStat?): Snapshot {
        val entries = JSONObject(raw)
        val hosts = mutableListOf<Host>()
        val remotes = mutableListOf<Remote>()
        val privateIds = mutableListOf<String>()
        val keys = entries.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val entry = entries.getJSONObject(id)
            if (entry.optBoolean("private")) privateIds.add(id)
            if (entry.has("ticket")) hosts.add(Host(id, entry.getString("label"), entry.getString("ticket")))
            if (entry.has("host")) {
                remotes.add(Remote(id, entry.getString("label"), entry.getString("host"), entry.optBoolean("private")))
            }
        }
        return Snapshot(raw, stat, hosts, remotes, privateIds)
    }

    private companion object {
        const val ENTRY = "book"
    }
}

/**
 * Encrypted history page store with anchor-only sidecars (`anchor-<id>`) and a lightweight
 * metadata index (`index`) so scroll settles avoid rewriting 8 MB page bodies and Hub refreshes
 * avoid decrypting 32 MB of scrollback. Caller holds Vault monitor.
 */
private class HistoryArchive(private val box: EncryptedBox) {
    private data class IndexedPage(
        val title: String,
        val time: Long,
        val length: Long,
        val lastModified: Long,
    )

    private data class CommittedPage(
        val title: String,
        val captured: Long,
        val initialRow: Int,
        val initialPixels: Int,
        val lines: WeakReference<List<String>>,
        val stat: FileStat,
    )

    private var summaryCache: MutableMap<String, IndexedPage>? = null
    private var indexStat: FileStat? = null
    private val committedPages = mutableMapOf<String, CommittedPage>()

    fun clearCache() {
        summaryCache = null
        indexStat = null
        committedPages.clear()
    }

    fun save(id: String, title: String, page: ReadingPage, captured: Long) {
        val initialRow = page.row
        val initialPixels = page.offset
        val bytes = HistoryPageCodec.encodeV2(
            title = title,
            captured = captured,
            initialRow = initialRow,
            initialPixels = initialPixels,
            lines = page.lines,
            maxCompressedBytes = MAX_PAGE_BYTES,
            maxUncompressedBytes = MAX_DECOMPRESSED_BYTES,
        )
        val pageKey = "$PAGE_PREFIX$id"
        box.write(pageKey, bytes)
        deleteAnchor(id)
        val surviving = prune()
        val survivingIds = surviving.mapTo(mutableSetOf()) { it.removePrefix(PAGE_PREFIX) }
        val stat = if (id in survivingIds) box.stat(pageKey) else null
        val index = loadIndex()
        var dirty = index.keys.retainAll(survivingIds)
        if (stat != null) {
            committedPages[id] = CommittedPage(
                title = title,
                captured = captured,
                initialRow = initialRow,
                initialPixels = initialPixels,
                lines = WeakReference(page.lines),
                stat = stat,
            )
            index[id] = IndexedPage(title, captured, stat.length, stat.lastModified)
            dirty = true
        } else {
            committedPages.remove(id)
        }
        if (dirty) runCatching { persistIndex(index) }
    }

    fun saveAnchor(id: String, captured: Long, row: Int, pixels: Int): Boolean {
        val pageKey = pageName(id) ?: return false
        val anchorKey = anchorName(id) ?: return false
        if (!box.exists(pageKey)) return false
        val payload = JSONObject().put("time", captured).put("row", row).put("pixels", pixels)
            .toString().encodeToByteArray()
        box.write(anchorKey, payload)
        box.touch(pageKey)
        val updatedStat = box.stat(pageKey)
        if (updatedStat != null) {
            committedPages[id]?.let { existing ->
                if (existing.captured == captured) committedPages[id] = existing.copy(stat = updatedStat)
            }
            summaryCache?.get(id)?.let { existing ->
                if (existing.time == captured) summaryCache?.put(id, existing.copy(lastModified = updatedStat.lastModified))
            }
        }
        return true
    }

    fun saveCheckpoint(saved: SavedPage) {
        if (canUseAnchorFastPath(saved) &&
            saveAnchor(saved.id, saved.time, saved.page.row, saved.page.offset)
        ) {
            return
        }
        save(saved.id, saved.title, saved.page, saved.time)
    }

    fun deleteFiles(id: String) {
        pageName(id)?.let { box.delete(it) }
        deleteAnchor(id)
        committedPages.remove(id)
    }

    fun removeFromIndex(ids: List<String>) {
        if (ids.isEmpty()) return
        val index = loadIndex()
        var changed = false
        for (id in ids) {
            if (index.remove(id) != null) changed = true
        }
        if (changed) runCatching { persistIndex(index) }
    }

    fun listPageIds(): List<String> = box.list(PAGE_PREFIX).map { it.removePrefix(PAGE_PREFIX) }

    fun clearAllFiles() {
        for (anchor in box.list(ANCHOR_PREFIX)) box.delete(anchor)
        box.delete(INDEX_ENTRY)
        committedPages.clear()
        summaryCache = mutableMapOf()
        indexStat = null
    }

    fun prune(): List<String> {
        val surviving = box.prune(
            prefix = PAGE_PREFIX,
            maxFiles = MAX_PAGES,
            maxBytes = MAX_TOTAL_BYTES,
            maxAgeMillis = MAX_PAGE_AGE_MILLIS,
        )
        val survivingIds = surviving.mapTo(mutableSetOf()) { it.removePrefix(PAGE_PREFIX) }
        for (anchorEntry in box.list(ANCHOR_PREFIX)) {
            if (anchorEntry.removePrefix(ANCHOR_PREFIX) !in survivingIds) box.delete(anchorEntry)
        }
        committedPages.keys.retainAll(survivingIds)
        summaryCache?.keys?.retainAll(survivingIds)
        return surviving
    }

    fun page(id: String): SavedPage? {
        val pageKey = pageName(id) ?: return null
        val stat = box.stat(pageKey) ?: return null
        if (System.currentTimeMillis() - stat.lastModified >= MAX_PAGE_AGE_MILLIS) {
            deleteFiles(id)
            removeFromIndex(listOf(id))
            return null
        }
        return readPage(id, stat)
    }

    fun summaries(): List<PageSummary> {
        val surviving = prune()
        val index = loadIndex()
        val survivingIds = surviving.mapTo(mutableSetOf()) { it.removePrefix(PAGE_PREFIX) }
        var dirty = index.keys.retainAll(survivingIds)
        val result = ArrayList<PageSummary>(surviving.size)
        for (name in surviving) {
            val id = name.removePrefix(PAGE_PREFIX)
            val stat = box.stat(name) ?: continue
            val cached = index[id]
            if (cached != null && indexMatchesPage(cached, id, stat)) {
                result.add(PageSummary(id, cached.title, cached.time))
                continue
            }
            val loaded = readPage(id, stat)
            if (loaded != null) {
                index[id] = IndexedPage(loaded.title, loaded.time, stat.length, stat.lastModified)
                dirty = true
                result.add(PageSummary(id, loaded.title, loaded.time))
            }
        }
        if (dirty) runCatching { persistIndex(index) }
        return result
    }

    fun pages(): List<SavedPage> = prune().mapNotNull { name ->
        val id = name.removePrefix(PAGE_PREFIX)
        val stat = box.stat(name) ?: return@mapNotNull null
        readPage(id, stat)
    }

    private fun canUseAnchorFastPath(saved: SavedPage): Boolean {
        val committed = committedPages[saved.id] ?: return false
        if (committed.title != saved.title || committed.captured != saved.time) return false
        if (committed.lines.get() !== saved.page.lines) return false
        if (anchorName(saved.id) == null) return false
        val pageKey = pageName(saved.id) ?: return false
        return box.stat(pageKey) == committed.stat
    }

    private fun pageName(id: String): String? = "$PAGE_PREFIX$id".takeIf { box.isValidName(it) }
    private fun anchorName(id: String): String? = "$ANCHOR_PREFIX$id".takeIf { box.isValidName(it) }
    private fun deleteAnchor(id: String) { anchorName(id)?.let { box.delete(it) } }

    private fun readPage(id: String, stat: FileStat): SavedPage? {
        committedPages[id]?.let { existing ->
            val existingLines = if (existing.stat == stat) existing.lines.get() else null
            if (existingLines != null) {
                val page = ReadingPage(existingLines, existing.initialRow)
                page.anchor(page.row, existing.initialPixels)
                applyAnchorSidecar(id, existing.captured, page)
                return SavedPage(id, existing.title, existing.captured, page)
            }
        }
        return try {
            val raw = box.read("$PAGE_PREFIX$id") ?: run {
                committedPages.remove(id)
                return null
            }
            val decoded = HistoryPageCodec.decode(raw, MAX_DECOMPRESSED_BYTES)
            val page = ReadingPage(decoded.lines, decoded.initialRow)
            page.anchor(page.row, decoded.initialPixels)
            applyAnchorSidecar(id, decoded.captured, page)
            committedPages[id] = CommittedPage(
                title = decoded.title,
                captured = decoded.captured,
                initialRow = decoded.initialRow,
                initialPixels = decoded.initialPixels,
                lines = WeakReference(decoded.lines),
                stat = stat,
            )
            SavedPage(id, decoded.title, decoded.captured, page)
        } catch (_: Exception) {
            // One unavailable key or damaged entry must not prevent opening other pages.
            committedPages.remove(id)
            null
        }
    }

    private fun applyAnchorSidecar(id: String, captured: Long, page: ReadingPage) {
        val anchorKey = anchorName(id) ?: return
        try {
            val raw = box.read(anchorKey) ?: return
            val anchor = JSONObject(raw.decodeToString())
            if (anchor.has("time") && anchor.getLong("time") == captured) {
                page.anchor(anchor.getInt("row"), anchor.getInt("pixels"))
            }
        } catch (_: Exception) {
            // Corrupt or unreadable anchor sidecar must never break opening the saved page.
        }
    }

    private fun indexMatchesPage(entry: IndexedPage, id: String, pageStat: FileStat): Boolean {
        if (entry.length != pageStat.length) return false
        if (entry.lastModified == pageStat.lastModified) return true
        // saveAnchor() touches page-<id> mtime without changing length, title, or captured time.
        val anchorStat = anchorName(id)?.let { box.stat(it) } ?: return false
        return pageStat.lastModified >= entry.lastModified && anchorStat.lastModified >= entry.lastModified
    }

    private fun loadIndex(): MutableMap<String, IndexedPage> {
        val currentStat = box.stat(INDEX_ENTRY)
        summaryCache?.let { cached -> if (indexStat == currentStat) return cached }
        val parsed = mutableMapOf<String, IndexedPage>()
        try {
            val raw = box.read(INDEX_ENTRY)
            if (raw != null) {
                val obj = JSONObject(raw.decodeToString())
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val id = keys.next()
                    val item = obj.optJSONObject(id) ?: continue
                    if (item.has("title") && item.has("time") && item.has("len") && item.has("mtime")) {
                        parsed[id] = IndexedPage(
                            title = item.getString("title"),
                            time = item.getLong("time"),
                            length = item.getLong("len"),
                            lastModified = item.getLong("mtime"),
                        )
                    }
                }
            }
        } catch (_: Exception) {
            parsed.clear()
        }
        summaryCache = parsed
        indexStat = currentStat
        return parsed
    }

    private fun persistIndex(index: Map<String, IndexedPage>) {
        if (index.isEmpty()) {
            box.delete(INDEX_ENTRY)
            summaryCache = mutableMapOf()
            indexStat = null
            return
        }
        val root = JSONObject()
        for ((id, item) in index) {
            root.put(
                id,
                JSONObject()
                    .put("title", item.title)
                    .put("time", item.time)
                    .put("len", item.length)
                    .put("mtime", item.lastModified),
            )
        }
        box.write(INDEX_ENTRY, root.toString().encodeToByteArray())
        summaryCache = index.toMutableMap()
        indexStat = box.stat(INDEX_ENTRY)
    }

    private companion object {
        const val PAGE_PREFIX = "page-"
        const val ANCHOR_PREFIX = "anchor-"
        const val INDEX_ENTRY = "index"
        const val MAX_PAGES = 24
        const val MAX_PAGE_BYTES = 8 * 1024 * 1024
        const val MAX_DECOMPRESSED_BYTES = 64 * 1024 * 1024
        const val MAX_TOTAL_BYTES = 32L * 1024 * 1024
        const val MAX_PAGE_AGE_MILLIS = 604_800_000L
    }
}

/**
 * Versioned binary + Deflate(BEST_SPEED) codec for history pages (`0x02` wire prefix) with
 * seamless v1 JSON (`'{'`) read fallback. Bounds both compressed output (fail-fast on write)
 * and decompressed payload (decompression-bomb guard on read).
 */
private object HistoryPageCodec {
    private const val MAGIC_V1_JSON: Byte = '{'.code.toByte()
    private const val MAGIC_V2: Byte = 0x02
    private const val IO_BUFFER_BYTES = 8 * 1024
    private const val INITIAL_OUTPUT_BYTES = 4 * 1024
    private const val INITIAL_LINE_CAPACITY = 4 * 1024
    private const val LARGE_STRING_THRESHOLD = 64 * 1024
    private const val PAGE_LIMIT_MESSAGE = "History exceeds the 8 MB limit."

    data class DecodedPage(
        val title: String,
        val captured: Long,
        val initialRow: Int,
        val initialPixels: Int,
        val lines: List<String>,
    )

    fun encodeV2(
        title: String,
        captured: Long,
        initialRow: Int,
        initialPixels: Int,
        lines: List<String>,
        maxCompressedBytes: Int,
        maxUncompressedBytes: Int,
    ): ByteArray {
        val output = BoundedByteOutput(maxCompressedBytes)
        output.writeByte(MAGIC_V2.toInt())
        val writer = BoundedDeflateWriter(output, maxUncompressedBytes)
        try {
            writer.writeLong(captured)
            writer.writeInt(initialRow)
            writer.writeInt(initialPixels)
            writer.writeUtf8(title)
            writer.writeInt(lines.size)
            for (line in lines) {
                writer.writeUtf8(line)
            }
            writer.finish()
        } finally {
            writer.close()
        }
        return output.toByteArray()
    }

    fun decode(raw: ByteArray, maxDecompressedBytes: Int): DecodedPage {
        if (raw.isEmpty()) throw IOException("Empty page payload")
        return when (raw[0]) {
            MAGIC_V1_JSON -> decodeV1(raw)
            MAGIC_V2 -> decodeV2(raw, maxDecompressedBytes)
            else -> throw IOException("Unsupported page format: ${raw[0]}")
        }
    }

    private fun decodeV1(raw: ByteArray): DecodedPage {
        val obj = JSONObject(raw.decodeToString())
        val title = obj.getString("title")
        val captured = obj.getLong("time")
        val initialRow = obj.getInt("row")
        val initialPixels = obj.getInt("pixels")
        val lines = obj.getJSONArray("lines")
        val lineList = List(lines.length()) { lines.getString(it) }
        return DecodedPage(title, captured, initialRow, initialPixels, lineList)
    }

    private fun decodeV2(raw: ByteArray, maxDecompressedBytes: Int): DecodedPage {
        if (raw.size < 2) throw IOException("Truncated v2 page header")
        val reader = BoundedInflaterReader(raw, offset = 1, length = raw.size - 1, maxDecompressedBytes)
        try {
            val captured = reader.readLong()
            val initialRow = reader.readInt()
            val initialPixels = reader.readInt()
            val titleLen = reader.readInt()
            val title = reader.readUtf8(titleLen)
            val lineCount = reader.readInt()
            if (lineCount < 0 || lineCount.toLong() * 4L > reader.maxRemainingBytes()) {
                throw IOException("Invalid v2 line count: $lineCount")
            }
            val lines = ArrayList<String>(minOf(lineCount, INITIAL_LINE_CAPACITY))
            for (i in 0 until lineCount) {
                val lineLen = reader.readInt()
                lines.add(reader.readUtf8(lineLen))
            }
            reader.verifyEof()
            return DecodedPage(title, captured, initialRow, initialPixels, lines)
        } finally {
            reader.close()
        }
    }

    private class BoundedByteOutput(private val maxBytes: Int) {
        private var buf = ByteArray(minOf(INITIAL_OUTPUT_BYTES, maxBytes.coerceAtLeast(1)))
        private var size = 0

        fun writeByte(value: Int) {
            if (size >= maxBytes) throw IllegalArgumentException(PAGE_LIMIT_MESSAGE)
            ensureCapacity(size + 1)
            buf[size++] = value.toByte()
        }

        fun write(src: ByteArray, offset: Int, length: Int) {
            if (length <= 0) return
            if (length > maxBytes - size) throw IllegalArgumentException(PAGE_LIMIT_MESSAGE)
            ensureCapacity(size + length)
            System.arraycopy(src, offset, buf, size, length)
            size += length
        }

        fun toByteArray(): ByteArray = if (size == buf.size) buf else buf.copyOf(size)

        private fun ensureCapacity(needed: Int) {
            if (needed <= buf.size) return
            var next = buf.size
            while (next < needed) {
                next = if (next >= maxBytes / 2) maxBytes else next * 2
            }
            buf = buf.copyOf(next)
        }
    }

    private class BoundedDeflateWriter(
        private val out: BoundedByteOutput,
        private val maxUncompressedBytes: Int,
    ) {
        private val deflater = Deflater(Deflater.BEST_SPEED)
        private val inBuf = ByteArray(IO_BUFFER_BYTES)
        private val outBuf = ByteArray(IO_BUFFER_BYTES)
        private var inPos = 0
        private var uncompressedBytes = 0L

        fun writeLong(value: Long) {
            writeInt((value ushr 32).toInt())
            writeInt(value.toInt())
        }

        fun writeInt(value: Int) {
            countUncompressed(4)
            if (inBuf.size - inPos < 4) flushInput()
            inBuf[inPos++] = (value ushr 24).toByte()
            inBuf[inPos++] = (value ushr 16).toByte()
            inBuf[inPos++] = (value ushr 8).toByte()
            inBuf[inPos++] = value.toByte()
        }

        fun writeUtf8(value: String) {
            val bytes = value.encodeToByteArray()
            writeInt(bytes.size)
            if (bytes.isEmpty()) return
            countUncompressed(bytes.size)
            writeRawBytes(bytes)
        }

        fun finish() {
            flushInput()
            deflater.finish()
            while (!deflater.finished()) {
                val n = deflater.deflate(outBuf, 0, outBuf.size)
                if (n > 0) out.write(outBuf, 0, n)
            }
        }

        fun close() {
            deflater.end()
        }

        private fun countUncompressed(delta: Int) {
            uncompressedBytes += delta
            require(uncompressedBytes <= maxUncompressedBytes) { PAGE_LIMIT_MESSAGE }
        }

        private fun writeRawBytes(bytes: ByteArray) {
            if (bytes.size <= inBuf.size - inPos) {
                System.arraycopy(bytes, 0, inBuf, inPos, bytes.size)
                inPos += bytes.size
                return
            }
            flushInput()
            if (bytes.size >= inBuf.size) {
                deflateChunk(bytes, 0, bytes.size)
            } else {
                System.arraycopy(bytes, 0, inBuf, 0, bytes.size)
                inPos = bytes.size
            }
        }

        private fun flushInput() {
            if (inPos == 0) return
            deflateChunk(inBuf, 0, inPos)
            inPos = 0
        }

        private fun deflateChunk(src: ByteArray, offset: Int, length: Int) {
            deflater.setInput(src, offset, length)
            while (!deflater.needsInput()) {
                val n = deflater.deflate(outBuf, 0, outBuf.size)
                if (n > 0) out.write(outBuf, 0, n)
            }
        }
    }

    private class BoundedInflaterReader(
        raw: ByteArray,
        offset: Int,
        length: Int,
        private val maxDecompressedBytes: Int,
    ) {
        private val inflater = Inflater()
        private val buf = ByteArray(IO_BUFFER_BYTES)
        private var pos = 0
        private var limit = 0
        private var totalInflated = 0L

        init {
            inflater.setInput(raw, offset, length)
        }

        fun maxRemainingBytes(): Long = maxDecompressedBytes.toLong() - totalInflated + (limit - pos)

        fun readInt(): Int {
            if (limit - pos >= 4) {
                val v = ((buf[pos].toInt() and 0xFF) shl 24) or
                    ((buf[pos + 1].toInt() and 0xFF) shl 16) or
                    ((buf[pos + 2].toInt() and 0xFF) shl 8) or
                    (buf[pos + 3].toInt() and 0xFF)
                pos += 4
                return v
            }
            return (readUnsignedByte() shl 24) or
                (readUnsignedByte() shl 16) or
                (readUnsignedByte() shl 8) or
                readUnsignedByte()
        }

        fun readLong(): Long {
            val hi = readInt().toLong()
            val lo = readInt().toLong() and 0xFFFF_FFFFL
            return (hi shl 32) or lo
        }

        fun readUtf8(byteLen: Int): String {
            if (byteLen < 0 || byteLen.toLong() > maxRemainingBytes()) {
                throw IOException("Invalid v2 string length: $byteLen")
            }
            if (byteLen == 0) return ""
            if (byteLen <= limit - pos) {
                val value = String(buf, pos, byteLen, Charsets.UTF_8)
                pos += byteLen
                return value
            }
            if (byteLen <= LARGE_STRING_THRESHOLD) {
                val out = ByteArray(byteLen)
                var written = 0
                while (written < byteLen) {
                    val available = limit - pos
                    if (available == 0) {
                        if (!refill()) throw EOFException("Truncated v2 string")
                        continue
                    }
                    val take = minOf(available, byteLen - written)
                    System.arraycopy(buf, pos, out, written, take)
                    pos += take
                    written += take
                }
                return String(out, 0, byteLen, Charsets.UTF_8)
            }
            val out = BoundedByteOutput(byteLen)
            var remaining = byteLen
            while (remaining > 0) {
                val available = limit - pos
                if (available == 0) {
                    if (!refill()) throw EOFException("Truncated v2 string")
                    continue
                }
                val take = minOf(available, remaining)
                out.write(buf, pos, take)
                pos += take
                remaining -= take
            }
            return String(out.toByteArray(), 0, byteLen, Charsets.UTF_8)
        }

        fun verifyEof() {
            if (pos < limit || refill()) throw IOException("Trailing decompressed bytes")
            if (!inflater.finished() || inflater.remaining != 0) throw IOException("Trailing compressed bytes")
        }

        fun close() {
            inflater.end()
        }

        private fun readUnsignedByte(): Int {
            if (pos >= limit && !refill()) throw EOFException("Unexpected end of v2 stream")
            return buf[pos++].toInt() and 0xFF
        }

        private fun refill(): Boolean {
            pos = 0
            limit = 0
            while (!inflater.finished()) {
                val n = inflater.inflate(buf, 0, buf.size)
                if (n > 0) {
                    totalInflated += n
                    if (totalInflated > maxDecompressedBytes) {
                        throw IOException("Decompressed page exceeds limit")
                    }
                    limit = n
                    return true
                }
                if (inflater.finished()) return false
                if (inflater.needsDictionary() || inflater.needsInput()) {
                    throw IOException("Truncated or invalid deflate stream")
                }
                throw IOException("Unexpected deflate state")
            }
            return false
        }
    }
}

/** Only rendered text is eligible for history. The identity and address book use separate keys. */
internal class Vault(
    private val dir: File,
    val io: CoroutineDispatcher = AppDispatchers().io,
    keys: KeyProvider = AndroidKeyStoreProvider,
    files: EntryFileStore = AndroidAtomicFileStore,
) : HistoryStore {
    constructor(context: Context, io: CoroutineDispatcher = AppDispatchers().io) :
        this(File(context.noBackupFilesDir, "ghost-link"), io)

    private val identityBox = EncryptedBox(dir, "ghost.identity.v1", keys, files)
    private val book = AddressBook(identityBox)
    private val archive = HistoryArchive(EncryptedBox(dir, "ghost.history.v1", keys, files))
    private val device = SecretBlob(identityBox, "device")
    private val policies = HistoryPrivacy(this, io, ::privateMode)
    override val privacy: ReaderPrivacy get() = policies
    private val deleted = mutableSetOf<String>()
    private val checkpoints = HistoryCheckpoints(this, io) { saved ->
        if (!isPrivate(saved.id) && saved.id !in deleted) archive.saveCheckpoint(saved)
    }

    // The original 32-byte seed and its biometric envelope share one atomic file.
    // A locked device must never silently fall back to a new identity.
    @Synchronized fun protected() = device.isWrapped()
    @Synchronized fun secret(): ByteArray = device.readSeed()
    @Synchronized fun envelope(): ByteArray = device.readEnvelope()
    @Synchronized fun replaceDevice(expected: ByteArray, replacement: ByteArray) =
        device.replace(expected, replacement)

    @Synchronized fun clearMemoryCache() {
        book.clearCache()
        archive.clearCache()
    }

    @Synchronized fun resetInvalidIdentity() {
        check(protected())
        File(dir, "transfers").deleteRecursively()
        clear()
        resume(null)
        book.delete()
        clearMemoryCache()
        check(!book.exists() && archive.prune().isEmpty())
        device.delete()
        policies.reset()
    }

    fun hasResume() = identityBox.exists("resume")
    @Synchronized fun resume(id: String?, reading: Boolean = false) {
        if (id == null) identityBox.delete("resume")
        else identityBox.write("resume", JSONObject().put("id", id).put("reading", reading).toString().encodeToByteArray())
    }

    @Synchronized fun restore(hosts: List<Host>, remotes: List<Remote>, pages: List<SavedPage>): Attach? {
        val saved = identityBox.read("resume")?.let { JSONObject(it.decodeToString()) } ?: return null
        val remote = remotes.find { it.id == saved.getString("id") } ?: return null
        val host = hosts.find { it.id == remote.host } ?: return null
        val cached = pages.find { it.id == remote.id && !remote.privateHistory }
        return Attach(host, remote, false, cached, saved.optBoolean("reading") && cached != null)
    }

    @Synchronized fun restore(hosts: List<Host>, remotes: List<Remote>): Attach? {
        val saved = identityBox.read("resume")?.let { JSONObject(it.decodeToString()) } ?: return null
        val remote = remotes.find { it.id == saved.getString("id") } ?: return null
        val host = hosts.find { it.id == remote.host } ?: return null
        val cached = if (remote.privateHistory) null else archive.page(remote.id)
        return Attach(host, remote, false, cached, saved.optBoolean("reading") && cached != null)
    }

    @Synchronized fun remember(host: Host) = book.update(host.id,
        JSONObject().put("label", host.label).put("ticket", host.ticket))

    @Synchronized fun remember(remote: Remote) {
        book.update(remote.id, JSONObject().put("label", remote.label).put("host", remote.host)
            .put("private", remote.privateHistory))
        if (remote.privateHistory) {
            checkpoints.discard(remote.id)
            archive.deleteFiles(remote.id)
            archive.removeFromIndex(listOf(remote.id))
            policies.committed(remote.id, true)
        }
    }

    @Synchronized fun rename(remote: Remote) {
        val entries = book.mutableEntries()
        val item = entries.getJSONObject(remote.id)
        require(item.getString("host") == remote.host)
        item.put("label", remote.label)
        book.write(entries)
    }

    // Apply only the shortcuts checked before the network call. A new shell may have
    // been saved in the meantime. Reading copies have their own retention policy.
    @Synchronized fun removeShortcuts(stale: List<Remote>): Boolean {
        if (stale.isEmpty()) return false
        val entries = book.mutableEntries()
        var changed = false
        for (remote in stale) {
            if (entries.optJSONObject(remote.id)?.optString("host") != remote.host) continue
            entries.remove(remote.id)
            changed = true
        }
        if (changed) book.write(entries)
        return changed
    }

    @Synchronized fun forget(id: String) {
        if (id.matches(Regex("[a-f0-9]{64}"))) File(dir, "transfers/$id").deleteRecursively()
        val entries = book.mutableEntries()
        val removed = entries.keys().asSequence().toList()
            .filter { it == id || entries.getJSONObject(it).optString("host") == id }
        removed.forEach { removedId ->
            entries.remove(removedId)
            checkpoints.discard(removedId)
            archive.deleteFiles(removedId)
            deleted.add(removedId)
            policies.cancelPending(removedId)
        }
        if (removed.isNotEmpty()) archive.removeFromIndex(removed)
        book.write(entries)
    }

    @Synchronized fun hosts(): List<Host> = book.hosts()

    @Synchronized fun remotes(): List<Remote> = book.remotes(
        onPrivate = { id -> if (!privacy[id].changing) policies.committed(id, true) },
        isPrivate = ::isPrivate,
    )

    @Synchronized override fun privateMode(id: String, enabled: Boolean) {
        checkpoints.discard(id)
        if (enabled) {
            archive.deleteFiles(id)
            archive.removeFromIndex(listOf(id))
        }
        val entries = book.mutableEntries()
        entries.optJSONObject(id)?.let {
            it.put("private", enabled)
            book.write(entries)
        }
        if (!enabled) {
            // Drop any private-period work submitted while updating the address book.
            checkpoints.discard(id)
        }
        policies.committed(id, enabled)
    }

    override fun isPrivate(id: String) = !privacy[id].canSave

    @Synchronized fun deletePage(id: String) {
        checkpoints.discard(id)
        archive.deleteFiles(id)
        archive.removeFromIndex(listOf(id))
        deleted.add(id)
        policies.cancelPending(id)
    }

    @Synchronized override fun begin(id: String) {
        if (deleted.remove(id)) checkpoints.discard(id)
    }

    override fun checkpoint(saved: SavedPage, report: (Boolean) -> Unit) {
        if (!isPrivate(saved.id)) checkpoints.submit(saved, report)
    }

    @Synchronized fun save(id: String, title: String, page: ReadingPage, captured: Long) {
        if (isPrivate(id) || id in deleted) return
        archive.save(id, title, page, captured)
    }

    @Synchronized fun saveAnchor(id: String, captured: Long, row: Int, pixels: Int): Boolean {
        if (isPrivate(id) || id in deleted) return false
        return archive.saveAnchor(id, captured, row, pixels)
    }

    @Synchronized fun clear() {
        deleted.addAll(checkpoints.clear())
        for (id in archive.listPageIds()) {
            checkpoints.discard(id)
            archive.deleteFiles(id)
            deleted.add(id)
            policies.cancelPending(id)
        }
        archive.clearAllFiles()
    }

    @Synchronized fun page(id: String): SavedPage? = archive.page(id)
    @Synchronized fun pageSummaries(): List<PageSummary> = archive.summaries()
    @Synchronized fun pages(): List<SavedPage> = archive.pages()
}

internal interface DeviceNameStore {
    val current: StateFlow<DevicesConfig>
    fun set(deviceId: String, name: String?)
}

internal object EmptyDeviceNameStore : DeviceNameStore {
    override val current: StateFlow<DevicesConfig> = MutableStateFlow(DevicesConfig())
    override fun set(deviceId: String, name: String?) = Unit
}

internal interface LinkLibraryOwner {
    val library: LinkLibrary
}

internal class LinkLibrary(
    context: Context,
    io: CoroutineDispatcher,
    val deviceNames: DeviceNameStore = EmptyDeviceNameStore,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + io),
) {
    val vault = Vault(context, io)
    val socket = LinkExecSocket(context, vault, deviceNames.current).apply { startAsync(scope, io) }
}
