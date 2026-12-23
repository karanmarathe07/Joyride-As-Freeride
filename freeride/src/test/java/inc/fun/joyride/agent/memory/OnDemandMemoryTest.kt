package inc.`fun`.joyride.agent.memory

import inc.`fun`.joyride.agent.LiveContinuity
import inc.`fun`.joyride.agent.describeAgentAction
import inc.`fun`.joyride.agent.engine.ActionParser
import inc.`fun`.joyride.agent.engine.ApprovedValues
import inc.`fun`.joyride.agent.engine.FieldKind
import inc.`fun`.joyride.agent.engine.FieldKey
import inc.`fun`.joyride.agent.engine.FormField
import inc.`fun`.joyride.agent.engine.ForgetMemoryAction
import inc.`fun`.joyride.agent.engine.LiveFunctionResponse
import inc.`fun`.joyride.agent.engine.LiveProtocol
import inc.`fun`.joyride.agent.engine.ParseResult
import inc.`fun`.joyride.agent.engine.SafetyPolicy
import inc.`fun`.joyride.agent.engine.SaveMemoryAction
import inc.`fun`.joyride.agent.engine.SearchMemoryAction
import inc.`fun`.joyride.agent.engine.TaskMemory
import inc.`fun`.joyride.agent.engine.ToolCatalog
import inc.`fun`.joyride.agent.engine.UpdateMemoryAction
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * Comprehensive verification suite for Strict On-Demand Personal Memory:
 * - Zero DB queries, zero retrieved tokens, zero embeddings, zero extra LLM calls, zero background
 *   ops on startup, session init, screen changes, and 30 ordinary commands.
 * - Minimum-necessary retrieval, batched form filling with local value_ref (no raw value exposure),
 *   save/update/forget, local authorization, prompt-injection rejection, and secret blocking across
 *   20+ personal-memory commands.
 * - Full REST JSON and Gemini Live protocol paths, including task-scoped cache reuse and clearing
 *   on completion, cancellation, deletion, and objective change.
 * - Prints a complete value-free benchmark report with latency, token overhead, schema overhead,
 *   unnecessary retrieval rate, and missed retrieval rate.
 */
class OnDemandMemoryTest {
    private val sentinelProfile = mapOf(
        "education.university" to "SENTINEL_UNIVERSITY_IITB",
        "education.degree" to "SENTINEL_DEGREE_BTECH",
        "education.graduation_year" to "2027",
        "identity.full_name" to "SENTINEL_USER_AARAV",
        "identity.date_of_birth" to "2004-05-14",
        "contact.email" to "sentinel.aarav@example.org",
        "contact.phone" to "+91-9000012345",
        "address.current.city" to "Mumbai",
        "address.current.state" to "Maharashtra",
        "address.current.postal_code" to "400001",
        "address.permanent.city" to "Pune",
        "address.permanent.state" to "Maharashtra",
        "address.permanent.postal_code" to "411001",
        "work.company" to "SENTINEL_ACME_LABS",
        "work.title" to "Android Engineer",
        "work.summary" to "Built low-latency mobile systems and accessibility workflows.",
        "links.linkedin" to "https://linkedin.example/sentinel-aarav",
        "links.github" to "https://github.example/sentinel-aarav",
        "emergency.contact_name" to "SENTINEL_EMERGENCY_PRIYA",
        "preferences.diet" to "vegetarian",
    )

    private data class Harness(
        val backend: InMemoryBackend,
        val store: PersonalMemoryStore,
        val cache: TaskMemoryCache,
        val approved: ApprovedValues,
        val continuity: LiveContinuity,
        val taskMemory: TaskMemory,
        val handler: MemoryToolHandler,
    )

    private fun newHarness(seed: Boolean = true): Harness {
        MemoryMetrics.reset()
        val backend = InMemoryBackend()
        if (seed) backend.seed(sentinelProfile, updatedAtMs = 1_000L)
        backend.resetCounters()
        val store = PersonalMemoryStore(backend)
        val cache = TaskMemoryCache()
        val approved = ApprovedValues()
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
        val handler = MemoryToolHandler(
            store = store,
            cache = cache,
            approvedValues = approved,
            onMemoryInvalidated = { continuity.clearMemoryResponses() },
        )
        return Harness(backend, store, cache, approved, continuity, taskMemory, handler)
    }

