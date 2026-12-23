package inc.`fun`.joyride.agent.engine

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Low-latency streaming player for Gemini Live's 24 kHz mono PCM16 audio output.
 * Chunks are written on a dedicated IO coroutine so the Live event loop never blocks.
 */
internal class LiveAudioPlayer(private val island: inc.`fun`.joyride.island.IslandSession) : AutoCloseable {
    private val queue = Channel<ByteArray>(Channel.UNLIMITED)
    @Volatile private var track: AudioTrack? = null
    @Volatile private var lastWriteAt = 0L
    @Volatile private var closed = false
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        if (job != null || closed) return
        job = scope.launch(Dispatchers.IO) {
            val minBuffer = runCatching {
                AudioTrack.getMinBufferSize(
                    LiveProtocol.AUDIO_OUTPUT_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
            }.getOrDefault(0)
            val bufferBytes = maxOf(minBuffer * 2, 12_000)
            val audioTrack = try {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(LiveProtocol.AUDIO_OUTPUT_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    )
                    .setBufferSizeInBytes(bufferBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } catch (_: Exception) {
                null
            }
            if (audioTrack == null || audioTrack.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { audioTrack?.release() }
                return@launch
            }
            track = audioTrack
            try {
                audioTrack.play()
                for (chunk in queue) {
                    if (closed || !isActive) break
                    var offset = 0
                    while (offset < chunk.size && !closed && isActive) {
                        val written = runCatching {
                            audioTrack.write(chunk, offset, chunk.size - offset, AudioTrack.WRITE_BLOCKING)
                        }.getOrDefault(0)
                        if (written <= 0) break
                        island.playback(chunk, offset, written, LiveProtocol.AUDIO_OUTPUT_RATE)
                        offset += written
                    }
                    lastWriteAt = SystemClock.elapsedRealtime()
                }
            } catch (_: Exception) {
                // Output route disappeared or session is closing.
            } finally {
                track = null
                runCatching { audioTrack.pause() }
                runCatching { audioTrack.flush() }
                runCatching { audioTrack.release() }
            }
        }
    }

    fun enqueue(pcm: ByteArray) {
        if (closed || pcm.isEmpty()) return
        queue.trySend(pcm)
        lastWriteAt = SystemClock.elapsedRealtime()
    }

    /** Drops queued audio immediately, used for barge-in/interruption. */
    fun flush() {
        island.speaker.value = -1
        while (queue.tryReceive().isSuccess) Unit
        val audioTrack = track ?: return
        runCatching {
            audioTrack.pause()
            audioTrack.flush()
            audioTrack.play()
        }
        lastWriteAt = 0L
    }

    /** True while model audio is queued or still draining; used to keep the mic detector from hearing itself. */
    fun isSpeaking(): Boolean {
        if (closed) return false
        val pending = !runCatching { queue.isEmpty }.getOrDefault(true)
        val last = lastWriteAt
        return pending || (last != 0L && SystemClock.elapsedRealtime() - last < 520L)
    }

    /** True once queued audio has been written and the output buffer had time to drain. */
    fun isIdle(): Boolean {
        val empty = runCatching { queue.isEmpty }.getOrDefault(true)
        if (!empty) return false
        val last = lastWriteAt
        val idle = last == 0L || SystemClock.elapsedRealtime() - last >= 520L
        if (idle) island.speaker.value = -1
        return idle
    }

    override fun close() {
        if (closed) return
        closed = true
        island.speaker.value = -1
        queue.close()
        job?.cancel()
        job = null
        runCatching {
            track?.pause()
            track?.flush()
        }
    }
}
