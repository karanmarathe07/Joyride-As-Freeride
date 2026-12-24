package inc.`fun`.joyride.agent.delegation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DelegationPlannerTest {
    private val allKeys = mapOf(
        "gemini" to "g-key",
        "groq" to "q-key",
        "openrouter" to "o-key",
    )

    @Test fun autoChainUsesFreeOrderAndProviderDefaults() {
        val chain = DelegationPlanner.chain(allKeys, emptyMap(), DelegationPlanner.AUTO)
        assertEquals(listOf("gemini", "groq", "openrouter"), chain.map { it.providerId })
        assertEquals(DelegationPlanner.DEFAULT_GEMINI_MODEL, chain[0].model)
        assertEquals(DelegationPlanner.DEFAULT_GROQ_MODEL, chain[1].model)
        assertEquals(DelegationPlanner.DEFAULT_OPENROUTER_MODEL, chain[2].model)
        assertEquals(listOf("g-key", "q-key", "o-key"), chain.map { it.apiKey })
        assertEquals(600, chain[0].maxOutputTokens)
        assertEquals("Google Gemini", chain[0].label)
        assertEquals("Groq", chain[1].label)
        assertEquals("OpenRouter", chain[2].label)
    }

    @Test fun missingKeysAreSkipped() {
        val onlyGroq = DelegationPlanner.chain(mapOf("groq" to "q-key"), emptyMap(), DelegationPlanner.AUTO)
        assertEquals(listOf("groq"), onlyGroq.map { it.providerId })
        assertTrue(DelegationPlanner.chain(emptyMap(), emptyMap()).isEmpty())
        val blankKey = DelegationPlanner.chain(mapOf("groq" to "   "), emptyMap())
        assertTrue(blankKey.isEmpty())
    }

    @Test fun geminiKeyFallsBackToGeminiLiveKey() {
        val keys = mapOf("gemini_live" to "live-key", "gemini" to "", "groq" to "")
        val chain = DelegationPlanner.chain(keys, emptyMap())
        assertEquals(1, chain.size)
        assertEquals("gemini", chain[0].providerId)
        assertEquals("live-key", chain[0].apiKey)
        // Own Gemini REST key wins over the Live fallback.
        val own = DelegationPlanner.chain(mapOf("gemini_live" to "live-key", "gemini" to "rest-key"), emptyMap())
        assertEquals("rest-key", own[0].apiKey)
    }

    @Test fun liveOnlyModelsAreReplacedByRestDefault() {
        val models = mapOf(
            "gemini" to "gemini-4-live",
            "groq" to "qwen/qwen3.8-27b",
            "openrouter" to "google/gemma-4-31b-it:free",
        )
        val chain = DelegationPlanner.chain(allKeys, models)
        assertEquals(DelegationPlanner.DEFAULT_GEMINI_MODEL, chain[0].model)
        assertEquals("qwen/qwen3.8-27b", chain[1].model)
        assertEquals("google/gemma-4-31b-it:free", chain[2].model)
        assertEquals(DelegationPlanner.DEFAULT_GEMINI_MODEL, DelegationPlanner.restModel("gemini", "gemini-live-1"))
        assertEquals(DelegationPlanner.DEFAULT_GEMINI_MODEL, DelegationPlanner.restModel("gemini", "gemini-3.1-flash-live-preview"))
        assertEquals("gemini-4-hydrogen", DelegationPlanner.restModel("gemini", "gemini-4-hydrogen"))
        // Tier-2 Gemini default is the low-latency free lite model.
        assertEquals("gemini-3.5-flash-lite", DelegationPlanner.DEFAULT_GEMINI_MODEL)
        assertEquals("gemini-3.5-flash-lite", DelegationPlanner.restModel("gemini", ""))
    }

    @Test fun openRouterAutoRouterAndNonFreeModelsAreReplaced() {
        assertEquals(
            DelegationPlanner.DEFAULT_OPENROUTER_MODEL,
            DelegationPlanner.restModel("openrouter", "openrouter/free"),
        )
        assertEquals(
            DelegationPlanner.DEFAULT_OPENROUTER_MODEL,
            DelegationPlanner.restModel("openrouter", "openrouter/free".uppercase()),
        )
        assertEquals(
            DelegationPlanner.DEFAULT_OPENROUTER_MODEL,
            DelegationPlanner.restModel("openrouter", "anthropic/claude-sonnet-4.5"),
        )
        assertEquals(
            "z-ai/glm-5.3:free",
            DelegationPlanner.restModel("openrouter", "z-ai/glm-5.3:free"),
        )
    }

    @Test fun preferredProviderMovesFirstButFallbacksRemain() {
        val chain = DelegationPlanner.chain(allKeys, emptyMap(), "groq")
        assertEquals(listOf("groq", "gemini", "openrouter"), chain.map { it.providerId })
        // A preferred provider without a key still falls back to the rest.
        val fallback = DelegationPlanner.chain(mapOf("openrouter" to "o-key"), emptyMap(), "groq")
        assertEquals(listOf("openrouter"), fallback.map { it.providerId })
        val normalized = DelegationPlanner.chain(allKeys, emptyMap(), "OpenRouter")
        assertEquals(listOf("openrouter", "gemini", "groq"), normalized.map { it.providerId })
    }

    @Test fun autoAndUnknownPreferencesKeepDefaultOrder() {
        for (pref in listOf(null, "", "auto", "AUTO", "bogus")) {
            val chain = DelegationPlanner.chain(allKeys, emptyMap(), pref)
            assertEquals(listOf("gemini", "groq", "openrouter"), chain.map { it.providerId })
        }
    }

    @Test fun normalizeProviderAndLiveDetection() {
        assertEquals("gemini", DelegationPlanner.normalizeProvider("gemini_live"))
        assertEquals("gemini", DelegationPlanner.normalizeProvider("google"))
        assertEquals("groq", DelegationPlanner.normalizeProvider(" Groq "))
        assertNull(DelegationPlanner.normalizeProvider("auto"))
        assertNull(DelegationPlanner.normalizeProvider("bogus"))
        assertTrue(DelegationPlanner.isLiveModel("gemini-4-live"))
        assertTrue(DelegationPlanner.isLiveModel("gemini-3.1-flash-live-preview"))
        assertTrue(!DelegationPlanner.isLiveModel("gemini-3.8-flash"))
    }
}
