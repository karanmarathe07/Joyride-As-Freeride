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
    private val enrollment = mutableListOf<Pattern>()
    private val cues = listOf("normally", "quietly", "a little faster", "from farther away", "in your usual surroundings")
    private var templates: List<Pattern>? = null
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
        templates = runCatching { if (store.contains("count")) (0 until store.getInt("count", 0).also { require(it == cues.size) }).map { read("sample$it") } else listOf(read("a"), read("b")) }.getOrNull()
    }

    @Synchronized fun begin() {
        enrollment.clear()
        training = true
        matcher = PhraseMatcher()
        deadline = SystemClock.elapsedRealtime() + 20000
        ignoreUntil = SystemClock.elapsedRealtime() + 350
        message = "1 of ${cues.size} · Say “Hey ${AgentSettings.assistantName(app)}” and pause."
    }

    @Synchronized fun cancel() {
        enrollment.clear()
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
            val saved = templates ?: return false
            val threshold = (PhraseMatcher.distance(saved[0],saved[1]) + .075f).coerceIn(.12f,.29f)
            val distance = saved.map { PhraseMatcher.distance(it, phrase) }.sorted().take(2).average()
            return distance < threshold
        }
        ignoreUntil = now + 450
        deadline = now + 20000
        if (enrollment.isNotEmpty() && enrollment.map { PhraseMatcher.distance(it, phrase) }.average() > .36) {
            notifyUi("This sample sounded different. Repeat the same phrase.")
            return false
        }
        enrollment.add(phrase)
        if (enrollment.size < cues.size) {
            notifyUi("${enrollment.size + 1} of ${cues.size} · Say the phrase ${cues[enrollment.size]} and pause.")
        } else {
            val saved = enrollment.toList()
            val edit = store.edit().clear().putString("name", AgentSettings.assistantName(app)).putInt("count", saved.size)
            saved.forEachIndexed { index, pattern ->
                edit.putString("sample$index", Base64.encodeToString(PhraseMatcher.pack(pattern), Base64.NO_WRAP))
            }
            templates = saved
            edit.apply()
            cancel()
            notifyUi("Voice learned. Say “Hey ${AgentSettings.assistantName(app)}” to start a session.")
        }
        return false
    }
}
