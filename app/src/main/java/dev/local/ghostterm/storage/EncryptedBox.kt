package dev.local.ghostterm.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal fun interface KeyProvider {
    fun getOrCreate(alias: String): SecretKey
}

internal object AndroidKeyStoreProvider : KeyProvider {
    override fun getOrCreate(alias: String): SecretKey {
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
    override fun exists(file: File): Boolean = AtomicFile(file).baseFile.exists()

    override fun read(file: File): ByteArray? {
        val atomic = AtomicFile(file)
        return if (atomic.baseFile.exists()) atomic.readFully() else null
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
 * Directory of named AES-256-GCM encrypted atomic files bound to one KeyStore [alias].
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
    init {
        dir.mkdirs()
    }

    private fun entry(name: String): File {
        require(name.matches(ENTRY_NAME)) { "Invalid entry name: $name" }
        return File(dir, name)
    }

    fun exists(name: String): Boolean = files.exists(entry(name))

    fun write(name: String, plaintext: ByteArray) {
        val target = entry(name)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keys.getOrCreate(alias))
        cipher.updateAAD(name.encodeToByteArray())
        val encoded = cipher.doFinal(plaintext)
        files.write(target, cipher.iv, encoded)
    }

    fun read(name: String): ByteArray? {
        val bytes = files.read(entry(name)) ?: return null
        require(bytes.size >= IV_SIZE) { "Corrupt encrypted entry: $name" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keys.getOrCreate(alias), GCMParameterSpec(TAG_BITS, bytes, 0, IV_SIZE))
        cipher.updateAAD(name.encodeToByteArray())
        return cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE)
    }

    fun delete(name: String) = files.delete(entry(name))

    /**
     * Retain newest entries matching `<prefix>[a-zA-Z0-9_-]+` within count, byte, and age budgets;
     * delete all others and return the surviving entry names newest-first.
     */
    fun prune(
        prefix: String,
        maxFiles: Int,
        maxBytes: Long,
        maxAgeMillis: Long,
        now: Long = System.currentTimeMillis(),
    ): List<String> {
        val pattern = Regex("${Regex.escape(prefix)}[a-zA-Z0-9_-]+")
        var total = 0L
        return dir.listFiles().orEmpty()
            .filter { it.name.matches(pattern) }
            .sortedByDescending { it.lastModified() }
            .filterIndexed { index, file ->
                total += file.length()
                val keep = index < maxFiles && total <= maxBytes && now - file.lastModified() < maxAgeMillis
                if (!keep) delete(file.name)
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
