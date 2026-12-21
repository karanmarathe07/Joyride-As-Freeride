package inc.`fun`.joyride.agent.engine

/**
 * Pure local screen-change detection over a 16x16 luma fingerprint of each captured frame.
 * It deliberately ignores small localized changes (blinking cursor, clock digits, a moving
 * pointer overlay) and reports meaningful changes such as a new screen, dialog or keyboard.
 */
class FrameChangeDetector(
    private val cellThreshold: Int = 16,
    private val fractionThreshold: Double = 0.06,
    private val meanThreshold: Double = 3.5,
) {
    data class Diff(val changedCells: Int, val totalCells: Int, val fraction: Double, val meanAbsDiff: Double)

    fun diff(previous: IntArray, current: IntArray): Diff {
        val n = minOf(previous.size, current.size)
        if (n == 0) return Diff(0, 0, 0.0, 0.0)
        var changed = 0
        var total = 0L
        for (i in 0 until n) {
            if (previous[i] < 0 || current[i] < 0) continue
            val d = kotlin.math.abs(previous[i] - current[i])
            total += d
            if (d >= cellThreshold) changed++
        }
        val divisor = maxOf(previous.size, current.size).coerceAtLeast(1)
        return Diff(changed, divisor, changed.toDouble() / divisor, total.toDouble() / n)
    }

    fun isMeaningful(previous: IntArray, current: IntArray): Boolean {
        if (previous.size != current.size) return true
        val d = diff(previous, current)
        return d.fraction >= fractionThreshold || d.meanAbsDiff >= meanThreshold
    }
}

/** 16x16 luma grid used as a cheap perceptual fingerprint. */
class FrameSignature(val cells: IntArray) {
    val gridSize: Int get() = GRID

    override fun equals(other: Any?): Boolean = other is FrameSignature && cells.contentEquals(other.cells)
    override fun hashCode(): Int = cells.contentHashCode()

    companion object {
        const val GRID = 16
        const val CELLS = GRID * GRID
        fun luma(argb: Int): Int {
            val r = (argb shr 16) and 0xff
            val g = (argb shr 8) and 0xff
            val b = argb and 0xff
            return (r * 299 + g * 587 + b * 114) / 1000
        }

        /** Builds a fingerprint from 16x16 ARGB pixels. */
        fun fromPixels(pixels: IntArray): FrameSignature {
            val out = IntArray(CELLS)
            for (i in 0 until minOf(CELLS, pixels.size)) out[i] = luma(pixels[i])
            return FrameSignature(out)
        }

        /**
         * Small deterministic synthetic frame generator for tests and benchmarks: background
         * plus optional rectangles. Coordinates are in 0..15 grid cells.
         */
        fun synthetic(background: Int, blocks: List<Block> = emptyList()): FrameSignature {
            val cells = IntArray(CELLS) { background }
            for (b in blocks) {
                for (y in b.top..minOf(GRID - 1, b.bottom)) for (x in b.left..minOf(GRID - 1, b.right)) {
                    if (x >= 0 && y >= 0) cells[y * GRID + x] = b.luma
                }
            }
            return FrameSignature(cells)
        }

        data class Block(val left: Int, val top: Int, val right: Int, val bottom: Int, val luma: Int)
    }
}
