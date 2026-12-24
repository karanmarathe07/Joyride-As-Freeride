package inc.`fun`.joyride.agent.memory

import org.json.JSONObject
import java.io.File
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

data class MemoryEntry(
    val key: String,
    val value: String,
    val updatedAtMs: Long,
)

/**
 * Storage contract for lazy personal memory. Implementations must NOT perform I/O, decryption,
 * indexing, or background work during construction.
 */
interface MemoryBackend {
    /** Cheap existence check that avoids decrypting/parsing when no records have ever been saved. */
    fun hasData(): Boolean
    fun readAll(): Map<String, MemoryEntry>
    fun writeAll(records: Map<String, MemoryEntry>)
    fun clearAll()
}

/** Normalization and validation rules for dot-path memory keys (e.g. `education.university`). */
object MemoryKeys {
    private val keyRegex = Regex("^[a-z0-9][a-z0-9._-]{0,79}$")
    private val wildcardKeys = setOf("*", "all", "everything", "profile", "full_profile", "dump", "any")
    private val separatorRegex = Regex("[\\s/]+")
    private val invalidCharsRegex = Regex("[^a-z0-9._-]")
    private val multiDotRegex = Regex("\\.{2,}")
    private val multiUnderRegex = Regex("_{2,}")

    fun normalize(raw: String): String {
        val cleaned = raw.trim()
            .lowercase(Locale.ROOT)
            .replace(separatorRegex, ".")
            .replace(invalidCharsRegex, "_")
            .replace(multiDotRegex, ".")
            .replace(multiUnderRegex, "_")
            .trim('.', '_', '-')
        return cleaned
    }

    fun isWildcard(raw: String): Boolean {
        val n = raw.trim().lowercase(Locale.ROOT)
        return n.isEmpty() || n in wildcardKeys || n.contains('*')
    }

    fun isValid(raw: String): Boolean {
        val n = normalize(raw)
        if (isWildcard(n)) return false
        if (!keyRegex.matches(n)) return false
        if (n.split('.').any { it.isBlank() || it in wildcardKeys }) return false
        return true
    }

    fun leaf(key: String): String = normalize(key).substringAfterLast('.')
}

/**
 * Pure JVM in-memory backend for unit tests and ephemeral runs. Records exact I/O counts so tests
 * can assert zero queries on ordinary commands.
 */
class InMemoryBackend : MemoryBackend {
    private val store = LinkedHashMap<String, MemoryEntry>()
    @Volatile var readCount: Int = 0
        private set
    @Volatile var writeCount: Int = 0
        private set
    @Volatile var clearCount: Int = 0
        private set
    @Volatile var existsChecks: Int = 0
        private set

    fun seed(entries: Map<String, String>, updatedAtMs: Long = 0L) {
        for ((k, v) in entries) {
            val norm = MemoryKeys.normalize(k)
            if (MemoryKeys.isValid(norm)) {
                store[norm] = MemoryEntry(norm, v, updatedAtMs)
            }
        }
    }

    fun resetCounters() {
        readCount = 0
        writeCount = 0
        clearCount = 0
        existsChecks = 0
    }

    fun keysSnapshot(): Set<String> = store.keys.toSet()

    override fun hasData(): Boolean {
        existsChecks++
        return store.isNotEmpty()
    }

    override fun readAll(): Map<String, MemoryEntry> {
        readCount++
        return LinkedHashMap(store)
    }

    override fun writeAll(records: Map<String, MemoryEntry>) {
        writeCount++
        store.clear()
        store.putAll(records)
    }

    override fun clearAll() {
        clearCount++
        store.clear()
    }
}

/**
 * Android Keystore AES-256-GCM encrypted file backend.
 *
 * Strictly lazy: construction only holds the [File] handle. Neither Keystore nor disk is touched
 * until a memory tool actually reads or writes personal data.
 */
