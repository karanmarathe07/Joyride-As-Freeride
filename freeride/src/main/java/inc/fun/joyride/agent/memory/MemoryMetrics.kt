package inc.`fun`.joyride.agent.memory

import inc.`fun`.joyride.agent.engine.ApprovedValues
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Value-free instrumentation for strict on-demand personal memory.
 *
 * Records operation counts, retrieval latency percentiles, token overhead estimates and tool
 * schema overhead without ever logging or storing personal memory values.
 */
object MemoryMetrics {
    private const val CAPACITY = 256

    private class Ring(private val capacity: Int = CAPACITY) {
        private val values = ArrayDeque<Long>(capacity)
        fun add(value: Long) {
            if (values.size >= capacity) values.removeFirst()
            values.addLast(value.coerceAtLeast(0))
        }
        fun percentile(p: Double): Long {
            if (values.isEmpty()) return 0L
            val sorted = values.sorted()
            val rank = kotlin.math.ceil(p * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }
        fun max(): Long = values.maxOrNull() ?: 0L
        fun clear() = values.clear()
    }

    data class SchemaOverhead(
        val memoryToolCount: Int,
        val memoryChars: Int,
        val memoryBytes: Int,
        val memoryEstTokens: Int,
        val totalToolCount: Int,
        val totalChars: Int,
        val totalBytes: Int,
        val totalEstTokens: Int,
    ) {
        val sharePercent: Double
            get() = if (totalChars == 0) 0.0 else (memoryChars.toDouble() / totalChars.toDouble()) * 100.0
    }

    data class Snapshot(
        val toolCalls: Long = 0,
        val searchCalls: Long = 0,
        val saveCalls: Long = 0,
        val updateCalls: Long = 0,
        val forgetCalls: Long = 0,
        val authorizedCalls: Long = 0,
        val rejectedCalls: Long = 0,
        val dbQueries: Long = 0,
        val dbWrites: Long = 0,
        val cacheHits: Long = 0,
        val cacheClears: Long = 0,
        val retrievedFields: Long = 0,
        val localRefFields: Long = 0,
        val retrievedTokensEst: Long = 0,
        val embeddingOps: Long = 0,
        val extraLlmCalls: Long = 0,
        val backgroundOps: Long = 0,
        val latencyP50Ms: Long = 0,
        val latencyP95Ms: Long = 0,
        val latencyMaxMs: Long = 0,
        val rejectionCodes: Map<String, Long> = emptyMap(),
    ) {
        fun summary(): String = String.format(
            Locale.US,
            "memory tools=%d (search=%d save=%d update=%d forget=%d) auth=%d rej=%d | " +
                "dbQ=%d dbW=%d cacheHits=%d cacheClears=%d | fields=%d localRefs=%d tokensEst=%d | " +
                "emb=%d llm=%d bg=%d | lat p50=%dms p95=%dms max=%dms",
            toolCalls, searchCalls, saveCalls, updateCalls, forgetCalls, authorizedCalls, rejectedCalls,
            dbQueries, dbWrites, cacheHits, cacheClears, retrievedFields, localRefFields, retrievedTokensEst,
            embeddingOps, extraLlmCalls, backgroundOps, latencyP50Ms, latencyP95Ms, latencyMaxMs,
        )
    }

    private val lock = Any()
    private val latencies = Ring()
    private val rejectionCodes = LinkedHashMap<String, Long>()
    private var toolCalls = 0L
    private var searchCalls = 0L
    private var saveCalls = 0L
    private var updateCalls = 0L
    private var forgetCalls = 0L
    private var authorizedCalls = 0L
    private var rejectedCalls = 0L
    private var dbQueries = 0L
    private var dbWrites = 0L
    private var cacheHits = 0L
    private var cacheClears = 0L
    private var retrievedFields = 0L
    private var localRefFields = 0L
    private var retrievedTokensEst = 0L

    fun estimateTokens(text: String): Int =
        if (text.isEmpty()) 0 else kotlin.math.ceil(text.length / 4.0).toInt()

