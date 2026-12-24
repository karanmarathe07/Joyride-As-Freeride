package inc.`fun`.joyride.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProvidersTest {
    @Test fun freeTierLiveModelsAreDetectedByName() {
        assertTrue(Providers.isFreeTierModel("gemini-4-live"))
        assertTrue(Providers.isFreeTierModel("models/gemini-4-live"))
        assertTrue(Providers.isFreeTierModel("gemini-live-1"))
        assertTrue(Providers.isFreeTierModel("gemini-live-duplex-1"))
        assertTrue(Providers.isFreeTierModel("google/gemma-4-31b-it:free"))
        assertTrue(Providers.isFreeTierModel("openrouter/free"))
        assertTrue(Providers.isFreeTierModel("some-free-model"))
        assertFalse(Providers.isFreeTierModel("gemini-3.1-flash-live-preview"))
        assertFalse(Providers.isFreeTierModel("gemini-3.8-flash"))
    }

    @Test fun liveModelsAreRecognized() {
        assertTrue(Providers.isLiveModel("gemini-4-live"))
        assertTrue(Providers.isLiveModel("gemini-3.1-flash-live-preview"))
        assertTrue(Providers.isLiveModel("models/gemini-live-1"))
        assertFalse(Providers.isLiveModel("gemini-3.8-flash"))
    }

    @Test fun suggestedModelsIncludeFreeLiveVariants() {
        assertTrue(Providers.GEMINI_LIVE.models.containsAll(
            listOf("gemini-4-live", "gemini-live-1", "gemini-live-duplex-1"),
        ))
        assertTrue(Providers.GEMINI_LIVE.models.all { Providers.isLiveModel(it) })
    }
}
