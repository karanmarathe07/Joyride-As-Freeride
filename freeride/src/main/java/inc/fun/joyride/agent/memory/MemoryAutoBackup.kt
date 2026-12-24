package inc.`fun`.joyride.agent.memory

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.Executors

/**
 * Production factory for [PersonalMemoryStore]. Construction stays lazy: only File handles and
 * lambdas are created, so no Keystore, file, or preference I/O runs until a memory tool actually
 * reads or writes personal data.
 */
object PersonalMemory {
    fun store(context: Context): PersonalMemoryStore {
        val app = context.applicationContext ?: context
        return PersonalMemoryStore(
            BackingUpMemoryBackend(
                KeystoreMemoryBackend(File(app.filesDir, "personal_memory.enc")),
            ) { entries ->
                MemoryAutoBackup(app).mirror(entries)
            },
        )
    }
}

/**
 * Keeps an optional user-chosen encrypted backup document up to date whenever personal memory
 * changes. The backup key is cached locally wrapped by Android Keystore so refreshes never need
 * the passphrase; the document itself remains restorable with only the passphrase.
 *
 * Disabled by default. All document and key work runs on one ordered background thread.
 */
class MemoryAutoBackup(context: Context) {
    private val app = context.applicationContext ?: context
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val vault = KeystoreBackupKeyVault(File(app.filesDir, VAULT_FILE))

    companion object {
        private const val PREFS = "memory_backup"
        private const val KEY_URI = "uri"
        private const val KEY_NAME = "name"
        private const val KEY_SALT = "salt"
        private const val KEY_ITERATIONS = "iterations"
        private const val KEY_LAST_AT = "last_at"
        private const val KEY_LAST_ERROR = "last_error"
        private const val VAULT_FILE = "memory_backup.key"
        private val worker = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "freeride-memory-backup").apply { isDaemon = true }
        }

        /** Single ordered background lane shared by auto-refresh and explicit backup/restore work. */
        fun submit(task: () -> Unit) {
            worker.execute { runCatching(task) }
        }
    }

    fun isEnabled(): Boolean = prefs.contains(KEY_URI) && vault.exists()

    fun documentName(): String =
        prefs.getString(KEY_NAME, null)?.takeIf { it.isNotBlank() } ?: "backup file"

    fun lastBackupAt(): Long = prefs.getLong(KEY_LAST_AT, 0L)

    fun lastError(): String = prefs.getString(KEY_LAST_ERROR, "").orEmpty()

    /** Called on memory writes. Cheap and I/O-free when auto-backup is off. */
    fun mirror(entries: Collection<MemoryEntry>) {
        if (!isEnabled()) return
        val snapshot = entries.toList()
        submit { writeSnapshot(snapshot) }
    }

    /** Synchronous refresh of the armed document. Call only on the backup worker thread. */
    fun mirrorNow(entries: Collection<MemoryEntry>) {
        writeSnapshot(entries.toList())
    }

    /**
     * Arms or replaces auto-backup for [uri] using an already derived key. The caller must already
     * hold persistable write access to the document and have written the current snapshot.
     */
    fun arm(
        uri: Uri,
        displayName: String,
        key: ByteArray,
        salt: ByteArray,
        iterations: Int,
        lastBackupAt: Long = System.currentTimeMillis(),
    ) {
        require(key.size == MemoryBackup.KEY_BYTES) { "Backup key must be ${MemoryBackup.KEY_BYTES} bytes." }
        require(salt.size == MemoryBackup.SALT_BYTES) { "Backup salt must be ${MemoryBackup.SALT_BYTES} bytes." }
        require(iterations in MemoryBackup.MIN_ITERATIONS..MemoryBackup.MAX_ITERATIONS) { "Invalid iteration count." }
        vault.save(key)
        prefs.edit()
            .putString(KEY_URI, uri.toString())
            .putString(KEY_NAME, displayName)
            .putString(KEY_SALT, Base64.getEncoder().encodeToString(salt))
            .putInt(KEY_ITERATIONS, iterations)
            .putLong(KEY_LAST_AT, lastBackupAt)
            .remove(KEY_LAST_ERROR)
            .apply()
    }

    /** Stops auto-refresh and releases persistable access. The backup document itself is untouched. */
    fun disable() {
        val uri = prefs.getString(KEY_URI, null)?.let(Uri::parse)
        prefs.edit().clear().apply()
        vault.clear()
        if (uri == null) return
        val held = runCatching { app.contentResolver.persistedUriPermissions }.getOrDefault(emptyList())
            .firstOrNull { it.uri == uri }
        val modes = (if (held?.isReadPermission == true) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
            (if (held?.isWritePermission == true) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        if (modes != 0) {
            runCatching { app.contentResolver.releasePersistableUriPermission(uri, modes) }
        }
    }

    private fun writeSnapshot(entries: List<MemoryEntry>) {
        if (!isEnabled()) return
        val uri = prefs.getString(KEY_URI, null)?.let(Uri::parse) ?: return markFailed()
        val key = vault.load() ?: return markFailed()
        val salt = decode(prefs.getString(KEY_SALT, null)) ?: return markFailed()
        val iterations = prefs.getInt(KEY_ITERATIONS, 0)
        val bytes = MemoryBackup.rewrite(entries, key, salt, iterations) ?: return markFailed()
        try {
            BackupDocuments.write(app.contentResolver, uri, bytes)
            prefs.edit()
                .putLong(KEY_LAST_AT, System.currentTimeMillis())
                .remove(KEY_LAST_ERROR)
                .apply()
        } catch (_: Exception) {
            markFailed()
        }
    }

    private fun markFailed() {
        prefs.edit().putString(KEY_LAST_ERROR, "Could not update the backup file.").apply()
    }

    private fun decode(value: String?): ByteArray? =
        value?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
            ?.takeIf { it.size == MemoryBackup.SALT_BYTES }
}

/** Storage Access Framework helpers for user-chosen backup documents. */
internal object BackupDocuments {
    fun write(resolver: ContentResolver, uri: Uri, bytes: ByteArray) {
        var stream = try {
            resolver.openOutputStream(uri, "wt")
        } catch (_: Exception) {
            null
        }
        if (stream == null) {
            stream = try {
                resolver.openOutputStream(uri, "rwt")
            } catch (_: Exception) {
                null
            }
        }
        if (stream == null) stream = resolver.openOutputStream(uri, "w")
        if (stream == null) throw IOException("Cannot open backup file for writing.")
        stream.use { out ->
            out.write(bytes)
            out.flush()
        }
    }

    fun read(resolver: ContentResolver, uri: Uri): ByteArray {
        val input = resolver.openInputStream(uri) ?: throw IOException("Cannot open backup file.")
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > MemoryBackup.MAX_BACKUP_BYTES) throw IOException("Backup file is too large.")
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }

    /** Takes persistable access to [uri]. Returns true when the grant was persisted. */
    fun persistAccess(resolver: ContentResolver, uri: Uri, write: Boolean): Boolean {
        val readFlag = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val writeFlag = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val attempts = if (write) listOf(readFlag or writeFlag, writeFlag) else listOf(readFlag)
        for (modes in attempts) {
            if (runCatching { resolver.takePersistableUriPermission(uri, modes) }.isSuccess) return true
        }
        return false
    }

    fun displayName(resolver: ContentResolver, uri: Uri): String {
        val queried = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        return queried?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "backup file"
    }
}
