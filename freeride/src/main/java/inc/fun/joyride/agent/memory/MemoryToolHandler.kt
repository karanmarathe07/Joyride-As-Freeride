package inc.`fun`.joyride.agent.memory

import inc.`fun`.joyride.agent.engine.ActionResult
import inc.`fun`.joyride.agent.engine.ApprovedValues
import inc.`fun`.joyride.agent.engine.ForgetMemoryAction
import inc.`fun`.joyride.agent.engine.FormField
import inc.`fun`.joyride.agent.engine.SaveMemoryAction
import inc.`fun`.joyride.agent.engine.SearchMemoryAction
import inc.`fun`.joyride.agent.engine.UpdateMemoryAction
import org.json.JSONArray
import org.json.JSONObject

/**
 * Shared execution handler for all four on-demand memory tools across REST and Gemini Live.
 *
 * Never logs personal values and never attaches full screen dumps to memory tool results.
 */
class MemoryToolHandler(
    private val store: PersonalMemoryStore?,
    private val cache: TaskMemoryCache,
    private val approvedValues: ApprovedValues,
    private val onMemoryInvalidated: () -> Unit = {},
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    fun search(
        action: SearchMemoryAction,
        trustedObjective: String,
        formFields: List<FormField>,
    ): ActionResult {
        val started = clock()
        MemoryMetrics.onToolCall("search_memory")

        if (store == null) {
            return rejected("search_memory", "memory_unavailable", "Personal memory store is not enabled.", "store_unavailable", started)
        }

        val auth = MemoryAuthorization.authorizeSearch(
            trustedObjective = trustedObjective,
            query = action.query,
            requestedFields = action.requestedFields,
            purpose = action.purpose,
            formFields = formFields,
        )
        if (auth is MemoryAuthDecision.Reject) {
            return rejected("search_memory", auth.status, auth.reason, auth.reasonCode, started)
        }
        val allowed = auth as MemoryAuthDecision.AllowSearch
        MemoryMetrics.onAuthorized()

        val useLocalOnly = action.localOnly ?: allowed.preferLocalRef
        val found = LinkedHashMap<String, String>()
        val missing = ArrayList<String>()

        if (allowed.authorizedFields.isNotEmpty()) {
            val misses = ArrayList<String>()
            var hitCount = 0
            for (key in allowed.authorizedFields) {
                val cached = cache.get(key)
                if (cached != null) {
                    found[key] = cached
                    hitCount++
                } else {
                    misses += key
                }
            }
            if (hitCount > 0) MemoryMetrics.onCacheHit(hitCount)
            if (misses.isNotEmpty()) {
                MemoryMetrics.onDbQuery()
                val fetched = store.getFields(misses)
                for (key in misses) {
                    val v = fetched[key]
                    if (v != null) {
                        found[key] = v
                        cache.put(key, v, bindLocalRef = useLocalOnly, approvedValues = approvedValues)
                    } else {
                        missing += key
                    }
                }
            }
            // Ensure cache hits also get opaque refs when local_only is requested.
            if (useLocalOnly) {
                for ((k, v) in found) {
                    cache.put(k, v, bindLocalRef = true, approvedValues = approvedValues)
                }
            }
        } else {
            // Query-only fallback (strictly bounded, token-matched against field keys only).
            MemoryMetrics.onDbQuery()
            val fetched = store.search(allowed.sanitizedQuery, emptyList())
            for ((k, v) in fetched) {
                if (!MemoryAuthorization.isForbiddenSecretKey(k)) {
                    found[k] = v
                    cache.put(k, v, bindLocalRef = useLocalOnly, approvedValues = approvedValues)
                }
            }
        }

        val data = JSONObject()
        val payloadForTokens: String
        val localRefCount: Int
        if (useLocalOnly) {
            val refs = JSONObject()
            for (key in found.keys) {
                refs.put(key, TaskMemoryCache.refFor(key))
            }
            data.put("refs", refs)
            data.put("local_only", true)
            localRefCount = refs.length()
            payloadForTokens = refs.toString()
        } else {
            val fieldsObj = JSONObject()
            for ((k, v) in found) fieldsObj.put(k, v)
            data.put("fields", fieldsObj)
            localRefCount = 0
            payloadForTokens = fieldsObj.toString()
        }
        if (missing.isNotEmpty()) data.put("missing", JSONArray(missing))
        if (allowed.rejectedFields.isNotEmpty()) {
            data.put("rejected_count", allowed.rejectedFields.size)
        }
        data.put("found_count", found.size)

        val elapsed = (clock() - started).coerceAtLeast(0L)
        MemoryMetrics.onRetrieved(found.size, localRefCount, payloadForTokens)
        MemoryMetrics.onLatency(elapsed)

        if (found.isNotEmpty()) {
            cache.recordRestPayload(data)
        }

        val message = when {
            found.isEmpty() -> "No matching stored personal fields found."
            useLocalOnly -> "Bound ${found.size} field(s) to local value_ref handles for fill_field. Raw values stayed on-device."
            else -> "Retrieved ${found.size} requested field(s)."
        }
        val hint = if (useLocalOnly && found.isNotEmpty()) {
            "Pass each value_ref (for example ${TaskMemoryCache.refFor(found.keys.first())}) to fill_field instead of a raw value."
        } else if (found.isEmpty() && missing.isNotEmpty()) {
            "Ask the user for the missing detail instead of guessing."
        } else {
            ""
        }

        return ActionResult(
            success = true,
            action = "search_memory",
            status = if (found.isEmpty()) "not_found" else "retrieved",
            message = message,
            hint = hint,
            dispatched = false,
            screenChanged = false,
            verified = true,
            durationMs = elapsed,
            data = data,
        )
    }

    fun save(action: SaveMemoryAction, trustedObjective: String): ActionResult {
        val started = clock()
        MemoryMetrics.onToolCall("save_memory")
        if (store == null) {
            return rejected("save_memory", "memory_unavailable", "Personal memory store is not enabled.", "store_unavailable", started)
        }
        val auth = MemoryAuthorization.authorizeSave(trustedObjective, action.key, action.value)
        if (auth is MemoryAuthDecision.Reject) {
            return rejected("save_memory", auth.status, auth.reason, auth.reasonCode, started)
        }
        val key = (auth as MemoryAuthDecision.AllowWrite).normalizedKey
        MemoryMetrics.onAuthorized()
        MemoryMetrics.onDbWrite()
        return when (val res = store.save(key, action.value)) {
            is MemoryWriteResult.Ok -> {
                cache.put(res.key, action.value.trim(), bindLocalRef = false, approvedValues = approvedValues)
                val elapsed = (clock() - started).coerceAtLeast(0L)
                MemoryMetrics.onLatency(elapsed)
                val data = JSONObject().put("key", res.key).put("created", res.created).put("length", res.valueLength)
                ActionResult(
                    success = true,
                    action = "save_memory",
                    status = if (res.created) "saved" else "updated",
                    message = if (res.created) "Saved memory key ${res.key}." else "Updated memory key ${res.key}.",
                    dispatched = false,
                    screenChanged = false,
                    verified = true,
                    durationMs = elapsed,
                    data = data,
                )
            }
            is MemoryWriteResult.Invalid -> rejected("save_memory", res.status, res.message, res.status, started)
            is MemoryWriteResult.NotFound -> rejected("save_memory", "not_found", "Memory key ${res.key} was not found.", "not_found", started)
        }
    }

    fun update(action: UpdateMemoryAction, trustedObjective: String): ActionResult {
        val started = clock()
        MemoryMetrics.onToolCall("update_memory")
        if (store == null) {
            return rejected("update_memory", "memory_unavailable", "Personal memory store is not enabled.", "store_unavailable", started)
        }
        val auth = MemoryAuthorization.authorizeUpdate(trustedObjective, action.key, action.value)
        if (auth is MemoryAuthDecision.Reject) {
            return rejected("update_memory", auth.status, auth.reason, auth.reasonCode, started)
        }
        val key = (auth as MemoryAuthDecision.AllowWrite).normalizedKey
        MemoryMetrics.onAuthorized()
        MemoryMetrics.onDbWrite()
        return when (val res = store.update(key, action.value)) {
            is MemoryWriteResult.Ok -> {
                cache.remove(res.key, approvedValues)
                cache.put(res.key, action.value.trim(), bindLocalRef = false, approvedValues = approvedValues)
                onMemoryInvalidated()
                val elapsed = (clock() - started).coerceAtLeast(0L)
                MemoryMetrics.onLatency(elapsed)
                val data = JSONObject().put("key", res.key).put("updated", true).put("length", res.valueLength)
                ActionResult(
                    success = true,
                    action = "update_memory",
                    status = "updated",
                    message = "Updated memory key ${res.key}.",
                    dispatched = false,
                    screenChanged = false,
                    verified = true,
                    durationMs = elapsed,
                    data = data,
                )
            }
            is MemoryWriteResult.NotFound -> rejected("update_memory", "not_found", "Memory key ${res.key} does not exist yet. Use save_memory to create it.", "not_found", started)
            is MemoryWriteResult.Invalid -> rejected("update_memory", res.status, res.message, res.status, started)
        }
    }

    fun forget(action: ForgetMemoryAction, trustedObjective: String): ActionResult {
        val started = clock()
        MemoryMetrics.onToolCall("forget_memory")
        if (store == null) {
            return rejected("forget_memory", "memory_unavailable", "Personal memory store is not enabled.", "store_unavailable", started)
        }
        val auth = MemoryAuthorization.authorizeForget(trustedObjective, action.key)
        if (auth is MemoryAuthDecision.Reject) {
            return rejected("forget_memory", auth.status, auth.reason, auth.reasonCode, started)
        }
        val key = (auth as MemoryAuthDecision.AllowWrite).normalizedKey
        MemoryMetrics.onAuthorized()
        MemoryMetrics.onDbWrite()
        return when (val res = store.forget(key)) {
            is MemoryWriteResult.Ok -> {
                cache.remove(res.key, approvedValues)
                cache.clear(approvedValues)
                onMemoryInvalidated()
                val elapsed = (clock() - started).coerceAtLeast(0L)
                MemoryMetrics.onLatency(elapsed)
                val data = JSONObject().put("key", res.key).put("deleted", true)
                ActionResult(
                    success = true,
                    action = "forget_memory",
                    status = "forgotten",
                    message = "Forgot memory key ${res.key}.",
                    dispatched = false,
                    screenChanged = false,
                    verified = true,
                    durationMs = elapsed,
                    data = data,
                )
            }
            is MemoryWriteResult.NotFound -> rejected("forget_memory", "not_found", "Memory key ${res.key} was not stored.", "not_found", started)
            is MemoryWriteResult.Invalid -> rejected("forget_memory", res.status, res.message, res.status, started)
        }
    }

    private fun rejected(
        actionName: String,
        status: String,
        message: String,
        reasonCode: String,
        started: Long,
    ): ActionResult {
        MemoryMetrics.onRejected(reasonCode)
        val elapsed = (clock() - started).coerceAtLeast(0L)
        MemoryMetrics.onLatency(elapsed)
        return ActionResult(
            success = false,
            action = actionName,
            status = status,
            message = message,
            dispatched = false,
            screenChanged = false,
            verified = false,
            durationMs = elapsed,
            hint = "Proceed without stored personal memory or ask the user directly.",
        )
    }
}
