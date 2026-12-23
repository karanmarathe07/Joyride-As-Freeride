package inc.`fun`.joyride.wake

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.IBinder
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.agent.AgentSettings

/** Microphone-only foreground service that keeps wake-word listening alive in the background. */
class WakeListenerService : Service() {
    companion object {
        const val ACTION_START = "inc.`fun`.joyride.action.WAKE_LISTEN_START"
        const val ACTION_STOP = "inc.`fun`.joyride.action.WAKE_LISTEN_STOP"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            WakeEngine.onStopListeningAction(applicationContext)
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(
            WakeEngine.CHANNEL_LISTENING,
            getString(R.string.wake_channel_listening),
            NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1,
            Intent(this, WakeListenerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 10,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, WakeEngine.CHANNEL_LISTENING)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.wake_listening_title))
            .setContentText(getString(R.string.wake_listening_text, AgentSettings.assistantName(this)))
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.notification_cursor),
                getString(R.string.wake_stop_listening), stop).build())
            .build()
        try {
            startForeground(WakeEngine.NOTIFY_LISTENING, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (_: RuntimeException) {
            WakeEngine.onServiceStartFailed(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }
        WakeEngine.onServiceReady(applicationContext)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        WakeEngine.onServiceDestroyed(applicationContext)
        super.onDestroy()
    }
}
