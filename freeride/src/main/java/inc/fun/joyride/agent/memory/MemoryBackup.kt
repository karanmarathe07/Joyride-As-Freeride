package inc.`fun`.joyride.agent.memory

import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.TreeMap
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Self-contained encrypted backup for personal memory.
 *
 * File layout: `[magic "FRMEMBK1" (8)][iterations (4, big-endian)][salt (16)][iv (12)][ciphertext+tag]`.
 * The payload is UTF-8 JSON encrypted with AES-256-GCM using a key derived from the user's
 * passphrase with PBKDF2-HMAC-SHA256. The header is authenticated as GCM additional data, so KDF
 * parameters cannot be tampered with. Android Keystore keys are never part of the backup, which is
 * what lets a reinstall recover memories from the file plus the passphrase alone.
 *
 * Pure Kotlin/JCE so the format is covered by JVM unit tests.
 */
object MemoryBackup {
    const val MAGIC = "FRMEMBK1"
    const val DEFAULT_FILE_NAME = "freeride-memories.frmem"
    const val MIN_PASSPHRASE_CHARS = 8
    const val DEFAULT_ITERATIONS = 210_000
    const val MIN_ITERATIONS = 10_000
    const val MAX_ITERATIONS = 2_000_000
    const val MAX_BACKUP_BYTES = 4 * 1024 * 1024
    const val KEY_BYTES = 32
    const val SALT_BYTES = 16

    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val HEADER_BYTES = 8 + 4 + SALT_BYTES
    private const val FORMAT_NAME = "freeride-memory-backup"

    data class Payload(val entries: Map<String, MemoryEntry>, val exportedAtMs: Long)

    sealed class ReadResult {
        data class Ok(
            val payload: Payload,
            val key: ByteArray,
            val salt: ByteArray,
            val iterations: Int,
            val skipped: Int,
        ) : ReadResult()

        data class Failure(val code: String, val message: String) : ReadResult()
    }

    data class Created(
        val bytes: ByteArray,
        val key: ByteArray,
        val salt: ByteArray,
        val iterations: Int,
    )

    data class Merged(
        val entries: Map<String, MemoryEntry>,
        val added: Int,
        val updated: Int,
        val unchanged: Int,
        val skipped: Int,
    )

