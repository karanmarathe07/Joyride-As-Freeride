package inc.`fun`.joyride.agent.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiTreeBuilderTest {
    private fun button(
        text: String = "Send",
        sourceId: Int = 1,
        bounds: IntRect = IntRect(0, 0, 100, 50),
        focused: Boolean = false,
        children: List<RawNode> = emptyList(),
    ) = RawNode(
        sourceId = sourceId,
        className = "android.widget.Button",
        packageName = "com.example",
        text = text,
        bounds = bounds,
        clickable = true,
        focused = focused,
        children = children,
    )

    private fun build(roots: List<RawNode>, maxElements: Int = 140) = UiTreeBuilder.build(
        packageName = "com.example",
        windowTitle = "Home",
        roots = roots,
        screenWidth = 1000,
        screenHeight = 2000,
        keyboardVisible = false,
        dialogVisible = false,
        permissionDialog = false,
        maxElements = maxElements,
    )

    @Test fun clickableButtonBecomesElementWithTextRoleAndBounds() {
        val result = build(listOf(button()))
        assertEquals(1, result.elements.size)
        val e = result.elements[0]
        assertEquals("E1", e.id)
        assertEquals("button", e.role)
        assertEquals("Send", e.label)
        assertEquals(IntRect(0, 0, 100, 50), e.bounds)
        assertEquals(1, result.sourceByElementId["E1"])
    }

    @Test fun rolesAreMappedFromClassAndFlags() {
        val switchNode = RawNode(
            sourceId = 1, className = "android.widget.Switch", text = "Wi-Fi",
            bounds = IntRect(0, 0, 100, 40), clickable = true,
        )
        val imageButton = RawNode(
            sourceId = 2, className = "android.widget.ImageButton", description = "Back",
            bounds = IntRect(0, 50, 40, 90), clickable = true,
        )
        val scroller = RawNode(
            sourceId = 3, className = "android.widget.ScrollView",
            bounds = IntRect(0, 100, 500, 500), scrollable = true,
        )
        val result = build(listOf(switchNode, imageButton, scroller))
        assertEquals(listOf("switch", "icon_button", "scroll"), result.elements.map { it.role })
    }

    @Test fun passwordFieldContentIsRedactedAndMarkedSensitive() {
        val pw = RawNode(
            sourceId = 7, className = "android.widget.EditText", packageName = "com.example",
            text = "hunter2secret", hint = "Password", bounds = IntRect(0, 0, 300, 60),
            editable = true, password = true, focused = true,
        )
        assertTrue(UiTreeBuilder.isSensitiveField(pw))
        val result = build(listOf(pw))
        assertEquals(1, result.elements.size)
        val e = result.elements[0]
        assertTrue(e.sensitive)
        assertEquals("", e.text)
        assertEquals("", e.value)
        assertEquals(e.id, result.focusedEditableId)
        assertEquals(e.id, result.focusedElementId)
        val json = e.toJson()
        assertTrue(json.optBoolean("sensitive"))
        assertFalse(json.has("value"))
    }

    @Test fun sensitiveHintKeywordsMarkFieldSensitive() {
        val otp = RawNode(
            sourceId = 1, className = "android.widget.EditText", hint = "Enter OTP",
            bounds = IntRect(0, 0, 200, 50), editable = true,
        )
        assertTrue(UiTreeBuilder.isSensitiveField(otp))
        assertEquals("a b c", UiTreeBuilder.clean("  a   b\n c  "))
    }

    @Test fun duplicateIdenticalButtonsAreCoalesced() {
        val result = build(listOf(button(sourceId = 1), button(sourceId = 2)))
        assertEquals(1, result.elements.size)
    }

    @Test fun childTextLabelsClickableContainerWithoutOwnText() {
        val child = RawNode(
            className = "android.widget.TextView", text = "Reply",
            bounds = IntRect(10, 10, 90, 40),
        )
        val container = button(text = "", children = listOf(child))
        val result = build(listOf(container))
        assertEquals(1, result.elements.size)
        assertEquals("Reply", result.elements[0].text)
    }

    @Test fun invisibleNodesAreSkipped() {
        val hidden = button().copy(visible = false)
        assertTrue(build(listOf(hidden)).elements.isEmpty())
    }

    @Test fun boundsAreClippedToScreen() {
        val offscreen = button(bounds = IntRect(-10, -5, 2000, 50))
        val result = build(listOf(offscreen))
        assertEquals(IntRect(0, 0, 1000, 50), result.elements[0].bounds)
    }

    @Test fun truncationPrefersInteractiveOverPlainText() {
        val plainText = RawNode(
            sourceId = 1, className = "android.widget.TextView", text = "Hello there",
            bounds = IntRect(0, 0, 200, 40),
        )
        val result = build(listOf(plainText, button(text = "Go", sourceId = 2)), maxElements = 1)
        assertEquals(1, result.elements.size)
        assertEquals("button", result.elements[0].role)
        assertEquals("E1", result.elements[0].id)
    }

    @Test fun focusedEditableIsReported() {
        val field = RawNode(
            sourceId = 3, className = "android.widget.EditText", hint = "Search",
            bounds = IntRect(0, 0, 400, 60), editable = true, focused = true,
        )
        val result = build(listOf(field))
        assertEquals("E1", result.focusedEditableId)
        assertEquals("E1", result.focusedElementId)
    }

    @Test fun signatureIsDeterministicAndSensitiveToContent() {
        val first = build(listOf(button(text = "One")))
        val second = build(listOf(button(text = "One")))
        val different = build(listOf(button(text = "Two")))
        assertEquals(first.signature, second.signature)
        assertFalse(first.signature == different.signature)
    }
}