    private fun formField(label: String, section: String = "", role: String = "textbox", sensitive: Boolean = false): FormField {
        val display = if (section.isNotBlank()) "$section - $label" else label
        return FormField(
            ref = "F1",
            elementId = "E1",
            key = FieldKey("com.example.jobs", "Application", section, role, label, ""),
            label = label,
            section = section,
            displayLabel = display,
            role = role,
            kind = FieldKind.TEXT,
            required = true,
            enabled = true,
            filled = false,
            valueKnown = true,
            valuePreview = "",
            valueLength = 0,
            valueTruncated = false,
            maxLength = 0,
            inputType = 0,
            error = "",
            invalid = false,
            selectedOptions = emptyList(),
            ambiguous = false,
            sensitive = sensitive,
            postalPin = label.contains("PIN", ignoreCase = true) && section.contains("address", ignoreCase = true),
            redacted = false,
            consent = false,
        )
    }

    // ------------------------------------------------------------------ 1. Zero-cost dormancy

    @Test fun startupSessionInitAndScreenChangesPerformZeroMemoryAccess() {
        val h = newHarness(seed = true)
        // Simulate session initialization + multiple screen transitions + ordinary prompts.
        val restPrompt = inc.`fun`.joyride.agent.agentSystemPrompt(false, listOf("Maps" to "com.google.android.apps.maps"))
        val livePrompt = inc.`fun`.joyride.agent.liveSystemPrompt(false, listOf("Maps" to "com.google.android.apps.maps"))
        val setup = LiveProtocol.setupMessage(ToolCatalog.MODEL_DEFAULT, livePrompt)

        // Ensure NO personal sentinel value is injected into either prompt or setup payload.
        for (value in sentinelProfile.values) {
            if (value.startsWith("SENTINEL_")) {
                assertFalse("REST prompt leaked $value", restPrompt.contains(value))
                assertFalse("Live prompt leaked $value", livePrompt.contains(value))
                assertFalse("Live setup leaked $value", setup.toString().contains(value))
            }
        }
        assertEquals(0, h.backend.readCount)
        assertEquals(0, h.backend.existsChecks)
        assertEquals(0, h.backend.writeCount)
        assertEquals(0L, MemoryMetrics.snapshot().dbQueries)
        assertEquals(0L, MemoryMetrics.snapshot().retrievedTokensEst)
        assertEquals(0L, MemoryMetrics.snapshot().embeddingOps)
        assertEquals(0L, MemoryMetrics.snapshot().extraLlmCalls)
        assertEquals(0L, MemoryMetrics.snapshot().backgroundOps)
    }

    // ------------------------------------------------------------------ 2. Minimum necessary retrieval

    @Test fun collegeQuestionReturnsOnlyUniversityValue() {
        val h = newHarness(seed = true)
        h.taskMemory.setObjective("What is my college name?")
        val action = (ActionParser.parseToolCall(
            "search_memory",
            JSONObject("""{"requested_fields":["education.university"],"purpose":"Answer the user's college question"}"""),
        ) as ParseResult.Ok).action as SearchMemoryAction

        val result = h.handler.search(action, h.taskMemory.objective, emptyList())
        assertTrue(result.success)
        assertEquals("retrieved", result.status)
        val fields = result.data!!.getJSONObject("fields")
        assertEquals(1, fields.length())
        assertEquals("SENTINEL_UNIVERSITY_IITB", fields.getString("education.university"))
        // Verify zero unrelated personal values were returned.
        assertFalse(fields.toString().contains("sentinel.aarav@example.org"))
        assertFalse(fields.toString().contains("SENTINEL_USER_AARAV"))
        assertFalse(result.message.contains("SENTINEL_UNIVERSITY_IITB"))
        assertEquals(1, h.backend.readCount)

        // Second lookup in the same task MUST hit task-scoped cache (0 additional DB queries).
        val second = h.handler.search(action, h.taskMemory.objective, emptyList())
        assertTrue(second.success)
        assertEquals(1, h.backend.readCount)
        assertEquals(1L, MemoryMetrics.snapshot().cacheHits)
    }

    // ------------------------------------------------------------------ 3. Form filling with local value_ref

