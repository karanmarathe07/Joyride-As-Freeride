package inc.`fun`.joyride.agent.engine

import inc.`fun`.joyride.draw.AnnotationShape
import inc.`fun`.joyride.draw.AnnotationTarget
import inc.`fun`.joyride.draw.NormalizedRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnotationTrackerTest {
    private fun element(
        id: String,
        label: String,
        res: String = "",
        role: String = "button",
        bounds: IntRect = IntRect(100, 100, 300, 200),
    ) = UiElement(
        id = id, role = role, description = label, resourceId = res, bounds = bounds, clickable = true,
    )

    private fun snapshot(
        elements: List<UiElement>,
        pkg: String = "com.example.settings",
        width: Int = 1000,
        height: Int = 2000,
    ) = ScreenSnapshot(
        version = 5, packageName = pkg, screenWidth = width, screenHeight = height, elements = elements,
    )

    private fun target(
        res: String = "search_button",
        label: String = "Search",
        role: String = "button",
        rect: NormalizedRect = NormalizedRect(100f, 50f, 300f, 100f),
    ) = AnnotationTarget(
        groupId = "d1", packageName = "com.example.settings", role = role, label = label,
        resourceShort = res, rect = rect, shape = AnnotationShape.CIRCLE, text = "",
    )

    @Test fun stableTargetNeedsNoUpdate() {
        val updates = AnnotationTracker.reconcile(
            listOf(target()),
            snapshot(listOf(element("E1", "Search", "search_button", bounds = IntRect(100, 100, 300, 200)))),
        )
        assertTrue(updates.isEmpty())
    }

    @Test fun movedTargetUpdatesRect() {
        val updates = AnnotationTracker.reconcile(
            listOf(target()),
            snapshot(listOf(element("E7", "Search", "search_button", bounds = IntRect(400, 500, 600, 600)))),
        )
        assertEquals(1, updates.size)
        assertEquals(false, updates[0].remove)
        val rect = updates[0].rect!!
        assertEquals(400f, rect.left, 0.5f)
        assertEquals(250f, rect.top, 0.5f)
        assertEquals(600f, rect.right, 0.5f)
        assertEquals(300f, rect.bottom, 0.5f)
    }

    @Test fun missingTargetOrAppChangeRemovesAnnotation() {
        val gone = AnnotationTracker.reconcile(
            listOf(target()),
            snapshot(listOf(element("E1", "Other", "other_button"))),
        )
        assertEquals(1, gone.size)
        assertTrue(gone[0].remove)

        val otherApp = AnnotationTracker.reconcile(
            listOf(target()),
            snapshot(listOf(element("E1", "Search", "search_button")), pkg = "com.other.app"),
        )
        assertEquals(1, otherApp.size)
        assertTrue(otherApp[0].remove)

        val blank = AnnotationTracker.reconcile(listOf(target()), snapshot(emptyList(), pkg = ""))
        assertTrue(blank.single().remove)
    }

    @Test fun ambiguousDuplicatesAreRemovedInsteadOfGuessing() {
        val duplicates = listOf(
            element("E1", "Search", "search_button", bounds = IntRect(100, 100, 300, 200)),
            element("E2", "Search", "search_button", bounds = IntRect(100, 500, 300, 600)),
        )
        val updates = AnnotationTracker.reconcile(listOf(target()), snapshot(duplicates))
        assertEquals(1, updates.size)
        assertTrue(updates[0].remove)
    }

    @Test fun labelOnlyTargetsRequireExactNonBlankLabel() {
        val t = target(res = "", label = "Wi-Fi", rect = NormalizedRect(100f, 50f, 400f, 100f))
        val found = AnnotationTracker.reconcile(
            listOf(t),
            snapshot(listOf(element("E1", "Wi-Fi", "", bounds = IntRect(100, 100, 400, 200)))),
        )
        assertTrue(found.isEmpty())
        val labelChanged = AnnotationTracker.reconcile(
            listOf(t),
            snapshot(listOf(element("E1", "Bluetooth", "", bounds = IntRect(100, 100, 400, 200)))),
        )
        assertTrue(labelChanged.single().remove)
    }
}
