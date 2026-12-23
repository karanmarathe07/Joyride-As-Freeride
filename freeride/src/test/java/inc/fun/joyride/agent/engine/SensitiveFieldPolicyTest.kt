package inc.`fun`.joyride.agent.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SensitiveFieldPolicyTest {
    private fun text(label: String, top: Int) = UiElement(
        id = "T$top", role = "text", text = label, bounds = IntRect(20, top, 320, top + 30),
    )

    private fun input(
        id: String = "E9",
        hint: String = "",
        description: String = "",
        resourceId: String = "",
        text: String = "",
        role: String = "textbox",
        clickable: Boolean = false,
        sensitive: Boolean = false,
        pinFamily: Boolean = false,
        inputType: Int = 1,
        focused: Boolean = false,
        className: String = "android.widget.EditText",
        top: Int = 200,
    ) = UiElement(
        id = id,
        role = role,
        text = text,
        description = description,
        hint = hint,
        resourceId = resourceId,
        className = className,
        packageName = "com.example.jobs",
        bounds = IntRect(20, top, 320, top + 45),
        clickable = clickable,
        editable = role == "textbox",
        focused = focused,
        sensitive = sensitive,
        pinFamily = pinFamily,
        inputType = inputType,
    )

    private fun snapshot(vararg elements: UiElement) = ScreenSnapshot(
        version = 7,
        packageName = "com.example.jobs",
        appLabel = "Jobs",
        windowTitle = "Apply",
        screenWidth = 1080,
        screenHeight = 2400,
        focusedEditableId = elements.firstOrNull { it.focused }?.id,
        focusedElementId = elements.firstOrNull { it.focused }?.id,
        elements = elements.toList(),
    )

    private fun assertBlocked(result: PolicyDecision) {
        assertTrue("expected Block but was $result", result is PolicyDecision.Block)
        assertEquals("sensitive_field", (result as PolicyDecision.Block).status)
    }

    private fun assertConfirm(result: PolicyDecision, category: String) {
        assertTrue("expected Confirm but was $result", result is PolicyDecision.Confirm)
        assertEquals(category, (result as PolicyDecision.Confirm).category)
    }

    // ---------------------------------------------------------------- classifier

    @Test fun corroboratedPostalPinInAddressSectionIsAllowedAsPrivateAddress() {
        val ok = SensitiveClassifier.classify(
            label = "PIN code", hint = "PIN code", resourceId = "com.example.jobs:id/et_pin",
            sectionText = "Permanent address", nearbyText = "City State",
        )
        assertFalse(ok.sensitive)
        assertTrue(ok.postalPin)
        assertEquals("postal_pin", ok.reason)

        // Bare "PIN" is also corroborated when the section clearly names an address.
        val bare = SensitiveClassifier.classify(
            label = "PIN", hint = "", resourceId = "et_pin",
            sectionText = "Address", nearbyText = "City State Country",
        )
        assertFalse(bare.sensitive)
        assertTrue(bare.postalPin)
    }

    @Test fun ambiguousPinWithoutAddressContextStaysSensitive() {
        val ambiguous = SensitiveClassifier.classify(label = "PIN", hint = "Enter PIN", resourceId = "et_pin")
        assertTrue(ambiguous.sensitive)
        assertFalse(ambiguous.postalPin)
        // A six-digit number alone proves nothing: the classifier never receives the value.
        val sixDigit = SensitiveClassifier.classify(
            label = "PIN", hint = "", resourceId = "et_pin", sectionText = "", nearbyText = "123456",
        )
        assertTrue(sixDigit.sensitive)
    }

    @Test fun loginPaymentAndAuthPinsAreAlwaysSensitiveEvenInsideAnAddressPage() {
        assertEquals(
            true,
            SensitiveClassifier.classify(
                label = "Login PIN", hint = "", resourceId = "et_pin",
                sectionText = "Address", nearbyText = "City State",
            ).sensitive,
        )
        assertEquals(
            true,
            SensitiveClassifier.classify(
                label = "PIN", hint = "Enter UPI PIN", resourceId = "et_pin",
                sectionText = "Address", nearbyText = "City State",
            ).sensitive,
        )
        assertEquals(
            true,
            SensitiveClassifier.classify(
                label = "PIN code", hint = "", resourceId = "et_pin",
                sectionText = "Payment card", nearbyText = "Card number CVV",
            ).sensitive,
        )
        assertEquals(
            true,
            SensitiveClassifier.classify(
                label = "PIN", hint = "", resourceId = "et_pin",
                sectionText = "Sign in", nearbyText = "City State",
            ).sensitive,
        )
    }

    @Test fun passwordsOtpCardsAndIdentityNumbersAlwaysWin() {
        val password = SensitiveClassifier.classify(label = "Password", hint = "", resourceId = "et_pw")
        assertTrue(password.sensitive)
        assertEquals("secure_input", SensitiveClassifier.classify(
            label = "Nickname", hint = "", resourceId = "et_x", inputType = 0x81,
        ).reason)
        assertEquals("secure_input", SensitiveClassifier.classify(
            label = "Code", hint = "", resourceId = "et_x", password = true,
        ).reason)
        assertTrue(SensitiveClassifier.classify(label = "Enter OTP", hint = "", resourceId = "et_otp").sensitive)
        assertTrue(SensitiveClassifier.classify(label = "Card number", hint = "", resourceId = "et_card").sensitive)
        assertTrue(SensitiveClassifier.classify(label = "CVV", hint = "", resourceId = "et_cvv").sensitive)
        assertTrue(SensitiveClassifier.classify(label = "Recovery code", hint = "", resourceId = "et_rec").sensitive)
        assertTrue(SensitiveClassifier.classify(label = "Aadhaar number", hint = "", resourceId = "et_aad").sensitive)
        assertTrue(SensitiveClassifier.classify(label = "PAN", hint = "", resourceId = "et_pan").sensitive)
        assertTrue(SensitiveClassifier.classify(label = "Password", hint = "", resourceId = "et_pw", inputType = 0x91).sensitive)
        assertFalse(SensitiveClassifier.classify(label = "City", hint = "", resourceId = "et_city").sensitive)
    }

    @Test fun treeBuilderRedactsPinFamilyValuesButAllowsNormalAddressFields() {
        val pinNode = RawNode(
            sourceId = 1, className = "android.widget.EditText", hint = "PIN code",
            resourceId = "com.example.jobs:id/et_pin", text = "411001",
            bounds = IntRect(20, 100, 320, 145), editable = true,
        )
        assertTrue(UiTreeBuilder.isSensitiveField(pinNode))
        val result = UiTreeBuilder.build(
            packageName = "com.example.jobs", windowTitle = "Apply", roots = listOf(pinNode),
            screenWidth = 1080, screenHeight = 2400, keyboardVisible = false,
            dialogVisible = false, permissionDialog = false,
        )
        val element = result.elements.single()
        assertTrue(element.sensitive)
        assertTrue(element.pinFamily)
        assertEquals("", element.text)
        assertEquals(0, element.valueLength)
        assertFalse(result.signature.toString().contains("411001"))
        assertFalse(element.toJson().has("value"))

        val cityNode = pinNode.copy(
            sourceId = 2, hint = "City", resourceId = "com.example.jobs:id/et_city", text = "Pune",
        )
        val city = UiTreeBuilder.build(
            packageName = "com.example.jobs", windowTitle = "Apply", roots = listOf(cityNode),
            screenWidth = 1080, screenHeight = 2400, keyboardVisible = false,
            dialogVisible = false, permissionDialog = false,
        ).elements.single()
        assertFalse(city.sensitive)
        assertEquals("Pune", city.text)
    }

    // ---------------------------------------------------------------- safety policy

    @Test fun postalPinFillProceedsThroughPrivateAddressConfirmation() {
        val snap = snapshot(
            text("Permanent address", 100),
            text("City", 140),
            input(
                id = "E1", hint = "PIN code", resourceId = "com.example.jobs:id/et_pin",
                pinFamily = true, sensitive = true, top = 180,
            ),
        )
        val fill = FillFieldAction(
            fieldId = "F1", formVersion = 7, value = "411001", elementId = "E1", resolvedValue = "411001",
        )
        val decision = SafetyPolicy.classify(fill, snap)
        assertConfirm(decision, "private_info")
        assertFalse((decision as PolicyDecision.Confirm).detail.contains("411001"))

        // The same text through type_text follows the same confirmation path.
        val typed = SafetyPolicy.classify(
            TypeTextAction("411001", elementId = "E1", screenVersion = 7), snap,
        )
        assertConfirm(typed, "private_info")
    }

    @Test fun ambiguousPinAndSensitiveFieldsAreBlockedForFill() {
        val snap = snapshot(
            input(id = "E1", hint = "PIN", resourceId = "com.example.jobs:id/et_pin", pinFamily = true, sensitive = true),
        )
        val fill = FillFieldAction(fieldId = "F1", formVersion = 7, value = "1234", elementId = "E1", resolvedValue = "1234")
        assertBlocked(SafetyPolicy.classify(fill, snap))

        val otp = snapshot(input(id = "E1", hint = "Enter OTP", resourceId = "com.example.jobs:id/et_otp"))
        assertBlocked(
            SafetyPolicy.classify(
                FillFieldAction(fieldId = "F1", formVersion = 7, value = "123456", elementId = "E1", resolvedValue = "123456"),
                otp,
            ),
        )
    }

    @Test fun consentControlsAreNeverAcceptedAutomatically() {
        val snap = snapshot(
            text("I agree to the terms and conditions", 100),
            input(
                id = "E1", role = "checkbox", clickable = true, inputType = 0,
                className = "android.widget.CheckBox", resourceId = "com.example.jobs:id/cb_terms", top = 140,
                description = "I agree to the terms and conditions",
            ),
        )
        val fill = FillFieldAction(fieldId = "F1", formVersion = 7, value = "true", elementId = "E1", resolvedValue = "true")
        val decision = SafetyPolicy.classify(fill, snap)
        assertTrue(decision is PolicyDecision.Block)
        assertEquals("consent_required", (decision as PolicyDecision.Block).status)
        assertTrue(ConsentPolicy.isConsentLabel("Subscribe to marketing emails"))
        assertFalse(ConsentPolicy.isConsentLabel("Remote work"))
    }

    @Test fun inspectFormIsReadOnlyAndAllowedInAnswerOnlyMode() {
        val snap = snapshot(input(id = "E1", hint = "City"))
        assertEquals(PolicyDecision.Allow, SafetyPolicy.classify(InspectFormAction(), snap, answerOnly = true))
        assertFalse(SafetyPolicy.isMutation(InspectFormAction()))
        assertTrue(SafetyPolicy.isMutation(FillFieldAction(fieldId = "F1", formVersion = 7, value = "Pune")))
        val blocked = SafetyPolicy.classify(
            FillFieldAction(fieldId = "F1", formVersion = 7, value = "Pune"),
            snap, answerOnly = true,
        )
        assertEquals("answer_only", (blocked as PolicyDecision.Block).status)
    }

    @Test fun normalFillOfNonSensitiveFieldIsAllowed() {
        val snap = snapshot(text("City", 100), input(id = "E1", hint = "City", top = 140))
        val fill = FillFieldAction(fieldId = "F1", formVersion = 7, value = "Pune", elementId = "E1", resolvedValue = "Pune")
        assertEquals(PolicyDecision.Allow, SafetyPolicy.classify(fill, snap))
        assertEquals("E1", SafetyPolicy.targetElement(fill, snap)?.id)
    }
}
