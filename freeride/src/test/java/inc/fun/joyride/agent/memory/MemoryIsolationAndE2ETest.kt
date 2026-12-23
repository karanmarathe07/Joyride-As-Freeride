package inc.`fun`.joyride.agent.memory

import inc.`fun`.joyride.agent.LiveContinuity
import inc.`fun`.joyride.agent.engine.ApprovedValues
import inc.`fun`.joyride.agent.engine.FieldResolution
import inc.`fun`.joyride.agent.engine.FieldResolver
import inc.`fun`.joyride.agent.engine.FillFieldAction
import inc.`fun`.joyride.agent.engine.ForgetMemoryAction
import inc.`fun`.joyride.agent.engine.FormFieldIndex
import inc.`fun`.joyride.agent.engine.FormTracker
import inc.`fun`.joyride.agent.engine.IntRect
import inc.`fun`.joyride.agent.engine.OcrLine
import inc.`fun`.joyride.agent.engine.PolicyDecision
import inc.`fun`.joyride.agent.engine.PrivacyMasker
import inc.`fun`.joyride.agent.engine.SafetyPolicy
import inc.`fun`.joyride.agent.engine.SaveMemoryAction
import inc.`fun`.joyride.agent.engine.ScreenSnapshot
import inc.`fun`.joyride.agent.engine.SearchMemoryAction
import inc.`fun`.joyride.agent.engine.TaskMemory
import inc.`fun`.joyride.agent.engine.TestScreens
import inc.`fun`.joyride.agent.engine.UiElement
import inc.`fun`.joyride.agent.engine.UpdateMemoryAction
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end form-filling pipeline tests (inspect_form -> search_memory -> local value_ref ->
 * fill_field -> post-fill redaction), isolation checks across every leak surface, and
 * English/Hindi/Hinglish natural memory command tests.
 */
class MemoryIsolationAndE2ETest {
    private val sentinelEmail = "sentinel.aarav@example.org"
    private val sentinelPhone = "+91-9000012345"
    private val sentinelName = "SENTINEL_AARAV_KUMAR"
    private val sentinelCurrentCity = "Mumbai"
    private val sentinelPermanentCity = "Pune"
    private val sentinelPin = "400001"

    private fun jobApplicationSnapshot(
        version: Int = 10,
        emailVal: String = "",
        nameVal: String = "",
        phoneVal: String = "",
        currentCityVal: String = "",
        permanentCityVal: String = "",
        pinVal: String = "",
        ocrLines: List<OcrLine> = emptyList(),
    ): ScreenSnapshot {
        val els = listOf(
            TestScreens.label("H1", "Personal details", 80),
            TestScreens.label("L1", "Full name", 140),
            TestScreens.textbox("E1", "Full name", 190, value = nameVal, resourceId = "com.jobs:id/et_name"),
            TestScreens.label("L2", "Email address", 300),
            TestScreens.textbox("E2", "Email address", 350, value = emailVal, resourceId = "com.jobs:id/et_email"),
            TestScreens.label("L3", "Phone number", 460),
            TestScreens.textbox("E3", "Phone number", 510, value = phoneVal, resourceId = "com.jobs:id/et_phone"),
            TestScreens.label("H2", "Current address", 640),
            TestScreens.label("L4", "City", 700),
            TestScreens.textbox("E4", "City", 750, value = currentCityVal, resourceId = "com.jobs:id/et_curr_city"),
            TestScreens.label("L5", "PIN code", 860),
            TestScreens.textbox("E5", "PIN code", 910, value = pinVal, resourceId = "com.jobs:id/et_curr_pin"),
            TestScreens.label("H3", "Permanent address", 1040),
            TestScreens.label("L6", "City", 1100),
            TestScreens.textbox("E6", "City", 1150, value = permanentCityVal, resourceId = "com.jobs:id/et_perm_city"),
            TestScreens.label("H4", "Account security", 1280),
            TestScreens.label("L7", "Login PIN", 1340),
            TestScreens.textbox("E7", "Login PIN", 1390, resourceId = "com.jobs:id/et_login_pin").copy(sensitive = true),
            UiElement(
                id = "E8", role = "checkbox", hint = "I agree to the terms and conditions",
                className = "android.widget.CheckBox", resourceId = "com.jobs:id/cb_terms",
                packageName = "com.jobs", bounds = IntRect(60, 1520, 960, 1600), clickable = true,
            ),
            UiElement(
                id = "E9", role = "button", text = "Submit application",
                className = "android.widget.Button", resourceId = "com.jobs:id/btn_submit",
                packageName = "com.jobs", bounds = IntRect(60, 1700, 960, 1800), clickable = true,
            ),
        )
        return TestScreens.snap(els, version = version, title = "Job Application").copy(ocrLines = ocrLines)
    }

