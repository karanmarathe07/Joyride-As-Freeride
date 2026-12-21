package inc.`fun`.joyride.wake

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.sin

class PhraseMatcherTest {
    private fun phrase(speed: Int, volume: Float): Array<FloatArray> {
        val matcher = PhraseMatcher()
        for (i in 0 until speed+10) {
            val samples = FloatArray(1280) { j ->
                val hz = 300 + 1600 * i / speed
                if (i >= speed) 0f else volume * sin(2*Math.PI*hz*j/16000).toFloat()
            }
            matcher.accept(samples)?.let { return it }
        }
        error("No endpoint")
    }

    @Test fun silenceDoesNotTrain() {
        val matcher = PhraseMatcher()
        repeat(120) { assertNull(matcher.accept(FloatArray(1280))) }
    }

    @Test fun storedPatternsMatchVariableSpeedAndLevel() {
        val raw = phrase(12, .4f)
        val saved = PhraseMatcher.unpack(PhraseMatcher.pack(raw))
        assertTrue(PhraseMatcher.distance(raw, saved) < .01f)
        val slower = phrase(14, .05f)
        assertTrue(PhraseMatcher.distance(saved, slower) < PhraseMatcher.distance(saved, slower.reversedArray()))
    }
}
