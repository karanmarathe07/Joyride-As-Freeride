package inc.`fun`.joyride.agent.memory

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import javax.crypto.Cipher
import kotlin.io.path.createTempDirectory
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Disk-backed AES-256-GCM benchmark mirroring `KeystoreMemoryBackend`'s exact wire format
 * `[version:1][iv:12][ciphertext]` using a JVM JCE key.
 *
 * NOTE: This measures JVM AES-256-GCM crypto + file I/O + JSON parsing on the host machine, NOT
 * Android Keystore TEE/StrongBox hardware latency. Run [PersonalMemoryKeystoreAndroidTest] on a
 * real Android device/emulator for hardware-backed timings.
 */
class EncryptedStorageBenchmarkTest {
    private class JvmAesGcmBackend(
        private val file: File,
        private val key: SecretKey,
    ) : MemoryBackend {
        var lastBytesRead: Long = 0L
        var totalDecrypts: Int = 0
        var lastDecryptNanos: Long = 0L

        override fun hasData(): Boolean = file.exists() && file.length() > 13

        override fun readAll(): Map<String, MemoryEntry> {
            if (!hasData()) return emptyMap()
            val raw = file.readBytes()
            lastBytesRead = raw.size.toLong()
            val iv = raw.copyOfRange(1, 13)
            val ct = raw.copyOfRange(13, raw.size)
            val t0 = System.nanoTime()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            val plaintext = String(cipher.doFinal(ct), Charsets.UTF_8)
            lastDecryptNanos = System.nanoTime() - t0
            totalDecrypts++
            val root = JSONObject(plaintext)
            val out = LinkedHashMap<String, MemoryEntry>()
            val it = root.keys()
            while (it.hasNext()) {
                val k = it.next()
                val o = root.optJSONObject(k) ?: continue
                out[k] = MemoryEntry(k, o.optString("v"), o.optLong("t", 0L))
            }
            return out
        }

        override fun writeAll(records: Map<String, MemoryEntry>) {
            val root = JSONObject()
            for ((k, e) in records) {
                root.put(k, JSONObject().put("v", e.value).put("t", e.updatedAtMs))
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val ct = cipher.doFinal(root.toString().toByteArray(Charsets.UTF_8))
            file.outputStream().use { out ->
                out.write(byteArrayOf(1))
                out.write(cipher.iv)
                out.write(ct)
            }
        }

        override fun clearAll() {
            if (file.exists()) file.delete()
        }
    }

    @Test fun benchmark10_100_1000SyntheticMemoriesAesGcmDisk() {
        val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
        val key = keyGen.generateKey()
        val tempDir = createTempDirectory("freeride_mem_bench").toFile()
        try {
            for (count in listOf(10, 100, 1000)) {
                val file = File(tempDir, "mem_$count.enc")
                val backend = JvmAesGcmBackend(file, key)
                val records = LinkedHashMap<String, MemoryEntry>(count)
                for (i in 0 until count) {
                    val k = "synthetic.item_$i"
                    records[k] = MemoryEntry(k, "synthetic_value_${i}_payload_0123456789abcdef", 1000L + i)
                }
                backend.writeAll(records)
                val fileSize = file.length()
                assertTrue(fileSize > 0)

                val store = PersonalMemoryStore(backend)
                val targetKey = "synthetic.item_${count / 2}"

                // Cold single-field retrieval
                System.gc()
                val heapBefore = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
                val coldStart = System.nanoTime()
                val coldResult = store.getFields(listOf(targetKey))
                val coldMs = (System.nanoTime() - coldStart) / 1_000_000.0
                val coldDecryptMs = backend.lastDecryptNanos / 1_000_000.0
                val heapAfter = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
                val heapDeltaKb = ((heapAfter - heapBefore).coerceAtLeast(0L)) / 1024.0
                assertEquals(1, coldResult.size)
                // Confirms single-field read decrypts the ENTIRE encrypted file.
                assertEquals(fileSize, backend.lastBytesRead)

                // Warm single-field retrievals (50 samples)
                val warmSamplesMs = ArrayList<Double>(50)
                val decryptSamplesMs = ArrayList<Double>(50)
                repeat(50) {
                    val t0 = System.nanoTime()
                    val r = store.getFields(listOf(targetKey))
                    warmSamplesMs += (System.nanoTime() - t0) / 1_000_000.0
                    decryptSamplesMs += backend.lastDecryptNanos / 1_000_000.0
                    assertEquals(1, r.size)
                }
                warmSamplesMs.sort()
                decryptSamplesMs.sort()
                val p50 = warmSamplesMs[warmSamplesMs.size / 2]
                val p95 = warmSamplesMs[((warmSamplesMs.size * 95) / 100).coerceAtMost(warmSamplesMs.lastIndex)]
                val decP50 = decryptSamplesMs[decryptSamplesMs.size / 2]

                println(
                    String.format(
                        Locale.US,
                        "[EncryptedStorage JVM-AES256GCM] n=%d | file=%dB | fullFileRead=%b | " +
                            "cold=%.3fms (decrypt=%.3fms) | warm p50=%.3fms p95=%.3fms (decrypt p50=%.3fms) | heapDelta=%.1fKB",
                        count, fileSize, backend.lastBytesRead == fileSize,
                        coldMs, coldDecryptMs, p50, p95, decP50, heapDeltaKb,
                    ),
                )
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