    @Test fun endToEndFormFillPipelineProtectsRawValuesAndRejectsUnauthorizedTargets() {
        MemoryMetrics.reset()
        val backend = InMemoryBackend().apply {
            seed(
                mapOf(
                    "identity.full_name" to sentinelName,
                    "contact.email" to sentinelEmail,
                    "contact.phone" to sentinelPhone,
                    "address.current.city" to sentinelCurrentCity,
                    "address.permanent.city" to sentinelPermanentCity,
                    "address.current.postal_code" to sentinelPin,
                    "preferences.diet" to "vegetarian",
                ),
            )
            resetCounters()
        }
        val store = PersonalMemoryStore(backend)
        val cache = TaskMemoryCache()
        val approved = ApprovedValues()
        val tracker = FormTracker()
        val taskMemory = TaskMemory(
            startedAtMs = 0L,
            clock = { 10L },
            onObjectiveChanged = { _, _ -> cache.clear(approved) },
            onTaskCleared = { cache.clear(approved) },
        )
        val handler = MemoryToolHandler(store, cache, approved)

        // 1. User gives form-filling objective; inspect_form runs first.
        taskMemory.setObjective("Fill this job application with my details and stop before submitting")
        val snap0 = jobApplicationSnapshot(version = 10)
        val index = tracker.inspect(snap0)
        assertTrue(index.fields.size >= 8)

        // 2. Model batches missing fields with local_only=true (includes a missing field,
        //    an unauthorized unrelated field, and a forbidden login PIN).
        val searchRes = handler.search(
            SearchMemoryAction(
                requestedFields = listOf(
                    "identity.full_name",
                    "identity.middle_name", // authorized via Full name field but missing from store
                    "contact.email",
                    "contact.phone",
                    "address.current.city",
                    "address.permanent.city",
                    "address.current.postal_code",
                    "links.portfolio", // missing from store
                    "preferences.diet", // unrelated, not on form
                    "auth.login_pin", // forbidden secret
                ),
                purpose = "Fill inspected job application fields",
                localOnly = true,
            ),
            taskMemory.objective,
            index.fields,
        )
        assertTrue(searchRes.success)
        assertEquals(1, backend.readCount) // single batched DB query
        val data = searchRes.data!!
        assertTrue(data.getBoolean("local_only"))
        assertFalse(data.has("fields"))
        val refs = data.getJSONObject("refs")
        assertEquals(6, refs.length())
        assertEquals("identity.middle_name", data.getJSONArray("missing").getString(0))
        assertEquals(3, data.getInt("rejected_count"))
        assertNull(approved.resolve("mem:links.portfolio"))
        assertNull(approved.resolve("mem:preferences.diet"))
        assertNull(approved.resolve("mem:auth.login_pin"))

        // 3. Resolve each field via FieldResolver and bind local value_ref -> fill_field.
        val nameField = index.fields.first { it.label == "Full name" }
        val emailField = index.fields.first { it.label == "Email address" }
        val currCityField = index.fields.first { it.label == "City" && it.section.contains("Current", true) }
        val permCityField = index.fields.first { it.label == "City" && it.section.contains("Permanent", true) }
        val loginPinField = index.fields.first { it.label == "Login PIN" }
        val termsField = index.fields.first { it.consent }

        // Valid resolution + local value_ref resolution.
        assertTrue(FieldResolver.resolve(index, nameField.ref, 10, 10) is FieldResolution.Found)
        assertEquals(sentinelName, approved.resolve(refs.getString("identity.full_name")))
        assertEquals(sentinelEmail, approved.resolve(refs.getString("contact.email")))
        assertEquals(sentinelCurrentCity, approved.resolve(refs.getString("address.current.city")))
        assertEquals(sentinelPermanentCity, approved.resolve(refs.getString("address.permanent.city")))
        assertEquals(sentinelPin, approved.resolve(refs.getString("address.current.postal_code")))

        // Distinct Current vs Permanent city refs must never swap!
        assertFalse(currCityField.ref == permCityField.ref)
        assertFalse(approved.resolve(refs.getString("address.current.city")) == approved.resolve(refs.getString("address.permanent.city")))

        // Stale form version rejected.
        assertTrue(FieldResolver.resolve(index, emailField.ref, 9, 10) is FieldResolution.Rejected)

        // Unauthorized destinations (Login PIN, Consent checkbox, Submit button) blocked/confirmed.
        assertTrue(FieldResolver.resolve(index, loginPinField.ref, 10, 10) is FieldResolution.Rejected)
        assertTrue(FieldResolver.resolve(index, termsField.ref, 10, 10) is FieldResolution.Rejected)
        val submitTap = SafetyPolicy.classify(
            inc.`fun`.joyride.agent.engine.TapAction(elementId = "E9", screenVersion = 10),
            snap0,
        )
        assertTrue(submitTap is PolicyDecision.Confirm)

        // 4. Subsequent screen observation AFTER local fills MUST redact raw values in BOTH
        //    briefJson(), promptText(), OCR lines, AND PrivacyMasker.plan() screenshot masks!
        val afterFill = jobApplicationSnapshot(
            version = 11,
            nameVal = sentinelName,
            emailVal = sentinelEmail,
            phoneVal = sentinelPhone,
            currentCityVal = sentinelCurrentCity,
            permanentCityVal = sentinelPermanentCity,
            pinVal = sentinelPin,
            ocrLines = listOf(OcrLine(sentinelEmail, 500, 350)),
        )
        val redacted = PrivacyMasker.redactLocalValues(afterFill, cache.localOnlyValues())
        val brief = redacted.briefJson().toString()
        val prompt = redacted.promptText()
        assertFalse("briefJson leaked email", brief.contains(sentinelEmail))
        assertFalse("briefJson leaked name", brief.contains(sentinelName))
        assertFalse("briefJson leaked phone", brief.contains(sentinelPhone))
        assertFalse("promptText leaked email", prompt.contains(sentinelEmail))
        assertFalse("promptText leaked name", prompt.contains(sentinelName))
        assertTrue("OCR line containing local value must be dropped", redacted.ocrLines.isEmpty())

        val maskPlan = PrivacyMasker.plan(redacted)
        assertFalse(maskPlan.withholdFrame)
        assertTrue("Filled local-only fields must have screenshot mask rects", maskPlan.screenRects.size >= 5)

        // 5. After task completion, stale mem:* refs must no longer resolve!
        val fillAfterFinish = FillFieldAction(emailField.ref, 11, valueRef = "mem:contact.email")
        taskMemory.startNextTask("Done filling form; stopped before submit.")
        assertNull(approved.resolve(fillAfterFinish.valueRef!!))
        assertEquals(0, cache.size())
        assertTrue(cache.localOnlyValues().isEmpty())
    }

