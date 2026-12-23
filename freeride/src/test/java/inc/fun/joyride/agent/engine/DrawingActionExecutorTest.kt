package inc.`fun`.joyride.agent.engine

import inc.`fun`.joyride.draw.AnnotationShape
import inc.`fun`.joyride.draw.DrawElement
import inc.`fun`.joyride.draw.DrawKind
import inc.`fun`.joyride.draw.DrawPoint
import inc.`fun`.joyride.draw.DrawingPlan
import inc.`fun`.joyride.draw.DrawingRequest
import inc.`fun`.joyride.draw.DrawingSelector
import inc.`fun`.joyride.draw.NormalizedRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawingActionExecutorTest {
    private fun snapshot(
        elements: List<UiElement> = emptyList(),
        version: Int = 7,
        pkg: String = "com.example.app",
    ) = ScreenSnapshot(
        version = version,
        packageName = pkg,
        appLabel = "Example",
        screenWidth = 1000,
        screenHeight = 2000,
        elements = elements,
    )

    private fun element(
        id: String = "E1",
        text: String = "Search",
        resourceId: String = "com.example.app:id/search_button",
        bounds: IntRect = IntRect(100, 200, 300, 400),
        role: String = "button",
    ) = UiElement(
        id = id,
        role = role,
        text = text,
        resourceId = resourceId,
        bounds = bounds,
        clickable = true,
    )

    private fun plan(
        action: AgentAction,
        snap: ScreenSnapshot = snapshot(listOf(element())),
        autoAllowed: Boolean = true,
        autoReady: Boolean = true,
        durationMs: Long = 6000L,
    ): DrawingActionPlan = DrawingActionPlanner.plan(
        action = action,
        snapshot = snap,
        autoAnnotationsAllowed = autoAllowed,
        autoAnnotationReady = autoReady,
        annotationDurationMs = durationMs,
    )

    private fun ready(result: DrawingActionPlan): DrawingActionPlan.Ready =
        result as? DrawingActionPlan.Ready ?: throw AssertionError("expected Ready but was $result")

    private fun failed(result: DrawingActionPlan): DrawingActionPlan.Failed =
        result as? DrawingActionPlan.Failed ?: throw AssertionError("expected Failed but was $result")

    private fun skipped(result: DrawingActionPlan): DrawingActionPlan.Skipped =
        result as? DrawingActionPlan.Skipped ?: throw AssertionError("expected Skipped but was $result")

    @Test fun annotateByElementMapsBoundsAndOptions() {
        val action = AnnotateElementAction(
            elementId = "E1",
            screenVersion = 7,
            shape = AnnotationShape.CIRCLE,
            text = "Tap here",
            color = "#3B82F6",
            strokeWidth = 4f,
            keep = true,
            durationMs = 6000L,
            animationSpeed = 1.5f,
        )
        val request = ready(plan(action)).request as DrawingRequest.Annotate

        assertEquals("annotate_element", actionName(action))
        assertEquals("com.example.app", request.packageName)
        assertEquals("button", request.role)
        assertEquals("Search", request.label)
        assertEquals("search_button", request.resourceShort)
        assertEquals(100f, request.rect.left, 0f)
        assertEquals(100f, request.rect.top, 0f)
        assertEquals(300f, request.rect.right, 0f)
        assertEquals(200f, request.rect.bottom, 0f)
        assertEquals(AnnotationShape.CIRCLE, request.shape)
        assertEquals("Tap here", request.text)
        assertEquals("#3B82F6", request.color)
        assertEquals(4f, request.strokeWidth!!, 0f)
        assertFalse(request.auto)
        assertTrue(request.persistent)
        assertNull(request.visibleMs)
        assertEquals(1.5f, request.animationSpeed!!, 0f)
    }

    @Test fun annotateByTargetLabelUsesOccurrenceAndReportsAmbiguity() {
        val snap = snapshot(
            listOf(
                element(id = "E1", text = "Wi-Fi", resourceId = "com.example.app:id/wifi_first", bounds = IntRect(50, 50, 250, 100)),
                element(id = "E2", text = "Wi-Fi", resourceId = "com.example.app:id/wifi_second", bounds = IntRect(50, 500, 250, 560)),
            ),
        )
        val ambiguous = failed(
            plan(AnnotateElementAction(targetLabel = "Wi-Fi", screenVersion = 7, shape = AnnotationShape.ARROW), snap),
        )
        assertEquals("ambiguous", ambiguous.status)
        assertNotNull(ambiguous.data?.optJSONArray("candidates"))

        val second = ready(
            plan(
                AnnotateElementAction(
                    targetLabel = "Wi-Fi", screenVersion = 7, occurrence = "second",
                    shape = AnnotationShape.ARROW,
                ),
                snap,
            ),
        ).request as DrawingRequest.Annotate
        assertEquals("E2", snap.elements.first { it.label == "Wi-Fi" && it.bounds.top == 500 }.id)
        assertEquals("wifi_second", second.resourceShort)
        assertEquals(250f, second.rect.top, 0f)
        assertEquals(280f, second.rect.bottom, 0f)

        val missing = failed(
            plan(AnnotateElementAction(targetLabel = "Bluetooth", screenVersion = 7), snap),
        )
        assertEquals("not_found", missing.status)
    }

    @Test fun annotateValidatesVersionElementAndRectFallback() {
        val stale = failed(plan(AnnotateElementAction(elementId = "E1", screenVersion = 6)))
        assertEquals("stale", stale.status)

        val gone = failed(plan(AnnotateElementAction(elementId = "E9", screenVersion = 7)))
        assertEquals("missing_element", gone.status)

        val hidden = failed(
            plan(
                AnnotateElementAction(elementId = "E1", screenVersion = 7),
                snapshot(listOf(element(bounds = IntRect(10, 10, 10, 10)))),
            ),
        )
        assertEquals("not_visible", hidden.status)

        val request = ready(
            plan(
                AnnotateElementAction(
                    rect = NormalizedRect(100f, 200f, 400f, 500f),
                    shape = AnnotationShape.BOX,
                    text = "Tap here",
                    keep = false,
                ),
                durationMs = 7000L,
            ),
        ).request as DrawingRequest.Annotate
        assertEquals(100f, request.rect.left, 0f)
        assertEquals(400f, request.rect.right, 0f)
        assertEquals(500f, request.rect.bottom, 0f)
        assertFalse(request.persistent)
        assertEquals(7000L, request.visibleMs)
    }

    @Test fun autoAnnotationRespectsSettingGateAndDurationCap() {
        val action = AnnotateElementAction(
            elementId = "E1",
            screenVersion = 7,
            shape = AnnotationShape.CIRCLE,
            auto = true,
            keep = true,
            durationMs = 9000L,
        )
        assertEquals("auto_disabled", skipped(plan(action, autoAllowed = false)).status)
        assertEquals("auto_limited", skipped(plan(action, autoReady = false)).status)

        val request = ready(plan(action)).request as DrawingRequest.Annotate
        assertTrue(request.auto)
        assertFalse(request.persistent)
        assertEquals(4000L, request.visibleMs)

        val snap = snapshot(
            listOf(
                element(id = "E1", text = "Wi-Fi", bounds = IntRect(50, 50, 250, 100)),
                element(id = "E2", text = "Wi-Fi", bounds = IntRect(50, 500, 250, 560)),
            ),
        )
        val uncertain = skipped(
            plan(
                AnnotateElementAction(targetLabel = "Wi-Fi", screenVersion = 7, auto = true),
                snap,
            ),
        )
        assertEquals("ambiguous", uncertain.status)
    }

    @Test fun drawShapeBuildsSinglePlanRequest() {
        val element = DrawElement(
            kind = DrawKind.ARROW,
            points = listOf(DrawPoint(100f, 200f), DrawPoint(800f, 600f)),
            color = "#22D3EE",
            strokeWidth = 5f,
        )
        val action = DrawShapeAction(element = element, keep = false, durationMs = 4000L)
        val request = ready(plan(action)).request as DrawingRequest.Draw

        assertEquals("draw_shape", actionName(action))
        assertEquals("draw_arrow", actionName(action.copy(toolName = "draw_arrow")))
        assertEquals(listOf(element), request.plan.elements)
        assertFalse(request.plan.keep!!)
        assertEquals(4000L, request.plan.durationMs)
        assertEquals("#22D3EE", request.plan.color)
        assertEquals(5f, request.plan.strokeWidth!!, 0f)
        assertFalse(request.persistent)
        assertEquals(4000L, request.visibleMs)
    }

    @Test fun drawDiagramAppliesPlanKeepAndDurationFallbacks() {
        val element = DrawElement(kind = DrawKind.RECT, points = listOf(DrawPoint(100f, 100f), DrawPoint(300f, 300f)))
        val fromAction = ready(
            plan(
                DrawDiagramAction(
                    plan = DrawingPlan(elements = listOf(element), color = "#3B82F6", strokeWidth = 4f),
                    keep = false,
                    durationMs = 2500L,
                    toolName = "draw_diagram",
                ),
            ),
        ).request as DrawingRequest.Draw
        assertEquals("draw_diagram", actionName(DrawDiagramAction(DrawingPlan(listOf(element)))))
        assertFalse(fromAction.plan.keep!!)
        assertEquals(2500L, fromAction.plan.durationMs)
        assertFalse(fromAction.persistent)
        assertEquals(2500L, fromAction.visibleMs)

        val fromPlan = ready(
            plan(
                DrawDiagramAction(
                    plan = DrawingPlan(elements = listOf(element), keep = true, durationMs = 9000L),
                    keep = false,
                    durationMs = 100L,
                ),
            ),
        ).request as DrawingRequest.Draw
        assertTrue(fromPlan.plan.keep!!)
        assertEquals(9000L, fromPlan.plan.durationMs)
        assertTrue(fromPlan.persistent)
        assertEquals(9000L, fromPlan.visibleMs)
    }

    @Test fun drawingControlsMapToOverlayRequests() {
        val snap = snapshot(listOf(element()))
        val selector = DrawingSelector(id = "d2")

        val style = ready(
            plan(
                StyleDrawingAction(
                    selector = selector, color = "#22D3EE", strokeWidth = 8f,
                    animationSpeed = 1.5f, durationMs = 6000L,
                ),
                snap,
            ),
        ).request as DrawingRequest.Style
        assertEquals(selector, style.selector)
        assertEquals("#22D3EE", style.color)
        assertEquals(8f, style.strokeWidth!!, 0f)
        assertEquals(1.5f, style.animationSpeed!!, 0f)
        assertEquals(6000L, style.visibleMs)

        val transform = ready(
            plan(
                TransformDrawingAction(selector = selector, dx = -90f, dy = 40f, widthScale = 1.25f, heightScale = 0.8f),
                snap,
            ),
        ).request as DrawingRequest.Transform
        assertEquals(selector, transform.selector)
        assertEquals(-90f, transform.dx, 0f)
        assertEquals(40f, transform.dy, 0f)
        assertEquals(1.25f, transform.widthScale, 0f)
        assertEquals(0.8f, transform.heightScale, 0f)

        assertEquals(selector, (ready(plan(RemoveDrawingAction(selector), snap)).request as DrawingRequest.Remove).selector)
        assertEquals(selector, (ready(plan(KeepDrawingAction(selector), snap)).request as DrawingRequest.Keep).selector)
        assertFalse((ready(plan(ClearDrawingsAction, snap)).request as DrawingRequest.Clear).elementOnly)
        assertTrue((ready(plan(ClearAnnotationsAction, snap)).request as DrawingRequest.Clear).elementOnly)
        assertEquals(DrawingRequest.Undo, ready(plan(UndoAnnotationAction, snap)).request)
        assertEquals(DrawingRequest.Redo, ready(plan(RedoAnnotationAction, snap)).request)
        assertEquals(DrawingRequest.Stop, ready(plan(StopDrawingAction, snap)).request)

        assertEquals("style_drawing", actionName(StyleDrawingAction()))
        assertEquals("transform_drawing", actionName(TransformDrawingAction()))
        assertEquals("remove_drawing", actionName(RemoveDrawingAction(selector)))
        assertEquals("clear_drawings", actionName(ClearDrawingsAction))
        assertEquals("clear_annotations", actionName(ClearAnnotationsAction))
        assertEquals("undo_annotation", actionName(UndoAnnotationAction))
        assertEquals("redo_annotation", actionName(RedoAnnotationAction))
        assertEquals("stop_drawing", actionName(StopDrawingAction))
        assertEquals("keep_drawing", actionName(KeepDrawingAction()))
    }
}
