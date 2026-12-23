package inc.`fun`.joyride.wake

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.agent.AgentForeground
import inc.`fun`.joyride.agent.AgentSettings

/** Android wiring for the optional “Hey Freeride” wake listener. All calls run on the main thread. */
// Holds only the application context; this object lives for the process lifetime.
@SuppressLint("StaticFieldLeak")
object WakeEngine : WakePort {
    const val ACTION_WAKE_START = "inc.`fun`.joyride.action.WAKE_START"
    const val CHANNEL_LISTENING = "wake_listening"
    const val CHANNEL_START = "wake_start"
    const val NOTIFY_LISTENING = 3
    const val NOTIFY_START = 4
    private const val PREFS = "wake"
    private const val PREF_WANTED = "listening"

    internal data class WakeUi(val checked: Boolean, val message: String, val canToggle: Boolean)

    private val main = Handler(Looper.getMainLooper())
    private var coordinator: WakeCoordinator? = null
    private lateinit var app: Context
    private lateinit var sherpa: SherpaWakeDetector
    private var notice = ""

    @Synchronized
    fun init(context: Context) {
        if (coordinator != null) return
        app = context.applicationContext
        PersonalWake.init(app)
        sherpa = SherpaWakeDetector(app)
        val detector = MainThreadDetector(sherpa, main)
        val wanted = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_WANTED, false)
        coordinator = WakeCoordinator(detector, this, initialWanted = wanted)
    }

    internal fun ui(context: Context): WakeUi {
        init(context)
        val c = coordinator ?: return WakeUi(false, "", true)
        val live = AgentForeground.active != null
        val permissions = hasWakePermissions(app)
        val message = when {
            !c.wanted -> notice
            c.sessionFlow -> app.getString(R.string.wake_status_session)
            c.blockedByPermission || !permissions ->
                notice.ifEmpty { app.getString(R.string.wake_permission_needed, AgentSettings.assistantName(app)) }
            c.listening && sherpa.noSignal -> "No microphone signal. Check Android microphone access and close other recording apps."
            c.listening && !sherpa.ready -> app.getString(R.string.wake_status_starting)
            c.listening -> app.getString(R.string.wake_status_listening, AgentSettings.assistantName(app))
            c.serviceStarting -> app.getString(R.string.wake_status_starting)
            c.pendingWake -> app.getString(R.string.wake_status_prompt)
            c.paused || c.needsReopen -> app.getString(R.string.wake_listener_unavailable)
            else -> app.getString(R.string.wake_status_resume, AgentSettings.assistantName(app))
        }
        val checked = c.wanted && !c.blockedByPermission && permissions &&
            (c.listening || c.serviceStarting || c.sessionFlow || c.pendingWake)
        return WakeUi(checked, message, !live)
    }

    internal fun permissionSummary(context: Context): String {
        init(context)
        val mic = app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notifications = android.os.Build.VERSION.SDK_INT < 33 ||
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val restricted = app.getSystemService(android.app.ActivityManager::class.java).isBackgroundRestricted
        return "Microphone: ${if (mic) "allowed" else "denied"} · Notifications: ${if (notifications) "allowed" else "denied"}" +
            "\nBackground restricted: ${if (restricted) "yes" else "no"} · Detector: ${if (isReady()) "ready" else "inactive or starting"}"
    }

    fun reloadName() {
        coordinator?.reloadName()
        stateChanged()
    }

    fun isReady() = coordinator?.listening == true && sherpa.ready && !sherpa.noSignal

    fun enable(context: Context) {
        init(context)
        notice = ""
        coordinator?.enable()
    }

    fun disable(context: Context) {
        init(context)
        notice = ""
        PersonalWake.cancel()
        coordinator?.disable()
        WakeIsland.release()
    }

    fun permissionDenied(context: Context, micGranted: Boolean, notificationsGranted: Boolean) {
        init(context)
        notice = when {
            !micGranted -> app.getString(R.string.wake_permission_microphone, AgentSettings.assistantName(app))
            !notificationsGranted -> app.getString(R.string.wake_permission_notifications)
            else -> ""
        }
        MainActivity.update()
        syncIslandNow()
    }

    fun onPermissionsChanged(context: Context) {
        init(context)
        val c = coordinator ?: return
        if (c.wanted && !hasWakePermissions(app)) c.onPermissionsLost()
        MainActivity.update()
    }

    fun onSessionStartRequested(context: Context) {
        init(context)
        coordinator?.onSessionStartRequested()
    }

    fun onSessionHalted(context: Context) {
        init(context)
        coordinator?.onSessionCancelled()
    }

    fun onSessionEnded(context: Context) {
        init(context)
        coordinator?.onSessionEnded()
    }

    fun onAppVisible(context: Context) {
        init(context)
        coordinator?.onAppVisible()
    }

    fun consumeWakeLaunch(context: Context): Boolean {
        init(context)
        return coordinator?.onWakeNotificationOpened() == true
    }

    fun onStopListeningAction(context: Context) {
        disable(context)
    }

    fun onServiceReady(context: Context) {
        init(context)
        coordinator?.onServiceReady()
    }

    fun onServiceDestroyed(context: Context) {
        init(context)
        coordinator?.onServiceDestroyed()
    }

    fun onServiceStartFailed(context: Context) {
        init(context)
        coordinator?.onServiceStartFailed()
    }

    override fun persistWanted(wanted: Boolean) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(PREF_WANTED, wanted).apply()
    }

    override fun hasPermissions(): Boolean = hasWakePermissions(app)

    override fun shouldReturnToWake(): Boolean = AgentSettings.wakeReturn(app)

    override fun isForeground(): Boolean {
        val activity = MainActivity.visible.value ?: return false
        if (!activity.canWakeStart()) return false
        if (app.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) return false
        if (app.getSystemService(PowerManager::class.java)?.isInteractive == false) return false
        return true
    }

    override fun isAppVisible(): Boolean {
        if (MainActivity.visible.value == null) return false
        if (app.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) return false
        return true
    }

    override fun consumeTest() = MainActivity.visible.value?.consumeWakeTest() == true

    private var commandRecorder: android.media.AudioRecord? = null
    internal fun claimCommandRecorder() = commandRecorder.also { commandRecorder = null }

    override fun prepareCommandCapture() {
        if (!AgentSettings.answerOnly(app)) return
        val mic = sherpa.takeDetectedRecorder() ?: return
        commandRecorder = mic
        main.postDelayed({
            if (commandRecorder === mic) {
                commandRecorder = null
                mic.release()
            }
        }, 1000)
    }

    override fun playWakeChime() {
        if (AgentSettings.wakeAckSound(app)) WakeSounds.chime(app)
    }

    override fun enterSessionFlow() {
        MainActivity.visible.value?.onWakeDetected()
    }

    override fun invokeBackgroundAssistant(): Boolean {
        val assistant = AssistantService.active ?: return false
        if (!AgentSettings.answerOnly(app) || app.getSystemService(KeyguardManager::class.java).isDeviceLocked ||
            !app.getSystemService(PowerManager::class.java).isInteractive) return false
        return try {
            assistant.showSession(null, 0)
            prepareCommandCapture()
            true
        } catch (_: RuntimeException) { false }
    }

    override fun showWakeNotification() {
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL_START, app.getString(R.string.wake_channel_start), NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(app, 11,
            Intent(app, MainActivity::class.java).setAction(ACTION_WAKE_START)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(app, CHANNEL_START)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(app.getString(R.string.wake_start_title))
            .setContentText(app.getString(R.string.wake_start_text, AgentSettings.assistantName(app)))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_CALL)
            .build()
        try {
            manager.notify(NOTIFY_START, notification)
        } catch (_: SecurityException) {
            // Notification access was revoked after the toggle was enabled.
        }
    }

    override fun cancelWakeNotification() {
        app.getSystemService(NotificationManager::class.java).cancel(NOTIFY_START)
    }

    override fun startListeningService(): Boolean = try {
        app.startForegroundService(Intent(app, WakeListenerService::class.java)
            .setAction(WakeListenerService.ACTION_START))
        true
    } catch (_: RuntimeException) {
        false
    }

    override fun stopListeningService() {
        app.stopService(Intent(app, WakeListenerService::class.java))
    }

    override fun listeningFailed() {
        PersonalWake.cancel()
        notice = app.getString(R.string.wake_failed)
    }

    override fun stateChanged() {
        if (coordinator?.listening == true) notice = ""
        MainActivity.update()
        syncIslandNow()
    }

    internal fun hasWakePermissions(context: Context): Boolean {
        val mic = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val notifications = android.os.Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        return mic && notifications
    }

    /** Keeps the small wake status pill in sync with the accessibility overlay when connected. */
    internal fun syncIsland(context: Context) {
        init(context)
        syncIslandNow()
    }

    private fun syncIslandNow() {
        if (!::app.isInitialized) return
        if (Looper.myLooper() == Looper.getMainLooper()) WakeIsland.sync(app, islandLabel())
        else main.post { if (::app.isInitialized) WakeIsland.sync(app, islandLabel()) }
    }

    private fun islandLabel(): String? {
        val c = coordinator ?: return null
        if (AgentForeground.active != null || c.sessionFlow) return null
        if (!c.wanted) return if (notice.isNotBlank()) "Wake listener unavailable" else null
        if (c.blockedByPermission || !hasWakePermissions(app)) return "Wake listener unavailable"
        if (c.listening && sherpa.noSignal) return "Wake listener unavailable"
        if (c.pendingWake || (c.listening && sherpa.ready)) return "Waiting for wake word"
        if (c.paused || c.needsReopen) return "Wake listener unavailable"
        return "Starting listener…"
    }

    /** Detector callbacks arrive on its audio thread. Move them to the main thread before state changes. */
    private class MainThreadDetector(
        private val inner: WakeDetector,
        private val handler: Handler,
    ) : WakeDetector {
        override fun start(onWake: () -> Unit, onError: (Throwable?) -> Unit) {
            inner.start(
                onWake = { handler.post(onWake) },
                onError = { error -> handler.post { onError(error) } },
            )
        }

        override fun release() = inner.release()
    }
}
