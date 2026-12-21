package inc.`fun`.joyride.island

import android.graphics.Rect
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import inc.`fun`.joyride.agent.engine.AgentAction
import kotlin.math.sqrt

internal class IslandSession {
    val paused = MutableStateFlow(false)
    @Volatile var muted = false
    val mic = MutableStateFlow(-1)
    val speaker = MutableStateFlow(-1)
    val micBands = MutableStateFlow<FloatArray?>(null)
    val speakerBands = MutableStateFlow<FloatArray?>(null)
    val application = MutableStateFlow<String?>(null)
    val action = MutableStateFlow<AgentAction?>(null)
    private val micEnvelope = LevelEnvelope()
    private val speakerEnvelope = LevelEnvelope()
    private val micBandEnvelope = BandEnvelope()
    private val speakerBandEnvelope = BandEnvelope()
    fun microphone(rms: Double) { mic.value = if (muted) -1 else micEnvelope.sample(rms) }
    fun microphone(samples: ShortArray, count: Int, rate: Int) {
        if (muted) { mic.value = -1; micBands.value = null; return }
        var sum = 0.0
        for (i in 0 until count) { val v = samples[i].toDouble(); sum += v * v }
        mic.value = micEnvelope.sample(sqrt(sum / count.coerceAtLeast(1)))
        micBands.value = micBandEnvelope.sample(IslandWaveStyle.bands(samples, count, rate))
    }
    fun playback(bytes: ByteArray, start: Int, count: Int, rate: Int = 24_000) {
        var sum = 0.0
        var i = start
        while (i + 1 < start + count) {
            val sample = (bytes[i].toInt() and 255) or (bytes[i + 1].toInt() shl 8)
            sum += sample.toDouble() * sample
            i += 2
        }
        speaker.value = speakerEnvelope.sample(sqrt(sum / (count / 2).coerceAtLeast(1)))
        speakerBands.value = speakerBandEnvelope.sample(IslandWaveStyle.bands(bytes, start, count, rate))
    }
    suspend fun awaitRunning() { paused.first { !it } }

    private data class Mask(val rect: Rect, val display: Rect)
    @Volatile private var mask: Mask? = null
    private val paint = Paint().apply { color = android.graphics.Color.BLACK }
    fun region(rect: Rect?, display: Rect) { mask = rect?.let { Mask(Rect(it), Rect(display)) } }

    /** Applied before OCR, JPEG encoding and perceptual comparison. */
    fun mask(bitmap: Bitmap): Rect? {
        val m = mask ?: return null
        val sx = bitmap.width.toFloat() / m.display.width()
        val sy = bitmap.height.toFloat() / m.display.height()
        val r = Rect(kotlin.math.floor((m.rect.left - m.display.left) * sx).toInt() - 1,
            kotlin.math.floor((m.rect.top - m.display.top) * sy).toInt() - 1,
            kotlin.math.ceil((m.rect.right - m.display.left) * sx).toInt() + 1,
            kotlin.math.ceil((m.rect.bottom - m.display.top) * sy).toInt() + 1)
        Canvas(bitmap).drawRect(r, paint)
        return r
    }
}
