package inc.`fun`.joyride

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import inc.`fun`.joyride.agent.*
import inc.`fun`.joyride.agent.engine.AgentPhase
import inc.`fun`.joyride.agent.memory.BackupDocuments
import inc.`fun`.joyride.agent.memory.MemoryAutoBackup
import inc.`fun`.joyride.agent.memory.MemoryBackup
import inc.`fun`.joyride.agent.memory.PersonalMemory
import inc.`fun`.joyride.art.*
import inc.`fun`.joyride.wake.WakeEngine
import inc.`fun`.joyride.wake.WakeNames
import inc.`fun`.joyride.wake.PersonalWake

private enum class Page(val title: String) {
    WELCOME("Welcome"), PROVIDER("AI provider"), MODEL("Model settings"),
    ACCESS("App permissions"), READY("You’re ready!"), HOME("Freeride"),
    WAKE("Voice & wake word"), PRIVACY("Privacy & safety"),
    MEMORY("Personal memory"), MEMORY_MANAGE("Manage memories"),
    ABOUT("About Freeride")
}

internal class FreerideUi(
    private val host: MainActivity,
    private val openUrl: (String) -> Unit,
    private val access: () -> Unit,
    private val toggle: (Boolean) -> Unit,
    private val refresh: () -> Unit,
    private val start: () -> Unit
) {
    private val prefs = host.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val root = FrameLayout(host)
    private val repo = "https://github.com/karanmarathe07/Joyride-As-Freeride"
    private val muted = 0xffa1a1a6.toInt()
    private val ink = 0xffe6e6e6.toInt()
    private val accent = 0xff67b3ff.toInt()
    private var page = Page.HOME
    private var setup = false
    private var enabled = false
    private var provider = AgentSettings.provider(host)

    private var update: (Boolean, Boolean, String) -> Unit = { _, _, _ -> }
    private var backupMessage = ""
    private var pendingBackupPassphrase: String? = null
    private var pendingRestorePassphrase: String? = null
    private val backupCreate = host.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val passphrase = pendingBackupPassphrase
        pendingBackupPassphrase = null
        val uri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null || passphrase == null) {
            if (passphrase != null) finishMemoryBackup("Backup cancelled.")
            return@registerForActivityResult
        }
        runMemoryBackup("Could not save the backup file. Try another location.") {
            val entries = PersonalMemory.store(host).listAllForManagement()
            val created = MemoryBackup.create(entries, passphrase)
            val resolver = host.contentResolver
            BackupDocuments.write(resolver, uri, created.bytes)
            val auto = MemoryAutoBackup(host)
            val armed = BackupDocuments.persistAccess(resolver, uri, write = true) &&
                runCatching {
                    auto.arm(uri, BackupDocuments.displayName(resolver, uri), created.key, created.salt, created.iterations)
                }.isSuccess
            buildString {
                append("Encrypted backup saved (${entries.size} ${if (entries.size == 1) "memory" else "memories"}).")
                append(
                    if (armed) " Auto-backup is on, so memory changes update this file automatically."
                    else " Auto-backup could not stay connected to this location; back up again to refresh the file.",
                )
            }
        }
    }
    private val backupOpen = host.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val passphrase = pendingRestorePassphrase
        pendingRestorePassphrase = null
        val uri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null || passphrase == null) {
            if (passphrase != null) finishMemoryBackup("Restore cancelled.")
            return@registerForActivityResult
        }
        runMemoryBackup("Could not read that backup file. Try another file.") {
            val resolver = host.contentResolver
            val bytes = BackupDocuments.read(resolver, uri)
            when (val read = MemoryBackup.read(bytes, passphrase)) {
                is MemoryBackup.ReadResult.Failure -> read.message
                is MemoryBackup.ReadResult.Ok -> {
                    val store = PersonalMemory.store(host)
                    val restored = store.restoreForManagement(read.payload.entries)
                    val auto = MemoryAutoBackup(host)
                    var armed = false
                    if (BackupDocuments.persistAccess(resolver, uri, write = true)) {
                        armed = runCatching {
                            auto.arm(
                                uri,
                                BackupDocuments.displayName(resolver, uri),
                                read.key,
                                read.salt,
                                read.iterations,
                                lastBackupAt = 0L,
                            )
                            auto.mirrorNow(store.listAllForManagement())
                        }.isSuccess
                    }
                    buildString {
                        when {
                            restored.added + restored.updated == 0 && restored.unchanged > 0 ->
                                append("Memories on this phone already match the backup.")
                            restored.added + restored.updated == 0 ->
                                append("No memories to restore from that backup.")
                            else -> {
                                append("Restored ${restored.added + restored.updated} of ${restored.total} ${if (restored.total == 1) "memory" else "memories"}")
                                append(" (${restored.added} new, ${restored.updated} updated).")
                            }
                        }
                        if (restored.unchanged > 0 && restored.added + restored.updated > 0) {
                            append(" ${restored.unchanged} kept as newer on this phone.")
                        }
                        if (restored.skipped > 0) {
                            append(" ${restored.skipped} invalid ${if (restored.skipped == 1) "entry was" else "entries were"} skipped.")
                        }
                        if (armed) append(" Auto-backup is on for this file.")
                    }
                }
            }
        }
    }
    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            when {
                page == Page.MEMORY_MANAGE -> show(Page.MEMORY)
                page == Page.MODEL && (setup || fromProviders) -> show(Page.PROVIDER)
                !setup -> home()
                page == Page.PROVIDER -> show(Page.WELCOME)
                page == Page.ACCESS -> show(Page.MODEL)
                page == Page.READY -> finishSetup()
                else -> host.finish()
            }
        }
    }
    private var fromProviders = false

    fun attach(state: Bundle?, running: Boolean) {
        host.onBackPressedDispatcher.addCallback(host, back)
        root.setBackgroundColor(Color.BLACK)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val safe = insets.getInsets(WindowInsets.Type.systemBars() or
                WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            val pad = ((host.windowManager.currentWindowMetrics.bounds.width() -
                safe.left - safe.right - host.dp(520)) / 2).coerceAtLeast(0)
            v.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
            insets
        }
        host.setContentView(root)
        setup = !running && !prefs.getBoolean("setup_complete", false) &&
            !prefs.contains("provider") && Providers.all.none { AgentSettings.apiKey(host, it.id).isNotBlank() }
        if (!running && state != null) {
            setup = state.getBoolean("setup", setup)
            provider = Providers.byId(state.getString("provider"))
            fromProviders = state.getBoolean("fromProviders")
        }
        val restored = state?.getString("page")?.let { Page.valueOf(it) }
        show(when {
            running -> Page.HOME
            restored != null -> restored
            setup -> Page.WELCOME
            else -> Page.HOME
        })
    }

    fun save(out: Bundle) {
        out.putString("page", page.name)
        out.putString("provider", provider.id)
        out.putBoolean("setup", setup)
        out.putBoolean("fromProviders", fromProviders)
    }

    fun render(live: Boolean, pending: Boolean, controls: Boolean, message: String) {
        enabled = controls
        update(live, pending, message)
    }

    fun home() {
        if (page != Page.HOME) show(Page.HOME)
    }

    fun editModel() {
        provider = AgentSettings.provider(host)
        fromProviders = false
        show(Page.MODEL)
    }

    private fun finishSetup() {
        prefs.edit().putBoolean("setup_complete", true).apply()
        setup = false
        home()
    }

    private fun label(value: String, size: Int = 15, color: Int = muted) = TextView(host).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        gravity = Gravity.CENTER
        typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 500, false)
        setLineSpacing(host.dp(3).toFloat(), 1f)
        includeFontPadding = false
    }

    private fun column() = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
    }

    private fun LinearLayout.put(view: View, gap: Int = 12, widthDp: Int = -1, heightDp: Int = -2) {
        fun units(n: Int) = if (n < 0) n else host.dp(n)
        addView(view, LinearLayout.LayoutParams(units(widthDp), units(heightDp)).apply {
            topMargin = host.dp(gap)
        })
    }

    private fun LinearLayout.space() = addView(Space(host), LinearLayout.LayoutParams(1, 0, 1f))

    private fun field(hintText: String, value: String, secret: Boolean = true) = EditText(host).apply {
        hint = hintText
        contentDescription = hintText
        textSize = 16f
        setTextColor(ink)
        setHintTextColor(muted)
        setSingleLine(true)
        inputType = InputType.TYPE_CLASS_TEXT or if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_TEXT_VARIATION_URI
        background = GradientDrawable().apply {
            cornerRadius = host.dp(18).toFloat()
            setColor(0xff1c1c1e.toInt())
        }
        setPadding(host.dp(18), host.dp(16), host.dp(18), host.dp(16))
        setText(value)
    }

    private fun icon(res: Int, name: String, tap: (View) -> Unit) = ImageButton(host).apply {
        setImageResource(res)
        contentDescription = name
        if (res == R.drawable.more) setBackgroundResource(R.drawable.more_background) else background = null
        setOnClickListener(tap)
    }

    private var testing = false
    private var testResult = ""

    fun cancelWakeTest() {
        testing = false
        testResult = ""
        PersonalWake.cancel()
    }

    fun consumeWakeTest(): Boolean {
        if (!testing || page != Page.WAKE) return false
        testing = false
        testResult = "Heard “Hey ${AgentSettings.assistantName(host)}” ✓ Test complete. Say it again to start a session."
        return true
    }

    private fun show(next: Page) {
        if (page == Page.WAKE) PersonalWake.cancel()
        testing = false
        testResult = ""
        host.currentFocus?.let {
            host.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(it.windowToken, 0)
        }
        page = next
        back.isEnabled = next != Page.HOME && next != Page.WELCOME
        update = { _, _, _ -> }
        root.removeAllViews()
        val scroll = ScrollView(host).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            accessibilityPaneTitle = next.title
        }
        root.addView(scroll)
        if (next == Page.WELCOME) {
            val welcome = WelcomeView(host, prefs.getBoolean("opened", false)) {
                prefs.edit().putBoolean("opened", true).apply()
                show(Page.PROVIDER)
            }
            scroll.addView(welcome)
            return
        }
        val body = column().apply {
            setPadding(host.dp(24), host.dp(8), host.dp(24), host.dp(24))
        }
        scroll.addView(body)
        if (next == Page.HOME) body.homePage()
        else {
            body.put(FrameLayout(host).apply {
                addView(icon(R.drawable.back, "Back") { back.handleOnBackPressed() },
                    FrameLayout.LayoutParams(host.dp(48), host.dp(48), Gravity.START))
            }, 0)
            body.put(label(next.title, 25, ink).apply { isAccessibilityHeading = true }, 6)
            when (next) {
                Page.PROVIDER -> body.providers()
                Page.MODEL -> body.model()
                Page.ACCESS -> body.permissions()
                Page.READY -> {
                    body.space()
                    body.put(host.providerArt(), 16, -1, 216)
                    body.put(label("Tap Start and ask ${AgentSettings.assistantName(host)} about your screen."))
                    body.space()
                    body.put(host.pill("Take me home") { finishSetup() })
                }
                Page.WAKE -> body.wake()
                Page.PRIVACY -> body.privacy()
                Page.MEMORY -> body.memorySettings()
                Page.MEMORY_MANAGE -> body.manageMemories()
                Page.ABOUT -> body.about()
                else -> Unit
            }
        }
        body.alpha = 0f
        body.animate().alpha(1f).setDuration(210).start()
        refresh()
    }

    private fun LinearLayout.homePage() {
        val more = icon(R.drawable.more, "More options", ::options)
        put(FrameLayout(host).apply {
            addView(label("Freeride", 21, ink), FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
            addView(more, FrameLayout.LayoutParams(host.dp(48), host.dp(48), Gravity.END))
        }, 0)
        space()
        val session = SessionButton(host, start) { options(more) }
        put(session, 20, 204, 204)
        val status = label("", 16, ink).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        put(status, 16)
        val bars = VoiceBars(host)
        put(bars, 8, 48, 24)
        val progress = label("", 14)
        put(progress, 8)
        val selected = AgentSettings.provider(host)
        val providerButton = host.pill(selected.label.substringBefore(" (") + "  ⌄", false) {
            show(Page.PROVIDER)
        }.apply {
            minimumHeight = host.dp(48)
            minHeight = host.dp(48)
            textSize = 15f
        }
        put(providerButton, 18, -2)
        space()
        val listen = wakeSwitch()
        put(listen, 20, -2)
        val footer = label("Freeride  •  v${BuildConfig.VERSION_NAME}", 13)
        put(footer, 6)
        update = { live, pending, message ->
            val busy = live || pending
            session.render(live, pending)
            more.visibility = if (busy) View.INVISIBLE else View.VISIBLE
            providerButton.visibility = if (busy) View.GONE else View.VISIBLE
            val task = AgentForeground.progress.value
            val listening = live && task.phase == AgentPhase.LISTENING
            bars.visibility = if (listening || (!busy && WakeEngine.isReady())) View.VISIBLE else View.GONE
            status.text = when {
                live -> if (task.phase == AgentPhase.IDLE) "Connecting…" else task.phaseLabel()
                pending -> "Starting session…"
                message.isNotBlank() -> message
                AgentSettings.problem(host) != null -> "Add an API key to start"
                !enabled -> "Enable app access to start"
                WakeEngine.isReady() -> "Say “Hey ${AgentSettings.assistantName(host)}”"
                AgentSettings.answerOnly(host) -> "Tap Start · Questions only"
                else -> "Tap Start to speak"
            }
            progress.text = if (live) listOf(task.detail, task.metricsLine(), task.planText())
                .filter(String::isNotBlank).joinToString("\n") else ""
            progress.visibility = if (progress.text.isEmpty()) View.GONE else View.VISIBLE
            val wake = WakeEngine.ui(host)
            listen.isChecked = wake.checked
            listen.isEnabled = !busy && wake.canToggle
            footer.text = if (wake.message.isNotBlank()) wake.message
                else "Freeride  •  v${BuildConfig.VERSION_NAME}"
        }
    }

    private fun options(anchor: View) {
        val content = column().apply {
            setBackgroundResource(R.drawable.menu_panel)
            setPadding(0, host.dp(8), 0, host.dp(8))
        }
        val popup = PopupWindow(ScrollView(host).apply { addView(content) },
            minOf(host.dp(264), root.width - host.dp(32)), -2, true)
        popup.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        popup.isOutsideTouchable = true
        fun row(title: String, symbol: Int, tap: () -> Unit) {
            content.put(label(title, 16, ink).apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                minimumHeight = host.dp(50)
                setPadding(host.dp(18), host.dp(6), host.dp(18), host.dp(6))
                setCompoundDrawablesRelativeWithIntrinsicBounds(symbol, 0, 0, 0)
                compoundDrawablePadding = host.dp(14)
                compoundDrawableTintList = android.content.res.ColorStateList.valueOf(ink)
                setOnClickListener { popup.dismiss(); tap() }
            }, 0)
        }
        row(Page.PROVIDER.title, R.drawable.notification_cursor) { show(Page.PROVIDER) }
        row(Page.MODEL.title, R.drawable.menu_preferences, ::editModel)
        row("Live Island", R.drawable.menu_preferences) { inc.`fun`.joyride.island.showIslandSettings(host) }
        row(Page.WAKE.title, R.drawable.menu_mic) { show(Page.WAKE) }
        row(Page.ACCESS.title, R.drawable.menu_access) { show(Page.ACCESS) }
        row(Page.PRIVACY.title, R.drawable.menu_privacy) { show(Page.PRIVACY) }
        row(Page.MEMORY.title, R.drawable.menu_privacy) { show(Page.MEMORY) }
        row("Check for updates", R.drawable.menu_update) { openUrl("$repo/releases/latest") }
        row(Page.ABOUT.title, R.drawable.menu_info) { show(Page.ABOUT) }
        popup.showAsDropDown(anchor, 0, 0, Gravity.END)
    }

    private fun LinearLayout.providers() {
        put(label("Choose who handles your voice and screen."))
        space()
        put(host.providerArt(), 6, -1, 170)
        space()
        Providers.all.forEach { option ->
            put(host.pill(option.label, option.id == provider.id) {
                provider = option
                fromProviders = true
                show(Page.MODEL)
            })
        }
        if (setup) put(host.pill("Skip for now", false) { finishSetup() })
    }

    private fun LinearLayout.model() {
        put(label(provider.label, 17, accent))
        put(label("Use your own provider key. Your key is saved on this device."))
        val key = field(provider.keyHint, AgentSettings.apiKey(host, provider.id))
        put(label("API key", 15, ink), 22)
        put(key, 8)
        put(host.pill("Get a free key", false) { openUrl(provider.keyUrl) })
        put(label("Model ID", 15, ink), 16)
        val model = field("Model ID", AgentSettings.model(host, provider.id), false)
        put(model)
        put(host.pill("Choose a suggested model", false) {
            android.app.AlertDialog.Builder(host).setTitle("Model ID")
                .setItems(provider.models.toTypedArray()) { _, i -> model.setText(provider.models[i]) }.show()
        })
        var sessionMinutes = AgentSettings.sessionMinutes(host)
        put(label("Live session duration", 15, ink), 18)
        val duration = host.pill("$sessionMinutes minutes", false) {}
        duration.setOnClickListener {
            val choices = AgentSettings.sessionDurations
            android.app.AlertDialog.Builder(host).setTitle("Live session duration")
                .setSingleChoiceItems(choices.map { "$it minutes" }.toTypedArray(),
                    choices.indexOf(sessionMinutes)) { dialog, index ->
                    sessionMinutes = choices[index]
                    duration.text = "$sessionMinutes minutes"
                    dialog.dismiss()
                }.show()
        }
        put(duration)
        put(label("A Continue session button appears 30 seconds before time runs out. Live reconnects automatically after temporary connection drops.", 14))
        val only = answerSwitch()
        put(only, 18)
        put(label("Drawings", 18, ink), 28)
        val autoDraw = Switch(host).apply {
            text = "Automatic annotations"
            textSize = 16f
            minimumHeight = host.dp(52)
            switchPadding = host.dp(12)
            setTextColor(ink)
            isChecked = AgentSettings.autoAnnotate(host)
            setOnCheckedChangeListener { _, on -> AgentSettings.setAutoAnnotate(host, on) }
        }
        put(autoDraw)
        put(label("Freeride may add brief, subtle annotations when they help explain the screen. Explicit drawing requests always work.", 14))
        fun choice(title: String, current: Int, values: List<Int>, unit: String, save: (Int) -> Unit) {
            var selected = current
            val button = host.pill("$title: $selected$unit", false) {}
            button.setOnClickListener {
                AlertDialog.Builder(host).setTitle(title)
                    .setSingleChoiceItems(values.map { "$it$unit" }.toTypedArray(), values.indexOf(selected)) { dialog, i ->
                        selected = values[i]
                        button.text = "$title: $selected$unit"
                        save(selected)
                        dialog.dismiss()
                    }.show()
            }
            put(button)
        }
        val colors = AgentSettings.drawingColors
        var selectedColor = AgentSettings.drawingColor(host)
        val colorButton = host.pill("Drawing colour: ${selectedColor.replaceFirstChar { it.uppercase() }}", false) {}
        colorButton.setOnClickListener {
            AlertDialog.Builder(host).setTitle("Drawing colour")
                .setSingleChoiceItems(colors.map { it.replaceFirstChar { c -> c.uppercase() } }.toTypedArray(), colors.indexOf(selectedColor)) { dialog, i ->
                    selectedColor = colors[i]
                    AgentSettings.setDrawingColor(host, selectedColor)
                    colorButton.text = "Drawing colour: ${selectedColor.replaceFirstChar { it.uppercase() }}"
                    dialog.dismiss()
                }.show()
        }
        put(colorButton)
        choice("Stroke width", AgentSettings.drawingWidth(host), AgentSettings.drawingWidths, "") { AgentSettings.setDrawingWidth(host, it) }
        choice("Animation speed", AgentSettings.drawingSpeed(host), AgentSettings.drawingSpeeds, "%") { AgentSettings.setDrawingSpeed(host, it) }
        choice("Annotation duration", AgentSettings.annotationDurationSeconds(host), AgentSettings.annotationDurations, "s") {
            AgentSettings.setAnnotationDurationSeconds(host, it)
        }
        put(label("Free reasoning helper", 18, ink), 28)
        val delegateSwitch = Switch(host).apply {
            text = "Delegate hard reasoning to a free helper"
            textSize = 16f
            minimumHeight = host.dp(52)
            switchPadding = host.dp(12)
            setTextColor(ink)
            isChecked = AgentSettings.delegationEnabled(host)
            setOnCheckedChangeListener { _, on -> AgentSettings.setDelegationEnabled(host, on) }
        }
        put(delegateSwitch)
        put(label("Planning, maths, checking and reasoning questions can be sent as redacted text to a free second provider (Gemini REST, Groq or OpenRouter) while your Live model keeps handling the phone. No images are sent; interrupting cancels the request.", 14))
        var delegateProvider = AgentSettings.delegationProvider(host)
        val delegateProviderButton = host.pill("Helper provider: ${delegationProviderLabel(delegateProvider)}", false) {}
        delegateProviderButton.setOnClickListener {
            val choices = AgentSettings.delegationProviders
            AlertDialog.Builder(host).setTitle("Reasoning helper provider")
                .setSingleChoiceItems(choices.map { delegationProviderLabel(it) }.toTypedArray(), choices.indexOf(delegateProvider)) { dialog, i ->
                    delegateProvider = choices[i]
                    AgentSettings.setDelegationProvider(host, delegateProvider)
                    delegateProviderButton.text = "Helper provider: ${delegationProviderLabel(delegateProvider)}"
                    dialog.dismiss()
                }.show()
        }
        put(delegateProviderButton)
        put(label("Free-tier notice: Google may use free-tier Gemini requests to improve its products; paid-tier keys are not used for training. Groq and OpenRouter apply their own free-tier terms. Never send passwords, PINs, OTPs or card secrets.", 14))
        put(label("During sessions, screen content and voice go to your provider. Gemini Live streams both continuously.", 14))
        space()
        put(host.pill(if (setup) "Continue" else "Save settings") {
            if (key.text.isBlank() && setup) {
                key.error = "Enter your API key to continue"
                key.requestFocus()
            } else {
                AgentSettings.setApiKey(host, provider.id, key.text.toString())
                AgentSettings.setModel(host, provider.id, model.text.toString())
                AgentSettings.setProvider(host, provider.id)
                AgentSettings.setAnswerOnly(host, only.isChecked)
                AgentSettings.setSessionMinutes(host, sessionMinutes)
                MainActivity.update("")
                if (setup) show(if (enabled) Page.READY else Page.ACCESS) else home()
            }
        }, 22)
    }

    private fun LinearLayout.permissions() {
        space()
        put(host.accessArt(), 8, -1, 260)
        val info = label("")
        put(info)
        put(label("Freeride Controls reads the screen and can tap, swipe and type for you. Microphone and screen sharing are requested when you start.", 14))
        space()
        val action = host.pill("Open Accessibility settings") {
            if (enabled && setup) show(Page.READY) else access()
        }
        put(action, 22)
        if (setup) put(host.pill("Skip for now", false) { show(Page.READY) })
        update = { _, _, _ ->
            info.text = if (enabled) "Freeride Controls is on" else "Select Freeride Controls in Accessibility and turn it on."
            action.text = if (enabled && setup) "Continue" else "Open Accessibility settings"
        }
    }

    private fun wakeSwitch() = Switch(host).apply {
        text = host.getString(R.string.wake_toggle, AgentSettings.assistantName(host))
        textSize = 15f
        setTextColor(ink)
        minimumHeight = host.dp(48)
        switchPadding = host.dp(14)
        setOnClickListener {
            testing = false
            testResult = ""
            toggle(isChecked)
        }
    }

    private fun LinearLayout.wake() {
        val listen = wakeSwitch()
        val role = host.getSystemService(android.app.role.RoleManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 31 && role.isRoleAvailable(android.app.role.RoleManager.ROLE_ASSISTANT)) {
            put(host.pill("Set FreeRide as default assistant") {
                host.startActivityForResult(role.createRequestRoleIntent(android.app.role.RoleManager.ROLE_ASSISTANT), 10)
            })
        }
        put(label("Assistant name", 16, ink), 26)
        val name = field("For example, Nova", AgentSettings.assistantName(host), false).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }
        put(name)
        put(label("Use one or two English words. A distinctive name with several syllables works best. Your assistant will remember this name.", 14))
        val phrases = label("", 14)
        put(phrases, 8)
        val save = host.pill("Save name") {
            val value = name.text.toString().trim().split(Regex("\\s+")).joinToString(" ")
            if (!WakeNames.valid(value)) {
                name.error = "Use 2–24 English letters and up to one space. Leave out Hey."
            } else {
                if (AgentSettings.assistantName(host) != value) PersonalWake.forget()
                AgentSettings.setAssistantName(host, value)
                testing = false
                testResult = "Saved. Say “Hey $value” or “Stop $value” during a task."
                phrases.text = "Wake phrase: “Hey $value” · Stop phrase: “Stop $value”"
                host.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(name.windowToken, 0)
                name.clearFocus()
                WakeEngine.reloadName()
            }
        }
        put(save)
        put(label("Wake-word sensitivity", 15, ink), 20)
        val levels = AgentSettings.wakeSensitivities
        var sensitivity = AgentSettings.wakeSensitivity(host)
        fun levelLabel(value: String) = value.replaceFirstChar { it.uppercase() }
        val sensitivityButton = host.pill("Sensitivity: ${levelLabel(sensitivity)}", false) {}
        sensitivityButton.setOnClickListener {
            AlertDialog.Builder(host).setTitle("Wake-word sensitivity")
                .setSingleChoiceItems(levels.map(::levelLabel).toTypedArray(), levels.indexOf(sensitivity)) { dialog, i ->
                    sensitivity = levels[i]
                    sensitivityButton.text = "Sensitivity: ${levelLabel(sensitivity)}"
                    AgentSettings.setWakeSensitivity(host, sensitivity)
                    testing = false
                    testResult = "Sensitivity saved."
                    WakeEngine.reloadName()
                    dialog.dismiss()
                    refresh()
                }.show()
        }
        put(sensitivityButton)
        put(label("Low needs clearer speech and ignores more noise. High reacts more easily to quiet or distant speech.", 14))
        val ackSound = Switch(host).apply {
            text = "Acknowledgement sound"
            textSize = 16f
            minimumHeight = host.dp(52)
            switchPadding = host.dp(12)
            setTextColor(ink)
            isChecked = AgentSettings.wakeAckSound(host)
            setOnCheckedChangeListener { _, on -> AgentSettings.setWakeAckSound(host, on) }
        }
        put(ackSound, 18)
        val returnToWake = Switch(host).apply {
            text = "Return to wake word after a task"
            textSize = 16f
            minimumHeight = host.dp(52)
            switchPadding = host.dp(12)
            setTextColor(ink)
            isChecked = AgentSettings.wakeReturn(host)
            setOnCheckedChangeListener { _, on -> AgentSettings.setWakeReturn(host, on) }
        }
        put(returnToWake)
        put(label("When on, listening for the wake word resumes after a stopped or ended task where Android allows it. When off, wake listening stays off after a session.", 14))
        put(listen, 20)
        val info = label("")
        put(info)
        val permissionInfo = label("", 14)
        put(permissionInfo, 4)
        val meter = VoiceBars(host)
        put(meter, 10, 60, 28)
        val result = label("", 16, accent).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        put(result)
        val teach = host.pill("Teach my voice") {
            testResult = ""
            if (PersonalWake.training) {
                PersonalWake.cancel()
            } else {
                testing = false
                PersonalWake.begin()
            }
            refresh()
        }
        put(teach)
        val test = host.pill("Test wake word", false) {
            PersonalWake.cancel()
            testing = !testing
            testResult = ""
            refresh()
        }
        put(test)
        val forget = host.pill("Forget voice", false) {
            testing = false
            PersonalWake.forget()
            testResult = "Voice patterns removed."
            refresh()
        }
        put(forget)
        put(label("Teach your phrase with five examples. Only sound patterns stay on this phone. Tap Forget voice or change the name to remove them. Normal listening resumes automatically after training.", 14))
        put(label("Say the phrase to start a session. Approve Android screen sharing when prompted. If Freeride is in the background, tap the wake notification first. Say “Stop ${AgentSettings.assistantName(host)}” during a task to stop it. Wake and stop phrases are detected on this phone, without sending idle background audio to Gemini.", 14))
        update = { live, pending, _ ->
            val state = WakeEngine.ui(host)
            val saved = AgentSettings.assistantName(host)
            listen.text = host.getString(R.string.wake_toggle, saved)
            listen.isChecked = state.checked
            listen.isEnabled = state.canToggle && !live && !pending
            save.isEnabled = !live && !pending
            info.text = state.message.ifBlank { "Wake word is off" }
            permissionInfo.text = WakeEngine.permissionSummary(host) + "\nDefault assistant: " +
                (if (role.isRoleHeld(android.app.role.RoleManager.ROLE_ASSISTANT)) "FreeRide" else "Other or none")
            phrases.text = "Wake phrase: “Hey $saved” · Stop phrase: “Stop $saved”"
            if (!state.checked) testing = false
            meter.visibility = if (WakeEngine.isReady()) View.VISIBLE else View.GONE
            test.isEnabled = WakeEngine.isReady() && !live && !pending
            teach.text = when {
                PersonalWake.training -> "Cancel training"
                PersonalWake.trained -> "Retrain my voice"
                else -> "Teach my voice"
            }
            teach.isEnabled = test.isEnabled || PersonalWake.training
            teach.alpha = if (teach.isEnabled) 1f else .45f
            forget.visibility = if (PersonalWake.trained && !PersonalWake.training) View.VISIBLE else View.GONE
            save.isEnabled = save.isEnabled && !PersonalWake.training
            test.visibility = if (PersonalWake.training) View.GONE else View.VISIBLE
            test.alpha = if (test.isEnabled) 1f else .45f
            test.text = if (testing) "Cancel test" else "Test once without starting"
            result.text = when {
                testResult.isNotEmpty() -> testResult
                PersonalWake.message.isNotBlank() -> PersonalWake.message
                testing && test.isEnabled -> "Test only · Say “Hey $saved” once."
                else -> ""
            }
            result.visibility = if (result.text.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun delegationProviderLabel(id: String): String = when (id) {
        "gemini" -> "Google Gemini"
        "groq" -> "Groq"
        "openrouter" -> "OpenRouter"
        else -> "Auto (best available)"
    }

    private fun answerSwitch() = Switch(host).apply {
        text = "Answer questions only"
        textSize = 16f
        minimumHeight = host.dp(52)
        switchPadding = host.dp(12)
        setTextColor(ink)
        isChecked = AgentSettings.answerOnly(host)
    }

    private fun LinearLayout.privacy() {
        put(answerSwitch().apply {
            setOnCheckedChangeListener { _, on -> AgentSettings.setAnswerOnly(host, on) }
        }, 28)
        put(label("When enabled, ${AgentSettings.assistantName(host)} can answer questions without controlling your phone. Screen sharing still applies."))
        put(label("Screen & voice", 18, ink), 32)
        put(label("Your chosen provider receives screen content and spoken requests. Gemini Live streams microphone audio, screen frames and tool results to Google. Close sensitive apps before you start."))
        put(label("Free-tier notice: Google may use free-tier Gemini requests to improve its products; paid-tier keys are not used for training. Groq and OpenRouter have their own free-tier terms. The optional reasoning helper receives only redacted screen text, task notes and your request, never screenshots or typed secrets."))
        put(label("The reasoning helper is on by default and sends only text when the Live model asks for planning or reasoning help. You can turn it off under Model settings; interrupting or saying stop cancels the request."))
        put(label("Your controls", 18, ink), 32)
        put(label("Idle wake-word detection runs on this device. Stop from the notification or home screen at any time, or use the floating Stop button while listening."))
        space()
        put(host.pill("Personal memory", false) { show(Page.MEMORY) })
        put(host.pill("Review app permissions", false) { show(Page.ACCESS) })
    }

    /**
     * Personal Memory settings overview. Strictly lazy: never opens Keystore or reads
     * `personal_memory.enc` when entering this page or any ordinary settings screen.
     */
    private fun LinearLayout.memorySettings() {
        put(label("Personal memory stays encrypted on this phone and is never injected automatically. It is accessed only when a command genuinely needs a stored fact.", 14), 16)
        val enableSwitch = Switch(host).apply {
            text = "Enable personal memory"
            textSize = 16f
            minimumHeight = host.dp(52)
            switchPadding = host.dp(12)
            setTextColor(ink)
            isChecked = AgentSettings.memoryEnabled(host)
            setOnCheckedChangeListener { _, on -> AgentSettings.setMemoryEnabled(host, on) }
        }
        put(enableSwitch, 22)
        val tempSwitch = Switch(host).apply {
            text = "Temporary session without memory"
            textSize = 16f
            minimumHeight = host.dp(52)
            switchPadding = host.dp(12)
            setTextColor(ink)
            isChecked = AgentSettings.tempNoMemory(host)
            setOnCheckedChangeListener { _, on -> AgentSettings.setTempNoMemory(host, on) }
        }
        put(tempSwitch, 12)
        put(label("When enabled, the next session runs with personal memory completely disabled, then resets automatically.", 14), 6)
        put(host.pill("Manage memories") { show(Page.MEMORY_MANAGE) }, 22)
        put(label("Backup & restore", 18, ink), 32)
        put(label("Save an encrypted backup file to a place you choose. After uninstalling and reinstalling Freeride, restore that file with your passphrase. Freeride cannot recover a forgotten passphrase, and only the file plus passphrase can bring memories back.", 14))
        val auto = MemoryAutoBackup(host)
        if (auto.isEnabled()) {
            put(label("Auto-backup: on · ${auto.documentName()}", 14, accent), 10)
            if (auto.lastError().isNotBlank()) {
                put(label("The last automatic update failed. The file may have been moved or deleted — back up again to reconnect it.", 13), 4)
            }
        }
        if (backupMessage.isNotBlank()) {
            put(label(backupMessage, 14, accent).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, 10)
        }
        put(host.pill("Back up memories", false) { promptBackup() }, 12)
        put(host.pill("Restore from backup", false) { promptRestore() }, 10)
        if (auto.isEnabled()) {
            put(host.pill("Turn off auto-backup", false) {
                AlertDialog.Builder(host)
                    .setTitle("Turn off auto-backup?")
                    .setMessage("Freeride will stop updating ${auto.documentName()}. The backup file stays where it is, so you can still restore it later with your passphrase.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Turn off") { _, _ ->
                        auto.disable()
                        finishMemoryBackup("Auto-backup turned off. The backup file was not deleted.")
                    }.show()
            }, 10)
        }
    }

    /**
     * Explicit user-initiated memory manager. Only this screen loads entries from the encrypted
     * PersonalMemoryStore, and all values stay masked by default.
     */
    private fun LinearLayout.manageMemories() {
        val store = PersonalMemory.store(host)
        var entries = runCatching { store.listAllForManagement() }.getOrDefault(emptyList())
        val revealed = HashSet<String>()
        var query = ""

        val searchBox = field("Search memories by key or category", "", false).apply {
            inputType = InputType.TYPE_CLASS_TEXT
        }
        put(searchBox, 12)

        val listContainer = column()
        val countLabel = label("", 13)
        put(countLabel, 8)
        put(listContainer, 8)

        fun showEditor(existing: inc.`fun`.joyride.agent.memory.MemoryEntry? = null, onSaved: () -> Unit) {
            val form = LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(host.dp(20), host.dp(12), host.dp(20), host.dp(4))
            }
            val keyInput = field("Key (e.g. education.university)", existing?.key.orEmpty(), false).apply {
                inputType = InputType.TYPE_CLASS_TEXT
                isEnabled = existing == null
            }
            val valInput = field("Value", existing?.value.orEmpty(), false).apply {
                inputType = InputType.TYPE_CLASS_TEXT
                setSingleLine(false)
                maxLines = 4
            }
            form.addView(keyInput, LinearLayout.LayoutParams(-1, -2))
            form.addView(valInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = host.dp(10) })
            val dialog = AlertDialog.Builder(host)
                .setTitle(if (existing == null) "Add memory" else "Edit memory")
                .setView(form)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", null)
                .create()
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val rawKey = keyInput.text.toString().trim()
                    val rawVal = valInput.text.toString().trim()
                    val normKey = inc.`fun`.joyride.agent.memory.MemoryKeys.normalize(rawKey)
                    when {
                        !inc.`fun`.joyride.agent.memory.MemoryKeys.isValid(normKey) -> {
                            keyInput.error = "Use a dot-path key like education.university"
                        }
                        inc.`fun`.joyride.agent.memory.MemoryAuthorization.isForbiddenSecretKey(normKey) ||
                            inc.`fun`.joyride.agent.memory.MemoryAuthorization.isForbiddenSecretValue(rawVal) -> {
                            valInput.error = "Passwords, PINs, OTPs and card numbers cannot be saved"
                        }
                        rawVal.isEmpty() -> {
                            valInput.error = "Enter a value"
                        }
                        else -> {
                            val res = if (existing == null) store.save(normKey, rawVal) else store.update(existing.key, rawVal)
                            if (res is inc.`fun`.joyride.agent.memory.MemoryWriteResult.Ok) {
                                entries = runCatching { store.listAllForManagement() }.getOrDefault(emptyList())
                                revealed.remove(res.key)
                                dialog.dismiss()
                                onSaved()
                            } else {
                                valInput.error = "Could not save memory"
                            }
                        }
                    }
                }
            }
            dialog.show()
        }

        fun renderList() {
            listContainer.removeAllViews()
            val q = query.trim().lowercase()
            val filtered = if (q.isEmpty()) entries else entries.filter { e ->
                e.key.lowercase().contains(q) ||
                    inc.`fun`.joyride.agent.memory.MemoryPrivacy.categoryOf(e.key).lowercase().contains(q)
            }
            countLabel.text = if (entries.isEmpty()) "No saved memories yet"
            else "${filtered.size} of ${entries.size} saved · values masked by default"
            if (filtered.isEmpty()) return
            val grouped = filtered.groupBy { inc.`fun`.joyride.agent.memory.MemoryPrivacy.categoryOf(it.key) }
                .toSortedMap()
            for ((category, items) in grouped) {
                listContainer.put(label(category, 14, accent).apply {
                    gravity = Gravity.START
                    isAccessibilityHeading = true
                }, 16)
                for (item in items) {
                    val card = LinearLayout(host).apply {
                        orientation = LinearLayout.VERTICAL
                        background = GradientDrawable().apply {
                            cornerRadius = host.dp(16).toFloat()
                            setColor(0xff1c1c1e.toInt())
                        }
                        setPadding(host.dp(16), host.dp(12), host.dp(16), host.dp(12))
                    }
                    card.addView(label(item.key, 14, ink).apply { gravity = Gravity.START })
                    val shown = if (item.key in revealed) item.value
                    else inc.`fun`.joyride.agent.memory.MemoryPrivacy.maskValue(item.value)
                    card.addView(label(shown, 15, muted).apply { gravity = Gravity.START },
                        LinearLayout.LayoutParams(-1, -2).apply { topMargin = host.dp(4) })
                    val row = LinearLayout(host).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.END
                    }
                    fun actionBtn(textLabel: String, onTap: () -> Unit) = TextView(host).apply {
                        text = textLabel
                        textSize = 13f
                        setTextColor(accent)
                        setPadding(host.dp(12), host.dp(8), host.dp(4), host.dp(4))
                        setOnClickListener { onTap() }
                    }
                    row.addView(actionBtn(if (item.key in revealed) "Hide" else "Show") {
                        if (!revealed.remove(item.key)) revealed.add(item.key)
                        renderList()
                    })
                    row.addView(actionBtn("Edit") { showEditor(item) { renderList() } })
                    row.addView(actionBtn("Delete") {
                        AlertDialog.Builder(host)
                            .setTitle("Delete memory?")
                            .setMessage("Remove “${item.key}” from encrypted storage?")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Delete") { _, _ ->
                                store.forget(item.key)
                                revealed.remove(item.key)
                                entries = runCatching { store.listAllForManagement() }.getOrDefault(emptyList())
                                renderList()
                            }.show()
                    })
                    card.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = host.dp(4) })
                    listContainer.put(card, 8)
                }
            }
        }

        searchBox.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                query = s?.toString().orEmpty()
                renderList()
            }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })

        renderList()
        put(host.pill("Add memory") { showEditor(null) { renderList() } }, 20)
        put(host.pill("Clear all memories", false) {
            AlertDialog.Builder(host)
                .setTitle("Clear all memories?")
                .setMessage("Permanently delete every saved personal memory from this device?")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear all") { _, _ ->
                    store.clearAllForManagement()
                    revealed.clear()
                    entries = emptyList()
                    renderList()
                }.show()
        }, 10)
    }

    private fun finishMemoryBackup(message: String) {
        backupMessage = message
        if (page == Page.MEMORY) show(Page.MEMORY)
    }

    private fun runMemoryBackup(failure: String, work: () -> String) {
        backupMessage = "Working…"
        if (page == Page.MEMORY) show(Page.MEMORY)
        MemoryAutoBackup.submit {
            val message = runCatching(work).getOrElse { failure }
            if (!host.isDestroyed) host.runOnUiThread { finishMemoryBackup(message) }
        }
    }

    private fun promptBackup() {
        val entries = runCatching { PersonalMemory.store(host).listAllForManagement() }.getOrDefault(emptyList())
        if (entries.isEmpty()) {
            finishMemoryBackup("No memories to back up yet. Add one under Manage memories first.")
            return
        }
        val form = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(20), host.dp(8), host.dp(20), host.dp(4))
        }
        form.addView(label("Create a passphrase (at least ${MemoryBackup.MIN_PASSPHRASE_CHARS} characters) to encrypt the backup. You need it to restore memories after uninstalling or on a new phone. Freeride cannot recover a forgotten passphrase.", 13).apply {
            gravity = Gravity.START
        }, LinearLayout.LayoutParams(-1, -2))
        val pass = field("Passphrase", "", true)
        val confirm = field("Confirm passphrase", "", true)
        form.addView(pass, LinearLayout.LayoutParams(-1, -2).apply { topMargin = host.dp(12) })
        form.addView(confirm, LinearLayout.LayoutParams(-1, -2).apply { topMargin = host.dp(10) })
        val dialog = AlertDialog.Builder(host)
            .setTitle("Back up memories")
            .setView(ScrollView(host).apply { addView(form) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Choose file", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val password = pass.text.toString()
                when {
                    password.length < MemoryBackup.MIN_PASSPHRASE_CHARS ->
                        pass.error = "Use at least ${MemoryBackup.MIN_PASSPHRASE_CHARS} characters"
                    password != confirm.text.toString() ->
                        confirm.error = "Passphrases do not match"
                    else -> {
                        pendingBackupPassphrase = password
                        dialog.dismiss()
                        launchBackupCreate()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun promptRestore() {
        val form = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(20), host.dp(8), host.dp(20), host.dp(4))
        }
        form.addView(label("Choose an encrypted Freeride backup file and enter the passphrase you used to create it. Memories already on this phone are kept when they are newer than the backup copy.", 13).apply {
            gravity = Gravity.START
        }, LinearLayout.LayoutParams(-1, -2))
        val pass = field("Backup passphrase", "", true)
        form.addView(pass, LinearLayout.LayoutParams(-1, -2).apply { topMargin = host.dp(12) })
        val dialog = AlertDialog.Builder(host)
            .setTitle("Restore from backup")
            .setView(ScrollView(host).apply { addView(form) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Choose file", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val password = pass.text.toString()
                if (password.isEmpty()) {
                    pass.error = "Enter the backup passphrase"
                } else {
                    pendingRestorePassphrase = password
                    dialog.dismiss()
                    launchBackupOpen()
                }
            }
        }
        dialog.show()
    }

    private fun launchBackupCreate() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, MemoryBackup.DEFAULT_FILE_NAME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            backupCreate.launch(intent)
        } catch (_: Exception) {
            pendingBackupPassphrase = null
            finishMemoryBackup("This phone has no file picker app to save the backup.")
        }
    }

    private fun launchBackupOpen() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            backupOpen.launch(intent)
        } catch (_: Exception) {
            pendingRestorePassphrase = null
            finishMemoryBackup("This phone has no file picker app to open the backup.")
        }
    }

    private fun LinearLayout.about() {
        space()
        put(ImageView(host).apply { setImageResource(R.drawable.cursor) }, 12, 100, 100)
        put(label("Version ${BuildConfig.VERSION_NAME}", 18, ink))
        put(label("Based on Joyride by Thomas Dimson and contributors."))
        space()
        put(host.pill("View on GitHub") { openUrl(repo) })
        put(host.pill("Check for updates", false) { openUrl("$repo/releases/latest") })
    }
}
