package inc.`fun`.joyride.agent.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsTest {
    private fun el(
        id: String,
        role: String = "button",
        text: String = "",
        description: String = "",
        hint: String = "",
        bounds: IntRect = IntRect(0, 0, 100, 40),
        clickable: Boolean = true,
        editable: Boolean = false,
        focused: Boolean = false,
        sensitive: Boolean = false,
        resourceId: String = "",
        enabled: Boolean = true,
        className: String = "",
    ) = UiElement(
        id = id, role = role, text = text, description = description, hint = hint,
        bounds = bounds, clickable = clickable, editable = editable, focused = focused,
        sensitive = sensitive, resourceId = resourceId, enabled = enabled, className = className,
    )

    @Test fun intRectGeometry() {
        val rect = IntRect(10, 20, 110, 70)
        assertEquals(100, rect.width)
        assertEquals(50, rect.height)
        assertEquals(60, rect.centerX)
        assertEquals(45, rect.centerY)
        assertFalse(rect.isEmpty)
        assertTrue(IntRect(5, 5, 5, 9).isEmpty)
        assertTrue(rect.contains(10, 20))
        assertTrue(rect.contains(109, 69))
        assertFalse(rect.contains(110, 45)) // right edge exclusive
        assertEquals(IntRect(50, 20, 110, 70), rect.intersect(IntRect(50, 0, 200, 200)))
        val json = rect.toJson()
        assertEquals(4, json.length())
        assertEquals(10, json.getInt(0))
    }

    @Test fun elementLabelPriorityAndValueRedaction() {
        val described = el("E1", text = "visible text", description = "Content description")
        assertEquals("Content description", described.label)

        val editableHint = el("E2", editable = true, clickable = false, hint = "Type here", text = "draft")
        assertEquals("Type here", editableHint.label)
        assertEquals("draft", editableHint.value)

        val sensitive = el(
            "E3", editable = true, clickable = false, hint = "Password",
            text = "super-secret-value", sensitive = true,
        )
        assertEquals("", sensitive.value)
        val json = sensitive.toJson()
        assertTrue(json.optBoolean("sensitive"))
        assertFalse(json.has("value"))
        assertFalse(json.toString().contains("super-secret-value"))
    }

    @Test fun elementRoleMatchingAndResourceShort() {
        val field = el("E1", role = "textbox", editable = true, resourceId = "com.example:id/search_box")
        assertEquals("search_box", field.resourceShort)
        assertTrue(field.matchesRole("field"))
        assertTrue(field.matchesRole("input"))
        assertTrue(field.matchesRole("textbox"))
        assertFalse(field.matchesRole("button"))

        val imageButton = el("E2", role = "button", className = "android.widget.ImageButton")
        assertTrue(imageButton.matchesRole("icon_button"))

        val toggle = el("E3", role = "switch")
        assertTrue(toggle.matchesRole("toggle"))
        assertFalse(toggle.matchesRole("checkbox"))
    }

    @Test fun snapshotElementLookupAndPrioritization() {
        val plain = el("E1", role = "text", text = "plain", clickable = false)
        val buttonEl = el("E2", text = "Go")
        val focusedField = el("E3", editable = true, clickable = false, focused = true, hint = "Search")
        val snap = ScreenSnapshot(
            version = 9,
            focusedElementId = "E3",
            focusedEditableId = "E3",
            elements = listOf(plain, buttonEl, focusedField),
        )
        assertEquals(buttonEl, snap.element("E2"))
        assertEquals(null, snap.element("nope"))
        assertEquals(null, snap.element(null))
        assertEquals(2, snap.interactiveCount)

        val prioritized = snap.prioritizedElements(2)
        assertEquals(listOf("E2", "E3"), prioritized.map { it.id }) // best two, original order kept
        assertEquals(snap.elements, snap.prioritizedElements(10))
    }

    @Test fun briefJsonReportsVersionTruncationAndFocus() {
        val elements = (1..3).map { el("E$it", text = "Item $it") }
        val snap = ScreenSnapshot(
            version = 4, packageName = "com.example", appLabel = "Example",
            screenWidth = 1080, screenHeight = 2400, keyboardVisible = true,
            focusedElementId = "E1",
            elements = elements,
            ocrLines = (1..25).map { OcrLine("line $it", x = it, y = it) },
        )
        val json = snap.briefJson(includeElements = true, maxElements = 2)
        assertEquals(4, json.getInt("screenVersion"))
        assertEquals("com.example", json.getString("package"))
        assertTrue(json.getBoolean("keyboard"))
        assertEquals(3, json.getInt("elementCount"))
        assertEquals(1, json.getInt("elementsTruncated"))
        assertEquals(2, json.getJSONArray("elements").length())
        assertEquals(20, json.getJSONArray("ocr").length())
        assertEquals(5, json.getInt("ocrTruncated"))
        assertEquals("E1", json.getJSONObject("focusedElement").getString("id"))
    }

    @Test fun promptTextRedactsSensitiveValues() {
        val field = el(
            "E1", editable = true, clickable = false, focused = true,
            hint = "Password", text = "hunter2secret", sensitive = true,
        )
        val snap = ScreenSnapshot(
            version = 2, packageName = "com.example", screenWidth = 100, screenHeight = 200,
            focusedElementId = "E1", focusedEditableId = "E1", elements = listOf(field),
        )
        val text = snap.promptText()
        assertTrue(text.contains("screenVersion=2"))
        assertTrue(text.contains("sensitive/redacted"))
        assertFalse(text.contains("hunter2secret"))
    }

    @Test fun fnvHashIsDeterministic() {
        assertEquals(ScreenSnapshot.fnv1a64("abc"), ScreenSnapshot.fnv1a64("abc"))
        assertFalse(ScreenSnapshot.fnv1a64("abc") == ScreenSnapshot.fnv1a64("abd"))
    }

    @Test fun taskBudgetClamping() {
        val tiny = TaskBudget.ofSeconds(0, 0)
        assertEquals(30_000L, tiny.maxDurationMs)
        assertEquals(10, tiny.maxToolCalls)
        val huge = TaskBudget.ofSeconds(99999, 99999, recoveries = 999)
        assertEquals(900_000L, huge.maxDurationMs)
        assertEquals(300, huge.maxToolCalls)
        assertEquals(30, huge.maxRecoveryAttempts)
    }

    @Test fun ocrLineJsonTruncatesLongText() {
        val line = OcrLine("x".repeat(500), x = 10, y = 20)
        assertEquals(160, line.toJson().getString("text").length)
    }
}