    @Test fun isolationPreventsLeakAcrossTaskMemoryContinuityApprovedValuesAndLogs() {
        val approved = ApprovedValues()
        val cache = TaskMemoryCache()
        val continuity = LiveContinuity()
        val taskMemory = TaskMemory(
            startedAtMs = 0L,
            clock = { 10L },
            onObjectiveChanged = { _, _ ->
                cache.clear(approved)
                continuity.clearMemoryResponses()
            },
            onTaskCleared = {
                cache.clear(approved)
                continuity.clearMemoryResponses()
            },
        )

        // Simulate a task that retrieves personal memory + manually injects a mem:* ref.
        taskMemory.setObjective("What is my email?")
        approved.register("mem:manual.leak", sentinelEmail)
        cache.put("contact.email", sentinelEmail, bindLocalRef = true, approvedValues = approved)
        continuity.updateHandle(JSONObject("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"h-1"}}"""))
        continuity.rememberResponse("c1", JSONObject().put("email", sentinelEmail), isMemoryTool = true)
        continuity.record("model", "Your email is $sentinelEmail")
        taskMemory.recordRejected("search_memory", "Search memory", "retrieved", "Fetched email")

        // Task finishes -> everything clears cleanly!
        taskMemory.startNextTask("Open Maps")
        assertNull(approved.resolve("mem:contact.email"))
        assertNull(approved.resolve("mem:manual.leak"))
        assertEquals(0, cache.size())
        assertNull(continuity.handle)
        assertTrue(continuity.needsFreshSession)
        assertFalse(continuity.context().contains(sentinelEmail))
        assertFalse(taskMemory.contextSummary().contains("Search memory"))
        assertTrue(taskMemory.recentRecords().isEmpty())

        // Redaction helper scrubs emails, phones, active values and dictated memory statements.
        val redacted = MemoryPrivacy.redact(
            "Remember my secret email is $sentinelEmail and call $sentinelPhone",
            listOf(sentinelName),
        )
        assertFalse(redacted.contains(sentinelEmail))
        assertFalse(redacted.contains(sentinelPhone))

        // Category grouping and default masking.
        assertEquals("Education", MemoryPrivacy.categoryOf("education.university"))
        assertEquals("Contact", MemoryPrivacy.categoryOf("contact.email"))
        assertEquals("Address", MemoryPrivacy.categoryOf("address.current.city"))
        assertEquals("Work", MemoryPrivacy.categoryOf("work.company"))
        assertTrue(MemoryPrivacy.isSensitiveDisplayKey("contact.email"))
        assertTrue(MemoryPrivacy.maskValue(sentinelEmail).all { it == '•' })
    }

