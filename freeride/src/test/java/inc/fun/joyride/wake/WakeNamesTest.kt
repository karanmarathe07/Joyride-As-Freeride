package inc.`fun`.joyride.wake

import inc.`fun`.joyride.agent.agentSystemPrompt
import inc.`fun`.joyride.agent.liveSystemPrompt
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class WakeNamesTest {
    @Test fun validatesNames() {
        listOf("Nova", "Jarvis", "Free Ride", "Joy").forEach { assertTrue(WakeNames.valid(it)) }
        listOf("", "Hey", "a", "a/b", "A@wake", "a\nb", "a".repeat(25)).forEach { assertFalse(WakeNames.valid(it)) }
    }

    @Test fun matchesReferenceTokenizer() {
        val scores = File("src/main/assets/wake/scores.txt").readLines()
        val vocab = File("src/main/assets/wake/tokens.txt").readLines().associate {
            it.substringBefore(' ') to scores[it.substringAfter(' ').toInt()].toDouble()
        }
        assertEquals("▁HE Y ▁NO V A @wake", WakeNames.keywords("Nova", vocab))
        assertEquals("▁HE Y ▁JA R VI S @wake", WakeNames.keywords("Jarvis", vocab))
        assertTrue(WakeNames.keywords("Freeride", vocab).contains("▁HE Y ▁F RE E ▁RI DE @wake"))
    }

    @Test fun stopPhrasesUseTheSameVocabularyAndCustomName() {
        val scores = File("src/main/assets/wake/scores.txt").readLines()
        val vocab = File("src/main/assets/wake/tokens.txt").readLines().associate {
            it.substringBefore(' ') to scores[it.substringAfter(' ').toInt()].toDouble()
        }
        val stop = WakeNames.stopKeywords("Freeride", vocab)
        assertTrue(stop.contains("▁ST O P ▁F RE E ▁RI DE @stop"))
        assertTrue(stop.contains("▁ST O P ▁F RE ER ID E @stop"))
        val nova = WakeNames.stopKeywords("Nova", vocab).split("/")
        assertEquals(3, nova.size)
        assertTrue("▁ST O P ▁NO V A @stop" in nova)
        assertTrue("▁NO V A ▁ST O P @stop" in nova)
        assertEquals("Stop Freeride", WakeNames.stopPhrase("Freeride"))
    }

    @Test fun stopUtteranceNeedsTheStopPhrase() {
        assertTrue(WakeNames.isStopUtterance("Stop FreeRide", "Freeride"))
        assertTrue(WakeNames.isStopUtterance("stop free ride.", "Freeride"))
        assertTrue(WakeNames.isStopUtterance("Stop Nova", "Nova"))
        assertFalse(WakeNames.isStopUtterance("Stop the music", "Freeride"))
        assertFalse(WakeNames.isStopUtterance("Please stop", "Freeride"))
        assertFalse(WakeNames.isStopUtterance("Stop FreeRide now", "Freeride"))
        assertFalse(WakeNames.isStopUtterance("Stop Nova", "Freeride"))
    }

    @Test fun sensitivityChangesDetectionThresholdsInOrder() {
        val low = WakeTuning.forSensitivity("low")
        val normal = WakeTuning.forSensitivity("normal")
        val high = WakeTuning.forSensitivity("high")
        assertTrue(low.threshold > normal.threshold && normal.threshold > high.threshold)
        assertTrue(low.score < normal.score && normal.score < high.score)
        assertEquals(normal, WakeTuning.forSensitivity("unknown"))
    }

    @Test fun bothEnginesUseName() {
        assertTrue(agentSystemPrompt(false, emptyList(), "Nova").contains("Nova"))
        assertTrue(liveSystemPrompt(true, emptyList(), "Nova").contains("Nova"))
    }
}