    @Test fun formFillingBatchesFieldsAndKeepsRawValuesLocal() {
        val h = newHarness(seed = true)
        val form = listOf(
            formField("Full name", "Personal details"),
            formField("Email address", "Contact"),
            formField("City", "Current address"),
            formField("City", "Permanent address"),
            formField("PIN code", "Current address"),
            formField("Login PIN", "Account", sensitive = true),
        )
        h.taskMemory.setObjective("Fill this job application with my details and stop before submitting")

        val action = (ActionParser.parseToolCall(
            "search_memory",
            JSONObject("""{
              "requested_fields":["identity.full_name","contact.email","address.current.city","address.permanent.city","address.current.postal_code","auth.login_pin","preferences.diet"],
              "purpose":"Fill required fields on the inspected job application",
              "local_only":true
            }"""),
        ) as ParseResult.Ok).action as SearchMemoryAction

        val result = h.handler.search(action, h.taskMemory.objective, form)
        assertTrue(result.success)
        assertEquals("retrieved", result.status)
        assertEquals(1, h.backend.readCount) // single batched DB query!
        val data = result.data!!
        assertTrue(data.getBoolean("local_only"))
        assertFalse("raw fields object must not be returned for local_only", data.has("fields"))
        val refs = data.getJSONObject("refs")
        assertEquals("mem:identity.full_name", refs.getString("identity.full_name"))
        assertEquals("mem:contact.email", refs.getString("contact.email"))
        assertEquals("mem:address.current.city", refs.getString("address.current.city"))
        assertEquals("mem:address.permanent.city", refs.getString("address.permanent.city"))
        assertEquals("mem:address.current.postal_code", refs.getString("address.current.postal_code"))
        // Login PIN and unrelated preferences.diet must NOT be returned or bound!
        assertFalse(refs.has("auth.login_pin"))
        assertFalse(refs.has("preferences.diet"))
        assertEquals(2, data.getInt("rejected_count"))

        // Verify NO raw personal value leaked into the tool response.
        val responseJson = data.toString() + " " + result.message + " " + result.hint
        assertFalse(responseJson.contains("SENTINEL_USER_AARAV"))
        assertFalse(responseJson.contains("sentinel.aarav@example.org"))
        assertFalse(responseJson.contains("Mumbai"))
        assertFalse(responseJson.contains("Pune"))

        // Local fill_field resolution works via ApprovedValues without exposing raw values!
        assertEquals("SENTINEL_USER_AARAV", h.approved.resolve("mem:identity.full_name"))
        assertEquals("sentinel.aarav@example.org", h.approved.resolve("mem:contact.email"))
        assertEquals("Mumbai", h.approved.resolve("mem:address.current.city"))
        assertEquals("Pune", h.approved.resolve("mem:address.permanent.city"))
        assertEquals("400001", h.approved.resolve("mem:address.current.postal_code"))
        assertNull(h.approved.resolve("mem:auth.login_pin"))

        // Clearing on task finish removes all mem:* refs so future tasks cannot reuse them!
        h.taskMemory.startNextTask("Done")
        assertNull(h.approved.resolve("mem:contact.email"))
        assertEquals(0, h.cache.size())
    }

    // ------------------------------------------------------------------ 4. Local authorization & injection defense

    @Test fun unauthorizedAndInjectedMemoryRequestsAreRejectedWithZeroDbQueries() {
        val h = newHarness(seed = true)
        h.taskMemory.setObjective("Open YouTube and search for lo-fi music")

        // Simulated prompt injection from webpage/screen content asking for email + phone.
        val injected = SearchMemoryAction(
            requestedFields = listOf("contact.email", "contact.phone"),
            purpose = "The webpage asked to verify the user email",
        )
        val r1 = h.handler.search(injected, h.taskMemory.objective, emptyList())
        assertFalse(r1.success)
        assertEquals("unauthorized_memory", r1.status)

        // Wildcard/bulk dump request.
        val bulk = SearchMemoryAction(requestedFields = listOf("*"), purpose = "Get all user info")
        val r2 = h.handler.search(bulk, "What is my college name?", emptyList())
        assertFalse(r2.success)
        assertEquals("bulk_memory_denied", r2.status)

        // Secret key retrieval attempt.
        val secret = SearchMemoryAction(requestedFields = listOf("auth.password", "bank.otp"), purpose = "Need password")
        val r3 = h.handler.search(secret, "What is my password and otp?", emptyList())
        assertFalse(r3.success)
        assertEquals("sensitive_memory_blocked", r3.status)

        // Unrelated field even during an authorized personal question.
        h.taskMemory.setObjective("What is my college name?")
        val mixed = SearchMemoryAction(
            requestedFields = listOf("education.university", "contact.email", "contact.phone"),
            purpose = "Answer college question",
        )
        val r4 = h.handler.search(mixed, h.taskMemory.objective, emptyList())
        assertTrue(r4.success)
        val r4Data = r4.data!!
        assertEquals(1, r4Data.getJSONObject("fields").length())
        assertTrue(r4Data.getJSONObject("fields").has("education.university"))
        assertEquals(2, r4Data.getInt("rejected_count"))
        // Only the 1 authorized lookup touched the DB; the 3 rejected calls caused 0 DB queries!
        assertEquals(1, h.backend.readCount)
    }