    @Test fun naturalCommandsWorkInEnglishHindiAndHinglish() {
        val backend = InMemoryBackend().apply {
            seed(
                mapOf(
                    "education.university" to "IIT Bombay",
                    "contact.email" to sentinelEmail,
                    "address.current.city" to "Mumbai",
                    "preferences.coffee" to "cortado",
                ),
            )
            resetCounters()
        }
        val store = PersonalMemoryStore(backend)
        val cache = TaskMemoryCache()
        val approved = ApprovedValues()
        val handler = MemoryToolHandler(store, cache, approved)

        // Hindi retrieve
        val hiRead = handler.search(
            SearchMemoryAction(requestedFields = listOf("education.university"), purpose = "Answer college question"),
            "मेरा कॉलेज क्या है?", emptyList(),
        )
        assertTrue(hiRead.success)
        assertEquals("IIT Bombay", hiRead.data!!.getJSONObject("fields").getString("education.university"))
        cache.clear(approved)

        // Hinglish retrieve
        val hingRead = handler.search(
            SearchMemoryAction(requestedFields = listOf("education.university"), purpose = "Answer college question"),
            "Mera college kya hai batao", emptyList(),
        )
        assertTrue(hingRead.success)
        cache.clear(approved)

        // Hindi save
        val hiSave = handler.save(
            SaveMemoryAction("preferences.language", "Hindi"),
            "याद रखो मेरी पसंद की भाषा हिंदी है",
        )
        assertTrue(hiSave.success)

        // Hinglish save
        val hingSave = handler.save(
            SaveMemoryAction("preferences.diet", "vegetarian"),
            "Yaad rakhna mera diet preference vegetarian hai",
        )
        assertTrue(hingSave.success)

        // Hindi update
        val hiUpdate = handler.update(
            UpdateMemoryAction("address.current.city", "Pune"),
            "मेरा शहर अपडेट करो पुणे",
        )
        assertTrue(hiUpdate.success)

        // Hinglish update
        val hingUpdate = handler.update(
            UpdateMemoryAction("preferences.coffee", "oat latte"),
            "Meri pasand ki coffee badal do oat latte",
        )
        assertTrue(hingUpdate.success)

        // Hindi forget
        val hiForget = handler.forget(
            ForgetMemoryAction("contact.email"),
            "मेरा ईमेल भूल जाओ",
        )
        assertTrue(hiForget.success)

        // Hinglish forget
        val hingForget = handler.forget(
            ForgetMemoryAction("preferences.coffee"),
            "Meri coffee preference bhool ja",
        )
        assertTrue(hingForget.success)

        // Hinglish form-fill intent
        val auth = MemoryAuthorization.authorizeSearch(
            trustedObjective = "Ye form bhar do mere details ke saath",
            query = "",
            requestedFields = listOf("address.current.city"),
            purpose = "Fill city field",
            formFields = emptyList(),
        )
        assertTrue(auth is MemoryAuthDecision.AllowSearch && auth.isFormFill && auth.preferLocalRef)

        // Ordinary Hindi/Hinglish command must STILL reject unauthorized memory access.
        val denied = handler.search(
            SearchMemoryAction(requestedFields = listOf("address.current.city"), purpose = "Check location"),
            "गाना चलाओ और वॉल्यूम बढ़ाओ", emptyList(),
        )
        assertFalse(denied.success)
        assertEquals("unauthorized_memory", denied.status)
    }
}
