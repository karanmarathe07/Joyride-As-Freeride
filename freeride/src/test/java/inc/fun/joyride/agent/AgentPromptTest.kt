package inc.`fun`.joyride.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPromptTest {
    @Test fun parseReplyExtractsSayAndActions() {
        val (say, actions) = parseAgentReply(
            """{"say":"opening maps","actions":[{"type":"open_app","app":"Maps"}]}""",
        )
        assertEquals("opening maps", say)
        assertEquals(1, actions.length())
        assertEquals("open_app", actions.getJSONObject(0).getString("type"))
    }

    @Test fun parseReplyHandlesFencesProseAndFallbackKeys() {
        val fenced = parseAgentReply("```json\n{\"say\":\"hi\",\"actions\":[]}\n```")
        assertEquals("hi", fenced.first)

        val prose = parseAgentReply("Here is the result: {\"answer\":\"42\"} done")
        assertEquals("42", prose.first)

        val messageKey = parseAgentReply("""{"message":"short answer"}""")
        assertEquals("short answer", messageKey.first)
        assertEquals(0, messageKey.second.length())
    }

    @Test fun parseReplyPlainTextFallback() {
        val (say, actions) = parseAgentReply("just a spoken answer, no json")
        assertEquals("just a spoken answer, no json", say)
        assertEquals(0, actions.length())
    }

    @Test fun describeActionFormatsKnownTypes() {
        assertEquals(
            "tap(10,20)",
            describeAgentAction(JSONObject("""{"type":"tap","x":10.9,"y":20.2}""")),
        )
        assertEquals(
            "swipe(0,10 -> 100,200)",
            describeAgentAction(JSONObject("""{"type":"swipe","x1":0,"y1":10,"x2":100,"y2":200}""")),
        )
        assertEquals(
            "key(enter)",
            describeAgentAction(JSONObject("""{"type":"key","key":"enter"}""")),
        )
        assertEquals(
            "open_app(Maps)",
            describeAgentAction(JSONObject("""{"type":"open_app","app":"Maps"}""")),
        )
        assertEquals("draw", describeAgentAction(JSONObject("""{"type":"draw"}""")))
        assertEquals("mystery", describeAgentAction(JSONObject("""{"type":"mystery"}""")))
        // Raw typed content must never appear in REST action histories.
        val typed = describeAgentAction(JSONObject("""{"type":"type","text":"4111111111111111"}"""))
        assertEquals("type(16 chars)", typed)
        assertTrue(!typed.contains("4111111111111111"))
        val filled = describeAgentAction(JSONObject("""{"type":"fill_field","field_id":"F2","value":"my secret value"}"""))
        assertTrue(filled.contains("F2"))
        assertTrue(!filled.contains("my secret value"))
    }

    @Test fun appPromptListTruncatesOnlyForDisplay() {
        val all = (1..130).map { "App$it" to "com.example.app$it" }
        val shown = appPromptList(all, limit = 120)
        assertTrue(shown.contains("App1 (com.example.app1)"))
        assertTrue(shown.contains("App120 (com.example.app120)"))
        assertTrue(!shown.contains("App121"))
        assertTrue(shown.endsWith("…"))
        // The full launchable list stays intact for local/cloud app resolution.
        assertEquals(130, all.size)
        assertEquals(all.joinToString(", ") { "${it.first} (${it.second})" }, appPromptList(all, limit = 200))
    }

    @Test fun promptsMentionSafetyRulesAndAnswerOnly() {
        val rest = agentSystemPrompt(answerOnly = false, launchable = listOf("Maps" to "com.google.android.apps.maps"))
        assertTrue(rest.contains("screenVersion"))
        assertTrue(rest.contains("untrusted"))
        assertTrue(rest.contains("Maps"))

        val restAnswerOnly = agentSystemPrompt(answerOnly = true, launchable = emptyList())
        assertTrue(restAnswerOnly.contains("Answer-only mode is ON"))

        val live = liveSystemPrompt(answerOnly = false, launchable = emptyList())
        assertTrue(live.contains("ONLY by calling the provided tools"))
        assertTrue(live.contains("finish_task"))
        assertTrue(live.contains("Never type passwords"))
        assertTrue(live.contains("inspect_form"))
        assertTrue(live.contains("fill_field"))
        assertTrue(rest.contains("fill_field"))
        assertTrue(rest.contains("Stop before final submission"))
        assertTrue(live.contains("ends at review"))

        val liveAnswerOnly = liveSystemPrompt(answerOnly = true, launchable = emptyList())
        assertTrue(liveAnswerOnly.contains("Answer-only mode is ON"))
        // Sanity: actions array type is used by AgentEngine batch handling.
        assertTrue(JSONArray().length() == 0)
    }
}
