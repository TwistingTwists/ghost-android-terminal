package dev.local.ghostterm.link

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import dev.local.ghostterm.core.ReadingPage
import dev.local.ghostterm.reader.HistoryStore
import dev.local.ghostterm.reader.SavedPage
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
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
    init { dir.mkdirs() }
    private val privateIds = mutableSetOf<String>()
    private val deleted = mutableSetOf<String>()
    private fun key(name: String): SecretKey {
        val alias = if (name.startsWith("page-")) "ghost.history.v1" else "ghost.identity.v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    private fun file(name: String): AtomicFile {
        require(name.matches(Regex("[a-zA-Z0-9_-]{1,100}")))
        return AtomicFile(File(dir, name))
    }

    private fun write(name: String, bytes: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(name))
        cipher.updateAAD(name.encodeToByteArray())
        val encoded = cipher.doFinal(bytes)
        val atomic = file(name)
        val out = atomic.startWrite()
        try {
            out.write(cipher.iv)
            out.write(encoded)
            atomic.finishWrite(out)
        } catch (failure: Exception) {
            atomic.failWrite(out)
            throw failure
        }
    }

    private fun read(name: String): ByteArray? {
        val atomic = file(name)
        if (!atomic.baseFile.exists()) return null
        val bytes = atomic.readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(name), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(name.encodeToByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12)
    }

    // The original 32-byte seed and its biometric envelope share one atomic file.
    // A locked device must never silently fall back to a new identity.
    @Synchronized fun protected() = read("device")?.size?.let { it != 32 } ?: false
    @Synchronized fun secret(): ByteArray = read("device")?.also { check(it.size == 32) } ?: ByteArray(32).also {
        SecureRandom().nextBytes(it)
        write("device", it)
    }

    @Synchronized fun envelope() = checkNotNull(read("device")).also { check(it.size == 60) }

    @Synchronized fun replaceDevice(expected: ByteArray, replacement: ByteArray) {
        check(expected.contentEquals(read("device")))
        require(replacement.size == 32 || replacement.size == 60)
        write("device", replacement)
    }

    @Synchronized fun resetInvalidIdentity() {
        check(protected())
        File(dir, "transfers").deleteRecursively()
        clear()
        resume(null)
        file("book").delete()
        check(!file("book").baseFile.exists() && prune().isEmpty())
        file("device").delete()
        check(!file("device").baseFile.exists())
        privateIds.clear()
    }

    fun hasResume() = file("resume").baseFile.exists()
    @Synchronized fun resume(id: String?, reading: Boolean = false) {
        if (id == null) file("resume").delete()
        else write("resume", JSONObject().put("id", id).put("reading", reading).toString().encodeToByteArray())
    }

    @Synchronized fun restore(hosts: List<Host>, remotes: List<Remote>, pages: List<SavedPage>): Attach? {
        val saved = read("resume")?.let { JSONObject(it.decodeToString()) } ?: return null
        val remote = remotes.find { it.id == saved.getString("id") } ?: return null
        val host = hosts.find { it.id == remote.host } ?: return null
        val cached = pages.find { it.id == remote.id && !remote.privateHistory }
        return Attach(host, remote, false, cached, saved.optBoolean("reading") && cached != null)
    }

    private fun book() = read("book")?.let { JSONObject(it.decodeToString()) } ?: JSONObject()
    private fun update(id: String, item: JSONObject?) {
        val book = book()
        if (item == null) book.remove(id) else book.put(id, item)
        write("book", book.toString().encodeToByteArray())
    }

    @Synchronized fun remember(host: Host) = update(host.id,
        JSONObject().put("label", host.label).put("ticket", host.ticket))
    @Synchronized fun remember(remote: Remote) {
        update(remote.id, JSONObject().put("label", remote.label).put("host", remote.host)
            .put("private", remote.privateHistory))
        if (remote.privateHistory) privateIds.add(remote.id)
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
        if (changed) write("book", entries.toString().encodeToByteArray())
        return changed
    }

    @Synchronized fun forget(id: String) {
        if (id.matches(Regex("[a-f0-9]{64}"))) File(dir, "transfers/$id").deleteRecursively()
        val entries = book()
        entries.keys().asSequence().toList().filter { it == id || entries.getJSONObject(it).optString("host") == id }
            .forEach { entries.remove(it); deletePage(it) }
        write("book", entries.toString().encodeToByteArray())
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
            if (entry.optBoolean("private")) privateIds.add(id)
            if (entry.has("host")) Remote(id, entry.getString("label"), entry.getString("host"), id in privateIds) else null
        }.toList()
    }

    @Synchronized override fun privateMode(id: String, enabled: Boolean) {
        if (enabled) file("page-$id").delete()
        book().optJSONObject(id)?.let { update(id, it.put("private", enabled)) }
        if (enabled) {
            privateIds.add(id)
        } else privateIds.remove(id)
    }
    @Synchronized override fun isPrivate(id: String) = id in privateIds
    @Synchronized fun deletePage(id: String) {
        file("page-$id").delete()
        deleted.add(id)
    }
    @Synchronized override fun begin(id: String) { deleted.remove(id) }

    @Synchronized override fun save(id: String, title: String, page: ReadingPage, captured: Long) {
        if (id in privateIds || id in deleted) return
        val obj = JSONObject().put("title", title).put("time", captured).put("row", page.row)
            .put("pixels", page.offset).put("lines", JSONArray(page.lines))
        val bytes = obj.toString().encodeToByteArray()
        require(bytes.size <= 8 * 1024 * 1024) { "History exceeds the 8 MB limit." }
        write("page-$id", bytes)
        prune()
    }

    private fun prune(): List<File> {
        var total = 0L
        val now = System.currentTimeMillis()
        return dir.listFiles().orEmpty().filter { it.name.matches(Regex("page-[a-zA-Z0-9_-]+")) }
            .sortedByDescending { it.lastModified() }.filterIndexed { index, f ->
                total += f.length()
                val keep = index < 24 && total <= 32L * 1024 * 1024 && now - f.lastModified() < 604800000L
                if (!keep) file(f.name).delete()
                keep
            }
    }

    @Synchronized fun clear() = prune().forEach { deletePage(it.name.removePrefix("page-")) }
    @Synchronized fun pages(): List<SavedPage> = prune().mapNotNull { f ->
        try {
            val obj = JSONObject(checkNotNull(read(f.name)).decodeToString())
            val lines = obj.getJSONArray("lines")
            val page = ReadingPage(List(lines.length()) { lines.getString(it) }, obj.getInt("row"))
            page.anchor(page.row, obj.getInt("pixels"))
            SavedPage(f.name.removePrefix("page-"), obj.getString("title"), obj.getLong("time"), page)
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
