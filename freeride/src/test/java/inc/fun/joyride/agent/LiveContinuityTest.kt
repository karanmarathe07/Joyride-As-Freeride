package inc.`fun`.joyride.agent

import inc.`fun`.joyride.agent.engine.LiveProtocol
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveContinuityTest {
    @Test fun resumeHandleIsRequestedAndReused() {
        val state = LiveContinuity()
        assertEquals(0, LiveProtocol.setupMessage("live", "p").getJSONObject("setup")
            .getJSONObject("sessionResumption").length())
        state.updateHandle(JSONObject("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"saved"}}"""))
        state.updateHandle(JSONObject("""{"sessionResumptionUpdate":{"resumable":false}}"""))
        assertEquals("saved", LiveProtocol.setupMessage("live", "p", state.handle)
            .getJSONObject("setup").getJSONObject("sessionResumption").getString("handle"))
    }

    @Test fun fallbackKeepsRecentConversationAndBoundsItsSize() {
        val state = LiveContinuity()
        assertEquals("", state.context())
        state.record("user", "Remember my assistant is Tuggy")
        state.record("model", "Your assistant is Tuggy")
        assertTrue(state.context().contains("Tuggy"))
        repeat(50) { state.record("user", "x".repeat(2000)) }
        state.record("user", "latest request")
        assertTrue(state.context().contains("latest request"))
        assertFalse(state.context().contains("Tuggy"))
        assertTrue(state.context().length < 14_000)
    }

    @Test fun replayedCallsKeepTheirPreviousResultAndCacheIsBounded() {
        val state = LiveContinuity()
        state.rememberResponse("tap-1", JSONObject().put("status", "interrupted"))
        state.rememberResponse("tap-1", JSONObject().put("status", "verified"))
        assertEquals("verified", JSONObject(state.responses.getValue("tap-1")).getString("status"))
        repeat(150) { state.rememberResponse("call-$it", JSONObject().put("ok", true)) }
        assertEquals(128, state.responses.size)
        assertFalse(state.responses.containsKey("tap-1"))
        assertTrue(state.responses.containsKey("call-149"))
    }

    @Test fun clearMemoryResponsesDropsMemoryTaskContextAndInvalidatesResumeHandle() {
        val state = LiveContinuity()
        state.updateHandle(JSONObject("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"resume-abc"}}"""))
        // Prior ordinary task turn is preserved.
        state.record("user", "Open Maps")
        state.record("tool", "open_app: verified")

        // Task that accesses personal memory.
        state.rememberResponse("mem-1", JSONObject("""{"ok":true,"status":"retrieved","data":{"fields":{"education.university":"IIT Bombay"}}}"""), isMemoryTool = true)
        state.rememberResponse("tap-2", JSONObject("""{"ok":true,"status":"verified"}"""), isMemoryTool = false)
        state.record("user", "What is my college name?")
        state.record("model", "Your college is IIT Bombay.")
        state.record("tool", "search_memory: retrieved Retrieved 1 requested field(s).")

        state.clearMemoryResponses()

        assertFalse(state.responses.containsKey("mem-1"))
        assertTrue(state.responses.containsKey("tap-2"))
        assertNull(state.handle)
        assertTrue(state.needsFreshSession)
        // Must refuse new resume handle until a fresh connection starts.
        state.updateHandle(JSONObject("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"resume-stale"}}"""))
        assertNull(state.handle)
        assertFalse(state.context().contains("IIT Bombay"))
        assertFalse(state.context().contains("search_memory:"))
        assertTrue(state.context().contains("open_app: verified"))

        state.onFreshConnectionStarted()
        assertFalse(state.needsFreshSession)
    }
}