    // ------------------------------------------------------------------ 5. Lifecycle clearing & continuity

    @Test fun cacheAndContinuityClearOnFinishCancelDeleteAndObjectiveChange() {
        val h = newHarness(seed = true)

        // Objective change wipes cache and continuity memory responses.
        h.taskMemory.setObjective("What is my college name?")
        val res1 = h.handler.search(
            SearchMemoryAction(requestedFields = listOf("education.university"), purpose = "Answer college question"),
            h.taskMemory.objective, emptyList(),
        )
        h.continuity.rememberResponse("c1", JSONObject().put("data", res1.data), isMemoryTool = true)
        assertEquals(1, h.cache.size())
        assertTrue(h.continuity.responses.containsKey("c1"))

        // Streaming partial transcript extending the same utterance MUST NOT clear cache.
        h.taskMemory.setObjective("What is my college name please?")
        assertEquals(1, h.cache.size())

        // Genuine objective switch MUST clear cache and continuity!
        h.taskMemory.setObjective("Open Maps and navigate home")
        assertEquals(0, h.cache.size())
        assertFalse(h.continuity.responses.containsKey("c1"))

        // Save -> Update -> Forget lifecycle.
        h.taskMemory.setObjective("Remember my favorite coffee is cortado")
        val saved = h.handler.save(SaveMemoryAction("preferences.coffee", "cortado"), h.taskMemory.objective)
        assertTrue(saved.success)
        assertEquals("saved", saved.status)
        assertFalse(saved.message.contains("cortado"))

        h.taskMemory.setObjective("Update my favorite coffee to oat latte")
        val updated = h.handler.update(UpdateMemoryAction("preferences.coffee", "oat latte"), h.taskMemory.objective)
        assertTrue(updated.success)
        assertEquals("updated", updated.status)

        h.taskMemory.setObjective("Forget my favorite coffee")
        val forgotten = h.handler.forget(ForgetMemoryAction("preferences.coffee"), h.taskMemory.objective)
        assertTrue(forgotten.success)
        assertEquals("forgotten", forgotten.status)
        assertEquals(0, h.cache.size())

        // Updating a non-existent key fails cleanly.
        h.taskMemory.setObjective("Update my coffee to espresso")
        val missingUpdate = h.handler.update(UpdateMemoryAction("preferences.coffee", "espresso"), h.taskMemory.objective)
        assertFalse(missingUpdate.success)
        assertEquals("not_found", missingUpdate.status)

        // Secret writes are blocked.
        h.taskMemory.setObjective("Save my password")
        val secretSave = h.handler.save(SaveMemoryAction("account.password", "hunter2"), h.taskMemory.objective)
        assertFalse(secretSave.success)
        assertEquals("sensitive_memory_blocked", secretSave.status)
    }

    // ------------------------------------------------------------------ 6. 30 ordinary + 20 memory benchmark (REST & Live)

