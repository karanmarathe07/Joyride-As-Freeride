package inc.`fun`.joyride.wake

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.PowerManager
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlin.math.roundToInt

/**
 * Small non-touchable status pill for wake-listener states outside a live session.
 * It uses the existing accessibility overlay only when Freeride Controls is connected.
 */
internal object WakeIsland {
    private var host: SkydiveWindows? = null
    private var view: LinearLayout? = null
    private var labelView: TextView? = null
    private var dot: View? = null
    private var receiverRegistered = false
    private var receiverContext: Context? = null
    private var shownLabel: String? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = WakeEngine.syncIsland(context)
    }

    private fun dp(context: Context, n: Int) = (n * context.resources.displayMetrics.density).roundToInt()

    fun sync(context: Context, label: String?) {
        val ax = SkydiveWindows.instance
        val app = context.applicationContext
        if (label != null) ensureReceiver(app)
        if (label == null || ax == null) {
            hideView()
            return
        }
        val locked = ax.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        val interactive = ax.getSystemService(PowerManager::class.java)?.isInteractive != false
        if (locked || !interactive) {
            hideView()
            return
        }
        if (host !== ax || view == null) {
            hideView()
            host = ax
            build(ax)
        }
        if (shownLabel != label) {
            shownLabel = label
            labelView?.text = label
            dot?.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (label == "Waiting for wake word") 0xff34d399.toInt() else 0xfffbbf24.toInt())
            }
        }
    }

    private fun ensureReceiver(app: Context) {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") app.registerReceiver(receiver, filter)
            receiverRegistered = true
            receiverContext = app
        }
    }

    private fun build(ax: SkydiveWindows) {
        val row = LinearLayout(ax).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = GradientDrawable().apply {
                cornerRadius = dp(ax, 22).toFloat()
                setColor(0xee101014.toInt())
                setStroke(maxOf(1, dp(ax, 1)), 0x44ffffff)
            }
            setPadding(dp(ax, 12), dp(ax, 7), dp(ax, 14), dp(ax, 7))
        }
        val indicator = View(ax).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xff34d399.toInt())
            }
        }
        row.addView(indicator, LinearLayout.LayoutParams(dp(ax, 8), dp(ax, 8)).apply { marginEnd = dp(ax, 8) })
        val text = TextView(ax).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            includeFontPadding = false
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        }
        row.addView(text, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val wm = ax.getSystemService(WindowManager::class.java) ?: return
        val insets = wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout(),
        )
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = insets.top + dp(ax, 6)
            title = "FreeRide wake status"
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        runCatching { wm.addView(row, params) }.onSuccess {
            view = row
            labelView = text
            dot = indicator
            shownLabel = null
        }.onFailure {
            host = null
        }
    }

    private fun hideView() {
        val v = view ?: return
        view = null
        labelView = null
        dot = null
        shownLabel = null
        val ax = host
        host = null
        runCatching {
            (ax ?: SkydiveWindows.instance)?.getSystemService(WindowManager::class.java)?.removeViewImmediate(v)
        }
    }

    fun release() {
        hideView()
        val app = receiverContext
        receiverContext = null
        if (receiverRegistered && app != null) {
            receiverRegistered = false
            runCatching { app.unregisterReceiver(receiver) }
        }
    }
}
