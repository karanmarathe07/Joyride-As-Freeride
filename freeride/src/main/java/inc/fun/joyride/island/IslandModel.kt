package inc.`fun`.joyride.island

import inc.`fun`.joyride.agent.engine.AgentPhase
import inc.`fun`.joyride.agent.engine.TaskProgress
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal data class IslandBox(val x: Int, val y: Int, val w: Int, val h: Int)

internal object IslandWaveStyle {
    const val BANDS = 7
    val speaking = 0xff60a5fa.toInt()
    // Fixed per-bar shape for scalar-only audio and the no-playback fallback. Never random.
    val profile = floatArrayOf(.55f, .78f, 1f, .9f, 1f, .78f, .55f)
    private val centers = doubleArrayOf(160.0, 300.0, 560.0, 950.0, 1600.0, 2700.0, 4500.0)
    private val window = FloatArray(1024) { (0.5 - 0.5 * cos(2 * PI * it / 1023)).toFloat() }

    /** Goertzel energy in seven speech-weighted bands, scaled to full-scale amplitude. */
    fun bands(samples: ShortArray, count: Int, rate: Int): FloatArray {
        val n = min(count, window.size)
        val out = FloatArray(BANDS)
        if (n < 64 || rate <= 0) return out
        val offset = count - n
        for (b in 0 until BANDS) {
            val coeff = 2.0 * cos(2.0 * PI * centers[b] / rate)
            var s1 = 0.0
            var s2 = 0.0
            for (i in 0 until n) {
                val w = window[(i * (window.size - 1)) / (n - 1)]
                val s0 = samples[offset + i] * w + coeff * s1 - s2
                s2 = s1
                s1 = s0
            }
            val power = (s1 * s1 + s2 * s2 - coeff * s1 * s2).coerceAtLeast(0.0)
            out[b] = (sqrt(power) / (n * 32768.0)).toFloat()
        }
        return out
    }

    fun bands(pcm: ByteArray, start: Int, count: Int, rate: Int): FloatArray {
        val n = min(count / 2, window.size)
        if (n < 64) return FloatArray(BANDS)
        val offset = start + count - n * 2
        return bands(ShortArray(n) { i ->
            val j = offset + i * 2
            ((pcm[j].toInt() and 255) or (pcm[j + 1].toInt() shl 8)).toShort()
        }, n, rate)
    }
}

/** Per-band automatic gain with a noise gate, so quiet rooms stay still. */
internal class BandEnvelope(private val size: Int = IslandWaveStyle.BANDS) {
    private val peak = DoubleArray(size) { 0.006 }
    fun sample(raw: FloatArray): FloatArray {
        val out = FloatArray(size)
        for (i in 0 until size) {
            val v = raw.getOrElse(i) { 0f }.toDouble()
            peak[i] = maxOf(0.006, peak[i] * 0.97, v)
            val gate = peak[i] * 0.18
            val x = ((v - gate) / (peak[i] - gate).coerceAtLeast(0.001)).coerceIn(0.0, 1.0)
            out[i] = sqrt(x).toFloat()
        }
        return out
    }
}

internal object IslandGeometry {
    fun place(left: Int, top: Int, right: Int, bottom: Int, anchor: Int, dx: Int, dy: Int,
              width: Int, height: Int): IslandBox {
        val w = width.coerceIn(1, (right - left).coerceAtLeast(1))
        val h = height.coerceIn(1, (bottom - top).coerceAtLeast(1))
        return IslandBox((anchor + dx - w / 2).coerceIn(left, maxOf(left, right - w)),
            (top + dy).coerceIn(top, maxOf(top, bottom - h)), w, h)
    }
}

internal fun TaskProgress.islandLabel(privateMode: Boolean): String {
    if (phase == AgentPhase.CONNECTING && detail.startsWith("Reconnect")) return "Reconnecting"
    if (phase == AgentPhase.OBSERVING && detail == "Understanding your command") return "Understanding"
    if (phase != AgentPhase.ACTING) return phaseLabel()
    if (privateMode) return "Working"
    return when {
        detail.startsWith("Open ") -> "Opening app"
        detail.startsWith("Type ") || detail.startsWith("Replace ") -> "Typing"
        detail.startsWith("Scroll ") || detail.startsWith("Swipe ") -> "Scrolling"
        detail.startsWith("Tap ") || detail.startsWith("Long-press ") -> "Selecting"
        detail.startsWith("Press search") -> "Searching"
        else -> "Working"
    }
}

// Envelope updates follow PCM chunks. Silence never generates synthetic activity.
internal class LevelEnvelope {
    private var peak = 3000.0
    private var level = 0.0
    fun sample(rms: Double): Int {
        peak = maxOf(1200.0, peak * .985, rms)
        val target = sqrt(((rms - 170.0) / peak).coerceIn(0.0, 1.0))
        level += (target - level) * if (target > level) .78 else .36
        return (level * 100).roundToInt()
    }
}