class KeystoreMemoryBackend(
    private val file: File,
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : MemoryBackend {
    companion object {
        const val DEFAULT_KEY_ALIAS = "freeride_personal_memory_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val FORMAT_VERSION: Byte = 1
    }

    override fun hasData(): Boolean = file.exists() && file.length() > IV_BYTES + 1

    override fun readAll(): Map<String, MemoryEntry> {
        if (!hasData()) return emptyMap()
        val raw = runCatching { file.readBytes() }.getOrNull() ?: return emptyMap()
        if (raw.size <= 1 + IV_BYTES || raw[0] != FORMAT_VERSION) return emptyMap()
        val iv = raw.copyOfRange(1, 1 + IV_BYTES)
        val ciphertext = raw.copyOfRange(1 + IV_BYTES, raw.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, androidKeystoreKey(keyAlias), GCMParameterSpec(TAG_BITS, iv))
        val plaintext = String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        val root = JSONObject(plaintext)
        val out = LinkedHashMap<String, MemoryEntry>()
        val it = root.keys()
        while (it.hasNext()) {
            val k = it.next()
            val obj = root.optJSONObject(k) ?: continue
            val value = obj.optString("v")
            val updated = obj.optLong("t", 0L)
            if (MemoryKeys.isValid(k) && value.isNotEmpty()) {
                out[k] = MemoryEntry(k, value, updated)
            }
        }
        return out
    }

    override fun writeAll(records: Map<String, MemoryEntry>) {
        if (records.isEmpty()) {
            clearAll()
            return
        }
        val root = JSONObject()
        for ((k, entry) in records) {
            root.put(k, JSONObject().put("v", entry.value).put("t", entry.updatedAtMs))
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, androidKeystoreKey(keyAlias))
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(root.toString().toByteArray(Charsets.UTF_8))
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.parentFile?.mkdirs()
        tmp.outputStream().use { out ->
            out.write(byteArrayOf(FORMAT_VERSION))
            out.write(iv)
            out.write(ciphertext)
            out.flush()
        }
        if (!tmp.renameTo(file)) {
            file.writeBytes(tmp.readBytes())
            tmp.delete()
        }
    }

    override fun clearAll() {
        if (file.exists()) file.delete()
    }
}

sealed class MemoryWriteResult {
    data class Ok(val key: String, val created: Boolean, val valueLength: Int) : MemoryWriteResult()
    data class NotFound(val key: String) : MemoryWriteResult()
    data class Invalid(val status: String, val message: String) : MemoryWriteResult()
}

data class MemoryRestoreOutcome(
    val added: Int,
    val updated: Int,
    val unchanged: Int,
    val skipped: Int,
    val total: Int,
)

/**
 * Lazy, exact-field personal memory store.
 *
 * Guarantees:
 * - Zero I/O at construction, app startup, session initialization, screen change, or ordinary commands.
 * - Zero embeddings, zero background indexing, zero background threads, zero LLM calls.
 * - Minimum-necessary retrieval: returns only explicitly requested fields (never full profiles).
 */
class PersonalMemoryStore(
    private val backend: MemoryBackend,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        const val MAX_FIELDS_PER_SEARCH = 12
        const val MAX_VALUE_CHARS = 2000
    }

    private val lock = Any()

    /**
     * Retrieves ONLY the explicitly requested normalized keys from the backend.
     * Unrelated entries are discarded locally and never returned.
     */
    fun getFields(requestedKeys: List<String>): Map<String, String> = synchronized(lock) {
        val keys = requestedKeys.map { MemoryKeys.normalize(it) }.filter { MemoryKeys.isValid(it) }.distinct()
            .take(MAX_FIELDS_PER_SEARCH)
        if (keys.isEmpty()) return emptyMap()
        if (!backend.hasData()) return emptyMap()
        val all = backend.readAll()
        val out = LinkedHashMap<String, String>()
        for (key in keys) {
            val exact = all[key]
            if (exact != null) {
                out[key] = exact.value
            }
        }
        return out
    }

    /**
     * Exact/minimal search for [requestedFields] first; only falls back to strict token matching
     * against stored field keys when [requestedFields] is empty and a specific [query] is given.
     * Never dumps the full profile.
     */
    fun search(
        query: String,
        requestedFields: List<String>,
        maxResults: Int = MAX_FIELDS_PER_SEARCH,
    ): Map<String, String> = synchronized(lock) {
        if (requestedFields.isNotEmpty()) return getFields(requestedFields)
        val tokens = query.lowercase(Locale.ROOT)
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 3 && it !in STOP_WORDS }
            .distinct()
        if (tokens.isEmpty()) return emptyMap()
        if (!backend.hasData()) return emptyMap()
        val all = backend.readAll()
        val scored = ArrayList<Pair<Int, MemoryEntry>>()
        for (entry in all.values) {
            val keyTokens = entry.key.split('.', '_', '-').filter { it.isNotEmpty() }.toSet()
            val score = tokens.count { tok -> tok in keyTokens || MemoryKeys.leaf(entry.key) == tok }
            if (score > 0) scored += score to entry
        }
        val out = LinkedHashMap<String, String>()
        for ((_, entry) in scored.sortedByDescending { it.first }.take(maxResults.coerceIn(1, MAX_FIELDS_PER_SEARCH))) {
            out[entry.key] = entry.value
        }
        return out
    }

    /** Saves a single normalized key/value pair (creating or replacing that key). */
    fun save(rawKey: String, value: String): MemoryWriteResult = synchronized(lock) {
        val key = MemoryKeys.normalize(rawKey)
        if (!MemoryKeys.isValid(key)) {
            return MemoryWriteResult.Invalid("invalid_key", "Memory key must be a valid dot-path such as education.university.")
        }
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_VALUE_CHARS) {
            return MemoryWriteResult.Invalid("invalid_value", "Memory value must be 1..$MAX_VALUE_CHARS characters.")
        }
        val all = if (backend.hasData()) LinkedHashMap(backend.readAll()) else LinkedHashMap()
        val created = !all.containsKey(key)
        all[key] = MemoryEntry(key, trimmed, clock())
        backend.writeAll(all)
        return MemoryWriteResult.Ok(key, created, trimmed.length)
    }

    /** Updates an existing memory entry. Refuses to silently create a new key if missing. */
    fun update(rawKey: String, value: String): MemoryWriteResult = synchronized(lock) {
        val key = MemoryKeys.normalize(rawKey)
        if (!MemoryKeys.isValid(key)) {
            return MemoryWriteResult.Invalid("invalid_key", "Memory key must be a valid dot-path such as education.university.")
        }
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_VALUE_CHARS) {
            return MemoryWriteResult.Invalid("invalid_value", "Memory value must be 1..$MAX_VALUE_CHARS characters.")
        }
        if (!backend.hasData()) return MemoryWriteResult.NotFound(key)
        val all = LinkedHashMap(backend.readAll())
        if (!all.containsKey(key)) return MemoryWriteResult.NotFound(key)
        all[key] = MemoryEntry(key, trimmed, clock())
        backend.writeAll(all)
        return MemoryWriteResult.Ok(key, created = false, trimmed.length)
    }

    /** Deletes a single memory entry. */
    fun forget(rawKey: String): MemoryWriteResult = synchronized(lock) {
        val key = MemoryKeys.normalize(rawKey)
        if (!MemoryKeys.isValid(key)) {
            return MemoryWriteResult.Invalid("invalid_key", "Memory key must be a valid dot-path such as education.university.")
        }
        if (!backend.hasData()) return MemoryWriteResult.NotFound(key)
        val all = LinkedHashMap(backend.readAll())
        val removed = all.remove(key) ?: return MemoryWriteResult.NotFound(key)
        if (all.isEmpty()) backend.clearAll() else backend.writeAll(all)
        return MemoryWriteResult.Ok(key, created = false, removed.value.length)
    }

    /**
     * Explicit user-initiated read for the "Manage memories" settings screen ONLY.
     * Never call this during startup, session initialization, ordinary settings, or agent turns.
     */
    fun listAllForManagement(): List<MemoryEntry> = synchronized(lock) {
        if (!backend.hasData()) return emptyList()
        return backend.readAll().values.sortedBy { it.key }
    }

    /** Explicit user-initiated wipe from the "Manage memories" settings screen ONLY. */
    fun clearAllForManagement() = synchronized(lock) {
        backend.clearAll()
    }

    /**
     * Explicit user-initiated restore from an encrypted backup file (Personal memory screen ONLY).
     * Never deletes local entries: newer local copies win, and invalid or forbidden entries are
     * skipped. Writes through the backend so an armed auto-backup is refreshed automatically.
     */
    fun restoreForManagement(incoming: Map<String, MemoryEntry>): MemoryRestoreOutcome = synchronized(lock) {
        val existing = if (backend.hasData()) backend.readAll() else emptyMap()
        val merged = MemoryBackup.merge(existing, incoming)
        if (merged.added > 0 || merged.updated > 0 || (existing.isEmpty() && merged.entries.isNotEmpty())) {
            backend.writeAll(merged.entries)
        }
        MemoryRestoreOutcome(merged.added, merged.updated, merged.unchanged, merged.skipped, merged.entries.size)
    }

    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "what", "who", "where", "when", "why", "how",
        "from", "that", "this", "your", "user", "about", "info", "information",
        "personal", "memory", "stored", "saved", "details", "data", "tell", "give",
        "find", "get", "look", "need", "please", "name", "value", "field", "all",
    )
}