    /** Derives the backup key from [passphrase]. Exposed so a restore can re-arm auto-backup. */
    fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, KEY_BYTES * 8)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /** Creates a fresh backup with a new random salt and key derived from [passphrase]. */
    fun create(
        entries: Collection<MemoryEntry>,
        passphrase: String,
        exportedAtMs: Long = System.currentTimeMillis(),
    ): Created {
        require(passphrase.length >= MIN_PASSPHRASE_CHARS) {
            "Passphrase must be at least $MIN_PASSPHRASE_CHARS characters."
        }
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val key = deriveKey(passphrase, salt, DEFAULT_ITERATIONS)
        return Created(encode(entries, key, salt, DEFAULT_ITERATIONS, exportedAtMs), key, salt, DEFAULT_ITERATIONS)
    }

    /** Re-encrypts [entries] under an already derived key (used by auto-backup without the passphrase). */
    fun rewrite(
        entries: Collection<MemoryEntry>,
        key: ByteArray,
        salt: ByteArray,
        iterations: Int,
        exportedAtMs: Long = System.currentTimeMillis(),
    ): ByteArray? {
        if (key.size != KEY_BYTES || salt.size != SALT_BYTES || iterations !in MIN_ITERATIONS..MAX_ITERATIONS) {
            return null
        }
        return runCatching { encode(entries, key, salt, iterations, exportedAtMs) }.getOrNull()
    }

    fun read(bytes: ByteArray, passphrase: String): ReadResult {
        if (bytes.size < HEADER_BYTES + IV_BYTES + 16 || bytes.size > MAX_BACKUP_BYTES) {
            return ReadResult.Failure("invalid_file", "This file is not a Freeride memory backup.")
        }
        val magic = bytes.copyOfRange(0, MAGIC.length)
        if (!magic.contentEquals(MAGIC.toByteArray(Charsets.US_ASCII))) {
            return ReadResult.Failure("invalid_file", "This file is not a Freeride memory backup.")
        }
        val iterations = ByteBuffer.wrap(bytes, MAGIC.length, 4).int
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) {
            return ReadResult.Failure("invalid_file", "This file is not a Freeride memory backup.")
        }
        val salt = bytes.copyOfRange(MAGIC.length + 4, HEADER_BYTES)
        val iv = bytes.copyOfRange(HEADER_BYTES, HEADER_BYTES + IV_BYTES)
        val ciphertext = bytes.copyOfRange(HEADER_BYTES + IV_BYTES, bytes.size)
        val header = bytes.copyOfRange(0, HEADER_BYTES)
        val key = deriveKey(passphrase, salt, iterations)
        val plaintext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(header)
            cipher.doFinal(ciphertext)
        } catch (_: Exception) {
            return ReadResult.Failure("bad_passphrase", "Wrong passphrase, or this backup file is damaged.")
        }
        val parsed = runCatching { parse(plaintext) }.getOrNull()
            ?: return ReadResult.Failure("invalid_file", "This file is not a Freeride memory backup.")
        return ReadResult.Ok(parsed.first, key, salt, iterations, parsed.second)
    }

    /**
     * Merges backup entries into [existing] without ever deleting local entries.
     * A backup entry replaces a local entry only when it is strictly newer and has a different
     * value. Invalid, overlong, and forbidden secret entries are skipped.
     */
    fun merge(existing: Map<String, MemoryEntry>, incoming: Map<String, MemoryEntry>): Merged {
        val out = TreeMap<String, MemoryEntry>()
        for ((rawKey, entry) in existing) {
            val key = MemoryKeys.normalize(rawKey)
            val value = entry.value.trim()
            if (isRestorable(key, value)) out[key] = MemoryEntry(key, value, entry.updatedAtMs.coerceAtLeast(0L))
        }
        var added = 0
        var updated = 0
        var unchanged = 0
        var skipped = 0
        for ((rawKey, entry) in incoming) {
            val key = MemoryKeys.normalize(rawKey)
            val value = entry.value.trim()
            if (!isRestorable(key, value)) {
                skipped++
                continue
            }
            val local = out[key]
            if (local == null) {
                out[key] = MemoryEntry(key, value, entry.updatedAtMs.coerceAtLeast(0L))
                added++
            } else if (entry.updatedAtMs > local.updatedAtMs && value != local.value) {
                out[key] = MemoryEntry(key, value, entry.updatedAtMs)
                updated++
            } else {
                unchanged++
            }
        }
        return Merged(out, added, updated, unchanged, skipped)
    }

    private fun isRestorable(key: String, value: String): Boolean =
        MemoryKeys.isValid(key) &&
            value.isNotEmpty() &&
            value.length <= PersonalMemoryStore.MAX_VALUE_CHARS &&
            !MemoryAuthorization.isForbiddenSecretKey(key) &&
            !MemoryAuthorization.isForbiddenSecretValue(value)

    private fun encode(
        entries: Collection<MemoryEntry>,
        key: ByteArray,
        salt: ByteArray,
        iterations: Int,
        exportedAtMs: Long,
    ): ByteArray {
        val root = JSONObject()
            .put("format", FORMAT_NAME)
            .put("version", 1)
            .put("exported_at", exportedAtMs)
        val records = JSONObject()
        for (entry in entries.sortedBy { it.key }) {
            records.put(entry.key, JSONObject().put("v", entry.value).put("t", entry.updatedAtMs))
        }
        root.put("entries", records)
        val plaintext = root.toString().toByteArray(Charsets.UTF_8)
        val header = ByteBuffer.allocate(HEADER_BYTES)
            .put(MAGIC.toByteArray(Charsets.US_ASCII))
            .putInt(iterations)
            .put(salt)
            .array()
        val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(header)
        val ciphertext = cipher.doFinal(plaintext)
        return ByteArray(HEADER_BYTES + IV_BYTES + ciphertext.size).also { out ->
            System.arraycopy(header, 0, out, 0, HEADER_BYTES)
            System.arraycopy(iv, 0, out, HEADER_BYTES, IV_BYTES)
            System.arraycopy(ciphertext, 0, out, HEADER_BYTES + IV_BYTES, ciphertext.size)
        }
    }

    private fun parse(plaintext: ByteArray): Pair<Payload, Int> {
        val root = JSONObject(String(plaintext, Charsets.UTF_8))
        if (root.optInt("version", 0) != 1) throw IllegalArgumentException("version")
        val records = root.optJSONObject("entries") ?: throw IllegalArgumentException("entries")
        val entries = LinkedHashMap<String, MemoryEntry>()
        var skipped = 0
        val keys = records.keys()
        while (keys.hasNext()) {
            val rawKey = keys.next()
            val item = records.optJSONObject(rawKey)
            val key = MemoryKeys.normalize(rawKey)
            val value = item?.optString("v", "")?.trim().orEmpty()
            if (item == null || !isRestorable(key, value)) {
                skipped++
                continue
            }
            val updated = item.optLong("t", 0L).coerceAtLeast(0L)
            val previous = entries[key]
            if (previous == null || updated > previous.updatedAtMs) {
                entries[key] = MemoryEntry(key, value, updated)
            }
        }
        return Payload(entries, root.optLong("exported_at", 0L)) to skipped
    }
}

/**
 * Decorates a [MemoryBackend] so successful writes and clears refresh an armed backup mirror.
 * Reads and construction stay lazy; a failing mirror never breaks the underlying memory write.
 */
class BackingUpMemoryBackend(
    private val delegate: MemoryBackend,
    private val onChanged: (Collection<MemoryEntry>) -> Unit,
) : MemoryBackend {
    override fun hasData(): Boolean = delegate.hasData()

    override fun readAll(): Map<String, MemoryEntry> = delegate.readAll()

    override fun writeAll(records: Map<String, MemoryEntry>) {
        delegate.writeAll(records)
        runCatching { onChanged(records.values.toList()) }
    }

    override fun clearAll() {
        delegate.clearAll()
        runCatching { onChanged(emptyList()) }
    }
}
