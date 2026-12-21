package inc.`fun`.joyride.skydive

import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.view.WindowManager.LayoutParams.*
import android.widget.*
import inc.`fun`.joyride.R
import inc.`fun`.joyride.agent.engine.TaskProgress
import inc.`fun`.joyride.agent.engine.AgentPhase
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** The cursor, ink, progress and messages never intercept user touches. */
internal class SkydiveOverlays(private val ax: SkydiveWindows, announcementMs: Long, stop: () -> Unit) : AutoCloseable {
    private val wm = ax.getSystemService(WindowManager::class.java)!!
    private fun dp(v: Int) = (v * ax.resources.displayMetrics.density).roundToInt()
    private fun layout(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(w, h, TYPE_ACCESSIBILITY_OVERLAY,
        FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or flags, PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.START
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
    private val topInset = wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
        WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
    private val banner = SkydiveAnnouncement(ax, announcementMs)
    private val ink = SkydiveInk(ax)
    private val pointer = SkydivePointer(ax)
    private val progress = SkydiveProgress(ax)
    // Separate, tightly bounded window so the rest of the screen remains touchable.
    private val stopButton = TextView(ax).apply {
        text = "Stop"
        contentDescription = "Stop Freeride session"
        gravity = Gravity.CENTER
        textSize = 15f
        setTextColor(Color.WHITE)
        setPadding(dp(18), dp(8), dp(18), dp(8))
        minimumHeight = dp(48)
        background = GradientDrawable().apply {
            setColor(0xf5222225.toInt())
            cornerRadius = dp(28).toFloat()
            setStroke(maxOf(1, dp(1)), 0x55ffffff)
        }
        setOnClickListener { stop() }
    }

    private var confirmation: ConfirmationHandle? = null
    /** True while the interactive confirmation card is on screen. */
    val isConfirming: Boolean get() = confirmation != null
    private val layer = FrameLayout(ax).apply {
        clipChildren = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(ink, MATCH_PARENT, MATCH_PARENT)
        addView(pointer, MATCH_PARENT, MATCH_PARENT)
        addView(banner, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { setMargins(dp(16), topInset + dp(8), dp(16), dp(48)) })
        addView(progress, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { setMargins(dp(20), 0, dp(20), dp(30)) })
    }
    init {
        pointer.connecting()
        wm.addView(layer, layout(MATCH_PARENT, MATCH_PARENT, FLAG_NOT_TOUCHABLE or FLAG_KEEP_SCREEN_ON))
    }

    fun connected(voice: Boolean) {
        if (voice) pointer.greet() else pointer.finishConnecting()
    }

    fun dismissGreeting() = pointer.dismissGreeting()

    fun announce(value: String) = banner.show(value).also { if (it) pointer.dismissGreeting() }

    fun updateProgress(value: TaskProgress) {
        progress.render(value)
        if (value.phase == AgentPhase.LISTENING && !isConfirming && layer.parent != null) {
            if (stopButton.parent == null) runCatching {
                wm.addView(stopButton, layout(WRAP_CONTENT, WRAP_CONTENT, FLAG_NOT_TOUCH_MODAL).apply {
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    x = dp(10)
                    title = "Freeride Stop"
                })
            }
        } else hideStop()
    }

    private fun hideStop() {
        if (stopButton.parent != null) runCatching { wm.removeViewImmediate(stopButton) }
    }

    fun draw(params: JSONObject, width: Int, height: Int): Boolean {
        if (!layer.isAttachedToWindow) return false
        if (params.optBoolean("clear")) {
            ink.clear()
            banner.dismiss()
            return true
        }
        return ink.add(params, width, height).also { if (it) pointer.dismissGreeting() }
    }

    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 100) {
        pointer.point(x, y, press, travelMs)
    }

    fun clearInk() = ink.clear()

    fun targetChanged(available: Boolean) {
        ink.clear()
        pointer.targetChanged(available)
        banner.dismiss()
    }

    /** Interactive confirmation card. Runs on the main thread; closes on tap or cancellation. */
    inner class ConfirmationHandle internal constructor(
        private val view: View,
        private val onResult: (Boolean) -> Unit,
    ) : AutoCloseable {
        private val done = AtomicBoolean(false)

        internal fun choose(approved: Boolean) {
            if (!done.compareAndSet(false, true)) return
            detach()
            onResult(approved)
        }

        override fun close() {
            if (done.compareAndSet(false, true)) detach()
        }

        private fun detach() {
            runCatching { wm.removeViewImmediate(view) }
        }
    }

    fun confirm(title: String, detail: String, positiveLabel: String = "Confirm", negativeLabel: String = "Cancel", onResult: (Boolean) -> Unit): ConfirmationHandle? {
        if (layer.parent == null) return null
        confirmation?.close()
        hideStop()
        val card = LinearLayout(ax).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setOnClickListener { }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
            background = GradientDrawable().apply {
                setColor(0xff16161d.toInt())
                cornerRadius = dp(20).toFloat()
                setStroke(maxOf(1, dp(1)), 0x44ffffff)
            }
            setPadding(dp(18), dp(16), dp(18), dp(12))
        }
        val titleView = TextView(ax).apply {
            text = title.take(80)
            textSize = 17f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            includeFontPadding = false
        }
        val detailView = TextView(ax).apply {
            text = detail.take(400)
            textSize = 14f
            setTextColor(0xffc9d2e0.toInt())
            includeFontPadding = false
            setLineSpacing(dp(2).toFloat(), 1.08f)
        }
        val buttonRow = LinearLayout(ax).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        fun cardButton(label: String, primary: Boolean) = Button(ax).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(if (primary) 0xff347aff.toInt() else 0xff2a2a33.toInt())
                cornerRadius = dp(12).toFloat()
            }
            stateListAnimator = null
            minimumHeight = dp(44)
            setPadding(dp(18), 0, dp(18), 0)
        }
        val cancel = cardButton(negativeLabel, primary = false)
        val confirmButton = cardButton(positiveLabel, primary = true)
        buttonRow.addView(cancel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            marginEnd = dp(8)
        })
        buttonRow.addView(confirmButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

        card.addView(titleView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        card.addView(detailView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        card.addView(buttonRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(12)
        })

        var holder: ConfirmationHandle? = null
        val handle = ConfirmationHandle(card) { approved ->
            if (confirmation === holder) confirmation = null
            onResult(approved)
        }
        holder = handle
        cancel.setOnClickListener { handle.choose(false) }
        confirmButton.setOnClickListener { handle.choose(true) }

        val width = minOf(ax.resources.displayMetrics.widthPixels - dp(32), dp(430)).coerceAtLeast(dp(240))
        val params = WindowManager.LayoutParams(
            width, WRAP_CONTENT, TYPE_ACCESSIBILITY_OVERLAY,
            FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(92)
            this.title = "Joyride confirmation"
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        return try {
            wm.addView(card, params)
            confirmation = handle
            handle
        } catch (_: Exception) {
            handle.close()
            null
        }
    }

    fun showEndPill(message: String): Boolean {
        if (SkydiveWindows.instance !== ax || layer.parent == null ||
            ax.getSystemService(android.app.KeyguardManager::class.java)!!.isKeyguardLocked ||
            !ax.getSystemService(android.os.PowerManager::class.java)!!.isInteractive) return false
        close()
        val icon = ax.getDrawable(R.drawable.cursor)!!.apply { setBounds(0, 0, dp(18), dp(18)) }
        val notice = TextView(ax).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            background = GradientDrawable().apply {
                setColor(0xff101014.toInt())
                cornerRadius = dp(32).toFloat()
                setStroke(maxOf(1, dp(1) - 1), 0x55ffffff)
            }
            text = message
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setCompoundDrawables(icon, null, null, null)
            compoundDrawablePadding = dp(7)
            setPadding(dp(17), dp(8), dp(17), dp(8))
            minimumHeight = dp(36)
        }
        wm.addView(notice, layout(WRAP_CONTENT, WRAP_CONTENT, FLAG_NOT_TOUCHABLE).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topInset + dp(6)
            title = "Freeride session end"
        })
        ax.keepEndPill(notice, 5_000L)
        return true
    }

    override fun close() {
        confirmation?.close()
        confirmation = null
        hideStop()
        targetChanged(false)
        if (layer.parent != null) wm.removeViewImmediate(layer)
    }
}
