package dev.local.ghostterm.storage

import java.security.SecureRandom

/**
 * Single-entry secret storage for a 32-byte identity seed or its 60-byte biometric envelope.
 *
 * ```
 *   Absent --[readSeed() / useSecret()]--> Seed(32B) <--[replace()]--> Envelope(60B)
 *     ^                                       |                              |
 *     +------------------[delete()]-----------+------------------------------+
 * ```
 *
 * A wrapped (60-byte) secret never silently falls back to generating a new seed.
 * Intermediate decrypted buffers are zeroed in `finally` blocks.
 */
internal class SecretBlob(
    private val box: EncryptedBox,
    private val name: String,
    private val random: SecureRandom = SecureRandom(),
) {
    @Synchronized fun isWrapped(): Boolean {
        val raw = box.read(name) ?: return false
        try {
            return raw.size != SEED_SIZE
        } finally {
            raw.fill(0)
        }
    }

    /** Return an owned 32-byte seed (generating and storing one if absent). Caller must zero it. */
    @Synchronized fun readSeed(): ByteArray {
        val existing = box.read(name)
        if (existing != null) {
            if (existing.size != SEED_SIZE) {
                existing.fill(0)
                error("Identity secret is wrapped (size=${existing.size})")
            }
            return existing
        }
        val created = ByteArray(SEED_SIZE)
        var stored = false
        try {
            random.nextBytes(created)
            box.write(name, created)
            stored = true
            return created
        } finally {
            if (!stored) created.fill(0)
        }
    }

    /** Borrow the 32-byte seed for [block] and zero the buffer unconditionally on exit. */
    fun <T> useSecret(block: (ByteArray) -> T): T {
        val seed = readSeed()
        try {
            return block(seed)
        } finally {
            seed.fill(0)
        }
    }

    /** Return an owned 60-byte biometric envelope. Caller must zero it. */
    @Synchronized fun readEnvelope(): ByteArray {
        val raw = checkNotNull(box.read(name)) { "Identity envelope missing" }
        if (raw.size != ENVELOPE_SIZE) {
            raw.fill(0)
            error("Expected 60-byte envelope (size=${raw.size})")
        }
        return raw
    }

    /** Compare-and-swap between the 32-byte seed and 60-byte biometric envelope. */
    @Synchronized fun replace(expected: ByteArray, replacement: ByteArray) {
        val current = box.read(name)
        try {
            check(current != null && expected.contentEquals(current))
            require(replacement.size == SEED_SIZE || replacement.size == ENVELOPE_SIZE)
            box.write(name, replacement)
        } finally {
            current?.fill(0)
        }
    }

    @Synchronized fun delete() {
        box.delete(name)
        check(!box.exists(name))
    }

    companion object {
        const val SEED_SIZE = 32
        const val ENVELOPE_SIZE = 60
    }
}
