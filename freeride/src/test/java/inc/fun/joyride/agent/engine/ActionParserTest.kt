package inc.`fun`.joyride.agent.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ActionParserTest {
    private fun ok(result: ParseResult): AgentAction = when (result) {
        is ParseResult.Ok -> result.action
        is ParseResult.Error -> throw AssertionError("expected Ok but was Error: ${result.message}")
    }

    private fun err(result: ParseResult): ParseResult.Error = when (result) {
        is ParseResult.Error -> result
        is ParseResult.Ok -> throw AssertionError("expected Error but was Ok: ${result.action.summary()}")
    }

    @Test fun tapElementToolCallParses() {
        val action = ok(
            ActionParser.parseToolCall(
                "tap_element",
                JSONObject("""{"element_id":"E4","screen_version":12,"expect":"keyboard"}"""),
            ),
        ) as TapAction
        assertEquals("E4", action.elementId)
        assertEquals(12, action.screenVersion)
        assertEquals(Expectation.KEYBOARD, action.expect)
        assertFalse(action.longPress)
    }

    @Test fun tapElementRequiresVersionAndWellFormedId() {
        err(ActionParser.parseToolCall("tap_element", JSONObject("""{"element_id":"E4"}""")))
        err(ActionParser.parseToolCall("tap_element", JSONObject("""{"element_id":"X4","screen_version":1}""")))
        err(ActionParser.parseToolCall("tap_element", JSONObject("""{"screen_version":1}""")))
        err(
            ActionParser.parseToolCall(
                "tap_element",
                JSONObject("""{"element_id":"E4","screen_version":1,"expect":"bogus"}"""),
            ),
        )
    }

    @Test fun longPressAndCoordinateTapParse() {
        val lp = ok(
            ActionParser.parseToolCall(
                "long_press_element",
                JSONObject("""{"element_id":"E2","screen_version":3}"""),
            ),
        ) as TapAction
        assertTrue(lp.longPress)
        val at = ok(ActionParser.parseToolCall("tap_at", JSONObject("""{"x":500,"y":250.5}"""))) as TapAction
        assertEquals(500.0, at.x!!, 0.0)
        assertEquals(250.5, at.y!!, 0.0)
        err(ActionParser.parseToolCall("tap_at", JSONObject("""{"x":1001,"y":0}""")))
        err(ActionParser.parseToolCall("tap_at", JSONObject("""{"x":-1,"y":0}""")))
    }

    @Test fun typeTextValidatesLengthAndVersionPairing() {
        val okAction = ok(
            ActionParser.parseToolCall("type_text", JSONObject("""{"text":"hello"}""")),
        ) as TypeTextAction
        assertEquals("hello", okAction.text)
        err(ActionParser.parseToolCall("type_text", JSONObject("""{"text":""}""")))
        err(
            ActionParser.parseToolCall(
                "type_text",
                JSONObject().put("text", "x".repeat(4001)),
            ),
        )
        err(
            ActionParser.parseToolCall(
                "type_text",
                JSONObject("""{"text":"hi","element_id":"E1"}"""),
            ),
        )
        // Privacy: summary/loopKey must not leak typed content.
        assertFalse(okAction.summary().contains("hello"))
        assertFalse(okAction.loopKey().contains("hello"))
        assertTrue(okAction.summary().contains("5 chars"))
    }

    @Test fun pressKeyNormalizesAndRejectsUnsupported() {
        val enter = ok(ActionParser.parseToolCall("press_key", JSONObject("""{"key":"RETURN"}"""))) as PressKeyAction
        assertEquals("enter", enter.key)
        val back = ok(ActionParser.parseToolCall("press_key", JSONObject("""{"key":"back"}"""))) as PressKeyAction
        assertEquals("back", back.key)
        err(ActionParser.parseToolCall("press_key", JSONObject("""{"key":"f5"}""")))
        err(ActionParser.parseToolCall("press_key", JSONObject("""{}""")))
    }

    @Test fun memoryToolsParseAndNeverExposeRawValues() {
        val search = ok(
            ActionParser.parseToolCall(
                "search_memory",
                JSONObject("""{"requested_fields":["education.university"],"purpose":"Answer college question","local_only":false}"""),
            ),
        ) as SearchMemoryAction
        assertEquals(listOf("education.university"), search.requestedFields)
        assertEquals(false, search.localOnly)
        assertFalse(search.summary().contains("university"))

        val searchJson = ok(
            ActionParser.parseJsonAction(
                JSONObject("""{"type":"search_memory","query":"email","requested_fields":["contact.email"],"purpose":"Fill form","local_only":true}"""),
            ),
        ) as SearchMemoryAction
        assertEquals(true, searchJson.localOnly)
        assertEquals(listOf("contact.email"), searchJson.requestedFields)

        err(ActionParser.parseToolCall("search_memory", JSONObject("""{"purpose":"nothing specified"}""")))

        val save = ok(
            ActionParser.parseToolCall(
                "save_memory",
                JSONObject("""{"key":"education.university","value":"IIT Bombay"}"""),
            ),
        ) as SaveMemoryAction
        assertEquals("education.university", save.key)
        assertEquals("IIT Bombay", save.value)
        assertFalse(save.summary().contains("IIT Bombay"))
        assertFalse(save.loopKey().contains("IIT Bombay"))

        val update = ok(
            ActionParser.parseJsonAction(
                JSONObject("""{"type":"update_memory","key":"address.current.city","value":"Pune"}"""),
            ),
        ) as UpdateMemoryAction
        assertFalse(update.summary().contains("Pune"))
        assertFalse(update.loopKey().contains("Pune"))

        val forget = ok(
            ActionParser.parseToolCall("forget_memory", JSONObject("""{"key":"contact.email"}""")),
        ) as ForgetMemoryAction
        assertEquals("contact.email", forget.key)

        err(ActionParser.parseToolCall("save_memory", JSONObject("""{"key":"","value":"x"}""")))
        err(ActionParser.parseToolCall("save_memory", JSONObject("""{"key":"a.b","value":""}""")))
        err(ActionParser.parseToolCall("save_memory", JSONObject().put("key", "a.b").put("value", "x".repeat(2001))))
        err(ActionParser.parseToolCall("forget_memory", JSONObject("""{}""")))
    }

    @Test fun scrollAndSwipeValidation() {
        val scroll = ok(
            ActionParser.parseToolCall("scroll", JSONObject("""{"direction":"down"}""")),
        ) as ScrollAction
        assertEquals("down", scroll.direction)
        err(ActionParser.parseToolCall("scroll", JSONObject("""{"direction":"diagonal"}""")))
        err(
            ActionParser.parseToolCall(
                "scroll",
                JSONObject("""{"direction":"down","element_id":"E9"}"""),
            ),
        )
        val swipe = ok(
            ActionParser.parseToolCall(
                "swipe",
                JSONObject("""{"from_x":500,"from_y":800,"to_x":500,"to_y":200,"duration_ms":10}"""),
            ),
        ) as SwipeAction
        assertEquals(60, swipe.durationMs) // clamped to minimum
        err(
            ActionParser.parseToolCall(
                "swipe",
                JSONObject("""{"from_x":10,"from_y":10,"to_x":10,"to_y":10}"""),
            ),
        )
        err(
            ActionParser.parseToolCall(
                "swipe",
                JSONObject("""{"from_x":0,"from_y":0,"to_x":2000,"to_y":0}"""),
            ),
        )
    }

    @Test fun openAppWaitPlanFinishAndReadScreen() {
        val open = ok(ActionParser.parseToolCall("open_app", JSONObject("""{"app":"WhatsApp"}"""))) as OpenAppAction
        assertEquals("WhatsApp", open.app)
        err(ActionParser.parseToolCall("open_app", JSONObject("""{"app":"  "}""")))

        val wait = ok(ActionParser.parseToolCall("wait", JSONObject("""{"ms":800}"""))) as WaitAction
        assertEquals(800, wait.ms)
        err(ActionParser.parseToolCall("wait", JSONObject("""{"ms":10}""")))
        err(ActionParser.parseToolCall("wait", JSONObject("""{"ms":6000}""")))

        val plan = ok(
            ActionParser.parseToolCall(
                "set_plan",
                JSONObject("""{"steps":["open","tap","done"],"active_step":2}"""),
            ),
        ) as PlanAction
        assertEquals(listOf("open", "tap", "done"), plan.steps)
        assertEquals(1, plan.activeStep) // 1-based wire value -> 0-based internal
        err(ActionParser.parseToolCall("set_plan", JSONObject("""{"steps":[]}""")))

        val finish = ok(
            ActionParser.parseToolCall("finish_task", JSONObject("""{"summary":"all done"}""")),
        ) as FinishAction
        assertEquals("all done", finish.summary)

        val read = ok(
            ActionParser.parseToolCall("read_screen", JSONObject("""{"include_ocr":true}""")),
        ) as ReadScreenAction
        assertTrue(read.includeOcr)
    }

    @Test fun inspectFormAndFillFieldParseAndValidate() {
        val inspect = ok(ActionParser.parseToolCall("inspect_form", JSONObject("""{"include_values":true}"""))) as InspectFormAction
        assertTrue(inspect.includeValues)
        assertFalse(ActionParser.parseToolCall("inspect_form", JSONObject("{}")) is ParseResult.Error)
        val restInspect = ok(ActionParser.parseJsonAction(JSONObject("""{"type":"inspect_form"}"""))) as InspectFormAction
        assertFalse(restInspect.includeValues)

        val fill = ok(
            ActionParser.parseToolCall(
                "fill_field",
                JSONObject("""{"field_id":"F2","form_version":12,"value":"Pune","max_words":300,"max_chars":1500,"limit_mode":"at_most"}"""),
            ),
        ) as FillFieldAction
        assertEquals("F2", fill.fieldId)
        assertEquals(12, fill.formVersion)
        assertEquals("Pune", fill.value)
        assertEquals(300, fill.maxWords)
        assertEquals(1500, fill.maxChars)
        assertEquals("at_most", fill.limitMode)
        assertTrue(fill.replace)
        // Privacy: the summary and loop key never contain the typed value.
        assertFalse(fill.summary().contains("Pune"))
        assertFalse(fill.loopKey().contains("Pune"))
        assertTrue(fill.summary().contains("4 chars"))

        val byRef = ok(
            ActionParser.parseToolCall(
                "fill_field",
                JSONObject("""{"field_id":"F1","form_version":3,"value_ref":"address.city","limit_mode":"exactly"}"""),
            ),
        ) as FillFieldAction
        assertEquals("address.city", byRef.valueRef)
        assertEquals("exactly", byRef.limitMode)
        val restFill = ok(
            ActionParser.parseJsonAction(JSONObject("""{"type":"fill_field","field_id":"F1","form_version":3,"value":"true"}""")),
        ) as FillFieldAction
        assertEquals("true", restFill.value)

        err(ActionParser.parseToolCall("fill_field", JSONObject("""{"form_version":1,"value":"x"}""")))
        err(ActionParser.parseToolCall("fill_field", JSONObject("""{"field_id":"E1","form_version":1,"value":"x"}""")))
        err(ActionParser.parseToolCall("fill_field", JSONObject("""{"field_id":"F1","value":"x"}""")))
        err(ActionParser.parseToolCall("fill_field", JSONObject("""{"field_id":"F1","form_version":1}""")))
        err(ActionParser.parseToolCall("fill_field", JSONObject("""{"field_id":"F1","form_version":1,"value":"x","value_ref":"a"}""")))
        err(ActionParser.parseToolCall("fill_field", JSONObject("""{"field_id":"F1","form_version":1,"value":""}""")))
        err(ActionParser.parseToolCall("fill_field", JSONObject().put("field_id", "F1").put("form_version", 1).put("value", "x".repeat(4001))))
        err(ActionParser.parseToolCall("fill_field", JSONObject("""{"field_id":"F1","form_version":1,"value":"x","max_words":0}""")))
        err(ActionParser.parseToolCall("fill_field", JSONObject("""{"field_id":"F1","form_version":1,"value":"x","limit_mode":"roughly"}""")))
    }

    @Test fun unknownToolIsError() {
        val e = err(ActionParser.parseToolCall("run_shell", JSONObject("""{"cmd":"rm"}""")))
        assertEquals("run_shell", e.rawName)
    }

    @Test fun legacyJsonActionsStillParse() {
        val tap = ok(ActionParser.parseJsonAction(JSONObject("""{"type":"tap","x":100,"y":200}"""))) as TapAction
        assertEquals(100.0, tap.x!!, 0.0)
        val tapById = ok(
            ActionParser.parseJsonAction(JSONObject("""{"type":"tap","element_id":"E7","screen_version":5}""")),
        ) as TapAction
        assertEquals("E7", tapById.elementId)
        val typed = ok(ActionParser.parseJsonAction(JSONObject("""{"type":"type","text":"hi"}"""))) as TypeTextAction
        assertEquals("hi", typed.text)
        val legacyScrollSwipe = ok(
            ActionParser.parseJsonAction(
                JSONObject("""{"type":"scroll","x1":500,"y1":800,"x2":500,"y2":200}"""),
            ),
        )
        assertTrue(legacyScrollSwipe is SwipeAction)
        val done = ok(ActionParser.parseJsonAction(JSONObject("""{"type":"done","say":"finished it"}"""))) as FinishAction
        assertEquals("finished it", done.summary)
        err(ActionParser.parseJsonAction(JSONObject("""{"type":"explode"}""")))
    }

    @Test fun guidanceValidation() {
        val labelAction = ok(
            ActionParser.parseJsonAction(
                JSONObject("""{"type":"label","text":"look here","x":500,"y":300}"""),
            ),
        ) as GuidanceAction
        assertEquals(1, labelAction.points.size)
        val draw = ok(
            ActionParser.parseJsonAction(
                JSONObject("""{"type":"draw","points":[[0,0],[500,500]]}"""),
            ),
        ) as GuidanceAction
        assertEquals(2, draw.points.size)
        val arrow = ok(ActionParser.parseToolCall("show_guidance",
            JSONObject("""{"shape":"arrow","xy":[50,75,800,950],"color":"#ff8844"}"""))) as GuidanceAction
        assertEquals("arrow", arrow.shape)
        assertEquals(listOf(50.0 to 75.0, 800.0 to 950.0), arrow.points)
        assertEquals("#ff8844", arrow.color)
        err(ActionParser.parseToolCall("show_guidance", JSONObject("""{"shape":"star","points":[[5,5]]}""")))
        assertTrue((ok(ActionParser.parseJsonAction(JSONObject("""{"type":"draw","clear":true}"""))) as GuidanceAction).clear)
        err(ActionParser.parseJsonAction(JSONObject("""{"type":"draw","points":[[0,0]]}""")))
        err(ActionParser.parseToolCall("show_guidance", JSONObject("""{}""")))
    }

    @Test fun expectationParsing() {
        assertEquals(Expectation.CHANGE, Expectation.parse(null))
        assertEquals(Expectation.CHANGE, Expectation.parse("any"))
        assertEquals(Expectation.NO_CHANGE, Expectation.parse("none"))
        assertEquals(Expectation.KEYBOARD, Expectation.parse("Keyboard"))
        assertEquals(null, Expectation.parse("bogus"))
    }

    @Test fun loopKeysAreStablePerActionKind() {
        assertEquals("tap:E3", TapAction(elementId = "E3").loopKey())
        assertEquals("long_press:E3", TapAction(elementId = "E3", longPress = true).loopKey())
        assertEquals("key:back", PressKeyAction("back").loopKey())
        assertEquals("open_app:whatsapp", OpenAppAction("WhatsApp").loopKey())
    }
}
