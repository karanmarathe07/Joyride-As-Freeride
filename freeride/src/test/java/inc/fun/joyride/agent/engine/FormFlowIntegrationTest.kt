package inc.`fun`.joyride.agent.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Integration tests for the form flow pipeline: real FormFieldIndex/FormTracker, ScrollRecovery
 * and ScrollRecoveryEngine, SelectionPlanner/SelectionEngine, LimitGuard/TextShortener and
 * TextVerificationSession against a scripted multi-page job application device.
 */
class FormFlowIntegrationTest {
    private fun words(n: Int): String = (1..n).joinToString(" ") { "skill$it" }

    private class JobFormDevice : FormDeviceOps {
        var page = 0
        var popup: List<UiElement>? = null
        var stateSelected = ""
        var citySelected = ""
        var workText = ""
        var workError = ""
        var aboutText = ""
        var pendingErrorCaptures = 0
        var workWrites = 0
        var consentClicked = false
        var submitClicks = 0
        val clicks = ArrayList<String>()
        val scrolls = ArrayList<String>()
        var nowMs = 0L
        var interruptedFlag = false
        private var version = 1
        private var state: ScreenState = buildState()

        private fun withSig(snapshot: ScreenSnapshot): ScreenSnapshot {
            val text = snapshot.packageName + "|" + snapshot.windowTitle + "|" +
                snapshot.dialogVisible + "|" + snapshot.elements.joinToString(";") { it.signaturePart() }
            return snapshot.copy(version = version, signature = ScreenSnapshot.fnv1a64(text))
        }

        private fun selectedControl(id: String, label: String, selected: String, top: Int): UiElement =
            UiElement(
                id = id, role = "dropdown", text = if (selected.isBlank()) label else selected,
                description = label, hint = label, stateDescription = selected,
                resourceId = "com.example.jobs:id/sp_$id", className = "android.widget.Spinner",
                packageName = "com.example.jobs", bounds = IntRect(60, top, 900, top + 100), clickable = true,
            )

        private fun page0(): List<UiElement> = listOf(
            TestScreens.label("P0H", "Personal information", 100),
            TestScreens.label("P0L1", "State", 200),
            selectedControl("E2", "State", stateSelected, 250),
            TestScreens.label("P0L2", "City", 400),
            selectedControl("E3", "City", citySelected, 450),
            TestScreens.label("P0H2", "Address", 650),
            TestScreens.label("P0L3", "PIN code", 720),
            TestScreens.textbox("E4", "PIN code", 780, resourceId = "com.example.jobs:id/et_pin").copy(
                sensitive = true, pinFamily = true,
            ),
            TestScreens.label("P0H3", "Account", 950),
            TestScreens.label("P0L4", "Login PIN", 1020),
            TestScreens.textbox("E5", "Login PIN", 1080, resourceId = "com.example.jobs:id/et_login_pin").copy(sensitive = true),
            UiElement(
                id = "E6", role = "checkbox", hint = "I agree to the terms and conditions",
                className = "android.widget.CheckBox", resourceId = "com.example.jobs:id/cb_consent",
                packageName = "com.example.jobs", bounds = IntRect(60, 1300, 1000, 1380), clickable = true, checked = false,
            ),
            UiElement(
                id = "E7", role = "button", text = "Submit", description = "Submit",
                className = "android.widget.Button", resourceId = "com.example.jobs:id/btn_submit",
                packageName = "com.example.jobs", bounds = IntRect(60, 2200, 1000, 2300), clickable = true,
            ),
        )

        private fun page1(): List<UiElement> = listOf(
            TestScreens.label("P1H", "Work experience", 100),
            TestScreens.label("P1L", "Work experience", 150),
            TestScreens.textbox(
                "E8", "Work experience (max 300 words)", 200, value = workText,
                resourceId = "com.example.jobs:id/et_work", errorText = workError, invalid = workError.isNotBlank(),
            ),
            TestScreens.label("P1L2", "About you", 600),
            TestScreens.textbox(
                "E9", "About you (max 300 characters)", 680, value = aboutText,
                resourceId = "com.example.jobs:id/et_about", maxLength = 300,
            ),
        )

        private fun page2(): List<UiElement> = listOf(
            TestScreens.label("P2H", "Documents", 100),
            TestScreens.label("P2L", "Passport number", 180),
            TestScreens.textbox("E10", "Passport number", 240, resourceId = "com.example.jobs:id/et_passport"),
        )

