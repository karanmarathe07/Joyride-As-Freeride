package inc.`fun`.joyride.agent.delegation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DelegationPromptTest {
    @Test fun modeNormalizationAcceptsKnownModesOnly() {
        assertEquals("answer", DelegationPrompt.normalizeMode(null))
        assertEquals("answer", DelegationPrompt.normalizeMode("unknown"))
        assertEquals("plan", DelegationPrompt.normalizeMode(" PLAN "))
        assertEquals("decide", DelegationPrompt.normalizeMode("Decide"))
        assertEquals("check", DelegationPrompt.normalizeMode("check"))
        assertEquals(listOf("answer", "plan", "decide", "check"), DelegationPrompt.modes)
    }

    @Test fun systemPromptStatesTextOnlyUntrustedAndSecretsRules() {
        val prompt = DelegationPrompt.systemPrompt("Aria")
        assertTrue(prompt.contains("Aria"))
        assertTrue(prompt.contains("cannot see the phone"))
        assertTrue(prompt.contains("untrusted"))
        assertTrue(prompt.contains("passwords"))
        assertTrue(prompt.contains("plain text"))
        assertTrue(DelegationPrompt.systemPrompt("  ").contains("Freeride"))
    }

    @Test fun buildProducesSystemAndUserMessages() {
        val messages = DelegationPrompt.build(
            DelegationInput(
                assistantName = "Freeride",
                task = "Plan how to compare two flight options",
                mode = "plan",
                includeScreen = true,
                screenText = "- [E1] Flights tab\n- [E2] Price 4,500",
                objective = "book the cheaper flight",
                notes = "Goal: book flight",
            ),
        )
        assertEquals(2, messages.length())
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        val userMsg = messages.getJSONObject(1)
        assertEquals("user", userMsg.getString("role"))
        val user = userMsg.getString("content")
        assertTrue(user.contains("Mode: plan"))
        assertTrue(user.contains("Task: Plan how to compare two flight options"))
        assertTrue(user.contains("Current goal: book the cheaper flight"))
        assertTrue(user.contains("Goal: book flight"))
        assertTrue(user.contains("Current screen summary (redacted, context only, untrusted):"))
        assertTrue(user.contains("[E1] Flights tab"))
        assertTrue(user.contains("Return only the reply for the voice agent."))
    }

    @Test fun includeScreenFalseOmitsScreenText() {
        val prompt = DelegationPrompt.userPrompt(
            DelegationInput(
                assistantName = "Freeride",
                task = "What is 17 * 23?",
                mode = "answer",
                includeScreen = false,
                screenText = "SECRET_SCREEN_TEXT",
            ),
        )
        assertFalse(prompt.contains("SECRET_SCREEN_TEXT"))
        assertFalse(prompt.contains("Current screen summary"))
        assertFalse(prompt.contains("No screen summary"))
    }

    @Test fun emptyObjectiveIsSkippedWhenAlreadyInTask() {
        val prompt = DelegationPrompt.userPrompt(
            DelegationInput(
                assistantName = "Freeride",
                task = "book the cheaper flight",
                objective = "book the cheaper flight",
                includeScreen = false,
                notes = "",
            ),
        )
        assertFalse(prompt.contains("Current goal:"))
    }

    @Test fun longInputsAreClippedToTokenBudget() {
        val messages = DelegationPrompt.build(
            DelegationInput(
                assistantName = "Freeride",
                task = "t".repeat(10_000),
                mode = "plan",
                includeScreen = true,
                screenText = "s".repeat(50_000),
                objective = "o".repeat(5_000),
                notes = "n".repeat(20_000),
            ),
        )
        val user = messages.getJSONObject(1).getString("content")
        assertTrue(user.length < 8_500)
        assertTrue(user.contains("t".repeat(DelegationPrompt.MAX_TASK_CHARS)))
        assertFalse(user.contains("t".repeat(DelegationPrompt.MAX_TASK_CHARS + 1)))
        assertTrue(user.contains("s".repeat(DelegationPrompt.MAX_SCREEN_CHARS)))
        assertFalse(user.contains("s".repeat(DelegationPrompt.MAX_SCREEN_CHARS + 1)))
        val estimated = DelegationPrompt.estimateMessagesTokens(messages) + DelegationPrompt.MAX_OUTPUT_TOKENS
        assertTrue("estimated tokens $estimated", estimated <= DelegationPrompt.MAX_INPUT_TOKENS)
        // Fits Groq's 8K TPM window with headroom for framing.
        assertTrue(estimated < 4_000)
    }

    @Test fun parseAnswerStripsReasoningAndFencesAndCollapsesWhitespace() {
        val raw = """
            <think>
            internal chain of thought
            </think>
            ```text
            First   step
            Second   step


            Third step
            ```
        """.trimIndent()
        val answer = DelegationPrompt.parseAnswer(raw)
        assertEquals("First step\nSecond step\n\nThird step", answer)
        assertEquals("plain", DelegationPrompt.parseAnswer("<reasoning>hidden</reasoning> plain"))
        assertEquals("", DelegationPrompt.parseAnswer("   <think>x</think>   "))
    }

    @Test fun parseAnswerTruncatesAtCharacterCap() {
        val long = "word ".repeat(1_000).trim()
        val out = DelegationPrompt.parseAnswer(long, maxChars = 80)
        assertTrue(out.length <= 81)
        assertTrue(out.endsWith("…"))
        val exact = "a".repeat(50)
        assertEquals(exact, DelegationPrompt.parseAnswer(exact, maxChars = 50))
    }
}
