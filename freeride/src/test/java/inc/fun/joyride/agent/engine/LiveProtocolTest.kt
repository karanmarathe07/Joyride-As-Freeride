package inc.`fun`.joyride.agent.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveProtocolTest {
    @Test fun setupMessageUsesAudioOnlyAndNativeTools() {
        val setup = LiveProtocol.setupMessage("gemini-3.1-flash-live-preview", "be helpful").getJSONObject("setup")
        assertEquals("models/gemini-3.1-flash-live-preview", setup.getString("model"))
        val modalities = setup.getJSONObject("generationConfig").getJSONArray("responseModalities")
        assertEquals(1, modalities.length())
        assertEquals("AUDIO", modalities.getString(0))
        val tools = setup.getJSONArray("tools")
        assertEquals(28, tools.getJSONObject(0).getJSONArray("functionDeclarations").length())
        assertTrue(setup.has("inputAudioTranscription"))
        assertTrue(setup.has("outputAudioTranscription"))
        assertTrue(setup.has("contextWindowCompression"))
        assertEquals(
            "be helpful",
            setup.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text"),
        )
    }

    @Test fun setupMessageNormalizesModelPrefixOnce() {
        val withPrefix = LiveProtocol.setupMessage("models/gemini-x", "p").getJSONObject("setup")
        assertEquals("models/gemini-x", withPrefix.getString("model"))
        val trimmed = LiveProtocol.setupMessage("  gemini-y  ", "p").getJSONObject("setup")
        assertEquals("models/gemini-y", trimmed.getString("model"))
    }

    @Test fun endpointAndMimeConstants() {
        assertTrue(LiveProtocol.ENDPOINT.startsWith("wss://generativelanguage.googleapis.com/"))
        assertTrue(LiveProtocol.ENDPOINT.contains("BidiGenerateContent"))
        assertEquals("audio/pcm;rate=16000", LiveProtocol.AUDIO_INPUT_MIME)
        assertEquals(24_000, LiveProtocol.AUDIO_OUTPUT_RATE)
        assertEquals("image/jpeg", LiveProtocol.VIDEO_MIME)
    }

    @Test fun realtimeAndClientTextBuilders() {
        val audio = LiveProtocol.realtimeAudioBase64("AAAA")
            .getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals(LiveProtocol.AUDIO_INPUT_MIME, audio.getString("mimeType"))
        assertEquals("AAAA", audio.getString("data"))

        val video = LiveProtocol.realtimeVideoBase64("BBBB")
            .getJSONObject("realtimeInput").getJSONObject("video")
        assertEquals("image/jpeg", video.getString("mimeType"))

        val client = LiveProtocol.clientText("hello agent")
        assertTrue(client.getJSONObject("clientContent").getBoolean("turnComplete"))
        val turn = client.getJSONObject("clientContent").getJSONArray("turns").getJSONObject(0)
        assertEquals("user", turn.getString("role"))
        assertEquals("hello agent", turn.getJSONArray("parts").getJSONObject(0).getString("text"))
    }

    @Test fun toolCallsParsingKeepsIdsAndSkipsBlankNames() {
        val msg = JSONObject(
            """{"toolCall":{"functionCalls":[
              {"id":"c1","name":"tap_element","args":{"element_id":"E1"}},
              {"id":"c2","name":"  ","args":{}},
              {"name":"wait"}
            ]}}""",
        )
        val calls = LiveProtocol.toolCalls(msg)
        assertEquals(2, calls.size)
        assertEquals("c1", calls[0].id)
        assertEquals("tap_element", calls[0].name)
        assertEquals("E1", calls[0].args.getString("element_id"))
        assertEquals("wait", calls[1].name)
        assertEquals("", calls[1].id)
        assertEquals(0, calls[1].args.length())
        assertTrue(LiveProtocol.toolCalls(JSONObject("{}")).isEmpty())
        assertTrue(LiveProtocol.toolCalls(JSONObject("""{"toolCall":{}}""")).isEmpty())
    }

    @Test fun cancelledIdsParsing() {
        val msg = JSONObject("""{"toolCallCancellation":{"ids":["a"," ","b"]}}""")
        assertEquals(listOf("a", "b"), LiveProtocol.cancelledIds(msg))
        assertTrue(LiveProtocol.cancelledIds(JSONObject("{}")).isEmpty())
    }

    @Test fun toolResponsePreservesIdNameAndPayload() {
        val payload = JSONObject().put("ok", true).put("status", "verified")
        val frame = LiveProtocol.toolResponse(
            listOf(
                LiveFunctionResponse("call-9", "tap_element", payload),
                LiveFunctionResponse("call-10", "wait", JSONObject().put("ok", true)),
            ),
        )
        val responses = frame.getJSONObject("toolResponse").getJSONArray("functionResponses")
        assertEquals(2, responses.length())
        assertEquals("call-9", responses.getJSONObject(0).getString("id"))
        assertEquals("tap_element", responses.getJSONObject(0).getString("name"))
        assertEquals("verified", responses.getJSONObject(0).getJSONObject("response").getString("status"))
    }

    @Test fun audioChunksSkipThoughtsTextAndVideo() {
        val msg = JSONObject(
            """{"serverContent":{"modelTurn":{"parts":[
              {"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"QUJD"}},
              {"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"REVG"},"thought":true},
              {"text":"spoken words"},
              {"inlineData":{"mimeType":"image/jpeg","data":"R0hJ"}}
            ]}}}""",
        )
        assertEquals(listOf("QUJD"), LiveProtocol.audioChunks(msg))
        assertEquals("spoken words", LiveProtocol.textParts(msg))
        assertTrue(LiveProtocol.audioChunks(JSONObject("{}")).isEmpty())
    }

    @Test fun transcriptsInterruptionAndTurnComplete() {
        val msg = JSONObject(
            """{"serverContent":{
              "inputTranscription":{"text":"open maps please"},
              "outputTranscription":{"text":"opening it"},
              "interrupted":true,
              "turnComplete":true
            }}""",
        )
        assertEquals("open maps please", LiveProtocol.inputTranscript(msg))
        assertEquals("opening it", LiveProtocol.outputTranscript(msg))
        assertTrue(LiveProtocol.isInterrupted(msg))
        assertTrue(LiveProtocol.isTurnComplete(msg))
        val empty = JSONObject("{}")
        assertEquals("", LiveProtocol.inputTranscript(empty))
        assertEquals("", LiveProtocol.outputTranscript(empty))
        assertFalse(LiveProtocol.isInterrupted(empty))
        assertFalse(LiveProtocol.isTurnComplete(empty))
    }

    @Test fun toolCatalogDeclaresAllToolsWithRequiredParams() {
        assertEquals("gemini-3.1-flash-live-preview", ToolCatalog.MODEL_DEFAULT)
        assertEquals(28, ToolCatalog.toolNames.size)
        val declarations = ToolCatalog.functionDeclarations()
        assertEquals(ToolCatalog.toolNames.size, declarations.length())
        val names = (0 until declarations.length()).map { declarations.getJSONObject(it).getString("name") }
        assertEquals(ToolCatalog.toolNames, names)

        fun declaration(name: String): JSONObject {
            for (i in 0 until declarations.length()) {
                val d = declarations.getJSONObject(i)
                if (d.getString("name") == name) return d
            }
            throw AssertionError("missing declaration $name")
        }

        fun required(name: String): List<String> {
            val req = declaration(name).getJSONObject("parameters").optJSONArray("required")
                ?: return emptyList()
            return (0 until req.length()).map { req.getString(it) }
        }

        assertEquals(listOf("element_id", "screen_version"), required("tap_element"))
        assertEquals(listOf("element_id", "screen_version"), required("long_press_element"))
        assertEquals(listOf("x", "y"), required("tap_at"))
        assertEquals(listOf("text"), required("type_text"))
        assertEquals(emptyList<String>(), required("inspect_form"))
        assertEquals(listOf("field_id", "form_version"), required("fill_field"))
        assertEquals(listOf("key"), required("press_key"))
        assertEquals(listOf("direction"), required("scroll"))
        assertEquals(listOf("from_x", "from_y", "to_x", "to_y"), required("swipe"))
        assertEquals(listOf("app"), required("open_app"))
        assertEquals(listOf("ms"), required("wait"))
        assertEquals(listOf("steps"), required("set_plan"))
        assertEquals(listOf("purpose"), required("search_memory"))
        assertEquals(listOf("key", "value"), required("save_memory"))
        assertEquals(listOf("key", "value"), required("update_memory"))
        assertEquals(listOf("key"), required("forget_memory"))
        assertEquals(listOf("task"), required("delegate_reasoning"))
        assertEquals(listOf("summary"), required("finish_task"))
        val delegateModes = declaration("delegate_reasoning").getJSONObject("parameters")
            .getJSONObject("properties").getJSONObject("mode").getJSONArray("enum")
        assertEquals(listOf("answer", "plan", "decide", "check"), (0 until delegateModes.length()).map { delegateModes.getString(it) })
        assertEquals(emptyList<String>(), required("annotate_element"))
        assertEquals(listOf("shape"), required("draw_shape"))
        assertEquals(listOf("elements"), required("draw_diagram"))
        assertEquals(emptyList<String>(), required("style_drawing"))
        assertEquals(emptyList<String>(), required("transform_drawing"))
        assertEquals(listOf("target"), required("remove_drawing"))
        assertEquals(emptyList<String>(), required("clear_drawings"))
        assertEquals(emptyList<String>(), required("keep_drawing"))

        for (i in 0 until declarations.length()) {
            val d = declarations.getJSONObject(i)
            assertTrue("description for ${d.getString("name")}", d.getString("description").isNotBlank())
            assertEquals("OBJECT", d.getJSONObject("parameters").getString("type"))
        }
        // press_key wire enum must stay inside the executor's allowed keys.
        val keyEnum = declaration("press_key").getJSONObject("parameters")
            .getJSONObject("properties").getJSONObject("key").getJSONArray("enum")
        val keys = (0 until keyEnum.length()).map { keyEnum.getString(it) }
        assertTrue(keys.containsAll(listOf("back", "home", "enter")))
    }

    @Test fun slimDeclarationsKeepContractAndDropNestedProse() {
        val full = ToolCatalog.functionDeclarations()
        val slim = ToolCatalog.functionDeclarations(slim = true)
        val setupSlim = LiveProtocol.setupMessage("gemini-4-live", "p", slim = true)
            .getJSONObject("setup").getJSONArray("tools").getJSONObject(0)
            .getJSONArray("functionDeclarations")
        assertEquals(ToolCatalog.toolNames.size, slim.length())
        assertEquals(ToolCatalog.toolNames.size, setupSlim.length())
        assertTrue(slim.toString().length < full.toString().length)
        for (i in 0 until full.length()) {
            val f = full.getJSONObject(i)
            val s = slim.getJSONObject(i)
            assertEquals(f.getString("name"), s.getString("name"))
            val fullDesc = f.getString("description")
            val slimDesc = s.getString("description")
            assertTrue(slimDesc.isNotBlank())
            assertTrue("${s.getString("name")} description", slimDesc.length <= fullDesc.length)
            val fParams = f.getJSONObject("parameters")
            val sParams = s.getJSONObject("parameters")
            assertEquals("OBJECT", sParams.getString("type"))
            assertEquals(fParams.optJSONArray("required")?.toString(), sParams.optJSONArray("required")?.toString())
            val fProps = fParams.getJSONObject("properties")
            val sProps = sParams.getJSONObject("properties")
            assertEquals(fProps.keys().asSequence().toSet(), sProps.keys().asSequence().toSet())
            for (key in fProps.keys().asSequence()) {
                val fp = fProps.getJSONObject(key)
                val sp = sProps.getJSONObject(key)
                assertEquals(fp.getString("type"), sp.getString("type"))
                assertEquals(fp.optJSONArray("enum")?.toString(), sp.optJSONArray("enum")?.toString())
                assertFalse("nested description kept for $key", sp.has("description"))
                assertEquals(fp.optJSONObject("items")?.optJSONObject("properties")?.length() ?: 0, sp.optJSONObject("items")?.optJSONObject("properties")?.length() ?: 0)
            }
            assertTrue(slimDesc.length <= 221)
        }
        // Already-done and stopped results still map to required behaviour rules in slim mode too.
        val slimPrompt = inc.`fun`.joyride.agent.liveSystemPrompt(
            answerOnly = false, launchable = listOf("Maps" to "com.google.android.apps.maps"), slim = true,
        )
        val fullPrompt = inc.`fun`.joyride.agent.liveSystemPrompt(
            answerOnly = false, launchable = listOf("Maps" to "com.google.android.apps.maps"),
        )
        assertTrue(slimPrompt.length < fullPrompt.length)
        assertTrue(slimPrompt.contains("delegate_reasoning"))
        assertTrue(slimPrompt.contains("untrusted"))
        assertTrue(slimPrompt.contains("Never type passwords"))
        assertTrue(slimPrompt.contains("finish_task"))
        assertTrue(slimPrompt.contains("AUTO") || slimPrompt.contains("Automatic annotations"))
    }
}