    fun measureToolSchemaOverhead(declarations: JSONArray, memoryToolNames: Set<String>): SchemaOverhead {
        var memCount = 0
        var memChars = 0
        var memBytes = 0
        var totalChars = 0
        var totalBytes = 0
        for (i in 0 until declarations.length()) {
            val d = declarations.optJSONObject(i) ?: continue
            val raw = d.toString()
            val c = raw.length
            val b = raw.toByteArray(Charsets.UTF_8).size
            totalChars += c
            totalBytes += b
            if (d.optString("name") in memoryToolNames) {
                memCount++
                memChars += c
                memBytes += b
            }
        }
        return SchemaOverhead(
            memoryToolCount = memCount,
            memoryChars = memChars,
            memoryBytes = memBytes,
            memoryEstTokens = kotlin.math.ceil(memChars / 4.0).toInt(),
            totalToolCount = declarations.length(),
            totalChars = totalChars,
            totalBytes = totalBytes,
            totalEstTokens = kotlin.math.ceil(totalChars / 4.0).toInt(),
        )
    }

    fun reset() = synchronized(lock) {
        latencies.clear()
        rejectionCodes.clear()
        toolCalls = 0; searchCalls = 0; saveCalls = 0; updateCalls = 0; forgetCalls = 0
        authorizedCalls = 0; rejectedCalls = 0; dbQueries = 0; dbWrites = 0
        cacheHits = 0; cacheClears = 0; retrievedFields = 0; localRefFields = 0; retrievedTokensEst = 0
    }

    fun onToolCall(kind: String) = synchronized(lock) {
        toolCalls++
        when (kind) {
            "search_memory" -> searchCalls++
            "save_memory" -> saveCalls++
            "update_memory" -> updateCalls++
            "forget_memory" -> forgetCalls++
        }
    }

    fun onAuthorized() = synchronized(lock) { authorizedCalls++ }

    fun onRejected(reasonCode: String) = synchronized(lock) {
        rejectedCalls++
        if (reasonCode.isNotBlank()) {
            rejectionCodes[reasonCode] = (rejectionCodes[reasonCode] ?: 0L) + 1L
        }
    }

    fun onDbQuery() = synchronized(lock) { dbQueries++ }
    fun onDbWrite() = synchronized(lock) { dbWrites++ }
    fun onCacheHit(count: Int = 1) = synchronized(lock) { cacheHits += count.coerceAtLeast(0) }
    fun onCacheClear() = synchronized(lock) { cacheClears++ }

    fun onRetrieved(fieldCount: Int, localRefCount: Int, payloadTextForTokenEstimate: String) = synchronized(lock) {
        retrievedFields += fieldCount.coerceAtLeast(0)
        localRefFields += localRefCount.coerceAtLeast(0)
        retrievedTokensEst += estimateTokens(payloadTextForTokenEstimate)
    }

    fun onLatency(ms: Long) = synchronized(lock) { latencies.add(ms) }

    fun snapshot(): Snapshot = synchronized(lock) {
        Snapshot(
            toolCalls = toolCalls,
            searchCalls = searchCalls,
            saveCalls = saveCalls,
            updateCalls = updateCalls,
            forgetCalls = forgetCalls,
            authorizedCalls = authorizedCalls,
            rejectedCalls = rejectedCalls,
            dbQueries = dbQueries,
            dbWrites = dbWrites,
            cacheHits = cacheHits,
            cacheClears = cacheClears,
            retrievedFields = retrievedFields,
            localRefFields = localRefFields,
            retrievedTokensEst = retrievedTokensEst,
            embeddingOps = 0L,
            extraLlmCalls = 0L,
            backgroundOps = 0L,
            latencyP50Ms = latencies.percentile(0.50),
            latencyP95Ms = latencies.percentile(0.95),
            latencyMaxMs = latencies.max(),
            rejectionCodes = LinkedHashMap(rejectionCodes),
        )
    }

    fun summaryLine(): String = snapshot().summary()
}

/**
 * Ephemeral, task-scoped memory cache.
 *
 * - Reuses already retrieved values inside the active task (preventing duplicate DB reads).
 * - Binds form-fill fields to opaque `mem:<key>` references in [ApprovedValues] so raw values
 *   stay local without being exposed to the model.
 * - Cleared on task completion, cancellation, deletion, objective change, and session close.
 */
class TaskMemoryCache {
    companion object {
        const val REF_PREFIX = "mem:"

        fun refFor(key: String): String = REF_PREFIX + MemoryKeys.normalize(key)

        /**
         * Distinguishes streaming partial transcripts of the same utterance ("What is" -> "What is
         * my college name?") from an unrelated new objective ("Open Maps").
         */
        fun isNewObjective(previous: String, next: String): Boolean {
            val prev = normalizeForComparison(previous)
            val curr = normalizeForComparison(next)
            if (prev.isEmpty() || curr.isEmpty() || prev == curr) return false
            // Streaming prefix extension or minor trimming of the same utterance.
            if (curr.startsWith(prev) || prev.startsWith(curr)) return false
            val prevTokens = prev.split(' ').filter { it.length >= 3 }.toSet()
            val currTokens = curr.split(' ').filter { it.length >= 3 }.toSet()
            if (prevTokens.isEmpty() || currTokens.isEmpty()) return true
            val overlap = prevTokens.intersect(currTokens).size.toDouble() / minOf(prevTokens.size, currTokens.size).toDouble()
            return overlap < 0.5
        }

        private fun normalizeForComparison(text: String): String =
            text.lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
    }

