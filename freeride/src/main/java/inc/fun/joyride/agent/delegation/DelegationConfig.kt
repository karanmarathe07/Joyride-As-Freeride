package inc.`fun`.joyride.agent.delegation

import android.content.Context
import inc.`fun`.joyride.agent.AgentSettings
import inc.`fun`.joyride.agent.Providers
import inc.`fun`.joyride.agent.realtime.RealtimeFlags

/** Resolves the free Tier-2 provider chain from on-device settings. */
internal object DelegationConfig {
    fun enabled(context: Context): Boolean =
        RealtimeFlags.twoTierDelegation(context) && AgentSettings.delegationEnabled(context)

    fun chain(context: Context): List<DelegationTarget> {
        val geminiKey = AgentSettings.apiKey(context, Providers.GEMINI.id).ifBlank {
            AgentSettings.apiKey(context, Providers.GEMINI_LIVE_ID)
        }
        val keys = mapOf(
            Providers.GEMINI.id to geminiKey,
            Providers.GROQ.id to AgentSettings.apiKey(context, Providers.GROQ.id),
            Providers.OPENROUTER.id to AgentSettings.apiKey(context, Providers.OPENROUTER.id),
        )
        // Use explicitly saved models only so the Tier-2 Gemini default stays the low-latency
        // lite model even when the REST agent's provider default is a heavier model.
        val models = mapOf(
            Providers.GEMINI.id to AgentSettings.savedModel(context, Providers.GEMINI.id),
            Providers.GROQ.id to AgentSettings.savedModel(context, Providers.GROQ.id),
            Providers.OPENROUTER.id to AgentSettings.savedModel(context, Providers.OPENROUTER.id),
        )
        return DelegationPlanner.chain(keys, models, AgentSettings.delegationProvider(context))
    }
}
