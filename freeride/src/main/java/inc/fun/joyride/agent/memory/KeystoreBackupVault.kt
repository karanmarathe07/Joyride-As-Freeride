package inc.`fun`.joyride.agent.memory

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal const val BACKUP_KEY_ALIAS = "freeride_memory_backup_v1"

/** Loads or creates an AES-256-GCM key in Android Keystore for the given alias. */
internal fun androidKeystoreKey(alias: String): SecretKey {
    val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val existing = ks.getKey(alias, null) as? SecretKey
    if (existing != null) return existing
    val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    val spec = KeyGenParameterSpec.Builder(
        alias,
        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
    )
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .build()
    gen.init(spec)
    return gen.generateKey()
}

/**
 * Stores the local auto-backup copy of the backup key wrapped by an Android Keystore key.
 *
 * Strictly lazy: construction only holds the [File] handle. Both this file and the Keystore key
 * are removed on uninstall, so a reinstall can only recover memory through the backup file and the
 * user's passphrase.
 */
class KeystoreBackupKeyVault(
    private val file: File,
    private val keyAlias: String = BACKUP_KEY_ALIAS,
) {
    private companion object {
        const val FORMAT_VERSION: Byte = 1
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }

    fun exists(): Boolean = file.exists() && file.length() > 1 + IV_BYTES + 16

    fun save(key: ByteArray) {
        require(key.size == MemoryBackup.KEY_BYTES) { "Backup key must be ${MemoryBackup.KEY_BYTES} bytes." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, androidKeystoreKey(keyAlias))
        val ciphertext = cipher.doFinal(key)
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.parentFile?.mkdirs()
        tmp.outputStream().use { out ->
            out.write(byteArrayOf(FORMAT_VERSION))
            out.write(cipher.iv)
            out.write(ciphertext)
            out.flush()
        }
        if (!tmp.renameTo(file)) {
            file.writeBytes(tmp.readBytes())
            tmp.delete()
        }
    }

    fun load(): ByteArray? {
        if (!exists()) return null
        return runCatching {
            val raw = file.readBytes()
            if (raw.size <= 1 + IV_BYTES + 16 || raw[0] != FORMAT_VERSION) return null
            val iv = raw.copyOfRange(1, 1 + IV_BYTES)
            val ciphertext = raw.copyOfRange(1 + IV_BYTES, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, androidKeystoreKey(keyAlias), GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(ciphertext)
        }.getOrNull()
    }

    fun clear() {
        if (file.exists()) file.delete()
    }
}
