package inc.`fun`.joyride.wake

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.AssetManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import inc.`fun`.joyride.art.VoiceLevel
import inc.`fun`.joyride.agent.AgentSettings
import com.k2fsa.sherpa.onnx.*

internal const val WAKE_RATE = 16000

/** One stream per listening period. Only the inference thread touches the native handles. */
internal class WakeStream(assets: AssetManager, name: String, tuning: WakeTuning = WakeTuning.NORMAL) : AutoCloseable {
    private val keywords = run {
        fun lines(path: String) = assets.open("wake/$path.txt").bufferedReader().use { it.readLines() }
        val scores = lines("scores")
        val vocabulary = lines("tokens").associate { line ->
            line.substringBefore(' ') to scores[line.substringAfter(' ').toInt()].toDouble()
        }
        WakeNames.keywords(name, vocabulary)
    }
    private val spotter = KeywordSpotter(assets, KeywordSpotterConfig(
        featConfig = FeatureConfig(sampleRate = WAKE_RATE, featureDim = 80),
        modelConfig = OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                encoder = "wake/encoder.onnx",
                decoder = "wake/decoder.onnx",
                joiner = "wake/joiner.onnx"
            ),
            tokens = "wake/tokens.txt", numThreads = 1, provider = "cpu"
        ),
        keywordsFile = "wake/keywords.txt",
        maxActivePaths = 4, keywordsScore = tuning.score, keywordsThreshold = tuning.threshold, numTrailingBlanks = 1
    ))
    private val stream = try {
        spotter.createStream(keywords)
    } catch (error: Throwable) {
        spotter.release()
        throw error
    }

    fun accept(samples: FloatArray): Boolean {
        stream.acceptWaveform(samples, WAKE_RATE)
        while (spotter.isReady(stream)) {
            spotter.decode(stream)
            when (spotter.getResult(stream).keyword.trim()) {
                "wake" -> { spotter.reset(stream); return true }
                "ignore" -> spotter.reset(stream)
            }
        }
        return false
    }

    override fun close() {
        try { stream.release() } finally { spotter.release() }
    }
}

internal class SherpaWakeDetector(private val context: Context) : WakeDetector {
    private var current: Listener? = null

    @Volatile var noSignal = false
        private set
    var ready = false
        private set

    override fun start(onWake: () -> Unit, onError: (Throwable?) -> Unit) {
        if (current != null) return
        val listener = Listener()
        current = listener
        Thread({
            try {
                val tuning = WakeTuning.forSensitivity(AgentSettings.wakeSensitivity(context))
                WakeStream(context.assets, AgentSettings.assistantName(context), tuning).use { stream ->
                    val main = android.os.Handler(context.mainLooper)
                    val detected = listener.listen(stream) { silent ->
                        main.post {
                            if (current === listener && !listener.cancelled) {
                                ready = true
                                noSignal = silent
                                WakeEngine.stateChanged()
                            }
                        }
                    }
                    if (detected) {
                        listener.awaitingHandoff = true
                        onWake()
                    }
                }
            } catch (error: Throwable) {
                if (!listener.cancelled) onError(error)
            } finally {
                if (!listener.awaitingHandoff) listener.stop()
            }
        }, "FreerideWake").start()
    }

    fun takeDetectedRecorder(): AudioRecord? = current?.takeDetectedRecorder()

    override fun release() {
        ready = false
        noSignal = false
        current?.stop()
        current = null
    }

    // A stop during model loading must prevent capture from starting later. Never hold
    // the microphone lock during inference or sleep, and never block on an audio read.
    private class Listener {
        @Volatile var cancelled = false
            private set
        private var recorder: AudioRecord? = null
        @Volatile var awaitingHandoff = false
        @Synchronized fun takeDetectedRecorder(): AudioRecord? {
            if (cancelled || !awaitingHandoff) return null
            return recorder.also { recorder = null }
        }

        @SuppressLint("MissingPermission") // WakeCoordinator checks permissions before starting.
        @Synchronized private fun open(source: Int) {
            if (cancelled) return
            val mono = AudioFormat.CHANNEL_IN_MONO
            val pcm = AudioFormat.ENCODING_PCM_16BIT
            val min = AudioRecord.getMinBufferSize(WAKE_RATE, mono, pcm)
            check(min > 0)
            val mic = AudioRecord(source,
                WAKE_RATE, mono, pcm, maxOf(min * 2, WAKE_RATE * 2))
            recorder = mic
            check(mic.state == AudioRecord.STATE_INITIALIZED)
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        }

        fun listen(stream: WakeStream, report: (Boolean) -> Unit): Boolean {
            val pcm = ShortArray(1280)
            val audio = FloatArray(pcm.size)
            var used = 0
            var fallback = false
            var reportedSilence: Boolean? = null
            var quietSince = SystemClock.elapsedRealtime()
            var gain = 1f
            open(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            while (!cancelled) {
                val count = synchronized(this) {
                    recorder?.read(pcm, used, pcm.size - used, AudioRecord.READ_NON_BLOCKING)
                        ?: return false
                }
                check(count >= 0)
                used += count
                val now = SystemClock.elapsedRealtime()
                if (now - quietSince > 3000) {
                    if (!fallback) {
                        // Some Android audio routes start successfully but return only zeros.
                        synchronized(this) {
                            if (cancelled) return false
                            closeMic()
                            open(MediaRecorder.AudioSource.MIC)
                        }
                        fallback = true
                        used = 0
                        quietSince = now
                        continue
                    }
                    if (reportedSilence != true) {
                        reportedSilence = true
                        report(true)
                    }
                }
                if (used < pcm.size) {
                    // Sleep until the remaining samples are due, capped for prompt cancellation.
                    Thread.sleep(((pcm.size - used) * 1000L / WAKE_RATE).coerceIn(1L, 40L))
                    continue
                }
                var peak = 0
                for (value in pcm) peak = maxOf(peak, kotlin.math.abs(value.toInt()))
                if (peak > 1) {
                    quietSince = now
                    if (reportedSilence != false) {
                        reportedSilence = false
                        report(false)
                    }
                }
                // Limit gain and reduce it immediately on louder frames to avoid clipping.
                val target = (12000f / peak.coerceAtLeast(1)).coerceIn(1f, 5f)
                gain = minOf(target, gain + .4f)
                VoiceLevel.sample((peak * gain).toInt())
                for (i in pcm.indices) audio[i] = pcm[i] * gain / 32768f
                used = 0
                if (cancelled) return false
                if (PersonalWake.accept(audio, stream.accept(audio))) return !cancelled
            }
            return false
        }

        @Synchronized fun stop() {
            cancelled = true
            closeMic()
        }

        private fun closeMic() {
            val mic = recorder ?: return
            recorder = null
            try {
                if (mic.recordingState == AudioRecord.RECORDSTATE_RECORDING) mic.stop()
            } finally {
                mic.release()
            }
        }
    }
}
