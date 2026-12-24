package inc.`fun`.joyride.agent.delegation

data class DelegationTarget(
    val providerId: String,
    val label: String,
    val model: String,
    val apiKey: String,
    val maxOutputTokens: Int = 600,
) {
    override fun toString(): String = "DelegationTarget($providerId, $model)"
}

/**
 * Pure planning logic for the free Tier-2 fallback chain: Gemini REST -> Groq -> OpenRouter.
 * Only saved keys are used; Live-only models and the OpenRouter auto-router are never called.
 */
object DelegationPlanner {
    const val AUTO = "auto"
    // Low-latency free model: on-device probes showed gemini-3.5-flash-lite answering in ~0.6 s
    // warm while gemini-3.8-flash repeatedly hit 503/timeouts under free-tier load.
    const val DEFAULT_GEMINI_MODEL = "gemini-3.5-flash-lite"
    const val DEFAULT_GROQ_MODEL = "qwen/qwen3.8-27b"
    const val DEFAULT_OPENROUTER_MODEL = "google/gemma-4-31b-it:free"
    val order: List<String> = listOf("gemini", "groq", "openrouter")
    private val labels = mapOf(
        "gemini" to "Google Gemini",
        "groq" to "Groq",
        "openrouter" to "OpenRouter",
    )

    fun normalizeProvider(id: String?): String? {
        val p = id?.trim()?.lowercase().orEmpty()
        return when (p) {
            "gemini", "gemini_live", "google" -> "gemini"
            else -> p.takeIf { it in order }
        }
    }

    fun isLiveModel(model: String): Boolean {
        val name = model.trim().lowercase()
        return name.endsWith("-live") || name.contains("-live-")
    }

    fun restModel(providerId: String, saved: String?): String {
        val id = normalizeProvider(providerId) ?: return saved?.trim().orEmpty()
        val trimmed = saved?.trim().orEmpty()
        return when (id) {
            "gemini" -> if (trimmed.isEmpty() || isLiveModel(trimmed)) DEFAULT_GEMINI_MODEL else trimmed
            "groq" -> trimmed.ifEmpty { DEFAULT_GROQ_MODEL }
            "openrouter" -> {
                val lower = trimmed.lowercase()
                if (trimmed.isEmpty() || lower == "openrouter/free" || !lower.endsWith(":free")) {
                    DEFAULT_OPENROUTER_MODEL
                } else {
                    trimmed
                }
            }
            else -> trimmed
        }
    }

    fun chain(
        keys: Map<String, String>,
        models: Map<String, String>,
        preferred: String? = AUTO,
    ): List<DelegationTarget> {
        val pref = normalizeProvider(preferred)
        val ordered = if (pref != null) listOf(pref) + this.order.filter { it != pref } else this.order
        val out = ArrayList<DelegationTarget>(ordered.size)
        for (id in ordered) {
            val own = keys[id]?.trim().orEmpty()
            // Gemini Live and Gemini REST share one Google AI key; a blank REST key falls back.
            val key = own.ifEmpty { if (id == "gemini") keys["gemini_live"]?.trim().orEmpty() else "" }
            if (key.isEmpty()) continue
            val model = restModel(id, models[id])
            if (model.isEmpty()) continue
            out += DelegationTarget(
                providerId = id,
                label = labels[id] ?: id,
                model = model,
                apiKey = key,
            )
        }
        return out
    }
}
