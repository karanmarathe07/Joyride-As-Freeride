package inc.`fun`.joyride.agent

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import inc.`fun`.joyride.wake.LocalStopDetected
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.sqrt

/** Records one spoken command in memory and returns a 16 kHz mono WAV. Nothing is saved to disk. */
object VoiceRecorder {
    private const val RATE = 16_000
    private const val ONSET_MS = 9_000L
    private const val MAX_SPEECH_MS = 15_000L
    private const val SILENCE_MS = 1_100L
    private const val SPEECH_RMS = 1200.0

    @SuppressLint("MissingPermission")
    internal suspend fun record(
        island: inc.`fun`.joyride.island.IslandSession,
        captured: AudioRecord? = null,
        onSamples: ((ShortArray, Int) -> Boolean)? = null,
    ): ByteArray = withContext(Dispatchers.IO) {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val samples = maxOf(min / 2, RATE / 10)
        val recorder = try {
            captured ?: AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(samples * 4)
                .build()
        } catch (_: Exception) {
            throw IllegalStateException("Microphone is not available.")
        }
        val pcm = ByteArrayOutputStream()
        val shorts = ShortArray(samples)
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("Microphone is not available.")
            if (captured == null) recorder.startRecording()
            val start = System.currentTimeMillis()
            var speechAt = 0L
            var lastVoice = 0L
            while (true) {
                coroutineContext.ensureActive()
                val read = recorder.read(shorts, 0, shorts.size)
                check(read >= 0) { "Microphone disconnected." }
                if (read == 0) continue
                if (island.muted) { island.mic.value = -1; continue }
                if (onSamples != null && onSamples(shorts, read)) throw LocalStopDetected()
                val now = System.currentTimeMillis()
                var sum = 0.0
                var peak = 0.0
                for (i in 0 until read) {
                    val value = shorts[i].toDouble()
                    sum += value * value
                    if (abs(value) > peak) peak = abs(value)
                }
                inc.`fun`.joyride.art.VoiceLevel.sample(peak.toInt())
                island.microphone(shorts, read, RATE)
                val voiced = sqrt(sum / read) > SPEECH_RMS || peak > 3000.0
                if (speechAt == 0L) {
                    if (voiced) {
                        speechAt = now
                        lastVoice = now
                    } else if (now - start > ONSET_MS) break
                }
                if (speechAt != 0L) {
                    if (voiced) lastVoice = now
                    for (i in 0 until read) {
                        pcm.write(shorts[i].toInt() and 0xFF)
                        pcm.write((shorts[i].toInt() shr 8) and 0xFF)
                    }
                    if ((now - lastVoice > SILENCE_MS && now - speechAt > 500) || now - speechAt > MAX_SPEECH_MS) break
                }
            }
        } finally {
            island.mic.value = -1
            runCatching { recorder.stop() }
            if (captured == null) runCatching { recorder.release() }
        }
        if (pcm.size() < RATE / 4) throw IllegalStateException("I didn't hear a command. Tap Start and speak.")
        wav(pcm.toByteArray())
    }

    private fun wav(pcm: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(44 + pcm.size)
        fun le32(v: Int) {
            out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
            out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
        }
        fun le16(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
        out.write("RIFF".toByteArray()); le32(36 + pcm.size); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); le32(16); le16(1); le16(1); le32(RATE); le32(RATE * 2); le16(2); le16(16)
        out.write("data".toByteArray()); le32(pcm.size); out.write(pcm)
        return out.toByteArray()
    }
}
