package dev.local.ghostterm.link

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import dev.local.ghostterm.core.ReadingPage
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

internal data class SavedPage(val id: String, val title: String, val time: Long, val page: ReadingPage)
internal data class Host(val id: String, val label: String, val ticket: String)
internal data class Remote(val id: String, val label: String, val host: String, val privateHistory: Boolean = false)

internal object LinkNative {
    init { System.loadLibrary("ghost_android") }
    external fun call(secret: ByteArray, ticket: String, operation: String, argument: String, data: Int, control: Int): String
}

/** Only rendered text is eligible for history. The identity and address book use separate keys. */
internal class Vault(context: Context) {
    private val dir = File(context.noBackupFilesDir, "ghost-link").apply { mkdirs() }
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

    @Synchronized fun secret(): ByteArray = read("device") ?: ByteArray(32).also {
        SecureRandom().nextBytes(it)
        write("device", it)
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

    @Synchronized fun forget(id: String) {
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

    @Synchronized fun privateMode(id: String, enabled: Boolean) {
        if (enabled) file("page-$id").delete()
        book().optJSONObject(id)?.let { update(id, it.put("private", enabled)) }
        if (enabled) {
            privateIds.add(id)
        } else privateIds.remove(id)
    }
    @Synchronized fun isPrivate(id: String) = id in privateIds
    @Synchronized fun deletePage(id: String) {
        file("page-$id").delete()
        deleted.add(id)
    }
    @Synchronized fun begin(id: String) { deleted.remove(id) }

    @Synchronized fun save(id: String, title: String, page: ReadingPage, captured: Long) {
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
    fun vault(context: Context): Vault = instance ?: synchronized(this) {
        instance ?: Vault(context.applicationContext).also { instance = it }
    }
}
