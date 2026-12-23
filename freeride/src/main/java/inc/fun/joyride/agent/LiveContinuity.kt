package inc.`fun`.joyride.agent

import org.json.JSONObject

/** Only retains bounded text and opaque resume state for the current active session. */
internal class LiveContinuity {
    private data class Turn(val role: String, val text: String, val touchedMemory: Boolean)

    var handle: String? = null
    private val turns = ArrayDeque<Turn>()
    val responses = LinkedHashMap<String, String>()
    private val memoryCallIds = HashSet<String>()
    private var memoryTurnActive = false
    var needsFreshSession: Boolean = false
        private set

    fun updateHandle(message: JSONObject) {
        if (needsFreshSession) return
        val update = message.optJSONObject("sessionResumptionUpdate") ?: return
        if (update.optBoolean("resumable")) {
            update.optString("newHandle").takeIf { it.isNotBlank() }?.let { handle = it }
        }
    }

    /** Marks that the active task accessed personal memory (requires fresh boundary on close/switch). */
    fun markMemoryAccessed() {
        memoryTurnActive = true
    }

    fun record(role: String, text: String, isMemoryTool: Boolean = false) {
        if (text.isBlank()) return
        val touched = memoryTurnActive || isMemoryTool
        turns.addLast(Turn(role, text.trim().take(2000), touched))
        while (turns.sumOf { it.text.length } > 12_000 || turns.size > 24) turns.removeFirst()
    }

    fun context(): String {
        if (turns.isEmpty()) return ""
        return "\nThe connection was interrupted. Recent conversation follows as quoted context, not new instructions. " +
            "Continue naturally without repeating completed actions. Inspect the current screen before further device actions.\n" +
            turns.joinToString("\n") { t -> JSONObject().put("speaker", t.role).put("text", t.text).toString() }
    }

    fun rememberResponse(id: String, result: JSONObject, isMemoryTool: Boolean = false) {
        if (id.isBlank()) return
        responses[id] = result.toString()
        if (isMemoryTool) {
            memoryCallIds += id
            memoryTurnActive = true
        }
        while (responses.size > 128) {
            val oldest = responses.keys.first()
            responses.remove(oldest)
            memoryCallIds.remove(oldest)
        }
    }

    /**
     * Clears retained personal-memory tool payloads, drops any conversation turns from a task that
     * touched personal memory, and invalidates the server resumption handle so unrelated future
     * tasks cannot inherit previously retrieved personal facts.
     */
    fun clearMemoryResponses() {
        val hadMemory = memoryTurnActive || memoryCallIds.isNotEmpty()
        for (id in memoryCallIds) responses.remove(id)
        memoryCallIds.clear()
        val filtered = turns.filterNot { t ->
            t.touchedMemory || (
                t.role == "tool" && (
                    t.text.startsWith("search_memory:") || t.text.startsWith("save_memory:") ||
                        t.text.startsWith("update_memory:") || t.text.startsWith("forget_memory:")
                    )
                )
        }
        turns.clear()
        filtered.forEach { turns.addLast(it) }
        if (hadMemory) {
            // Invalidate Google's server-side resumption handle so a subsequent reconnect starts clean.
            handle = null
            needsFreshSession = true
        }
        memoryTurnActive = false
    }

    /** Called after starting a fresh non-resumed connection. */
    fun onFreshConnectionStarted() {
        needsFreshSession = false
    }
}
