package inc.`fun`.joyride.agent.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawingToolsParserTest {
    private fun ok(result: ParseResult): AgentAction = when (result) {
        is ParseResult.Ok -> result.action
        is ParseResult.Error -> throw AssertionError("expected Ok but was Error: ${result.message}")
    }

    private fun err(result: ParseResult): ParseResult.Error = when (result) {
        is ParseResult.Error -> result
        is ParseResult.Ok -> throw AssertionError("expected Error but was Ok: ${result.action.summary()}")
    }

    @Test fun annotateElementParsesExplicitAndAutoRequests() {
        val action = ok(
            ActionParser.parseToolCall(
                "annotate_element",
                JSONObject("""{"element_id":"e4","screen_version":12,"shape":"circle","text":"Search","color":"BLUE","auto":true,"keep":true,"duration_ms":3000}"""),
            ),
        ) as AnnotateElementAction
        assertEquals("E4", action.elementId)
        assertEquals(12, action.screenVersion)
        assertEquals("circle", action.shape.wire)
        assertEquals("#3B82F6", action.color)
        assertTrue(action.auto)
        assertTrue(action.keep)
        assertEquals(3000L, action.durationMs)

        err(ActionParser.parseToolCall("annotate_element", JSONObject("""{"element_id":"E4"}""")))
        err(ActionParser.parseToolCall("annotate_element", JSONObject("""{"element_id":"X4","screen_version":1}""")))
        err(ActionParser.parseToolCall("annotate_element", JSONObject("""{"shape":"circle"}""")))
        err(ActionParser.parseToolCall("annotate_element", JSONObject("""{"element_id":"E1","screen_version":1,"shape":"star"}""")))
        err(ActionParser.parseToolCall("annotate_element", JSONObject("""{"element_id":"E1","screen_version":1,"text":"OTP: 123456"}""")))
        err(ActionParser.parseToolCall("annotate_element", JSONObject("""{"element_id":"E1","screen_version":1,"color":"notacolor"}""")))
    }

    @Test fun annotateSupportsTargetLabelAndVisualRectFallback() {
        val byLabel = ok(
            ActionParser.parseToolCall(
                "annotate_element",
                JSONObject("""{"target_label":"Wi-Fi","screen_version":3,"shape":"arrow"}"""),
            ),
        ) as AnnotateElementAction
        assertEquals("Wi-Fi", byLabel.targetLabel)
        assertEquals("arrow", byLabel.shape.wire)

        val byRect = ok(
            ActionParser.parseToolCall(
                "annotate_element",
                JSONObject("""{"rect":{"x":100,"y":200,"width":300,"height":100},"shape":"callout","text":"Tap here"}"""),
            ),
        ) as AnnotateElementAction
        assertNotNull(byRect.rect)
        assertEquals(400f, byRect.rect!!.right, 0f)
        assertEquals(300f, byRect.rect!!.bottom, 0f)
        err(ActionParser.parseToolCall("annotate_element", JSONObject("""{"rect":{"x":900,"y":200,"width":300,"height":100}}""")))
    }

    @Test fun drawShapeParsesShapesAndPaths() {
        val arrow = ok(
            ActionParser.parseToolCall(
                "draw_shape",
                JSONObject("""{"shape":"arrow","points":[{"x":100,"y":200},{"x":800,"y":600}],"color":"#22D3EE","keep":false,"duration_ms":4000}"""),
            ),
        ) as DrawShapeAction
        assertEquals("arrow", arrow.element.kind.wire)
        assertEquals(2, arrow.element.points.size)
        assertEquals("#22d3ee", arrow.element.color)
        assertFalse(arrow.keep)
        assertEquals(4000L, arrow.durationMs)

        val path = ok(
            ActionParser.parseToolCall("draw_shape", JSONObject("""{"shape":"path","svg_path":"M 10 10 C 100 100 200 0 300 100"}""")),
        ) as DrawShapeAction
        assertEquals("path", path.element.kind.wire)
        assertTrue(path.element.commands.size >= 2)
        assertTrue(path.keep)

        err(ActionParser.parseToolCall("draw_shape", JSONObject("""{"shape":"arrow","points":[[0,0]]}""")))
        err(ActionParser.parseToolCall("draw_shape", JSONObject("""{"shape":"label","points":[[10,10]]}""")))
        err(ActionParser.parseToolCall("draw_shape", JSONObject("""{"shape":"line","points":[[0,0],[10,10]],"duration_ms":10}""")))
        err(ActionParser.parseToolCall("draw_shape", JSONObject("""{"shape":"path","svg_path":"M 0 0 A 5 5 0 0 0 10 10"}""")))
    }

    @Test fun drawDiagramParsesMultiPartPlan() {
        val diagram = ok(
            ActionParser.parseToolCall(
                "draw_diagram",
                JSONObject(
                    """
                    {
                      "keep": true,
                      "elements": [
                        {"shape": "step", "points": [[150,200]], "text": "Phone"},
                        {"shape": "arrow", "points": [[250,200],[400,200]]},
                        {"shape": "step", "points": [[500,200]], "text": "Router"},
                        {"shape": "path", "svg_path": "M 600 200 L 750 200"}
                      ]
                    }
                    """.trimIndent(),
                ),
            ),
        ) as DrawDiagramAction
        assertEquals(4, diagram.plan.elements.size)
        assertTrue(diagram.keep)
        err(ActionParser.parseToolCall("draw_diagram", JSONObject("""{"elements":[]}""")))
        err(ActionParser.parseToolCall("draw_diagram", JSONObject("""{"elements":[{"shape":"circle","points":[[0,0],[10,10]]},{"shape":"bogus"}]}""")))
    }

    @Test fun styleTransformRemoveKeepAndClearParse() {
        val style = ok(
            ActionParser.parseToolCall("style_drawing", JSONObject("""{"target":"last","color":"blue","stroke_width":8,"animation_speed":1.5,"duration_ms":6000}""")),
        ) as StyleDrawingAction
        assertEquals("last", if (style.selector.last) "last" else "")
        assertEquals("#3B82F6", style.color)
        assertEquals(8f, style.strokeWidth!!, 0f)
        assertEquals(1.5f, style.animationSpeed!!, 0f)
        assertEquals(6000L, style.durationMs)
        err(ActionParser.parseToolCall("style_drawing", JSONObject("""{}""")))
        err(ActionParser.parseToolCall("style_drawing", JSONObject("""{"animation_speed":9}""")))

        val left = ok(
            ActionParser.parseToolCall("transform_drawing", JSONObject("""{"target":"d2","move":"left"}""")),
        ) as TransformDrawingAction
        assertEquals("d2", left.selector.id)
        assertEquals(-90f, left.dx, 0f)
        assertEquals(1f, left.widthScale, 0f)

        val bigger = ok(
            ActionParser.parseToolCall("transform_drawing", JSONObject("""{"move":"bigger"}""")),
        ) as TransformDrawingAction
        assertEquals(1.25f, bigger.widthScale, 0f)
        assertEquals(1.25f, bigger.heightScale, 0f)
        err(ActionParser.parseToolCall("transform_drawing", JSONObject("""{}""")))
        err(ActionParser.parseToolCall("transform_drawing", JSONObject("""{"scale":9}""")))

        val remove = ok(ActionParser.parseToolCall("remove_drawing", JSONObject("""{"target":"arrow"}"""))) as RemoveDrawingAction
        assertEquals("arrow", remove.selector.kind)
        val removeAll = ok(ActionParser.parseToolCall("remove_drawing", JSONObject("""{"target":"all"}"""))) as RemoveDrawingAction
        assertTrue(removeAll.selector.all)
        err(ActionParser.parseToolCall("remove_drawing", JSONObject("""{}""")))

        val keep = ok(ActionParser.parseToolCall("keep_drawing", JSONObject("""{}"""))) as KeepDrawingAction
        assertTrue(keep.selector.last)
        val keepAll = ok(ActionParser.parseToolCall("keep_drawing", JSONObject("""{"target":"all"}"""))) as KeepDrawingAction
        assertTrue(keepAll.selector.all)

        assertTrue(ok(ActionParser.parseToolCall("clear_drawings", JSONObject("{}"))) is ClearDrawingsAction)
        assertTrue(ok(ActionParser.parseJsonAction(JSONObject("""{"type":"clear_drawings"}"""))) is ClearDrawingsAction)
        assertTrue(ok(ActionParser.parseJsonAction(JSONObject("""{"type":"annotate_element","element_id":"E1","screen_version":2}"""))) is AnnotateElementAction)
    }
}
