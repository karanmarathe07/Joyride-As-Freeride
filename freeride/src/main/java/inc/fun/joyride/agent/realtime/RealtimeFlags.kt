package inc.`fun`.joyride.agent.realtime

import android.content.Context

/**
 * Feature flags for the realtime incremental pipeline. All default to ON; they can be flipped
 * without a rebuild for regression testing (debug builds: `adb shell run-as <pkg>`).
 */
object RealtimeFlags {
    private const val PREFS = "realtime_flags"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun incrementalSpeech(context: Context): Boolean =
        prefs(context).getBoolean("incremental_speech", true)

    fun localFastPath(context: Context): Boolean =
        prefs(context).getBoolean("local_fast_path", true)

    fun speculativePreparation(context: Context): Boolean =
        prefs(context).getBoolean("speculative_preparation", true)

    fun twoTierDelegation(context: Context): Boolean =
        prefs(context).getBoolean("two_tier_delegation", true)

    fun set(context: Context, key: String, value: Boolean) {
        val k = when (key) {
            "incremental_speech", "local_fast_path", "speculative_preparation", "two_tier_delegation" -> key
            else -> return
        }
        prefs(context).edit().putBoolean(k, value).apply()
    }
}
