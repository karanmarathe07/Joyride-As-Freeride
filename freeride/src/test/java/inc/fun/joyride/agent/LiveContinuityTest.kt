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
}
