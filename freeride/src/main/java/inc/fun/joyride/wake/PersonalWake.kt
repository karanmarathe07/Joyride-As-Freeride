package inc.`fun`.joyride.wake

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.agent.AgentSettings

private typealias Pattern = Array<FloatArray>

/** Supplemental on-device match for an opt-in pair of examples. No audio is retained. */
internal object PersonalWake {
    private val main = Handler(Looper.getMainLooper())
    private val store by lazy { app.getSharedPreferences("wake_patterns", Context.MODE_PRIVATE) }
    private lateinit var app: Context
    private var first: Pattern? = null
    private var templates: Pair<Pattern, Pattern>? = null
    private var matcher = PhraseMatcher()
    private var deadline = 0L
    private var ignoreUntil = 0L
    @Volatile var message = ""
        private set
    @Volatile var training = false
        private set
    val trained get() = synchronized(this) { templates != null }

    @Synchronized fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        if (store.getString("name", null) != AgentSettings.assistantName(app)) {
            store.edit().clear().apply()
            return
        }
        fun read(key: String) = PhraseMatcher.unpack(Base64.decode(store.getString(key, ""), Base64.NO_WRAP))
        templates = runCatching { read("a") to read("b") }.getOrNull()
    }

    @Synchronized fun begin() {
        first = null
        training = true
        matcher = PhraseMatcher()
        deadline = SystemClock.elapsedRealtime() + 20000
        ignoreUntil = SystemClock.elapsedRealtime() + 350
        message = "1 of 2 · Say “Hey ${AgentSettings.assistantName(app)}” and pause."
    }

    @Synchronized fun cancel() {
        first = null
        training = false
        message = ""
        matcher = PhraseMatcher()
        ignoreUntil = SystemClock.elapsedRealtime() + 600
    }

    @Synchronized fun forget() {
        cancel()
        templates = null
        store.edit().clear().apply()
    }

    private fun notifyUi(text: String) {
        message = text
        main.post { MainActivity.update() }
    }

    @Synchronized fun accept(audio: FloatArray, standardMatch: Boolean): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now < ignoreUntil) return false
        if (!training && standardMatch) return true
        if (!training && templates == null) return false
        if (training && now > deadline) {
            cancel()
            notifyUi("No clear phrase. Tap Teach my voice and try again in a quiet room.")
            return false
        }
        val phrase = matcher.accept(audio) ?: return false
        if (!training) {
            val (a,b) = templates ?: return false
            val threshold = (PhraseMatcher.distance(a,b) + .075f).coerceIn(.12f,.29f)
            val distance = (PhraseMatcher.distance(a,phrase) + PhraseMatcher.distance(b,phrase)) / 2
            return distance < threshold
        }
        val previous = first
        ignoreUntil = now + 450
        deadline = now + 20000
        if (previous == null) {
            first = phrase
            notifyUi("2 of 2 · Repeat “Hey ${AgentSettings.assistantName(app)}” and pause.")
        } else if (PhraseMatcher.distance(previous, phrase) > .36f) {
            notifyUi("The samples sounded different. Repeat the same phrase once more.")
        } else {
            fun encode(pattern: Pattern) = Base64.encodeToString(PhraseMatcher.pack(pattern), Base64.NO_WRAP)
            templates = previous to phrase
            store.edit().putString("name", AgentSettings.assistantName(app))
                .putString("a", encode(previous)).putString("b", encode(phrase)).apply()
            cancel()
            notifyUi("Voice learned. Say “Hey ${AgentSettings.assistantName(app)}” to start a session.")
        }
        return false
    }
}
