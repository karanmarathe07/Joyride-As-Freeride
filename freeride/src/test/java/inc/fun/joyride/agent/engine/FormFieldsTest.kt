package inc.`fun`.joyride.agent.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FormFieldsTest {
    private var nextId = 1

    private fun text(
        label: String,
        top: Int,
        left: Int = 20,
        right: Int = 320,
        resourceId: String = "",
        labelFor: String = "",
    ): UiElement {
        val id = "E" + nextId++
        return UiElement(
            id = id,
            role = "text",
            text = label,
            labelFor = labelFor,
            resourceId = resourceId,
            bounds = IntRect(left, top, right, top + 30),
        )
    }

    private fun field(
        top: Int,
        resourceId: String = "",
        hint: String = "",
        label: String = "",
        textValue: String = "",
        sensitive: Boolean = false,
        pinFamily: Boolean = false,
        enabled: Boolean = true,
        role: String = "textbox",
        clickable: Boolean = false,
        checked: Boolean = false,
        invalid: Boolean = false,
        errorText: String = "",
        maxLength: Int = -1,
        required: Boolean = false,
        labeledBy: String = "",
        showingHint: Boolean = false,
        className: String = "android.widget.EditText",
        left: Int = 20,
        right: Int = 320,
    ): UiElement {
        val id = "E" + nextId++
        return UiElement(
            id = id,
            role = role,
            text = if (sensitive) "" else textValue.take(300),
            description = label,
            hint = hint,
            resourceId = resourceId,
            className = className,
            packageName = "com.example.jobs",
            bounds = IntRect(left, top, right, top + 45),
            clickable = clickable,
            editable = role == "textbox",
            enabled = enabled,
            sensitive = sensitive,
            pinFamily = pinFamily,
            checked = checked,
            invalid = invalid,
            errorText = errorText,
            maxLength = maxLength,
            required = required,
            labeledBy = labeledBy,
            showingHint = showingHint,
            inputType = if (role == "textbox") 1 else 0,
            valueLength = if (sensitive) 0 else textValue.length,
            valueTruncated = !sensitive && textValue.length > 300,
        )
    }

    private fun snapshot(vararg elements: UiElement, version: Int = 10) = ScreenSnapshot(
        version = version,
        packageName = "com.example.jobs",
        appLabel = "Jobs",
        windowTitle = "Apply",
        screenWidth = 1080,
        screenHeight = 2400,
        elements = elements.toList(),
    )

    /** Synthetic two-page job application with duplicate City labels in two sections. */
    private fun jobForm(): ScreenSnapshot {
        nextId = 1
        val currentHeading = text("Current address", 100)
        val currentCityLabel = text("City", 140, resourceId = "com.example.jobs:id/tv_city")
        val currentCity = field(180, resourceId = "com.example.jobs:id/et_city")
        val currentStateLabel = text("State", 240, resourceId = "com.example.jobs:id/tv_state")
        val currentState = field(280, resourceId = "com.example.jobs:id/et_state", required = true, hint = "State *")
        val permanentHeading = text("Permanent address", 400)
        val permanentCityLabel = text("City", 440, resourceId = "com.example.jobs:id/tv_city_perm")
        val permanentCity = field(480, resourceId = "com.example.jobs:id/et_city_perm", textValue = "Mumbai")
        val pinLabel = text("PIN code", 540, resourceId = "com.example.jobs:id/tv_pin")
        val pin = field(
            580,
            resourceId = "com.example.jobs:id/et_pin",
            hint = "PIN code",
            pinFamily = true,
            sensitive = true,
            textValue = "411001",
        )
        return snapshot(
            currentHeading, currentCityLabel, currentCity, currentStateLabel, currentState,
            permanentHeading, permanentCityLabel, permanentCity, pinLabel, pin,
        )
    }

    @Test fun duplicateCityLabelsInDifferentSectionsStayDistinct() {
        val index = FormFieldIndex.build(jobForm())
        val cities = index.fields.filter { it.label == "City" }
        assertEquals(2, cities.size)
        assertEquals("Current address", cities[0].section)
        assertEquals("Permanent address", cities[1].section)
        assertEquals("Current address — City", cities[0].displayLabel)
        assertEquals("Permanent address — City", cities[1].displayLabel)
        assertNotEquals(cities[0].key, cities[1].key)
        assertFalse(cities[0].ambiguous)
        assertFalse(cities[1].ambiguous)
        // F# refs are scoped to this capture; only the live index accepts them.
        assertEquals("F1", cities[0].ref)
        assertEquals("F3", cities[1].ref)
        assertTrue(FieldResolver.resolve(index, "F1", index.version, index.version) is FieldResolution.Found)
        assertTrue(FieldResolver.resolve(index, "F3", index.version, index.version) is FieldResolution.Found)
    }

    @Test fun labelAssociationPrefersExplicitThenResourceThenHintThenNearby() {
        val elements = listOf(
            // Explicit labeledBy relationship overrides resource and nearby text.
            text("Full name", 50, resourceId = "com.example.jobs:id/tv_name", labelFor = "com.example.jobs:id/et_name"),
            field(90, resourceId = "com.example.jobs:id/et_name"),
            // Nearby text when resource ids do not match.
            text("Email address", 150),
            field(190, resourceId = "com.example.jobs:id/input_1"),
            // Hint when nothing else is present.
            field(250, resourceId = "com.example.jobs:id/input_2", hint = "Mobile number", label = ""),
        )
        val index = FormFieldIndex.build(snapshot(*elements.toTypedArray()))
        assertEquals("Full name", index.fields[0].label)
        assertEquals("Email address", index.fields[1].label)
        assertEquals("Mobile number", index.fields[2].label)
    }

    @Test fun resourceIdPairsMatchStrippedPrefixes() {
        nextId = 1
        val label = text("Country", 100, resourceId = "com.example.jobs:id/label_country")
        val control = field(140, resourceId = "com.example.jobs:id/edit_country")
        val index = FormFieldIndex.build(snapshot(label, control))
        assertEquals("Country", index.fields.single().label)
    }

    @Test fun sameSectionDuplicateLabelsAreAmbiguousAndAskForOneAnswer() {
        nextId = 1
        val heading = text("Contact details", 100)
        val l1 = text("City", 140, resourceId = "com.example.jobs:id/tv_a")
        val f1 = field(180, resourceId = "com.example.jobs:id/et_a")
        val l2 = text("City", 240, resourceId = "com.example.jobs:id/tv_b")
        val f2 = field(280, resourceId = "com.example.jobs:id/et_b")
        val index = FormFieldIndex.build(snapshot(heading, l1, f1, l2, f2))
        assertEquals(2, index.fields.size)
        assertTrue(index.fields.all { it.ambiguous })
        assertTrue(index.fields[0].displayLabel.contains("(1 of 2)"))
        val rejected = FieldResolver.resolve(index, "F1", index.version, index.version)
        assertTrue(rejected is FieldResolution.Rejected)
        assertEquals("ambiguous_field", (rejected as FieldResolution.Rejected).status)
        assertTrue(rejected.message.contains("Ask one specific question"))
    }

    @Test fun prefilledFilledEmptyAndTruncatedValuesAreReportedWithoutFullContent() {
        nextId = 1
        val longText = "experienced professional ".repeat(30).trim()
        val longLabel = text("Work Experience", 100, resourceId = "com.example.jobs:id/tv_work")
        val longField = field(
            140, resourceId = "com.example.jobs:id/et_work",
            textValue = longText,
        )
        val emptyLabel = text("Nickname", 240, resourceId = "com.example.jobs:id/tv_nick")
        val emptyField = field(280, resourceId = "com.example.jobs:id/et_nick", showingHint = true)
        val prefilledLabel = text("City", 340, resourceId = "com.example.jobs:id/tv_city")
        val prefilled = field(380, resourceId = "com.example.jobs:id/et_city", textValue = "Pune")
        val raw = snapshot(longLabel, longField, emptyLabel, emptyField, prefilledLabel, prefilled)
        // Run the raw full value through the snapshot preview limits.
        val builder = UiTreeBuilder.build(
            packageName = raw.packageName, windowTitle = raw.windowTitle,
            roots = listOf(
                RawNode(
                    sourceId = 1, className = "android.widget.EditText", packageName = raw.packageName,
                    resourceId = "com.example.jobs:id/et_work", text = longText,
                    bounds = IntRect(20, 140, 320, 185), editable = true,
                ),
            ),
            screenWidth = 1080, screenHeight = 2400, keyboardVisible = false,
            dialogVisible = false, permissionDialog = false,
        )
        val index = FormFieldIndex.build(raw)
        val work = index.fields.first { it.label == "Work Experience" }
        assertEquals(300, work.valuePreview.length)
        assertEquals(longText.length, work.valueLength)
        // Snapshot builder keeps the preview limit at 300 and full values stay local.
        val builtWork = builder.elements.first { it.editable }
        assertEquals(300, builtWork.text.length)
        assertEquals(longText.length, builtWork.valueLength)
        assertTrue(builtWork.valueTruncated)
        assertFalse(work.valueKnown)

        val nick = index.fields.first { it.label == "Nickname" }
        assertFalse(nick.filled)
        val plain = FieldResolver.toJson(index)
        assertEquals("empty", plain.getJSONArray("fields").getJSONObject(1).getString("value_state"))
        val city = index.fields.first { it.label == "City" }
        assertTrue(city.filled)
        assertEquals("Pune", city.valuePreview)
        // Default inspect payload has only a bounded preview, never the full long answer.
        val workJson = plain.getJSONArray("fields").getJSONObject(0)
        assertEquals("hidden", workJson.getString("value_state"))
        assertTrue(workJson.getBoolean("value_truncated"))
        assertFalse(workJson.has("value"))
        assertFalse(plain.toString().contains(longText))
        // Values are included only when explicitly requested and the field is known and not sensitive.
        val withValues = FieldResolver.toJson(index, includeValues = true)
        assertFalse(withValues.getJSONArray("fields").getJSONObject(0).has("value"))
        assertEquals("Pune", withValues.getJSONArray("fields").getJSONObject(2).getString("value"))
    }

    @Test fun validationErrorsAttachToTheirFieldIncludingOffscreenNamedErrors() {
        nextId = 1
        val heading = text("Address", 100)
        val cityLabel = text("City", 140, resourceId = "com.example.jobs:id/tv_city")
        val city = field(180, resourceId = "com.example.jobs:id/et_city")
        val cityError = text("Enter a valid city", 230, resourceId = "com.example.jobs:id/tv_city_error")
        val stateLabel = text("State", 300, resourceId = "com.example.jobs:id/tv_state")
        val state = field(340, resourceId = "com.example.jobs:id/et_state")
        // Offscreen error that names the field instead of sitting next to it.
        val offscreen = text("State is required", 1600, resourceId = "com.example.jobs:id/tv_error_summary")
        val index = FormFieldIndex.build(snapshot(heading, cityLabel, city, cityError, stateLabel, state, offscreen))
        val cityField = index.fields.first { it.label == "City" }
        val stateField = index.fields.first { it.label == "State" }
        assertEquals("Enter a valid city", cityField.error)
        assertTrue(cityField.invalid)
        assertEquals("State is required", stateField.error)
        assertTrue(stateField.invalid)
        assertTrue(index.orphanErrors.isEmpty())
    }

    @Test fun disabledFieldsAreMarkedButHiddenFieldsNeverAppear() {
        nextId = 1
        val l1 = text("City", 100, resourceId = "com.example.jobs:id/tv_city")
        val f1 = field(140, resourceId = "com.example.jobs:id/et_city", enabled = false)
        val l2 = text("Country", 200, resourceId = "com.example.jobs:id/tv_country")
        val f2 = field(240, resourceId = "com.example.jobs:id/et_country", enabled = true)
        val index = FormFieldIndex.build(snapshot(l1, f1, l2, f2))
        val city = index.fields.first { it.label == "City" }
        assertFalse(city.enabled)
        assertEquals("disabled", (FieldResolver.resolve(index, city.ref, index.version, index.version) as FieldResolution.Rejected).status)
    }

    @Test fun requiredMarkerAndMaxLengthComeFromMetadata() {
        nextId = 1
        val l = text("City", 100, resourceId = "com.example.jobs:id/tv_city")
        val f = field(140, resourceId = "com.example.jobs:id/et_city", required = true, maxLength = 40, hint = "City *")
        val index = FormFieldIndex.build(snapshot(l, f))
        val city = index.fields.single()
        assertTrue(city.required)
        assertEquals(40, city.maxLength)
    }

    @Test fun checkboxConsentAndAlreadyCorrectControlAreHandled() {
        nextId = 1
        val termsLabel = text("I agree to the terms and conditions", 100, resourceId = "com.example.jobs:id/tv_terms")
        val terms = field(
            140, role = "checkbox", clickable = true, resourceId = "com.example.jobs:id/cb_terms",
            className = "android.widget.CheckBox",
        )
        val remoteLabel = text("Remote work", 200, resourceId = "com.example.jobs:id/tv_remote")
        val remote = field(
            240, role = "checkbox", clickable = true, checked = true, resourceId = "com.example.jobs:id/cb_remote",
            className = "android.widget.CheckBox",
        )
        // The checkbox takes its label from nearby text because checkbox labels are separate nodes.
        val index = FormFieldIndex.build(snapshot(termsLabel, terms, remoteLabel, remote))
        val termsField = index.fields[0]
        val remoteField = index.fields[1]
        assertTrue(termsField.consent)
        assertEquals("consent_required", (FieldResolver.resolve(index, termsField.ref, index.version, index.version) as FieldResolution.Rejected).status)
        assertTrue(remoteField.filled)
        assertTrue(remoteField.selectedOptions.contains("checked"))
        assertFalse(remoteField.consent)
    }

    @Test fun postalPinIsCorroboratedByAddressSectionAndAmbiguousPinIsBlocked() {
        val index = FormFieldIndex.build(jobForm())
        val pin = index.fields.first { it.label == "PIN code" }
        assertEquals("Permanent address", pin.section)
        assertTrue(pin.postalPin)
        assertFalse(pin.sensitive)
        assertTrue(pin.redacted)
        assertFalse(pin.valueKnown)
        assertTrue(FieldResolver.resolve(index, pin.ref, index.version, index.version) is FieldResolution.Found)

        nextId = 1
        val heading = text("Login details", 100)
        val label = text("PIN", 140, resourceId = "com.example.jobs:id/tv_pin")
        val pinField = field(180, resourceId = "com.example.jobs:id/et_pin", pinFamily = true, sensitive = true, textValue = "123456")
        val login = FormFieldIndex.build(snapshot(heading, label, pinField))
        val blocked = login.fields.single()
        assertTrue(blocked.sensitive)
        assertFalse(blocked.postalPin)
        assertEquals("sensitive_field", (FieldResolver.resolve(login, blocked.ref, login.version, login.version) as FieldResolution.Rejected).status)
    }

    @Test fun staleReferencesAndWrongFormVersionAreRejected() {
        val snapshot = jobForm()
        val index = FormFieldIndex.build(snapshot)
        val city = index.fields.first { it.label == "City" }
        // Newer capture invalidates E# ids and F# references from the old capture.
        assertEquals("stale", (FieldResolver.resolve(index, city.ref, index.version, index.version + 1) as FieldResolution.Rejected).status)
        assertEquals("stale", (FieldResolver.resolve(index, city.ref, index.version - 1, index.version) as FieldResolution.Rejected).status)
        val wrong = FieldResolver.resolve(index, city.ref, null, index.version) as FieldResolution.Rejected
        assertEquals("stale", wrong.status)
        val missing = FieldResolver.resolve(index, "F99", index.version, index.version) as FieldResolution.Rejected
        assertEquals("missing_field", missing.status)
        assertNull(index.field("F99"))
    }

    @Test fun trackerReconcilesStatusesAcrossCapturesAndBuildsProgressSummary() {
        val tracker = FormTracker()
        val first = jobForm()
        val index = tracker.inspect(first)
        assertEquals("", tracker.summaryLine().take(0))
        assertTrue(tracker.summaryLine().contains("0 fields verified"))

        val city = index.fields.first { it.label == "City" }
        val state = index.fields.first { it.label == "State" }
        tracker.setStatus(city.key, FieldState.VERIFIED)
        tracker.setStatus(state.key, FieldState.NEEDS_INPUT)
        assertTrue(tracker.summaryLine().contains("1 field verified"))
        assertTrue(tracker.summaryLine().contains("State needs help"))

        // A new capture (new version, shifted bounds) reconciles status by stable key.
        val moved = first.copy(
            version = 11,
            elements = first.elements.map { el -> el.copy(bounds = IntRect(el.bounds.left, el.bounds.top + 40, el.bounds.right, el.bounds.bottom + 40)) },
        )
        val second = tracker.inspect(moved)
        assertEquals(FieldState.VERIFIED, second.fields.first { it.label == "City" }.status)
        assertEquals(FieldState.NEEDS_INPUT, second.fields.first { it.label == "State" }.status)
        assertEquals(11, second.version)
        assertNull("old form version is stale after a new capture", tracker.indexFor(10))
        assertNotNull(tracker.indexFor(11))

        tracker.setStatus(state.key, FieldState.VERIFIED)
        tracker.setStatus(city.key, FieldState.VERIFIED)
        val line = tracker.summaryLine()
        assertTrue(line, line.contains("2 fields verified"))
        assertFalse(line.contains("needs help"))
    }

    @Test fun summaryUsesFieldNameOnlyAndNeverValues() {
        val tracker = FormTracker()
        val index = tracker.inspect(jobForm())
        val permanentCity = index.fields.first { it.label == "City" && it.section == "Permanent address" }
        tracker.setStatus(permanentCity.key, FieldState.INVALID)
        val line = tracker.summaryLine()
        assertTrue(line.contains("City needs help"))
        assertFalse("summary must not echo field values", line.contains("Mumbai"))
        assertFalse(line.contains("411001"))
    }
}
