package dev.local.ghostterm.link

import android.content.Context
import dev.local.ghostterm.core.ReadingPage
import dev.local.ghostterm.reader.HistoryCheckpoints
import dev.local.ghostterm.reader.HistoryStore
import dev.local.ghostterm.reader.HistoryPrivacy
import dev.local.ghostterm.reader.ReaderPrivacy
import dev.local.ghostterm.reader.SavedPage
import dev.local.ghostterm.storage.EncryptedBox
import dev.local.ghostterm.storage.SecretBlob
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

internal data class Host(val id: String, val label: String, val ticket: String)
internal data class Remote(val id: String, val label: String, val host: String, val privateHistory: Boolean = false)

internal object LinkNative {
    init { System.loadLibrary("ghost_android") }
    external fun call(secret: ByteArray, ticket: String, operation: String, argument: String, data: Int, control: Int, scope: Long = 0): String
}

/** Only rendered text is eligible for history. The identity and address book use separate keys. */
internal class Vault(private val dir: File) : HistoryStore {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "ghost-link"))

    private val identityBox = EncryptedBox(dir, "ghost.identity.v1")
    private val historyBox = EncryptedBox(dir, "ghost.history.v1")
    private val device = SecretBlob(identityBox, "device")
    private val policies = HistoryPrivacy(this, ::privateMode)
    override val privacy: ReaderPrivacy get() = policies
    private val deleted = mutableSetOf<String>()
    private val checkpoints = HistoryCheckpoints(this) { saved ->
        save(saved.id, saved.title, saved.page, saved.time)
    }

    // The original 32-byte seed and its biometric envelope share one atomic file.
    // A locked device must never silently fall back to a new identity.
    @Synchronized fun protected() = device.isWrapped()
    @Synchronized fun secret(): ByteArray = device.readSeed()
    @Synchronized fun envelope(): ByteArray = device.readEnvelope()
    @Synchronized fun replaceDevice(expected: ByteArray, replacement: ByteArray) =
        device.replace(expected, replacement)

    @Synchronized fun resetInvalidIdentity() {
        check(protected())
        File(dir, "transfers").deleteRecursively()
        clear()
        resume(null)
        identityBox.delete("book")
        check(!identityBox.exists("book") && prune().isEmpty())
        device.delete()
        policies.reset()
    }

    @Synchronized fun hasResume() = identityBox.exists("resume")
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

    private fun book() = identityBox.read("book")?.let { JSONObject(it.decodeToString()) } ?: JSONObject()
    private fun update(id: String, item: JSONObject?) {
        val book = book()
        if (item == null) book.remove(id) else book.put(id, item)
        identityBox.write("book", book.toString().encodeToByteArray())
    }

    @Synchronized fun remember(host: Host) = update(host.id,
        JSONObject().put("label", host.label).put("ticket", host.ticket))
    @Synchronized fun remember(remote: Remote) {
        update(remote.id, JSONObject().put("label", remote.label).put("host", remote.host)
            .put("private", remote.privateHistory))
        if (remote.privateHistory) {
            checkpoints.discard(remote.id)
            historyBox.delete("page-${remote.id}")
            policies.committed(remote.id, true)
        }
    }

    @Synchronized fun rename(remote: Remote) {
        val item = book().getJSONObject(remote.id)
        require(item.getString("host") == remote.host)
        update(remote.id, item.put("label", remote.label))
    }

    // Apply only the shortcuts checked before the network call. A new shell may have
    // been saved in the meantime. Reading copies have their own retention policy.
    @Synchronized fun removeShortcuts(stale: List<Remote>): Boolean {
        if (stale.isEmpty()) return false
        val entries = book()
        var changed = false
        for (remote in stale) {
            if (entries.optJSONObject(remote.id)?.optString("host") != remote.host) continue
            entries.remove(remote.id)
            changed = true
        }
        if (changed) identityBox.write("book", entries.toString().encodeToByteArray())
        return changed
    }

    @Synchronized fun forget(id: String) {
        if (id.matches(Regex("[a-f0-9]{64}"))) File(dir, "transfers/$id").deleteRecursively()
        val entries = book()
        entries.keys().asSequence().toList().filter { it == id || entries.getJSONObject(it).optString("host") == id }
            .forEach { entries.remove(it); deletePage(it) }
        identityBox.write("book", entries.toString().encodeToByteArray())
    }

    @Synchronized fun hosts(): List<Host> {
        val entries = book()
        return entries.keys().asSequence().mapNotNull { id ->
            val entry = entries.getJSONObject(id)
            if (entry.has("ticket")) Host(id, entry.getString("label"), entry.getString("ticket")) else null
        }.toList()
    }

    @Synchronized fun remotes(): List<Remote> {
        val entries = book()
        return entries.keys().asSequence().mapNotNull { id ->
            val entry = entries.getJSONObject(id)
            if (entry.optBoolean("private") && !privacy[id].changing) policies.committed(id, true)
            if (entry.has("host")) Remote(id, entry.getString("label"), entry.getString("host"), isPrivate(id)) else null
        }.toList()
    }

    @Synchronized override fun privateMode(id: String, enabled: Boolean) {
        checkpoints.discard(id)
        if (enabled) historyBox.delete("page-$id")
        book().optJSONObject(id)?.let { update(id, it.put("private", enabled)) }
        if (!enabled) {
            // Drop any private-period work submitted while updating the address book.
            checkpoints.discard(id)
        }
        policies.committed(id, enabled)
    }
    override fun isPrivate(id: String) = !privacy[id].canSave
    @Synchronized fun deletePage(id: String) {
        checkpoints.discard(id)
        historyBox.delete("page-$id")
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
        val obj = JSONObject().put("title", title).put("time", captured).put("row", page.row)
            .put("pixels", page.offset).put("lines", JSONArray(page.lines))
        val bytes = obj.toString().encodeToByteArray()
        require(bytes.size <= 8 * 1024 * 1024) { "History exceeds the 8 MB limit." }
        historyBox.write("page-$id", bytes)
        prune()
    }

    private fun prune(): List<String> = historyBox.prune(
        prefix = "page-",
        maxFiles = 24,
        maxBytes = 32L * 1024 * 1024,
        maxAgeMillis = 604_800_000L,
    )

    @Synchronized fun clear() {
        deleted.addAll(checkpoints.clear())
        prune().forEach { deletePage(it.removePrefix("page-")) }
    }
    @Synchronized fun pages(): List<SavedPage> = prune().mapNotNull { name ->
        try {
            val obj = JSONObject(checkNotNull(historyBox.read(name)).decodeToString())
            val lines = obj.getJSONArray("lines")
            val page = ReadingPage(List(lines.length()) { lines.getString(it) }, obj.getInt("row"))
            page.anchor(page.row, obj.getInt("pixels"))
            SavedPage(name.removePrefix("page-"), obj.getString("title"), obj.getLong("time"), page)
        } catch (_: Exception) {
            // One unavailable key or damaged entry must not prevent opening other pages.
            null
        }
    }
}

internal object Library {
    @Volatile private var instance: Vault? = null
    @Volatile private var execInstance: LinkExecSocket? = null
    fun vault(context: Context): Vault = instance ?: synchronized(this) {
        instance ?: Vault(context.applicationContext).also { instance = it }
    }

    fun execSocket(context: Context): LinkExecSocket = execInstance ?: synchronized(this) {
        execInstance ?: run {
            val app = context.applicationContext
            LinkExecSocket(app, vault(app)).also { socket ->
                socket.start()
                execInstance = socket
            }
        }
    }
}