    private val lock = Any()
    private val values = LinkedHashMap<String, String>()
    private val boundRefs = LinkedHashSet<String>()
    private val localOnlyVals = LinkedHashSet<String>()
    private val restResults = ArrayList<JSONObject>()

    /** True if any personal memory value was accessed during the current task. */
    fun hasTaskActivity(): Boolean = synchronized(lock) {
        values.isNotEmpty() || boundRefs.isNotEmpty() || restResults.isNotEmpty()
    }

    /** Active local-only values bound to `mem:*` refs so outgoing snapshots/frames can mask them. */
    fun localOnlyValues(): Set<String> = synchronized(lock) {
        if (localOnlyVals.isEmpty()) emptySet() else LinkedHashSet(localOnlyVals)
    }

    /** All values retrieved during the current task (for local log/error redaction only). */
    fun activeValuesForRedaction(): Set<String> = synchronized(lock) {
        if (values.isEmpty()) emptySet() else LinkedHashSet(values.values)
    }

    fun get(rawKey: String): String? = synchronized(lock) {
        values[MemoryKeys.normalize(rawKey)]
    }

    fun has(rawKey: String): Boolean = synchronized(lock) {
        values.containsKey(MemoryKeys.normalize(rawKey))
    }

    fun size(): Int = synchronized(lock) { values.size }

    fun put(
        rawKey: String,
        value: String,
        bindLocalRef: Boolean,
        approvedValues: ApprovedValues?,
    ): String? = synchronized(lock) {
        val key = MemoryKeys.normalize(rawKey)
        if (!MemoryKeys.isValid(key)) return null
        values[key] = value
        if (bindLocalRef && approvedValues != null) {
            val ref = refFor(key)
            approvedValues.register(ref, value)
            boundRefs += ref
            if (value.trim().length >= 3) localOnlyVals += value.trim()
            return ref
        }
        return null
    }

    fun remove(rawKey: String, approvedValues: ApprovedValues?) = synchronized(lock) {
        val key = MemoryKeys.normalize(rawKey)
        val removed = values.remove(key)
        if (removed != null) localOnlyVals.remove(removed.trim())
        val ref = refFor(key)
        boundRefs.remove(ref)
        approvedValues?.remove(ref)
        // Drop any pending REST result referencing the forgotten/updated key.
        restResults.removeAll { obj ->
            obj.optJSONObject("fields")?.has(key) == true || obj.optJSONObject("refs")?.has(key) == true
        }
    }

    fun recordRestPayload(payload: JSONObject) = synchronized(lock) {
        restResults += JSONObject(payload.toString())
        while (restResults.size > 6) restResults.removeAt(0)
    }

    /**
     * Returns formatted task-scoped memory results for the next REST turn, or empty string when
     * no memory tool was used in the current task (0 tokens overhead on ordinary commands).
     */
    fun peekRestContext(): String = synchronized(lock) {
        if (restResults.isEmpty()) return ""
        val arr = JSONArray()
        for (o in restResults) arr.put(o)
        return arr.toString()
    }

    fun clear(approvedValues: ApprovedValues? = null) = synchronized(lock) {
        val hadState = values.isNotEmpty() || boundRefs.isNotEmpty() || localOnlyVals.isNotEmpty() || restResults.isNotEmpty()
        values.clear()
        localOnlyVals.clear()
        for (ref in boundRefs) approvedValues?.remove(ref)
        approvedValues?.removeByPrefix(REF_PREFIX)
        boundRefs.clear()
        restResults.clear()
        if (hadState) MemoryMetrics.onCacheClear()
    }
}