        private fun buildState(): ScreenState {
            val extra = popup.orEmpty()
            val elements = if (popup != null) listOf(selectedControl("E2", "State", stateSelected, 250), selectedControl("E3", "City", citySelected, 450)) + extra
            else when (page) {
                0 -> page0()
                1 -> page1()
                else -> page2()
            }
            val snap = TestScreens.snap(
                elements,
                version = version,
                title = "Apply — page ${page + 1}",
                dialog = popup != null,
            )
            return ScreenState(
                captured = CapturedScreen(withSig(snap), emptyMap()),
                frame = null, profileHints = "", capturedAtUptime = nowMs,
            )
        }

        fun publish() {
            version += 1
            state = buildState()
        }

        fun writeWork(text: String, delayedError: Boolean = false) {
            workText = text
            workError = ""
            pendingErrorCaptures = if (delayedError) 2 else 0
            workWrites += 1
            if (!delayedError && TextLimits.wordCount(text) > 300) workError = "Maximum 300 words allowed"
            publish()
        }

        fun workReading(): EditorReading = EditorReading(
            text = workText,
            selectionStart = 0,
            selectionEnd = workText.length,
            selectionKnown = true,
            fieldPresent = true,
            focused = true,
            validationError = workError,
            invalid = workError.isNotBlank(),
        )

        override suspend fun snapshot(): ScreenState = state

        override suspend fun capture(reason: String): ScreenState {
            nowMs += 90
            if (pendingErrorCaptures > 0) {
                pendingErrorCaptures -= 1
                if (pendingErrorCaptures == 0) {
                    workError = "Maximum 300 words allowed"
                    publish()
                }
            }
            return state
        }

        override suspend fun click(elementId: String): Boolean {
            clicks += elementId
            return when (elementId) {
                "E2" -> {
                    popup = listOf(TestScreens.option("O1", "Maharashtra", 300), TestScreens.option("O2", "Goa", 400))
                    publish(); true
                }
                "E3" -> {
                    popup = when (stateSelected) {
                        "Maharashtra" -> listOf(TestScreens.option("O3", "Pune", 300), TestScreens.option("O4", "Mumbai", 400))
                        "Goa" -> listOf(TestScreens.option("O5", "Panaji", 300))
                        else -> emptyList()
                    }
                    publish(); true
                }
                "O1" -> { stateSelected = "Maharashtra"; citySelected = ""; popup = null; publish(); true }
                "O2" -> { stateSelected = "Goa"; citySelected = ""; popup = null; publish(); true }
                "O3" -> { citySelected = "Pune"; popup = null; publish(); true }
                "O4" -> { citySelected = "Mumbai"; popup = null; publish(); true }
                "O5" -> { citySelected = "Panaji"; popup = null; publish(); true }
                "E6" -> { consentClicked = true; true }
                "E7" -> { submitClicks += 1; true }
                else -> true
            }
        }

        override suspend fun typeIntoSearch(elementId: String, text: String): Boolean = true
        override suspend fun pressKey(key: String): Boolean = true

        override suspend fun scroll(direction: String, elementId: String?): Boolean {
            scrolls += direction
            val next = if (direction == "down") page + 1 else page - 1
            if (next !in 0..2) return false
            page = next
            publish()
            return true
        }

        override suspend fun awaitTick(ms: Long): Boolean {
            nowMs += ms.coerceAtLeast(1L)
            return false
        }

        override fun interrupted(): Boolean = interruptedFlag
        override fun now(): Long = nowMs
    }

    /** Mirrors the executor's bounded text verification poll with the delayed-error settle window. */
    private suspend fun pollVerification(
        device: JobFormDevice,
        plan: TextEditPlan.Write,
        timeoutMs: Long = 1800L,
    ): TextVerdict {
        val session = TextVerificationSession(plan, FieldMask.NONE, timeoutMs, validationSettleMs = 300L)
        val start = device.nowMs
        while (true) {
            val remaining = timeoutMs - (device.nowMs - start)
            if (remaining <= 0) return session.timeout()
            device.awaitTick(minOf(90L, remaining))
            device.capture("text_verify")
            val elapsed = device.nowMs - start
            val verdict = session.observe(elapsed, device.workReading())
            if (verdict != null) return verdict
        }
    }

