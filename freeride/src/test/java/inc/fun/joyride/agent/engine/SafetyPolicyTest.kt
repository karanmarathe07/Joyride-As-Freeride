package inc.`fun`.joyride.agent.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SafetyPolicyTest {
    private fun el(
        id: String = "E1",
        text: String = "",
        description: String = "",
        hint: String = "",
        resourceId: String = "",
        clickable: Boolean = true,
        editable: Boolean = false,
        focused: Boolean = false,
        sensitive: Boolean = false,
        bounds: IntRect = IntRect(0, 0, 200, 60),
    ) = UiElement(
        id = id,
        role = if (editable) "textbox" else "button",
        text = text,
        description = description,
        hint = hint,
        resourceId = resourceId,
        bounds = bounds,
        clickable = clickable,
        editable = editable,
        focused = focused,
        sensitive = sensitive,
    )

    private fun snapshot(
        elements: List<UiElement> = emptyList(),
        pkg: String = "com.example.app",
        label: String = "Example",
        permissionDialog: Boolean = false,
        focusedEditableId: String? = null,
        ocrLines: List<OcrLine> = emptyList(),
    ) = ScreenSnapshot(
        version = 7,
        packageName = pkg,
        appLabel = label,
        screenWidth = 1000,
        screenHeight = 2000,
        permissionDialog = permissionDialog,
        focusedEditableId = focusedEditableId,
        focusedElementId = focusedEditableId,
        elements = elements,
        ocrLines = ocrLines,
    )

    private fun confirm(result: PolicyDecision): PolicyDecision.Confirm {
        if (result is PolicyDecision.Confirm) return result
        throw AssertionError("expected Confirm but was $result")
    }

    private fun block(result: PolicyDecision): PolicyDecision.Block {
        if (result is PolicyDecision.Block) return result
        throw AssertionError("expected Block but was $result")
    }

    @Test fun answerOnlyBlocksMutationsButAllowsReads() {
        val snap = snapshot(elements = listOf(el(text = "Open")))
        val tap = block(
            SafetyPolicy.classify(TapAction(elementId = "E1", screenVersion = 7), snap, answerOnly = true),
        )
        assertEquals("answer_only", tap.status)
        assertEquals(
            PolicyDecision.Allow,
            SafetyPolicy.classify(ReadScreenAction(), snap, answerOnly = true),
        )
        assertEquals(
            PolicyDecision.Allow,
            SafetyPolicy.classify(FinishAction("done"), snap, answerOnly = true),
        )
        assertEquals(
            PolicyDecision.Allow,
            SafetyPolicy.classify(GuidanceAction(text = "look"), snap, answerOnly = true),
        )
    }

    @Test fun destructivePaymentSendAndSecurityTapsNeedConfirmation() {
        fun classifyLabel(label: String): PolicyDecision.Confirm = confirm(
            SafetyPolicy.classify(
                TapAction(elementId = "E1", screenVersion = 7),
                snapshot(elements = listOf(el(text = label))),
            ),
        )
        assertEquals("destructive", classifyLabel("Delete").category)
        assertEquals("destructive", classifyLabel("Clear all").category)
        assertEquals("payment", classifyLabel("Pay now").category)
        assertEquals("sharing", classifyLabel("Send").category)
        assertEquals("sharing", classifyLabel("Share").category)
        assertEquals("security", classifyLabel("Password").category)
        assertEquals("install", classifyLabel("Install").category)
    }

    @Test fun ordinaryTapIsAllowed() {
        val snap = snapshot(elements = listOf(el(text = "Open photos")))
        assertEquals(
            PolicyDecision.Allow,
            SafetyPolicy.classify(TapAction(elementId = "E1", screenVersion = 7), snap),
        )
        assertFalse(SafetyPolicy.requiresConfirmation(TapAction(elementId = "E1", screenVersion = 7), snap))
    }

    @Test fun permissionDialogGrantingNeedsConfirmationDenyingIsAllowed() {
        val allowSnap = snapshot(
            permissionDialog = true,
            elements = listOf(el(text = "Allow")),
        )
        val decision = confirm(
            SafetyPolicy.classify(TapAction(elementId = "E1", screenVersion = 7), allowSnap),
        )
        assertEquals("permission", decision.category)

        val denySnap = snapshot(
            permissionDialog = true,
            elements = listOf(el(text = "Don't allow")),
        )
        assertEquals(
            PolicyDecision.Allow,
            SafetyPolicy.classify(TapAction(elementId = "E1", screenVersion = 7), denySnap),
        )
    }

    @Test fun coordinateTapIsMappedBackToContainingElement() {
        val deleteEl = el(
            text = "Delete",
            bounds = IntRect(400, 400, 600, 600),
        )
        val snap = snapshot(elements = listOf(deleteEl))
        val decision = confirm(
            SafetyPolicy.classify(TapAction(x = 500.0, y = 250.0), snap), // 500,500 px on 1000x2000
        )
        assertEquals("destructive", decision.category)
    }

    @Test fun coordinateTapNearOcrDeleteLineNeedsConfirmation() {
        val snap = snapshot(ocrLines = listOf(OcrLine("Delete", 500, 500)))
        val decision = confirm(
            SafetyPolicy.classify(TapAction(x = 520.0, y = 510.0), snap),
        )
        assertEquals("destructive", decision.category)
    }

    @Test fun typingIntoSensitiveFieldIsBlocked() {
        val field = el(
            editable = true, clickable = false, sensitive = true, hint = "Password",
        )
        val snap = snapshot(elements = listOf(field), focusedEditableId = "E1")
        val decision = block(
            SafetyPolicy.classify(TypeTextAction("whatever", elementId = "E1", screenVersion = 7), snap),
        )
        assertEquals("sensitive_field", decision.status)
    }

    @Test fun typingIntoPasswordLabelledFieldIsBlockedEvenWithoutFlag() {
        val field = el(editable = true, clickable = false, hint = "Password")
        val snap = snapshot(elements = listOf(field), focusedEditableId = "E1")
        val decision = block(
            SafetyPolicy.classify(TypeTextAction("whatever", elementId = "E1", screenVersion = 7), snap),
        )
        assertEquals("sensitive_field", decision.status)
    }

    @Test fun typingPrivateInfoNeedsConfirmationAndIsHidden() {
        val field = el(editable = true, clickable = false, hint = "Name")
        val snap = snapshot(elements = listOf(field), focusedEditableId = "E1")
        val decision = confirm(
            SafetyPolicy.classify(
                TypeTextAction("user@example.com", elementId = "E1", screenVersion = 7),
                snap,
            ),
        )
        assertEquals("private_info", decision.category)
        assertFalse(decision.detail.contains("user@example.com"))
        assertEquals("[email address hidden]", SafetyPolicy.safeExcerpt("user@example.com"))
    }

    @Test fun typingOrdinaryTextIsAllowed() {
        val field = el(editable = true, clickable = false, hint = "Search")
        val snap = snapshot(elements = listOf(field), focusedEditableId = "E1")
        assertEquals(
            PolicyDecision.Allow,
            SafetyPolicy.classify(TypeTextAction("red shoes", elementId = "E1", screenVersion = 7), snap),
        )
    }

    @Test fun enterInMessagingFieldNeedsConfirmation() {
        val field = el(
            editable = true, clickable = false, focused = true,
            description = "Message", text = "see you soon",
        )
        val snap = snapshot(
            elements = listOf(field),
            pkg = "com.whatsapp",
            label = "WhatsApp",
            focusedEditableId = "E1",
        )
        val decision = confirm(SafetyPolicy.classify(PressKeyAction("enter"), snap))
        assertEquals("sharing", decision.category)
    }

    @Test fun enterInSearchFieldIsAllowed() {
        val field = el(
            editable = true, clickable = false, focused = true,
            description = "Search", text = "cats",
        )
        val snap = snapshot(elements = listOf(field), focusedEditableId = "E1")
        assertEquals(
            PolicyDecision.Allow,
            SafetyPolicy.classify(PressKeyAction("enter"), snap),
        )
    }

    @Test fun privateInfoKindClassification() {
        assertEquals("card-like number", SafetyPolicy.privateInfoKind("4111111111111111"))
        assertEquals("email address", SafetyPolicy.privateInfoKind("a@b.com"))
        assertEquals("phone number", SafetyPolicy.privateInfoKind("+91 98765 43210"))
        assertEquals(null, SafetyPolicy.privateInfoKind("hello there"))
        assertEquals(null, SafetyPolicy.privateInfoKind(""))
        assertEquals(null, SafetyPolicy.privateInfoKind("   "))
    }

    @Test fun isMutationClassification() {
        assertTrue(SafetyPolicy.isMutation(TapAction(elementId = "E1")))
        assertTrue(SafetyPolicy.isMutation(TypeTextAction("x")))
        assertTrue(SafetyPolicy.isMutation(OpenAppAction("Maps")))
        assertTrue(SafetyPolicy.isMutation(ScrollAction("down")))
        assertFalse(SafetyPolicy.isMutation(ReadScreenAction()))
        assertFalse(SafetyPolicy.isMutation(WaitAction(100)))
        assertFalse(SafetyPolicy.isMutation(FinishAction("x")))
        assertFalse(SafetyPolicy.isMutation(GuidanceAction(text = "hi")))
    }
}
