package inc.`fun`.joyride.wake

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.AssetManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import inc.`fun`.joyride.agent.AgentSettings
import com.k2fsa.sherpa.onnx.*

internal const val WAKE_RATE = 16000

/** One stream per listening period. Only the inference thread touches the native handles. */
internal class WakeStream(assets: AssetManager, name: String) : AutoCloseable {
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
        maxActivePaths = 4, keywordsScore = 1.65f, keywordsThreshold = .14f, numTrailingBlanks = 1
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
                "wake" -> return true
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

    var ready = false
        private set

    override fun start(onWake: () -> Unit, onError: (Throwable?) -> Unit) {
        if (current != null) return
        val listener = Listener()
        current = listener
        Thread({
            try {
                WakeStream(context.assets, AgentSettings.assistantName(context)).use { stream ->
                    val detected = listener.listen(stream) {
                        android.os.Handler(context.mainLooper).post {
                            if (current === listener && !listener.cancelled) {
                                ready = true
                                WakeEngine.stateChanged()
                            }
                        }
                    }
                    if (detected) onWake()
                }
            } catch (error: Throwable) {
                if (!listener.cancelled) onError(error)
            } finally {
                listener.stop()
            }
        }, "FreerideWake").start()
    }

    override fun release() {
        ready = false
        current?.stop()
        current = null
    }

    // A stop during model loading must prevent capture from starting later. Never hold
    // the microphone lock during inference or sleep, and never block on an audio read.
    private class Listener {
        @Volatile var cancelled = false
            private set
        private var recorder: AudioRecord? = null

        @SuppressLint("MissingPermission") // WakeCoordinator checks permissions before starting.
        @Synchronized private fun open() {
            if (cancelled) return
            val mono = AudioFormat.CHANNEL_IN_MONO
            val pcm = AudioFormat.ENCODING_PCM_16BIT
            val min = AudioRecord.getMinBufferSize(WAKE_RATE, mono, pcm)
            check(min > 0)
            val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,
                WAKE_RATE, mono, pcm, maxOf(min * 2, WAKE_RATE))
            recorder = mic
            check(mic.state == AudioRecord.STATE_INITIALIZED)
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        }

        fun listen(stream: WakeStream, onReady: () -> Unit): Boolean {
            val pcm = ShortArray(1280)
            val audio = FloatArray(pcm.size)
            var used = 0
            open()
            onReady()
            while (!cancelled) {
                val count = synchronized(this) {
                    recorder?.read(pcm, used, pcm.size - used, AudioRecord.READ_NON_BLOCKING)
                        ?: return false
                }
                check(count >= 0)
                used += count
                if (used < pcm.size) {
                    Thread.sleep(30)
                    continue
                }
                for (i in pcm.indices) audio[i] = pcm[i] / 32768f
                used = 0
                if (stream.accept(audio)) return !cancelled
            }
            return false
        }

        @Synchronized fun stop() {
            cancelled = true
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