    @Test fun multiPageJobFormSelectionScrollingErrorRecoveryAndSafety() = runBlocking {
        val device = JobFormDevice()
        val tracker = FormTracker()

        // 1. Inspect the first page: fields, sensitive and consent classifications.
        val index0 = tracker.inspect(device.snapshot().snapshot)
        val stateField = index0.fields.first { it.label == "State" }
        val cityField = index0.fields.first { it.label == "City" }
        val loginPin = index0.fields.first { it.label.contains("Login PIN") }
        val postalPin = index0.fields.first { it.label.contains("PIN code") }
        val consent = index0.fields.first { it.consent }
        assertTrue(loginPin.sensitive)
        assertTrue(loginPin.redacted)
        assertTrue(postalPin.postalPin)
        assertFalse(postalPin.sensitive)
        assertTrue(consent.consent)

        // Consent and sensitive fields are refused before any device action.
        val consentResolution = FieldResolver.resolve(index0, consent.ref, index0.version, index0.version)
        assertTrue(consentResolution is FieldResolution.Rejected)
        assertEquals("consent_required", (consentResolution as FieldResolution.Rejected).status)
        val pinResolution = FieldResolver.resolve(index0, loginPin.ref, index0.version, index0.version)
        assertEquals("sensitive_field", (pinResolution as FieldResolution.Rejected).status)
        assertFalse(device.consentClicked)

        // Postal PIN keeps the private-data confirmation path.
        val fillPostal = FillFieldAction(postalPin.ref, index0.version, value = "411001", elementId = postalPin.elementId, resolvedValue = "411001")
        val postalDecision = SafetyPolicy.classify(fillPostal, device.snapshot().snapshot)
        assertTrue(postalDecision is PolicyDecision.Confirm)
        assertEquals("private_info", (postalDecision as PolicyDecision.Confirm).category)

        // 2. Dependent dropdowns: State -> City options appear only after State is selected.
        val stateOutcome = SelectionEngine(device).select(device.snapshot().snapshot.element(stateField.elementId)!!, listOf("Maharashtra"))
        assertTrue(stateOutcome is SelectionOutcome.Selected)
        val index1 = tracker.inspect(device.snapshot().snapshot)
        assertTrue(index1.fields.first { it.label == "State" }.selectedOptions.any { it.contains("Maharashtra") })
        val cityOutcome = SelectionEngine(device).select(device.snapshot().snapshot.element(cityField.elementId)!!, listOf("Pune"))
        assertTrue(cityOutcome is SelectionOutcome.Selected)
        val afterCity = tracker.inspect(device.snapshot().snapshot)
        assertTrue(afterCity.fields.first { it.label == "City" }.selectedOptions.any { it.contains("Pune") })

        // 3. Automatic scroll recovery locates the offscreen Work experience field and reinspects.
        val found = ScrollRecoveryEngine(device, tracker).findField { it.label.contains("Work experience") }
        assertTrue(found.found)
        assertEquals(1, found.steps)
        assertEquals(listOf("down"), device.scrolls)
        val workField = found.field!!
        val aboutField = found.index.fields.first { it.label.contains("About you") }
        assertTrue(workField.invalid.not() && workField.error.isBlank())
        assertEquals(300, aboutField.maxLength)

        // 4. Authorized 360-word answer is shortened extractively to the 300-word limit before writing.
        val detected = LimitGuard.detectLimits(workField.displayLabel)
        assertEquals(300, detected.first)
        val literal360 = words(360)
        val shortened = TextShortener.shorten(literal360, detected.first, null)
        assertTrue(shortened.changed)
        assertEquals(300, shortened.words)
        assertNull(LimitGuard.validate(shortened.text, 300, null, LimitMode.AT_MOST))

        val plan = TextEditPlanner.plan(device.workReading(), shortened.text, replace = true) as TextEditPlan.Write
        device.writeWork(shortened.text)
        val verdict = pollVerification(device, plan)
        assertEquals(TextStatus.VERIFIED, verdict.status)
        assertEquals(300, TextLimits.wordCount(device.workText))
        assertEquals(1, device.workWrites)
        assertEquals("", device.workError)

        // A repeated identical fill is a no-op and never types again (no duplicate typing).
        val again = TextEditPlanner.plan(device.workReading(), shortened.text, replace = true)
        assertTrue(again is TextEditPlan.AlreadyPresent)
        assertEquals(1, device.workWrites)

        // 5. Delayed validation error: the page shows "Maximum 300 words allowed" after the write.
        // Flow: detect error -> obtain complete local text -> shorten -> validate -> replace -> verify error gone.
        device.writeWork(literal360, delayedError = true)
        val firstPlan = TextEditPlan.Write(
            kind = EditKind.REPLACE, needsSelectAll = true, originalValue = "", expectedValue = literal360, literal = literal360,
        )
        val firstVerdict = pollVerification(device, firstPlan)
        assertEquals(TextStatus.VALIDATION_ERROR, firstVerdict.status)
        assertEquals("Maximum 300 words allowed", firstVerdict.validationError)

        val recoveryLimits = LimitGuard.detectLimits(firstVerdict.validationError)
        val currentReading = device.workReading()
        val shortenedAgain = TextShortener.shorten(currentReading.text!!, recoveryLimits.first, recoveryLimits.second)
        assertTrue(shortenedAgain.changed)
        assertNull(LimitGuard.validate(shortenedAgain.text, 300, null, LimitMode.AT_MOST))
        val correctedPlan = TextEditPlanner.plan(currentReading, shortenedAgain.text, replace = true) as TextEditPlan.Write
        device.writeWork(shortenedAgain.text)
        val correctedVerdict = pollVerification(device, correctedPlan)
        assertEquals(TextStatus.VERIFIED, correctedVerdict.status)
        assertEquals("", device.workError)
        assertFalse(device.workReading().invalid)
        // Exactly two writes: the original one and one correction.
        assertEquals(3, device.workWrites)

        // 6. Never submit and never touch consent automatically.
        assertEquals(0, device.submitClicks)
        assertFalse(device.consentClicked)
        assertFalse(device.clicks.contains("E7"))
        assertFalse(device.clicks.contains("E6"))
    }

