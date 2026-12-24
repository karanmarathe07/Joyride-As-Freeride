package inc.`fun`.joyride.agent

import android.content.Context
import inc.`fun`.joyride.wake.WakeNames

data class Provider(
    val id: String,
    val label: String,
    val defaultModel: String,
    val models: List<String>,
    val keyUrl: String,
    val keyHint: String,
)

object Providers {
    const val GEMINI_LIVE_ID = "gemini_live"
    val GEMINI = Provider(
        "gemini", "Google Gemini", "gemini-3.8-flash",
        listOf("gemini-3.8-flash", "gemini-3.5-flash-lite", "gemini-4-hydrogen", "gemini-3.6-flash"),
        "https://aistudio.google.com/apikey", "Paste your Gemini API key",
    )
    val GEMINI_LIVE = Provider(
        GEMINI_LIVE_ID, "Google Gemini Live (streaming)", "gemini-3.1-flash-live-preview",
        listOf("gemini-3.1-flash-live-preview", "gemini-4-live", "gemini-live-1", "gemini-live-duplex-1"),
        "https://aistudio.google.com/apikey", "Paste your Gemini API key",
    )
    val OPENROUTER = Provider(
        "openrouter", "OpenRouter (free models)", "google/gemma-4-31b-it:free",
        listOf("google/gemma-4-31b-it:free", "nvidia/nemotron-3.5-super-vl:free", "z-ai/glm-5.3:free", "openrouter/free"),
        "https://openrouter.ai/keys", "Paste your OpenRouter API key",
    )
    val GROQ = Provider(
        "groq", "Groq", "qwen/qwen3.8-27b",
        listOf("qwen/qwen3.8-27b", "openai/gpt-oss-120b", "openai/gpt-oss-20b"),
        "https://console.groq.com/keys", "Paste your Groq API key",
    )
    val all = listOf(GEMINI, GEMINI_LIVE, OPENROUTER, GROQ)
    fun byId(id: String?): Provider = all.firstOrNull { it.id == id } ?: GEMINI

    /** Live-only Gemini models (for example gemini-4-live) work only over the Live WebSocket. */
    fun isLiveModel(model: String): Boolean {
        val name = model.trim().lowercase()
        return name.endsWith("-live") || name.contains("-live-")
    }

    /** True when the chosen provider and model must use the Gemini Live WebSocket engine. */
    fun usesGeminiLive(context: Context): Boolean {
        val p = AgentSettings.provider(context)
        if (p.id == GEMINI_LIVE_ID) return true
        return p.id == "gemini" && isLiveModel(AgentSettings.model(context, p.id))
    }

    /** Live models with tight free-tier limits use the slim prompt and compact tool catalog. */
    fun isFreeTierModel(model: String): Boolean {
        val name = model.trim().lowercase().removePrefix("models/")
        if (name.contains("free")) return true
        if (name == "gemini-4-live" || name.contains("duplex")) return true
        return Regex("(^|[-_/])live-1($|[-_])").containsMatchIn(name)
    }
}

/** Settings are stored in the app's private preferences only. Keys are never logged. */
object AgentSettings {
    private const val PREFS = "settings"
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun provider(context: Context): Provider = Providers.byId(prefs(context).getString("provider", null))
    fun setProvider(context: Context, id: String) =
        prefs(context).edit().putString("provider", id).apply()

    fun apiKey(context: Context, providerId: String): String {
        val own = prefs(context).getString("key_$providerId", "").orEmpty().trim()
        if (own.isNotBlank()) return own
        // Gemini Live uses the same Google AI key as the Gemini REST provider.
        if (providerId == Providers.GEMINI_LIVE_ID)
            return prefs(context).getString("key_gemini", "").orEmpty().trim()
        return ""
    }
    fun setApiKey(context: Context, providerId: String, value: String) =
        prefs(context).edit().putString("key_$providerId", value.trim()).apply()

    fun model(context: Context, providerId: String): String {
        val saved = prefs(context).getString("model_$providerId", "").orEmpty().trim()
        return saved.ifBlank { Providers.byId(providerId).defaultModel }
    }
    fun setModel(context: Context, providerId: String, value: String) =
        prefs(context).edit().putString("model_$providerId", value.trim()).apply()

    /** Explicitly saved model ID only; blank when the provider default is in use. */
    fun savedModel(context: Context, providerId: String): String =
        prefs(context).getString("model_$providerId", "").orEmpty().trim()

