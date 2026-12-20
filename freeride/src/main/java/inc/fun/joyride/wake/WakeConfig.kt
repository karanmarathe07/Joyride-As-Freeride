package inc.`fun`.joyride.wake

import android.content.Context
import inc.`fun`.joyride.BuildConfig
import inc.`fun`.joyride.R
import java.io.File
import java.io.IOException

/** Wake-word configuration. The AccessKey is never logged. */
internal object WakeConfig {
    const val MODEL_ASSET = "wake/hey_joyride_android.ppn"
    private const val MODEL_FILE = "hey_joyride_android.ppn"
    const val SENSITIVITY = 0.5f

    /** Key from the in-app wake settings, or the local build key as a fallback. */
    fun accessKey(context: Context): String {
        val saved = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString("picovoice_key", "").orEmpty().trim()
        return saved.ifBlank { BuildConfig.PICOVOICE_ACCESS_KEY.trim() }
    }

    /** Returns an asset path or an absolute file path, or null when the model is missing. */
    fun modelPath(context: Context): String? {
        val file = File(context.filesDir, MODEL_FILE)
        if (file.isFile && file.length() > 0) return file.absolutePath
        return try {
            context.assets.open(MODEL_ASSET).use { MODEL_ASSET }
        } catch (_: IOException) {
            null
        }
    }

    fun modelPresent(context: Context): Boolean = modelPath(context) != null

    /** Returns an actionable message when the key or Android model is missing. */
    fun problem(context: Context): String? = when {
        accessKey(context).isBlank() -> context.getString(R.string.wake_setup_key)
        !modelPresent(context) -> context.getString(R.string.wake_setup_model)
        else -> null
    }
}
