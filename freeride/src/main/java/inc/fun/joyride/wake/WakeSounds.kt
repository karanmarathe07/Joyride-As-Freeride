package inc.`fun`.joyride.wake

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper

/** Two distinct, short cues: the wake chime and the live-microphone ready tone. */
internal object WakeSounds {
    private const val VOLUME = 85
    private val main = Handler(Looper.getMainLooper())

    /** Short single beep when “Hey Freeride” is detected. */
    fun chime(context: Context) = play(context, ToneGenerator.TONE_PROP_BEEP, 160)

    /** Two-tone acknowledgement when the live WebRTC microphone becomes active. */
    fun ready(context: Context) = play(context, ToneGenerator.TONE_PROP_ACK, 200)

    private fun play(context: Context, tone: Int, durationMs: Int) {
        val app = context.applicationContext
        main.post {
            try {
                val generator = ToneGenerator(AudioManager.STREAM_MUSIC, VOLUME)
                if (!generator.startTone(tone, durationMs)) {
                    generator.release()
                    return@post
                }
                main.postDelayed({ runCatching { generator.release() } }, durationMs + 150L)
            } catch (_: RuntimeException) {
                // The cue is optional. A missing audio path must not stop a session.
            }
        }
    }
}
