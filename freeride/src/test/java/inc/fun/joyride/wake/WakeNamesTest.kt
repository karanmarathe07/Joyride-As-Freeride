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

    @Test fun bothEnginesUseName() {
        assertTrue(agentSystemPrompt(false, emptyList(), "Nova").contains("Nova"))
        assertTrue(liveSystemPrompt(true, emptyList(), "Nova").contains("Nova"))
    }
}
