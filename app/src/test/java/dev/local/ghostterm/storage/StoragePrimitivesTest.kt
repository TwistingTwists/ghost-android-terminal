package dev.local.ghostterm.storage

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StoragePrimitivesTest {
    @get:Rule val temp = TemporaryFolder()

    private class MemoryKeyProvider : KeyProvider {
        private val keys = mutableMapOf<String, SecretKey>()
        override fun getOrCreate(alias: String): SecretKey = keys.getOrPut(alias) {
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
    }

    private object JvmFileStore : EntryFileStore {
        override fun exists(file: File): Boolean = file.exists()
        override fun read(file: File): ByteArray? = if (file.exists()) file.readBytes() else null
        override fun write(file: File, iv: ByteArray, ciphertext: ByteArray) {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.outputStream().use {
                it.write(iv)
                it.write(ciphertext)
            }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        override fun delete(file: File) { file.delete() }
    }

    private fun box(alias: String = "test.v1", keys: KeyProvider = MemoryKeyProvider()) =
        EncryptedBox(temp.root, alias, keys, JvmFileStore)

    @Test fun roundTripAndAadPreventsFileSwapping() {
        val keys = MemoryKeyProvider()
        val box = box("identity.v1", keys)
        box.write("alpha", "secret-a".encodeToByteArray())
        assertTrue(box.exists("alpha"))
        assertEquals("secret-a", box.read("alpha")?.decodeToString())

        // Copying alpha's ciphertext to beta must fail GCM AAD verification.
        File(temp.root, "alpha").copyTo(File(temp.root, "beta"))
        assertThrows(AEADBadTagException::class.java) { box.read("beta") }

        // Reading with a separate alias box must fail decryption.
        val otherBox = box("history.v1", keys)
        assertThrows(AEADBadTagException::class.java) { otherBox.read("alpha") }
    }

    @Test fun rejectsInvalidEntryNames() {
        val box = box()
        assertThrows(IllegalArgumentException::class.java) { box.write("../escape", byteArrayOf(1)) }
        assertThrows(IllegalArgumentException::class.java) { box.write("bad.name", byteArrayOf(1)) }
        assertThrows(IllegalArgumentException::class.java) { box.write("", byteArrayOf(1)) }
    }

    @Test fun pruneEnforcesCountBytesAndAge() {
        val box = box("history.v1")
        val now = 1_000_000L
        box.write("page-old", ByteArray(32))
        File(temp.root, "page-old").setLastModified(now - 20_000L)
        box.write("page-mid", ByteArray(32))
        File(temp.root, "page-mid").setLastModified(now - 5_000L)
        box.write("page-new", ByteArray(32))
        File(temp.root, "page-new").setLastModified(now - 1_000L)
        // Non-matching file must stay untouched.
        box.write("book", ByteArray(16))

        val kept = box.prune(prefix = "page-", maxFiles = 2, maxBytes = 10_000L, maxAgeMillis = 10_000L, now = now)
        assertEquals(listOf("page-new", "page-mid"), kept)
        assertFalse(box.exists("page-old"))
        assertTrue(box.exists("book"))

        val byCount = box.prune(prefix = "page-", maxFiles = 1, maxBytes = 10_000L, maxAgeMillis = 10_000L, now = now)
        assertEquals(listOf("page-new"), byCount)
        assertFalse(box.exists("page-mid"))
    }

    @Test fun secretBlobZeroesOnUseAndEnforcesEnvelopeCas() {
        val box = box("identity.v1")
        val secret = SecretBlob(box, "device")
        assertFalse(secret.isWrapped())

        lateinit var borrowed: ByteArray
        val copy = secret.useSecret { bytes ->
            borrowed = bytes
            assertEquals(SecretBlob.SEED_SIZE, bytes.size)
            bytes.copyOf()
        }
        // useSecret must wipe the borrowed seed buffer on exit.
        assertTrue(borrowed.all { it == 0.toByte() })

        // Repeated reads return the same stored seed.
        val readAgain = secret.readSeed()
        assertArrayEquals(copy, readAgain)

        // Compare-and-swap into a 60-byte biometric envelope.
        val envelope = ByteArray(SecretBlob.ENVELOPE_SIZE) { (it + 1).toByte() }
        assertThrows(IllegalStateException::class.java) { secret.replace(ByteArray(32), envelope) }
        secret.replace(readAgain, envelope)
        assertTrue(secret.isWrapped())

        // Wrapped identity must never silently fall back to creating a new seed.
        assertThrows(IllegalStateException::class.java) { secret.readSeed() }
        assertArrayEquals(envelope, secret.readEnvelope())

        secret.delete()
        assertFalse(secret.isWrapped())
    }
}
