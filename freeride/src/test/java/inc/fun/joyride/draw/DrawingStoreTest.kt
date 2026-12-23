package inc.`fun`.joyride.draw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawingStoreTest {
    private fun line(x1: Float = 100f, y1: Float = 100f, x2: Float = 200f, y2: Float = 200f) =
        DrawElement(DrawKind.LINE, listOf(DrawPoint(x1, y1), DrawPoint(x2, y2)))

    private fun arrow(x1: Float = 100f, y1: Float = 100f, x2: Float = 300f, y2: Float = 300f) =
        DrawElement(DrawKind.ARROW, listOf(DrawPoint(x1, y1), DrawPoint(x2, y2)))

    @Test fun expiryKeepAndClear() {
        val store = DrawingStore()
        val g = store.add(listOf(line()), now = 1000, persistent = false, expiresAt = 5000)
        assertEquals("d1", g.id)
        assertFalse(store.prune(4999))
        assertTrue(store.prune(5000))
        assertEquals(0, store.groups().size)

        val kept = store.add(listOf(arrow()), now = 1000, persistent = false, expiresAt = 2000)
        assertEquals(1, store.keep(DrawingSelector(id = kept.id)))
        assertTrue(kept.persistent)
        assertNull(kept.expiresAt)
        assertFalse(store.prune(1_000_000))
        assertEquals(1, store.groups().size)
        assertEquals(1, store.clear())
        assertEquals(0, store.groups().size)
    }

    @Test fun styleTransformAndVisibility() {
        val store = DrawingStore()
        val g = store.add(listOf(line()), now = 0, persistent = true)
        assertEquals(1, store.style(DrawingSelector.LAST, color = "#22D3EE", strokeWidth = 9f, animationSpeed = 1.5f, now = 0))
        assertEquals("#22D3EE", g.colorOverride)
        assertEquals(9f, g.strokeWidthOverride!!, 0f)
        assertEquals(1.5f, g.animationSpeed, 0f)
        assertTrue(g.selected)

        assertEquals(1, store.transform(DrawingSelector(id = "d1"), dx = -50f, dy = 20f, widthScale = 1.5f, heightScale = 0.5f))
        assertEquals(-50f, g.offsetX, 0f)
        assertEquals(20f, g.offsetY, 0f)
        assertEquals(1.5f, g.scaleX, 0f)
        assertEquals(0.5f, g.scaleY, 0f)

        assertEquals(1, store.style(DrawingSelector.LAST, visibleMs = 2000, now = 100))
        assertFalse(g.persistent)
        assertEquals(2100L, g.expiresAt)
    }

    @Test fun removeByKindLastIdAndAll() {
        val store = DrawingStore()
        store.add(listOf(line(), arrow()), now = 0, persistent = true)
        store.add(listOf(DrawElement(DrawKind.LABEL, listOf(DrawPoint(50f, 50f)), text = "Hi")), now = 0, persistent = true)
        store.add(listOf(arrow(10f, 10f, 90f, 90f)), now = 0, persistent = true)

        val removedArrow = store.remove(DrawingSelector(kind = "arrow"))
        assertEquals(2, removedArrow.elements)
        assertEquals(1, removedArrow.groups)
        assertEquals(2, store.groups().size)

        assertEquals(1, store.remove(DrawingSelector.LAST).removed)
        assertEquals(1, store.groups().size)
        assertEquals(0, store.remove(DrawingSelector(id = "d99")).removed)
        assertTrue(store.remove(DrawingSelector.ALL).groups == 1)
        assertTrue(store.groups().isEmpty())
    }

    @Test fun clearElementAnnotationsKeepsStandaloneDrawings() {
        val store = DrawingStore()
        val rect = NormalizedRect(100f, 100f, 300f, 200f)
        val elements = AnnotationGeometry.build(AnnotationShape.CIRCLE, rect, "")
        store.add(
            elements = elements, now = 0, persistent = false, expiresAt = 5000,
            target = true, annotationShape = AnnotationShape.CIRCLE, annotationText = "",
            annotationPackage = "com.example", annotationRole = "button", annotationLabel = "Search",
            annotationResource = "search_button", annotationRect = rect,
        )
        store.add(listOf(arrow()), now = 0, persistent = true)
        assertEquals(2, store.groups().size)
        assertEquals(1, store.clearElementAnnotations())
        assertEquals(1, store.groups().size)
        assertTrue(store.annotationTargets().isEmpty())
        assertTrue(store.groups().single().elements.any { it.kind == DrawKind.ARROW })
    }

    @Test fun reconcileMovesAndRemovesTargetAnnotations() {
        val store = DrawingStore()
        val rect = NormalizedRect(100f, 100f, 300f, 200f)
        val g = store.add(
            elements = AnnotationGeometry.build(AnnotationShape.HIGHLIGHT, rect, ""),
            now = 0, persistent = true, target = true,
            annotationShape = AnnotationShape.HIGHLIGHT, annotationText = "",
            annotationPackage = "com.example", annotationRole = "button", annotationLabel = "Search",
            annotationResource = "search_button", annotationRect = rect,
        )
        val targets = store.annotationTargets()
        assertEquals(1, targets.size)
        assertEquals(rect, targets[0].rect)
        val newRect = NormalizedRect(400f, 300f, 600f, 400f)
        assertEquals(1, store.reconcile(listOf(ReconcileUpdate(g.id, rect = newRect))))
        assertEquals(newRect, g.annotationRect)
        assertEquals(1, store.reconcile(listOf(ReconcileUpdate(g.id, remove = true))))
        assertTrue(store.groups().isEmpty())
    }

    @Test fun stopAbortsOnlyInProgressAnimations() {
        val store = DrawingStore()
        val finished = store.add(listOf(line()), now = 0, persistent = true)
        val slow = DrawElement(DrawKind.LINE, listOf(DrawPoint(0f, 0f), DrawPoint(100f, 100f)), delayMs = 2000, animationMs = 1000)
        store.add(listOf(slow), now = 1000, persistent = true)
        assertTrue(DrawingAnimation.isDone(finished, 5000, true))
        assertFalse(DrawingAnimation.isDone(store.groups().last(), 1500, true))
        // Reduced motion shows everything at once, so nothing is aborted.
        assertEquals(0, store.abortAnimating(1500, animationsEnabled = false))
        assertEquals(1, store.abortAnimating(1500, animationsEnabled = true))
        assertEquals(1, store.groups().size)
    }

    @Test fun autoAnnotationGateThrottles() {
        var now = 1000L
        val gate = AutoAnnotationGate({ now }, minGapMs = 2500L)
        assertTrue(gate.allowed())
        gate.mark()
        now += 1000
        assertFalse(gate.allowed())
        now += 1500
        assertTrue(gate.allowed())
        gate.mark()
        gate.reset()
        assertTrue(gate.allowed())
    }
}