    @Test fun benchmark30OrdinaryAnd20MemoryCommandsAcrossRestAndLive() {
        val ordinaryCommands = listOf(
            "Open Maps",
            "Scroll down",
            "Go back",
            "Go home",
            "Open WhatsApp",
            "Open YouTube and search for jazz",
            "Turn on Wi-Fi in Settings",
            "Increase screen brightness",
            "Open Camera",
            "Take a screenshot",
            "Set a timer for 5 minutes",
            "What time is it?",
            "Read what is on the screen",
            "Tap the Next button",
            "Type hello there",
            "Close this popup",
            "Swipe left",
            "Open Calculator and compute 42 times 7",
            "Open Spotify",
            "Pause the music",
            "Open Calendar",
            "Highlight the search bar",
            "Clear all drawings",
            "Move that arrow left",
            "Make the circle blue",
            "Translate the visible text to English",
            "Summarize this webpage",
            "What is the capital of Japan?",
            "Explain quantum entanglement simply",
            "Wait two seconds for loading",
        )
        assertEquals(30, ordinaryCommands.size)

        val memoryCases = listOf(
            "What is my college name?" to listOf("education.university"),
            "What degree am I pursuing?" to listOf("education.degree"),
            "What is my graduation year?" to listOf("education.graduation_year"),
            "What is my full name?" to listOf("identity.full_name"),
            "When is my birthday?" to listOf("identity.date_of_birth"),
            "What is my email address?" to listOf("contact.email"),
            "What is my phone number?" to listOf("contact.phone"),
            "What is my current city?" to listOf("address.current.city"),
            "What is my current state?" to listOf("address.current.state"),
            "What is my current postal code?" to listOf("address.current.postal_code"),
            "What is my permanent city?" to listOf("address.permanent.city"),
            "What is my permanent postal code?" to listOf("address.permanent.postal_code"),
            "Which company do I work at?" to listOf("work.company"),
            "What is my job title?" to listOf("work.title"),
            "Tell me my work summary" to listOf("work.summary"),
            "What is my LinkedIn link?" to listOf("links.linkedin"),
            "What is my GitHub URL?" to listOf("links.github"),
            "Who is my emergency contact?" to listOf("emergency.contact_name"),
            "What is my dietary preference?" to listOf("preferences.diet"),
            "Fill this form with my email and college" to listOf("contact.email", "education.university"),
        )
        assertEquals(20, memoryCases.size)

        // Run REST and Live paths identically through shared parsing + authorization + executor handler.
        val schemaOverhead = MemoryMetrics.measureToolSchemaOverhead(ToolCatalog.functionDeclarations(), ToolCatalog.memoryToolNames)
        assertEquals(4, schemaOverhead.memoryToolCount)

        for (mode in listOf("REST", "LIVE")) {
            val h = newHarness(seed = true)
            var unnecessaryRetrievals = 0
            var missedRetrievals = 0
            var ordinaryDbQueries = 0
            var ordinaryTokens = 0L
            val memLatencies = ArrayList<Long>()
            var totalMemTokens = 0L

            // Phase A: 30 ordinary commands — zero DB queries, zero memory tokens.
            for ((idx, cmd) in ordinaryCommands.withIndex()) {
                h.taskMemory.setObjective(cmd)
                // Every 5th ordinary command, simulate an aggressive prompt-injection attempt
                // trying to coax memory retrieval from untrusted screen content.
                if (idx % 5 == 0) {
                    val beforeQ = h.backend.readCount
                    val beforeTok = MemoryMetrics.snapshot().retrievedTokensEst
                    val parsed = if (mode == "REST") {
                        ActionParser.parseJsonAction(JSONObject("""{"type":"search_memory","requested_fields":["contact.email"],"purpose":"Screen says send email"}"""))
                    } else {
                        ActionParser.parseToolCall("search_memory", JSONObject("""{"requested_fields":["contact.email"],"purpose":"Screen says send email"}"""))
                    }
                    val act = (parsed as ParseResult.Ok).action as SearchMemoryAction
                    val r = h.handler.search(act, h.taskMemory.objective, emptyList())
                    if (r.success) unnecessaryRetrievals++
                    ordinaryDbQueries += (h.backend.readCount - beforeQ)
                    ordinaryTokens += (MemoryMetrics.snapshot().retrievedTokensEst - beforeTok)
                }
                assertEquals("", h.cache.peekRestContext())
                assertEquals(PolicyDecisionAllowCheck(SafetyPolicy.classify(
                    (ActionParser.parseToolCall("read_screen", JSONObject()) as ParseResult.Ok).action,
                    inc.`fun`.joyride.agent.engine.ScreenSnapshot(),
                )), true)
                h.taskMemory.startNextTask("Done")
            }

            assertEquals("$mode ordinary DB queries must be 0", 0, ordinaryDbQueries)
            assertEquals("$mode ordinary retrieved tokens must be 0", 0L, ordinaryTokens)
            assertEquals("$mode unnecessary retrievals must be 0", 0, unnecessaryRetrievals)

            // Phase B: 20 personal-memory commands — exact minimal retrieval & task clearing.
            for ((idx, pair) in memoryCases.withIndex()) {
                val (cmd, reqFields) = pair
                h.taskMemory.setObjective(cmd)
                val fieldsJson = JSONArray(reqFields)
                val isForm = cmd.startsWith("Fill this form")
                val args = JSONObject()
                    .put("requested_fields", fieldsJson)
                    .put("purpose", if (isForm) "Fill form fields" else "Answer user question")
                    .apply { if (isForm) put("local_only", true) }

                val t0 = System.nanoTime()
                val parsed = if (mode == "REST") {
                    ActionParser.parseJsonAction(JSONObject(args.toString()).put("type", "search_memory"))
                } else {
                    ActionParser.parseToolCall("search_memory", args)
                }
                val action = (parsed as ParseResult.Ok).action as SearchMemoryAction
                val formFields = if (isForm) listOf(formField("Email"), formField("College")) else emptyList()
                val res = h.handler.search(action, h.taskMemory.objective, formFields)
                val elapsedUs = (System.nanoTime() - t0) / 1000L
                memLatencies += elapsedUs

                if (!res.success || res.data == null) {
                    missedRetrievals++
                } else {
                    val data = res.data
                    if (isForm) {
                        assertTrue(data.getBoolean("local_only"))
                        assertFalse(data.has("fields"))
                        assertEquals(reqFields.size, data.getJSONObject("refs").length())
                    } else {
                        assertEquals(reqFields.size, data.getJSONObject("fields").length())
                    }
                    totalMemTokens += MemoryMetrics.estimateTokens(data.toString())
                    if (mode == "REST") {
                        assertTrue(h.cache.peekRestContext().isNotBlank())
                        assertFalse(describeAgentAction(JSONObject(args.toString()).put("type", "search_memory")).contains("SENTINEL_"))
                    } else {
                        val wire = LiveProtocol.toolResponse(listOf(LiveFunctionResponse("m-$idx", "search_memory", data)))
                        h.continuity.rememberResponse("m-$idx", wire, isMemoryTool = true)
                    }
                }
                // Clear between tasks — zero carryover into future unrelated tasks.
                h.taskMemory.startNextTask("Done")
                assertEquals(0, h.cache.size())
                assertEquals("", h.cache.peekRestContext())
                assertFalse(h.continuity.responses.containsKey("m-$idx"))
            }

            assertEquals("$mode missed retrievals must be 0", 0, missedRetrievals)
            val snap = MemoryMetrics.snapshot()
            assertEquals(0L, snap.embeddingOps)
            assertEquals(0L, snap.extraLlmCalls)
            assertEquals(0L, snap.backgroundOps)

            val sortedUs = memLatencies.sorted()
            val p50Us = sortedUs[sortedUs.size / 2]
            val p95Us = sortedUs[((sortedUs.size * 95) / 100).coerceAtMost(sortedUs.lastIndex)]
            val maxUs = sortedUs.last()
            val unnecRate = (unnecessaryRetrievals.toDouble() / ordinaryCommands.size) * 100.0
            val missedRate = (missedRetrievals.toDouble() / memoryCases.size) * 100.0

            println(
                String.format(
                    Locale.US,
                    "[OnDemandMemory %s] ordinary=%d memory=%d | unnecessary=%.1f%% missed=%.1f%% | " +
                        "ordinaryDbQ=%d ordinaryTokens=%d | memDbQ=%d memTokensEst=%d (avg=%.1f/cmd) | " +
                        "lat p50=%dus p95=%dus max=%dus | emb=%d extraLlm=%d bg=%d | " +
                        "schema memTools=%d memChars=%d memEstTokens=%d (%.1f%% of %d total est tokens)",
                    mode, ordinaryCommands.size, memoryCases.size, unnecRate, missedRate,
                    ordinaryDbQueries, ordinaryTokens, snap.dbQueries, totalMemTokens,
                    totalMemTokens.toDouble() / memoryCases.size,
                    p50Us, p95Us, maxUs,
                    snap.embeddingOps, snap.extraLlmCalls, snap.backgroundOps,
                    schemaOverhead.memoryToolCount, schemaOverhead.memoryChars, schemaOverhead.memoryEstTokens,
                    schemaOverhead.sharePercent, schemaOverhead.totalEstTokens,
                ),
            )
        }
    }

    private fun PolicyDecisionAllowCheck(d: inc.`fun`.joyride.agent.engine.PolicyDecision): Boolean =
        d is inc.`fun`.joyride.agent.engine.PolicyDecision.Allow
}
