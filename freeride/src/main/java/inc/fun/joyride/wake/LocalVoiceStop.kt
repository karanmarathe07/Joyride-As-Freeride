package inc.`fun`.joyride.wake

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.AssetManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig

/** Raised inside the REST recorder when the local stop phrase is heard. */
class LocalStopDetected : Exception("Stopped by voice.")

/** On-device keyword spotter for “Stop <assistant name>”. It shares no cloud audio path. */
internal class StopStream(
    assets: AssetManager,
    name: String,
    tuning: WakeTuning = WakeTuning.NORMAL,
) : AutoCloseable {
    private val keywords = run {
        fun lines(path: String) = assets.open("wake/$path.txt").bufferedReader().use { it.readLines() }
        val scores = lines("scores")
        val vocabulary = lines("tokens").associate { line ->
            line.substringBefore(' ') to scores[line.substringAfter(' ').toInt()].toDouble()
        }
        WakeNames.stopKeywords(name, vocabulary)
    }
    private val spotter = KeywordSpotter(assets, KeywordSpotterConfig(
        featConfig = FeatureConfig(sampleRate = WAKE_RATE, featureDim = 80),
        modelConfig = OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                encoder = "wake/encoder.onnx",
                decoder = "wake/decoder.onnx",
                joiner = "wake/joiner.onnx",
            ),
            tokens = "wake/tokens.txt", numThreads = 1, provider = "cpu",
        ),
        keywordsFile = "wake/keywords.txt",
        maxActivePaths = 4, keywordsScore = tuning.score, keywordsThreshold = tuning.threshold,
        numTrailingBlanks = 1,
    ))
    private val stream = try {
        spotter.createStream(keywords)
    } catch (error: Throwable) {
        spotter.release()
        throw error
    }
    private var closed = false
    private var ignoreUntil = 0L

    @Synchronized
    fun accept(samples: FloatArray): Boolean {
        if (closed || samples.isEmpty()) return false
        val now = SystemClock.uptimeMillis()
        if (now < ignoreUntil) return false
        stream.acceptWaveform(samples, WAKE_RATE)
        while (!closed && spotter.isReady(stream)) {
            spotter.decode(stream)
            val keyword = spotter.getResult(stream).keyword.trim()
            if (keyword == "stop") {
                ignoreUntil = now + 1_600L
                runCatching { spotter.reset(stream) }
                return true
            }
            // Never reset on a blank result: that drops partial keyword progress.
            if (keyword.isNotEmpty()) runCatching { spotter.reset(stream) }
        }
        return false
    }

    @Synchronized
    fun reset() {
        if (!closed) runCatching { spotter.reset(stream) }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            runCatching { stream.release() }
            runCatching { spotter.release() }
        } finally {
            ignoreUntil = 0L
        }
    }
}

/**
 * Optional microphone monitor used only in REST sessions after the command has been recorded.
 * Live sessions feed the shared microphone stream into [StopStream] and never open this monitor.
 */
internal class RestStopListener(
    private val context: Context,
    private val name: String,
    private val tuning: WakeTuning,
    private val onStop: () -> Unit,
) : AutoCloseable {
    @Volatile private var running = false
    private var thread: Thread? = null
    private val main = Handler(Looper.getMainLooper())

    fun start(): Boolean {
        if (thread != null) return true
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        running = true
        thread = Thread({ listen() }, "FreerideStop").apply { start() }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun listen() {
        val stream = runCatching { StopStream(context.assets, name, tuning) }.getOrNull() ?: return
        var recorder: AudioRecord? = null
        try {
            val mono = AudioFormat.CHANNEL_IN_MONO
            val pcm = AudioFormat.ENCODING_PCM_16BIT
            val min = AudioRecord.getMinBufferSize(WAKE_RATE, mono, pcm)
            if (min <= 0) return
            recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                WAKE_RATE, mono, pcm, maxOf(min * 2, WAKE_RATE),
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) return
            recorder.startRecording()
            val buffer = ShortArray(1280)
            val floats = FloatArray(1280)
            var used = 0
            while (running) {
                val read = recorder.read(buffer, used, buffer.size - used, AudioRecord.READ_NON_BLOCKING)
                if (read < 0) break
                used += read
                if (used < buffer.size) {
                    Thread.sleep(25)
                    continue
                }
                var peak = 0
                for (i in buffer.indices) {
                    peak = maxOf(peak, kotlin.math.abs(buffer[i].toInt()))
                    floats[i] = buffer[i] / 32768f
                }
                used = 0
                if (peak > 1 && stream.accept(floats)) {
                    main.post(onStop)
                    break
                }
            }
        } catch (_: Throwable) {
            // Microphone unavailable or route lost; the on-screen Stop control still works.
        } finally {
            runCatching { recorder?.let { if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop() } }
            runCatching { recorder?.release() }
            runCatching { stream.close() }
        }
    }

    override fun close() {
        running = false
        thread?.interrupt()
        thread = null
    }
}
