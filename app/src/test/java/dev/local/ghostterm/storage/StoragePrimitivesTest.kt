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

        // Truncated entry shorter than the 12-byte GCM IV must fail fast.
        File(temp.root, "short").writeBytes(ByteArray(5))
        assertThrows(IllegalArgumentException::class.java) { box.read("short") }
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
        box.write("page-old", ByteArray(64))
        File(temp.root, "page-old").setLastModified(now - 20_000L)
        box.write("page-mid", ByteArray(64))
        File(temp.root, "page-mid").setLastModified(now - 5_000L)
        box.write("page-new", ByteArray(64))
        File(temp.root, "page-new").setLastModified(now - 1_000L)
        // Non-matching file and over-100-char filename must stay untouched.
        box.write("book", ByteArray(16))
        val overlong = File(temp.root, "page-" + "a".repeat(100))
        overlong.writeBytes(ByteArray(16))

        // Age limit evicts page-old.
        val keptByAge = box.prune(prefix = "page-", maxFiles = 10, maxBytes = 10_000L, maxAgeMillis = 10_000L, now = now)
        assertEquals(listOf("page-new", "page-mid"), keptByAge)
        assertFalse(box.exists("page-old"))
        assertTrue(box.exists("book"))
        assertTrue(overlong.exists())

        // Byte budget evicts page-mid while keeping page-new (each file is 12 IV + 64 + 16 tag = 92 B).
        val oneFileSize = File(temp.root, "page-new").length()
        val keptByBytes = box.prune(prefix = "page-", maxFiles = 10, maxBytes = oneFileSize + 10, maxAgeMillis = 10_000L, now = now)
        assertEquals(listOf("page-new"), keptByBytes)
        assertFalse(box.exists("page-mid"))

        // Count limit of 0 evicts the remaining page.
        val keptByCount = box.prune(prefix = "page-", maxFiles = 0, maxBytes = 10_000L, maxAgeMillis = 10_000L, now = now)
        assertEquals(emptyList<String>(), keptByCount)
        assertFalse(box.exists("page-new"))
    }

    @Test fun secretBlobZeroesOnUseAndEnforcesEnvelopeCas() {
        val box = box("identity.v1")
        val secret = SecretBlob(box, "device")
        assertFalse(secret.isWrapped())
        assertThrows(IllegalStateException::class.java) { secret.readEnvelope() }

        lateinit var borrowed: ByteArray
        val copy = secret.useSecret { bytes ->
            borrowed = bytes
            assertEquals(SecretBlob.SEED_SIZE, bytes.size)
            bytes.copyOf()
        }
        // useSecret must wipe the borrowed seed buffer on exit.
        assertTrue(borrowed.all { it == 0.toByte() })

        // Repeated reads return the same stored seed, and readEnvelope rejects unwrapped seed.
        val readAgain = secret.readSeed()
        assertArrayEquals(copy, readAgain)
        assertThrows(IllegalStateException::class.java) { secret.readEnvelope() }

        // Compare-and-swap into a 60-byte biometric envelope; reject wrong expected or wrong size.
        val envelope = ByteArray(SecretBlob.ENVELOPE_SIZE) { (it + 1).toByte() }
        assertThrows(IllegalStateException::class.java) { secret.replace(ByteArray(32), envelope) }
        assertThrows(IllegalArgumentException::class.java) { secret.replace(readAgain, ByteArray(10)) }
        secret.replace(readAgain, envelope)
        assertTrue(secret.isWrapped())

        // Wrapped identity must never silently fall back to creating a new seed.
        assertThrows(IllegalStateException::class.java) { secret.readSeed() }
        assertArrayEquals(envelope, secret.readEnvelope())

        secret.delete()
        assertFalse(secret.isWrapped())
    }
}
