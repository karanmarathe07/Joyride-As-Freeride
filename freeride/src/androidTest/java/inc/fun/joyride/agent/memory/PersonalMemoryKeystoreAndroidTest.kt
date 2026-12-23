package inc.`fun`.joyride.agent.memory

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale

/**
 * On-device Android Keystore AES-256-GCM benchmark and verification test.
 * Run with: `./gradlew :freeride:connectedDebugAndroidTest` on a device or emulator.
 */
@RunWith(AndroidJUnit4::class)
class PersonalMemoryKeystoreAndroidTest {
    @Test fun benchmarkKeystoreEncryptedStorage10_100_1000() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(context.cacheDir, "mem_bench_keystore").apply { mkdirs() }
        try {
            for (count in listOf(10, 100, 1000)) {
                val file = File(dir, "mem_$count.enc")
                val backend = KeystoreMemoryBackend(file, keyAlias = "freeride_bench_mem_v1")
                val records = LinkedHashMap<String, MemoryEntry>(count)
                for (i in 0 until count) {
                    val k = "synthetic.item_$i"
                    records[k] = MemoryEntry(k, "synthetic_value_${i}_payload_0123456789abcdef", 1000L + i)
                }
                backend.writeAll(records)
                val sizeBytes = file.length()
                assertTrue(sizeBytes > 0L)

                val store = PersonalMemoryStore(backend)
                val targetKey = "synthetic.item_${count / 2}"
                val cold0 = System.nanoTime()
                assertEquals(1, store.getFields(listOf(targetKey)).size)
                val coldMs = (System.nanoTime() - cold0) / 1_000_000.0

                val samples = ArrayList<Double>(20)
                repeat(20) {
                    val t0 = System.nanoTime()
                    assertEquals(1, store.getFields(listOf(targetKey)).size)
                    samples += (System.nanoTime() - t0) / 1_000_000.0
                }
                samples.sort()
                val p50 = samples[samples.size / 2]
                val p95 = samples[((samples.size * 95) / 100).coerceAtMost(samples.lastIndex)]
                android.util.Log.i(
                    "JoyrideMemBench",
                    String.format(
                        Locale.US,
                        "Keystore n=%d file=%dB cold=%.3fms warm_p50=%.3fms warm_p95=%.3fms",
                        count, sizeBytes, coldMs, p50, p95,
                    ),
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
