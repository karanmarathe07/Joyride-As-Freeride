package inc.`fun`.joyride.wake

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Real-device trials for the on-device wake and stop keyword spotters with synthetic TTS speech. */
class VoiceDetectorDeviceTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val appContext = instrument.targetContext
    private val testAssets = instrument.context.assets
    private val chunk = 1280 // 80 ms at 16 kHz

    private fun readWav(asset: String): FloatArray {
        val bytes = testAssets.open("voice/$asset").readBytes()
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var rate = 16000
        var channels = 1
        var bits = 16
        var dataStart = -1
        var dataLen = 0
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val len = buffer.getInt(pos + 4)
            if (id == "fmt ") {
                channels = buffer.getShort(pos + 10).toInt()
                rate = buffer.getInt(pos + 12)
                bits = buffer.getShort(pos + 22).toInt()
            } else if (id == "data") {
                dataStart = pos + 8
                dataLen = len.coerceAtMost(bytes.size - dataStart)
                break
            }
            pos += 8 + len + (len and 1)
        }
        require(dataStart >= 0 && bits == 16) { "Unsupported WAV $asset" }
        val frames = dataLen / (2 * channels)
        val mono = FloatArray(frames)
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                sum += buffer.getShort(dataStart + (i * channels + c) * 2) / 32768f
            }
            mono[i] = sum / channels
        }
        if (rate == 16000) return mono
        val outLen = (mono.size.toLong() * 16000 / rate).toInt()
        return FloatArray(outLen) { i ->
            val src = i.toDouble() * rate / 16000.0
            val a = src.toInt().coerceIn(0, mono.lastIndex)
            val b = (a + 1).coerceAtMost(mono.lastIndex)
            val t = (src - a).toFloat()
            mono[a] * (1 - t) + mono[b] * t
        }
    }

    private fun padded(samples: FloatArray): FloatArray {
        val tail = FloatArray(8000) // 0.5 s trailing silence
        val out = FloatArray(samples.size + tail.size)
        samples.copyInto(out)
        tail.copyInto(out, samples.size)
        return out
    }

    private fun feed(samples: FloatArray, chunk: Int, accept: (FloatArray) -> Boolean): Int {
        var at = 0
        while (at < samples.size) {
            val end = minOf(at + chunk, samples.size)
            val part = samples.copyOfRange(at, end)
            if (accept(part)) return end
            at = end
        }
        return -1
    }

    @Test fun detectorsInitializeAndIgnoreSilence() {
        val wake = WakeStream(appContext.assets, "Freeride", WakeTuning.NORMAL)
        val stop = StopStream(appContext.assets, "Freeride", WakeTuning.NORMAL)
        val silence = FloatArray(chunk)
        val noise = FloatArray(chunk) { i -> ((i * 7919 % 2001) - 1000) / 32768f }
        try {
            repeat(25) { assertFalse(wake.accept(silence)) }
            repeat(25) { assertFalse(stop.accept(silence)) }
            repeat(5) { assertFalse(wake.accept(noise)) }
            repeat(5) { assertFalse(stop.accept(noise)) }
        } finally {
            wake.close()
            stop.close()
        }
    }

    @Test fun syntheticPhraseTrials() {
        val cases = listOf(
            Triple("wake_pos_hey_freeride.wav", "wake", true),
            Triple("wake_pos_hey_free_ride.wav", "wake", true),
            Triple("wake_neg_hey_freelance.wav", "wake", false),
            Triple("stop_pos_stop_freeride.wav", "stop", true),
            Triple("stop_pos_stop_free_ride.wav", "stop", true),
            Triple("stop_neg_stop_music.wav", "stop", false),
        )
        val report = StringBuilder()
        val failures = mutableListOf<String>()
        for (frame in listOf(320, 640, 1280)) for ((file, kind, expected) in cases) {
            val audio = padded(readWav(file))
            val start = android.os.SystemClock.elapsedRealtime()
            val detectedChunk = if (kind == "wake") {
                WakeStream(appContext.assets, "Freeride", WakeTuning.NORMAL).use { stream ->
                    feed(audio, frame) { stream.accept(it) }
                }
            } else {
                StopStream(appContext.assets, "Freeride", WakeTuning.NORMAL).use { stream ->
                    feed(audio, frame) { stream.accept(it) }
                }
            }
            val elapsed = android.os.SystemClock.elapsedRealtime() - start
            val hit = detectedChunk >= 0
            val audioPosition = if (hit) detectedChunk / 16 else -1
            val line = "$kind $file expected=$expected hit=$hit frame=$frame audioPositionMs=$audioPosition totalMs=$elapsed"
            report.appendLine(line)
            Log.i("WakeVoiceTest", line)
            if (hit != expected) failures.add(line)
        }
        Log.i("WakeVoiceTest", "SUMMARY\n$report")
        assertTrue("Detectors ran", report.isNotEmpty())
        assertTrue("Trials with an unexpected result:\n${failures.joinToString("\n")}", failures.isEmpty())
    }
}
