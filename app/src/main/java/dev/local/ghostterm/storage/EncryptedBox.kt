package dev.local.ghostterm.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.KeyStoreException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class FileStat(val length: Long, val lastModified: Long)

internal interface KeyProvider {
    fun getOrCreate(alias: String): SecretKey
    fun invalidate(alias: String) {}
}

internal object AndroidKeyStoreProvider : KeyProvider {
    private val cache = mutableMapOf<String, SecretKey>()

    @Synchronized override fun getOrCreate(alias: String): SecretKey =
        cache[alias] ?: loadOrCreate(alias).also { cache[alias] = it }

    @Synchronized override fun invalidate(alias: String) {
        cache.remove(alias)
    }

    private fun loadOrCreate(alias: String): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }
}

internal interface EntryFileStore {
    fun exists(file: File): Boolean
    fun read(file: File): ByteArray?
    fun write(file: File, iv: ByteArray, ciphertext: ByteArray)
    fun delete(file: File)
    fun stat(file: File): FileStat? =
        if (file.exists()) FileStat(file.length(), file.lastModified()) else null
    fun touch(file: File, now: Long): Boolean =
        file.exists() && file.setLastModified(now)
}

internal object AndroidAtomicFileStore : EntryFileStore {
    // On API 26-29, AtomicFile.startWrite() moves baseFile to baseFile.bak before creating the
    // replacement; a crash mid-write leaves only .bak, which AtomicFile.readFully() recovers.
    override fun exists(file: File): Boolean = file.exists() || File("${file.path}.bak").exists()

    override fun stat(file: File): FileStat? {
        val target = when {
            file.exists() -> file
            else -> File("${file.path}.bak").takeIf { it.exists() }
        } ?: return null
        return FileStat(target.length(), target.lastModified())
    }

    override fun touch(file: File, now: Long): Boolean {
        val target = if (file.exists()) file else File("${file.path}.bak").takeIf { it.exists() } ?: return false
        return target.setLastModified(now)
    }

    override fun read(file: File): ByteArray? = try {
        AtomicFile(file).readFully()
    } catch (_: FileNotFoundException) {
        null
    }

    override fun write(file: File, iv: ByteArray, ciphertext: ByteArray) {
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
            out.write(iv)
            out.write(ciphertext)
            atomic.finishWrite(out)
        } catch (failure: Exception) {
            atomic.failWrite(out)
            throw failure
        }
    }

    override fun delete(file: File) {
        AtomicFile(file).delete()
    }
}

/**
 * Thread-safe directory of named AES-256-GCM encrypted atomic files bound to one KeyStore [alias].
 *
 * Each entry's name is authenticated as GCM AAD so files cannot be swapped across names
 * or read across distinct [alias] boxes.
 */
internal class EncryptedBox(
    val dir: File,
    private val alias: String,
    private val keys: KeyProvider = AndroidKeyStoreProvider,
    private val files: EntryFileStore = AndroidAtomicFileStore,
) {
    private val lock = Any()
    private var cachedKey: SecretKey? = null

    init {
        dir.mkdirs()
    }

    private fun entry(name: String): File {
        require(ENTRY_NAME.matches(name)) { "Invalid entry name: $name" }
        return File(dir, name)
    }

    private fun keyLocked(): SecretKey =
        cachedKey ?: keys.getOrCreate(alias).also { cachedKey = it }

    private fun invalidateKeyLocked() {
        cachedKey = null
        keys.invalidate(alias)
    }

    private inline fun <T> withKeyRetryLocked(block: (SecretKey) -> T): T {
        val first = keyLocked()
        return try {
            block(first)
        } catch (invalidated: KeyPermanentlyInvalidatedException) {
            invalidateKeyLocked()
            throw invalidated
        } catch (failure: Exception) {
            if (failure !is InvalidKeyException && failure !is KeyStoreException) throw failure
            invalidateKeyLocked()
            val refreshed = keyLocked()
            if (refreshed === first) throw failure
            block(refreshed)
        }
    }

    fun isValidName(name: String): Boolean = ENTRY_NAME.matches(name)

    fun exists(name: String): Boolean = synchronized(lock) { files.exists(entry(name)) }

    fun stat(name: String): FileStat? = synchronized(lock) { files.stat(entry(name)) }

    fun touch(name: String, now: Long = System.currentTimeMillis()): Boolean =
        synchronized(lock) { files.touch(entry(name), now) }

    fun write(name: String, plaintext: ByteArray) = synchronized(lock) {
        val target = entry(name)
        val (iv, encoded) = withKeyRetryLocked { key ->
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(name.encodeToByteArray())
            val generatedIv = cipher.iv
            check(generatedIv.size == IV_SIZE) { "Expected $IV_SIZE-byte GCM IV (got ${generatedIv.size})" }
            generatedIv to cipher.doFinal(plaintext)
        }
        files.write(target, iv, encoded)
    }

    fun read(name: String): ByteArray? = synchronized(lock) {
        val bytes = files.read(entry(name)) ?: return null
        require(bytes.size >= IV_SIZE) { "Corrupt encrypted entry: $name" }
        withKeyRetryLocked { key ->
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, bytes, 0, IV_SIZE))
            cipher.updateAAD(name.encodeToByteArray())
            cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE)
        }
    }

    fun delete(name: String) = synchronized(lock) { files.delete(entry(name)) }

    fun list(prefix: String): List<String> = synchronized(lock) {
        dir.listFiles().orEmpty()
            .map { it.name }
            .filter { it.startsWith(prefix) && it.length > prefix.length && ENTRY_NAME.matches(it) }
    }

    /**
     * Retain newest entries starting with [prefix] within count, byte, and age budgets;
     * delete all others and return the surviving entry names newest-first.
     */
    fun prune(
        prefix: String,
        maxFiles: Int,
        maxBytes: Long,
        maxAgeMillis: Long,
        now: Long = System.currentTimeMillis(),
    ): List<String> = synchronized(lock) {
        var total = 0L
        dir.listFiles().orEmpty()
            .filter { it.name.startsWith(prefix) && it.name.length > prefix.length && ENTRY_NAME.matches(it.name) }
            .sortedByDescending { it.lastModified() }
            .filterIndexed { index, file ->
                total += file.length()
                val keep = index < maxFiles && total <= maxBytes && now - file.lastModified() < maxAgeMillis
                if (!keep) files.delete(file)
                keep
            }
            .map { it.name }
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        const val TAG_BITS = 128
        val ENTRY_NAME = Regex("[a-zA-Z0-9_-]{1,100}")
    }
}
