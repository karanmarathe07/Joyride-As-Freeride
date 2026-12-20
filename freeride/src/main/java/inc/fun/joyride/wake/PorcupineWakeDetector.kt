package inc.`fun`.joyride.wake

import ai.picovoice.porcupine.PorcupineManager
import ai.picovoice.porcupine.PorcupineManagerCallback
import ai.picovoice.porcupine.PorcupineManagerErrorCallback
import android.content.Context

/**
 * On-device Porcupine detector for the custom Android “Hey Joyride” model.
 * Audio stays inside Porcupine's in-memory pipeline. Nothing is recorded,
 * logged, stored or sent to WebRTC from this detector.
 */
internal class PorcupineWakeDetector(private val context: Context) : WakeDetector {
    private var manager: PorcupineManager? = null
    private var started = false

    override fun start(onWake: () -> Unit, onError: (Throwable?) -> Unit) {
        if (started) return
        val key = WakeConfig.accessKey(context)
        check(key.isNotBlank()) { "Picovoice AccessKey is missing" }
        val model = WakeConfig.modelPath(context)
        check(model != null) { "Hey Joyride model is missing" }
        val callback = PorcupineManagerCallback { _: Int -> onWake() }
        val errors = PorcupineManagerErrorCallback { error -> onError(error) }
        val created = PorcupineManager.Builder()
            .setAccessKey(key)
            .setKeywordPath(model)
            .setSensitivity(WakeConfig.SENSITIVITY)
            .setErrorCallback(errors)
            .build(context.applicationContext, callback)
        try {
            created.start()
        } catch (t: Throwable) {
            runCatching { created.delete() }
            throw t
        }
        manager = created
        started = true
    }

    override fun release() {
        if (!started && manager == null) return
        started = false
        val current = manager
        manager = null
        if (current != null) {
            runCatching { current.stop() }
            runCatching { current.delete() }
        }
    }
}
