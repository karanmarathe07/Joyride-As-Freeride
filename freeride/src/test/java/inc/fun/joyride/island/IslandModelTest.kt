package inc.`fun`.joyride.island

import inc.`fun`.joyride.agent.engine.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class IslandModelTest {
    @Test fun waveformSplitsAudioIntoSevenIndependentBands() {
        val rate = 16_000
        val n = 1024
        val tone = ShortArray(n) { i -> (8000 * sin(2 * PI * 950.0 * i / rate)).roundToInt().toShort() }
        val bands = IslandWaveStyle.bands(tone, n, rate)
        assertEquals(7, bands.size)
        assertEquals(3, bands.indices.maxBy { bands[it] })
        assertTrue(bands[3] > bands[2] * 4 && bands[3] > bands[4] * 4)
        assertTrue(IslandWaveStyle.bands(ShortArray(n), n, rate).all { it < 0.0001f })
    }

    @Test fun playbackBytesProduceTheSameBands() {
        val rate = 24_000
        val n = 1024
        val pcm = ByteArray(n * 2)
        for (i in 0 until n) {
            val v = (6000 * sin(2 * PI * 2700.0 * i / rate)).roundToInt()
            pcm[i * 2] = (v and 0xff).toByte()
            pcm[i * 2 + 1] = ((v shr 8) and 0xff).toByte()
        }
        val bands = IslandWaveStyle.bands(pcm, 0, pcm.size, rate)
        assertEquals(5, bands.indices.maxBy { bands[it] })
    }

    @Test fun bandEnvelopeIgnoresSilenceAndFollowsSound() {
        val envelope = BandEnvelope()
        assertTrue(envelope.sample(FloatArray(7)).all { it == 0f })
        val loud = envelope.sample(FloatArray(7) { .05f })
        assertTrue(loud.all { it > .8f })
    }

    @Test fun measuredRenoPortrait() {
        val placed = IslandGeometry.place(18,107,1062,2280,540,0,0,426,114)
        assertEquals(540,placed.x+placed.w/2)
        assertEquals(107,placed.y)
    }
    @Test fun safeForOffCenterCutoutsRotationKeyboardAndExtremeScaling() {
        for (density in listOf(1,2,3,4)) for (width in listOf(240,360,740))
            for (anchor in listOf(0,width/8,width/2,width)) for (offset in listOf(-140,0,140)) {
                val right = width*density-8
                val box = IslandGeometry.place(8,36,right,218,anchor*density,offset*density,660,
                    (220*density*1.6).toInt(),240*density)
                assertTrue(box.x >= 8 && box.x+box.w <= right)
                assertTrue(box.y >= 36 && box.y+box.h <= 218)
            }
    }
    @Test fun compactLabelsNeverEchoArguments() {
        val p = TaskProgress(phase=AgentPhase.ACTING,title="Private",detail="Open secret account")
        assertEquals("Opening app",p.islandLabel(false)); assertEquals("Working",p.islandLabel(true))
        assertEquals("Working",p.copy(detail="private content").islandLabel(false))
    }
    @Test fun envelopeAttacksThenReturnsToSilence() {
        val e = LevelEnvelope()
        assertEquals(0,e.sample(100.0))
        val loud = e.sample(9000.0); assertTrue(loud > 65)
        assertTrue(e.sample(0.0) in 1 until loud)
        repeat(30) { e.sample(0.0) }; assertEquals(0,e.sample(0.0))
    }
    @Test fun islandResizeDoesNotTriggerInference() {
        val a = IntArray(256) { 200 }; val b = a.copyOf()
        for (i in 0..30) b[i] = -1
        val detector = FrameChangeDetector()
        assertFalse(detector.isMeaningful(a,b)); assertFalse(detector.isMeaningful(b,a))
        for (i in 80..120) b[i] = 30
        assertTrue(detector.isMeaningful(a,b))
    }
}
