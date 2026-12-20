package inc.`fun`.joyride

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import inc.`fun`.joyride.agent.AgentForeground
import inc.`fun`.joyride.agent.AgentSettings
import inc.`fun`.joyride.agent.Provider
import inc.`fun`.joyride.agent.Providers
import inc.`fun`.joyride.agent.engine.AgentPhase
import inc.`fun`.joyride.skydive.SkydiveWindows
import inc.`fun`.joyride.wake.WakeConfig
import inc.`fun`.joyride.wake.WakeEngine
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    companion object {
        private const val REQUEST_SESSION = 1
        private const val REQUEST_SCREEN = 2
        private const val REQUEST_WAKE = 3
        internal val visible = MutableStateFlow<MainActivity?>(null)
        private var message = ""

        fun update(text: String? = null) {
            if (text != null) message = text
            visible.value?.refresh()
        }

        internal fun isServiceEnabled(resolver: ContentResolver, service: ComponentName): Boolean {
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            return enabled?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
        }
    }

    private val live get() = AgentForeground.active != null
    private val controls by lazy { ComponentName(this, SkydiveWindows::class.java) }
    private val controlsEnabled get() = SkydiveWindows.instance != null || isServiceEnabled(contentResolver, controls)
    private var pendingStart = false
    private var wakeLaunch = false
    private var loadingSettings = false
    private var loadingWake = false

    private lateinit var statusView: TextView
    private lateinit var progressView: TextView
    private lateinit var startButton: Button
    private lateinit var controlsStatus: TextView
    private lateinit var providerSpinner: Spinner
    private lateinit var keyField: EditText
    private lateinit var modelField: EditText
    private lateinit var answerOnlySwitch: Switch
    private lateinit var keyLink: Button
    private lateinit var suggestions: LinearLayout
    private lateinit var savedNote: TextView
    private lateinit var picovoiceField: EditText
    private lateinit var wakeSwitch: Switch
    private lateinit var wakeStatus: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        WakeEngine.init(applicationContext)
        buildUi()
        wakeLaunch = intent?.action == WakeEngine.ACTION_WAKE_START
        picovoiceField.setText(getSharedPreferences("settings", MODE_PRIVATE)
            .getString("picovoice_key", "").orEmpty())
        refresh()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun label(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(0xff141419.toInt())
            cornerRadius = dp(18).toFloat()
            setStroke(maxOf(1, dp(1)), 0x22ffffff)
        }
        setPadding(dp(18), dp(16), dp(18), dp(16))
    }

    private fun cardParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = dp(14)
    }

    private fun textField(hint: String, password: Boolean = false, uri: Boolean = false) = EditText(this).apply {
        this.hint = hint
        textSize = 15f
        setTextColor(Color.WHITE)
        setHintTextColor(0x88ffffff.toInt())
        setSingleLine(true)
        inputType = when {
            password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            uri -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            else -> InputType.TYPE_CLASS_TEXT
        }
        backgroundTintList = ColorStateList.valueOf(0xff459dff.toInt())
        setPadding(0, dp(10), 0, dp(10))
    }

    private fun button(text: String, primary: Boolean = true) = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 15f
        setTextColor(Color.WHITE)
        backgroundTintList = ColorStateList.valueOf(if (primary) 0xff347aff.toInt() else 0xff2a2a33.toInt())
        minHeight = dp(48)
    }

    private fun fullWidth(view: View) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = dp(10)
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                val content = dp(520)
                val pad = ((windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right - content) / 2)
                    .coerceAtLeast(0)
                v.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
                insets
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }
        scroll.addView(content, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        content.addView(label("Joyride Free", 28f, Color.WHITE, bold = true))
        content.addView(label("Voice control with Gemini, OpenRouter or Groq", 14f, 0xff9aa3b2.toInt()).apply {
            setPadding(0, dp(4), 0, 0)
        })

        // Session card.
        val sessionCard = card()
        statusView = label("Ready.", 14f, 0xffc9d2e0.toInt()).apply { setLineSpacing(0f, 1.15f) }
        sessionCard.addView(statusView)
        progressView = label("", 13f, 0xff9aa3b2.toInt()).apply {
            setLineSpacing(0f, 1.18f)
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        sessionCard.addView(progressView)
        startButton = button("Start with voice")
        startButton.setOnClickListener {
            if (live) AgentForeground.active?.end() else startSession()
        }
        sessionCard.addView(startButton, fullWidth(startButton))
        content.addView(sessionCard, cardParams())

        // App access card.
        val accessCard = card()
        accessCard.addView(label("App access", 15f, Color.WHITE, bold = true))
        controlsStatus = label("Checking…", 14f, 0xffc9d2e0.toInt()).apply { setPadding(0, dp(6), 0, 0) }
        accessCard.addView(controlsStatus)
        val accessButton = button("Open Accessibility settings", primary = false)
        accessButton.setOnClickListener { openAccessibility() }
        accessCard.addView(accessButton, fullWidth(accessButton))
        content.addView(accessCard, cardParams())

        // Model card.
        val modelCard = card()
        modelCard.addView(label("Model", 15f, Color.WHITE, bold = true))
        providerSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item,
                Providers.all.map { it.label }).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (loadingSettings) return
                    val p = Providers.all.getOrNull(position) ?: return
                    AgentSettings.setProvider(this@MainActivity, p.id)
                    showProvider(position)
                }
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            }
        }
        modelCard.addView(providerSpinner, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        keyLink = button("Get a free key", primary = false)
        keyLink.setOnClickListener { openUrl(AgentSettings.provider(this).keyUrl) }
        modelCard.addView(keyLink, fullWidth(keyLink))
        keyField = textField("Paste your API key", password = true)
        modelCard.addView(keyField, fullWidth(keyField))
        modelCard.addView(label("Model ID", 12f, 0xff9aa3b2.toInt()).apply { setPadding(0, dp(8), 0, 0) })
        modelField = textField("Model ID", uri = true)
        modelCard.addView(modelField, fullWidth(modelField))
        suggestions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, 0)
        }
        modelCard.addView(suggestions)
        answerOnlySwitch = Switch(this).apply {
            text = "Answer questions only (do not touch the phone)"
            textSize = 14f
            setTextColor(0xffc9d2e0.toInt())
            setPadding(0, dp(8), 0, 0)
            isChecked = AgentSettings.answerOnly(this@MainActivity)
        }
        modelCard.addView(answerOnlySwitch, fullWidth(answerOnlySwitch))
        val saveButton = button("Save settings")
        saveButton.setOnClickListener { saveSettings() }
        modelCard.addView(saveButton, fullWidth(saveButton))
        savedNote = label("", 13f, 0xff67b3ff.toInt()).apply { setPadding(0, dp(6), 0, 0) }
        modelCard.addView(savedNote)
        content.addView(modelCard, cardParams())

        // Wake word card.
        val wakeCard = card()
        wakeCard.addView(label("Wake word", 15f, Color.WHITE, bold = true))
        wakeSwitch = Switch(this).apply {
            text = getString(R.string.wake_toggle)
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(0, dp(8), 0, 0)
            setOnCheckedChangeListener { _, on -> if (!loadingWake) toggleWake(on) }
        }
        wakeCard.addView(wakeSwitch, fullWidth(wakeSwitch))
        wakeStatus = label("", 13f, 0xff9aa3b2.toInt()).apply {
            setPadding(0, dp(4), 0, 0)
            setLineSpacing(0f, 1.1f)
        }
        wakeCard.addView(wakeStatus)
        wakeCard.addView(label("Picovoice AccessKey (for wake word)", 12f, 0xff9aa3b2.toInt()).apply {
            setPadding(0, dp(10), 0, 0)
        })
        picovoiceField = textField("Optional here if built with the key", password = true)
        wakeCard.addView(picovoiceField, fullWidth(picovoiceField))
        val saveWake = button("Save Picovoice key", primary = false)
        saveWake.setOnClickListener {
            AgentSettings.setPicovoiceKey(this, picovoiceField.text.toString())
            savedNote.text = "Picovoice key saved."
            refresh()
        }
        wakeCard.addView(saveWake, fullWidth(saveWake))
        wakeCard.addView(label(
            "The wake word also needs the Android “Hey Joyride” model file at " +
                "app/src/main/assets/wake/hey_joyride_android.ppn, then a rebuild. " +
                "Without it, use Start with voice.", 12f, 0xff9aa3b2.toInt()).apply {
            setPadding(0, dp(8), 0, 0)
            setLineSpacing(0f, 1.15f)
        })
        content.addView(wakeCard, cardParams())

        content.addView(label(
            "Privacy: during a session, screenshots of your screen and your spoken command go to the " +
                "model provider you choose. In Gemini Live mode, screen frames (sent when the screen changes, " +
                "up to a few per second and about one per second when static), your microphone audio and tool " +
                "results stream live to Google during the session, and spoken replies play on the phone. " +
                "Passwords and sensitive fields are never sent to the model. Idle wake-word audio stays on " +
                "the phone. Keys stay on this phone and are never logged.", 12f, 0xff7f8796.toInt()).apply {
            setPadding(0, dp(16), 0, 0)
            setLineSpacing(0f, 1.15f)
        })

        setContentView(scroll)

        val initial = Providers.all.indexOfFirst { it.id == AgentSettings.provider(this).id }.coerceAtLeast(0)
        loadingSettings = true
        providerSpinner.setSelection(initial)
        loadingSettings = false
        showProvider(initial)
    }

    private fun showProvider(index: Int) {
        val provider = Providers.all.getOrNull(index) ?: return
        loadingSettings = true
        keyField.hint = provider.keyHint
        keyField.setText(AgentSettings.apiKey(this, provider.id))
        modelField.setText(AgentSettings.model(this, provider.id))
        answerOnlySwitch.isChecked = AgentSettings.answerOnly(this)
        suggestions.removeAllViews()
        for (model in provider.models) {
            val row = label(model, 13f, 0xff67b3ff.toInt()).apply {
                setPadding(0, dp(5), 0, dp(1))
                setOnClickListener { modelField.setText(model) }
            }
            suggestions.addView(row)
        }
        loadingSettings = false
        updateKeyLink(provider)
    }

    private fun updateKeyLink(provider: Provider) {
        keyLink.text = "Get a free key (${provider.label})"
    }

    private fun saveSettings(silent: Boolean = false) {
        val provider = Providers.all.getOrNull(providerSpinner.selectedItemPosition) ?: return
        AgentSettings.setProvider(this, provider.id)
        AgentSettings.setApiKey(this, provider.id, keyField.text.toString())
        AgentSettings.setModel(this, provider.id, modelField.text.toString())
        AgentSettings.setAnswerOnly(this, answerOnlySwitch.isChecked)
        if (!silent) {
            val live = Providers.usesGeminiLive(this)
            savedNote.text = if (live) "Saved. This model uses Gemini Live streaming." else "Saved."
            val shown = savedNote.text
            savedNote.postDelayed({ if (savedNote.text == shown) savedNote.text = "" }, 2500)
        }
    }

    private fun refresh() {
        if (!::statusView.isInitialized) return
        val wake = WakeEngine.ui(this)
        statusView.text = when {
            live -> "Session active. Say your command. Tap Stop to end."
            pendingStart -> "Starting session…"
            message.isNotBlank() -> message
            else -> "Ready. Tap Start with voice, then speak your command."
        }
        startButton.text = if (live) "Stop" else "Start with voice"
        val progress = AgentForeground.progress.value
        val showProgress = live && progress.phase != AgentPhase.IDLE &&
            progress.phase != AgentPhase.DONE && progress.phase != AgentPhase.ERROR
        if (showProgress) {
            val lines = ArrayList<String>(4)
            val head = progress.phaseLabel() +
                if (progress.detail.isNotBlank()) " · " + progress.detail.take(90) else ""
            lines += head
            val metrics = progress.metricsLine()
            if (metrics.isNotBlank()) lines += metrics
            val plan = progress.planText()
            if (plan.isNotBlank()) lines += plan
            progressView.text = lines.joinToString("\n")
            progressView.visibility = View.VISIBLE
        } else {
            progressView.visibility = View.GONE
        }
        controlsStatus.text = if (controlsEnabled) "On. Joyride Free can act in apps." else
            "Off. Turn on “${getString(R.string.controls_name)}” in Accessibility settings."
        loadingWake = true
        wakeSwitch.isChecked = wake.checked
        loadingWake = false
        wakeSwitch.isEnabled = wake.canToggle && !live
        wakeStatus.text = wake.message.ifBlank { getString(R.string.wake_status_resume) }
        updateKeyLink(AgentSettings.provider(this))
    }

    private fun openAccessibility() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .putExtra(":settings:fragment_args_key", controls.flattenToString()))
            Toast.makeText(this, "Turn on ${getString(R.string.controls_name)}.", Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Open Accessibility in Android Settings.", Toast.LENGTH_LONG).show()
        }
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
        }
    }

    private fun notificationsGranted(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun permissionsNeeded(): Array<String> {
        val needed = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            needed += Manifest.permission.RECORD_AUDIO
        if (!notificationsGranted()) needed += Manifest.permission.POST_NOTIFICATIONS
        return needed.toTypedArray()
    }

    private fun startSession(): Boolean {
        if (live || pendingStart) return false
        message = ""
        saveSettings(silent = true)
        val problem = AgentSettings.problem(this)
        if (problem != null) {
            message = problem
            refresh()
            return false
        }
        if (!controlsEnabled) {
            message = "Turn on Joyride Free Controls in Accessibility settings first."
            refresh()
            openAccessibility()
            return false
        }
        // Hand the microphone over from the wake detector before any consent step.
        WakeEngine.onSessionStartRequested(this)
        pendingStart = true
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notifications = notificationsGranted()
        if (!mic || !notifications) {
            requestPermissions(permissionsNeeded(), REQUEST_SESSION)
            refresh()
            return true
        }
        share()
        refresh()
        return true
    }

    private fun share() {
        val manager = getSystemService(MediaProjectionManager::class.java) ?: return failStart("Screen capture is not available.")
        val prompt = if (Build.VERSION.SDK_INT >= 34)
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else manager.createScreenCaptureIntent()
        try {
            startActivityForResult(prompt, REQUEST_SCREEN)
        } catch (_: ActivityNotFoundException) {
            failStart("Screen capture is not available on this phone.")
        }
    }

    private fun failStart(text: String) {
        pendingStart = false
        message = text
        WakeEngine.onSessionHalted(this)
        refresh()
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code == REQUEST_WAKE) {
            val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val notifications = notificationsGranted()
            if (mic && notifications) WakeEngine.enable(this)
            else WakeEngine.permissionDenied(this, mic, notifications)
            refresh()
            return
        }
        if (code != REQUEST_SESSION) return
        if (!pendingStart) return
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notifications = notificationsGranted()
        if (mic && notifications) share()
        else failStart("Allow microphone and notification access to start a session.")
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != REQUEST_SCREEN || !pendingStart) return
        pendingStart = false
        if (result == Activity.RESULT_OK && data != null && !live && controlsEnabled) {
            try {
                startForegroundService(Intent(this, AgentForeground::class.java).putExtra("projection", data))
                message = ""
            } catch (_: RuntimeException) {
                message = "Could not start the session. Try again."
                WakeEngine.onSessionHalted(this)
            }
        } else if (result == Activity.RESULT_OK && !controlsEnabled) {
            message = "Turn on Joyride Free Controls in Accessibility settings first."
            WakeEngine.onSessionHalted(this)
        } else {
            // Consent cancelled. Resume listening if it is still on.
            WakeEngine.onSessionHalted(this)
        }
        refresh()
    }

    private fun toggleWake(on: Boolean) {
        if (live) {
            refresh()
            return
        }
        if (!on) {
            WakeEngine.disable(this)
            refresh()
            return
        }
        AgentSettings.setPicovoiceKey(this, picovoiceField.text.toString())
        val problem = WakeConfig.problem(this)
        if (problem != null) {
            refresh()
            return
        }
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notifications = notificationsGranted()
        if (!mic || !notifications) {
            requestPermissions(permissionsNeeded(), REQUEST_WAKE)
            refresh()
            return
        }
        WakeEngine.enable(this)
        refresh()
    }

    internal fun canWakeStart(): Boolean =
        !live && !pendingStart && !isFinishing && !isDestroyed

    internal fun onWakeDetected() {
        if (!startSession() && !live && !pendingStart) WakeEngine.onSessionHalted(this)
    }

    private fun handleWakeLaunch() {
        if (!wakeLaunch) return
        wakeLaunch = false
        if (WakeEngine.consumeWakeLaunch(this)) {
            if (!startSession() && !live && !pendingStart) WakeEngine.onSessionHalted(this)
            refresh()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        wakeLaunch = intent.action == WakeEngine.ACTION_WAKE_START
        if (wakeLaunch && visible.value === this) handleWakeLaunch()
    }

    override fun onResume() {
        super.onResume()
        visible.value = this
        WakeEngine.onAppVisible(this)
        refresh()
        handleWakeLaunch()
    }

    override fun onPause() {
        visible.compareAndSet(this, null)
        super.onPause()
    }

}