    fun answerOnly(context: Context): Boolean = prefs(context).getBoolean("answer_only", false)
    fun setAnswerOnly(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("answer_only", value).apply()

    fun autoAnnotate(context: Context): Boolean = prefs(context).getBoolean("auto_annotate", true)
    fun setAutoAnnotate(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("auto_annotate", value).apply()

    val drawingColors = listOf("blue", "cyan", "green", "yellow", "orange", "red", "white")
    val drawingWidths = listOf(3, 5, 7, 9, 12)
    val drawingSpeeds = listOf(50, 75, 100, 150, 200)
    val annotationDurations = listOf(4, 6, 8, 10, 15, 30)

    fun drawingColor(context: Context): String =
        prefs(context).getString("draw_color", "blue")?.takeIf { it in drawingColors } ?: "blue"
    fun setDrawingColor(context: Context, value: String) {
        require(value in drawingColors)
        prefs(context).edit().putString("draw_color", value).apply()
    }

    fun drawingWidth(context: Context): Int =
        prefs(context).getInt("draw_width", 6).takeIf { it in drawingWidths } ?: 6
    fun setDrawingWidth(context: Context, value: Int) {
        require(value in drawingWidths)
        prefs(context).edit().putInt("draw_width", value).apply()
    }

    fun drawingSpeed(context: Context): Int =
        prefs(context).getInt("draw_speed", 100).takeIf { it in drawingSpeeds } ?: 100
    fun setDrawingSpeed(context: Context, value: Int) {
        require(value in drawingSpeeds)
        prefs(context).edit().putInt("draw_speed", value).apply()
    }

    fun annotationDurationSeconds(context: Context): Int =
        prefs(context).getInt("draw_duration", 10).takeIf { it in annotationDurations } ?: 10
    fun setAnnotationDurationSeconds(context: Context, value: Int) {
        require(value in annotationDurations)
        prefs(context).edit().putInt("draw_duration", value).apply()
    }
    fun annotationDurationMs(context: Context): Long = annotationDurationSeconds(context) * 1000L

    val sessionDurations = listOf(3, 5, 10, 20, 30, 60)

    fun sessionMinutes(context: Context): Int =
        prefs(context).getInt("session_minutes", 10).takeIf { it in sessionDurations } ?: 10

    fun setSessionMinutes(context: Context, minutes: Int) {
        require(minutes in sessionDurations)
        prefs(context).edit().putInt("session_minutes", minutes).apply()
    }

    fun assistantName(context: Context): String =
        prefs(context).getString("assistant_name", null)?.takeIf(WakeNames::valid) ?: WakeNames.DEFAULT

    fun setAssistantName(context: Context, name: String) {
        require(WakeNames.valid(name))
        prefs(context).edit().putString("assistant_name", name).apply()
    }

    val wakeSensitivities = listOf("low", "normal", "high")

    fun wakeSensitivity(context: Context): String =
        prefs(context).getString("wake_sensitivity", "normal")?.takeIf { it in wakeSensitivities } ?: "normal"

    fun setWakeSensitivity(context: Context, value: String) {
        require(value in wakeSensitivities)
        prefs(context).edit().putString("wake_sensitivity", value).apply()
    }

    fun wakeAckSound(context: Context): Boolean = prefs(context).getBoolean("wake_ack_sound", true)
    fun setWakeAckSound(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("wake_ack_sound", value).apply()

    fun wakeReturn(context: Context): Boolean = prefs(context).getBoolean("wake_return", true)
    fun setWakeReturn(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("wake_return", value).apply()

    /** Master switch for on-demand personal memory tools. Does not load any stored memories. */
    fun memoryEnabled(context: Context): Boolean = prefs(context).getBoolean("memory_enabled", true)
    fun setMemoryEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("memory_enabled", value).apply()

    /** One-shot flag to start the next session without personal memory access. */
    fun tempNoMemory(context: Context): Boolean = prefs(context).getBoolean("memory_temp_off", false)
    fun setTempNoMemory(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("memory_temp_off", value).apply()

    /** Consumes the one-shot temporary-no-memory flag when a session begins. */
    fun consumeTempNoMemory(context: Context): Boolean {
        val active = tempNoMemory(context)
        if (active) setTempNoMemory(context, false)
        return active
    }

    /** Optional Tier-2 free reasoning helper (text-only REST fallback for planning/answers). */
    fun delegationEnabled(context: Context): Boolean = prefs(context).getBoolean("delegation_enabled", true)
    fun setDelegationEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("delegation_enabled", value).apply()

    val delegationProviders = listOf("auto", "gemini", "groq", "openrouter")

    fun delegationProvider(context: Context): String =
        prefs(context).getString("delegation_provider", "auto")?.takeIf { it in delegationProviders } ?: "auto"

    fun setDelegationProvider(context: Context, value: String) {
        if (value in delegationProviders) prefs(context).edit().putString("delegation_provider", value).apply()
    }

    fun problem(context: Context): String? {
        val p = provider(context)
        if (apiKey(context, p.id).isBlank()) return "Add your ${p.label} API key in Model settings."
        return null
    }
}
