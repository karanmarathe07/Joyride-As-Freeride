package inc.`fun`.joyride.wake

import android.content.Context
import inc.`fun`.joyride.BuildConfig
import inc.`fun`.joyride.R
import java.io.IOException

/** Local-only wake-word configuration. The AccessKey is never logged or persisted. */
internal object WakeConfig {
    const val MODEL_ASSET = "wake/hey_joyride_android.ppn"
    const val SENSITIVITY = 0.5f

    fun accessKey(): String = BuildConfig.PICOVOICE_ACCESS_KEY

    fun modelPresent(context: Context): Boolean = try {
        context.assets.open(MODEL_ASSET).use { true }
    } catch (_: IOException) {
        false
    }

    /** Returns an actionable message when the local key or Android model is missing. */
    fun problem(context: Context): String? = when {
        accessKey().isBlank() -> context.getString(R.string.wake_setup_key)
        !modelPresent(context) -> context.getString(R.string.wake_setup_model)
        else -> null
    }
}
