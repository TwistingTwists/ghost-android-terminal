package dev.local.ghostterm.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal fun interface KeyProvider {
    fun getOrCreate(alias: String): SecretKey
}

internal object AndroidKeyStoreProvider : KeyProvider {
    @Synchronized override fun getOrCreate(alias: String): SecretKey {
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
}

internal object AndroidAtomicFileStore : EntryFileStore {
    // On API 26-29, AtomicFile.startWrite() moves baseFile to baseFile.bak before creating the
    // replacement; a crash mid-write leaves only .bak, which AtomicFile.readFully() recovers.
    override fun exists(file: File): Boolean = file.exists() || File("${file.path}.bak").exists()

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

    init {
        dir.mkdirs()
    }

    private fun entry(name: String): File {
        require(ENTRY_NAME.matches(name)) { "Invalid entry name: $name" }
        return File(dir, name)
    }

    fun exists(name: String): Boolean = synchronized(lock) { files.exists(entry(name)) }

    fun write(name: String, plaintext: ByteArray) = synchronized(lock) {
        val target = entry(name)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keys.getOrCreate(alias))
        cipher.updateAAD(name.encodeToByteArray())
        val iv = cipher.iv
        check(iv.size == IV_SIZE) { "Expected $IV_SIZE-byte GCM IV (got ${iv.size})" }
        val encoded = cipher.doFinal(plaintext)
        files.write(target, iv, encoded)
    }

    fun read(name: String): ByteArray? = synchronized(lock) {
        val bytes = files.read(entry(name)) ?: return null
        require(bytes.size >= IV_SIZE) { "Corrupt encrypted entry: $name" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keys.getOrCreate(alias), GCMParameterSpec(TAG_BITS, bytes, 0, IV_SIZE))
        cipher.updateAAD(name.encodeToByteArray())
        cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE)
    }

    fun delete(name: String) = synchronized(lock) { files.delete(entry(name)) }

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