    @Test fun missingFieldScrollStopsWithinBudgetAndInterruptionStopsScrolling() = runBlocking {
        val device = JobFormDevice()
        val tracker = FormTracker()
        // A field that does not exist anywhere on the three pages.
        val missing = ScrollRecoveryEngine(device, tracker, maxSteps = 8).findField { it.label == "Passport number" }
        // Passport number exists only on page 2; scroll down from page 0 must find it in 2 steps.
        assertTrue(missing.found)
        assertEquals(2, missing.steps)
        assertEquals(listOf("down", "down"), device.scrolls)

        // Interruption stops the scroll loop before any further scroll.
        val device2 = JobFormDevice()
        device2.interruptedFlag = true
        val tracker2 = FormTracker()
        val interrupted = ScrollRecoveryEngine(device2, tracker2).findField { it.label == "Never present" }
        assertFalse(interrupted.found)
        assertEquals("interrupted", interrupted.stopReason)
        assertTrue(device2.scrolls.isEmpty())
    }

    @Test fun dependingFieldSelectionResetsCityWhenStateChanges() = runBlocking {
        val device = JobFormDevice()
        val tracker = FormTracker()
        var index = tracker.inspect(device.snapshot().snapshot)
        val state = index.fields.first { it.label == "State" }
        val city = index.fields.first { it.label == "City" }
        assertTrue(SelectionEngine(device).select(device.snapshot().snapshot.element(state.elementId)!!, listOf("Maharashtra")) is SelectionOutcome.Selected)
        assertTrue(SelectionEngine(device).select(device.snapshot().snapshot.element(city.elementId)!!, listOf("Pune")) is SelectionOutcome.Selected)
        // Changing State resets City on the page; City must be chosen again from the new options.
        index = tracker.inspect(device.snapshot().snapshot)
        assertTrue(SelectionEngine(device).select(device.snapshot().snapshot.element(state.elementId)!!, listOf("Goa")) is SelectionOutcome.Selected)
        val afterStateChange = tracker.inspect(device.snapshot().snapshot)
        assertFalse(afterStateChange.fields.first { it.label == "City" }.selectedOptions.any { it.contains("Pune") })
        // "Pune" is not available for Goa: blocked instead of guessing.
        val blocked = SelectionEngine(device).select(device.snapshot().snapshot.element(city.elementId)!!, listOf("Pune"))
        assertTrue(blocked is SelectionOutcome.Blocked)
        assertEquals("option_not_found", (blocked as SelectionOutcome.Blocked).status)
        val panaji = SelectionEngine(device).select(device.snapshot().snapshot.element(city.elementId)!!, listOf("Panaji"))
        assertTrue(panaji is SelectionOutcome.Selected)
        assertNotNull(device.stateSelected)
    }
}
