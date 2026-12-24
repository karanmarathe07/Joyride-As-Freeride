package inc.`fun`.joyride

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import inc.`fun`.joyride.agent.AgentForeground
import inc.`fun`.joyride.agent.AgentSettings
import inc.`fun`.joyride.skydive.SkydiveWindows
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
    private val controlsConnected get() = SkydiveWindows.instance != null
    private var pendingStart = false
    private var wakeLaunch = false
    private lateinit var ui: FreerideUi

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        WakeEngine.init(applicationContext)
        wakeLaunch = intent?.action == WakeEngine.ACTION_WAKE_START
        ui = FreerideUi(this, ::openUrl, ::openAccessibility, ::toggleWake, ::refresh) {
            if (live) AgentForeground.active?.end() else startSession()
        }
        ui.attach(state, live || wakeLaunch)
        refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        ui.save(outState)
        super.onSaveInstanceState(outState)
    }

    private fun refresh() {
        if (!::ui.isInitialized) return
        ui.render(live, pendingStart, controlsEnabled, message)
    }

    private fun openAccessibility() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .putExtra(":settings:fragment_args_key", controls.flattenToString()))
            val hint = message.ifBlank { "Turn on ${getString(R.string.controls_name)}." }
            Toast.makeText(this, hint, Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Open Accessibility in Android Settings.", Toast.LENGTH_LONG).show()
        }
    }

    private fun controlsDisconnectedMessage(): String =
        if (isServiceEnabled(contentResolver, controls)) {
            // After an app update or a system kill, ColorOS can keep the service listed as "On"
            // while it is not bound; toggling it off and on reconnects it.
            "${getString(R.string.controls_name)} is on but not connected. Turn it off and on again in Accessibility settings."
        } else {
            "Turn on ${getString(R.string.controls_name)} in Accessibility settings first."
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
        ui.home()
        val problem = AgentSettings.problem(this)
        if (problem != null) {
            ui.editModel()
            message = problem
            refresh()
            return false
        }
        if (!controlsConnected) {
            message = controlsDisconnectedMessage()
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
        if (result == Activity.RESULT_OK && data != null && !live && SkydiveWindows.instance != null) {
            try {
                startForegroundService(Intent(this, AgentForeground::class.java).putExtra("projection", data))
                message = ""
            } catch (_: RuntimeException) {
                message = "Could not start the session. Try again."
                WakeEngine.onSessionHalted(this)
            }
        } else if (result == Activity.RESULT_OK && SkydiveWindows.instance == null) {
            message = controlsDisconnectedMessage()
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

    internal fun consumeWakeTest() = ui.consumeWakeTest()

    internal fun onWakeDetected() {
        if (AgentSettings.answerOnly(this) && canWakeStart()) {
            startActivity(Intent(this, inc.`fun`.joyride.wake.VoiceQuestionActivity::class.java))
        } else if (!startSession() && !live && !pendingStart) WakeEngine.onSessionHalted(this)
    }

    private fun handleWakeLaunch() {
        if (!wakeLaunch) return
        wakeLaunch = false
        if (WakeEngine.consumeWakeLaunch(this)) {
            onWakeDetected()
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
        WakeEngine.onPermissionsChanged(this)
        WakeEngine.onAppVisible(this)
        refresh()
        handleWakeLaunch()
    }

    override fun onPause() {
        ui.cancelWakeTest()
        visible.compareAndSet(this, null)
        super.onPause()
    }

}
