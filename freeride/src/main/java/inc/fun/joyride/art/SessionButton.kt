package inc.`fun`.joyride.art

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.FrameLayout

internal fun Context.accessArt() = illustration(SkyView.Scene.ACCESS)
internal fun Context.providerArt() = illustration(SkyView.Scene.SIGN_IN)

internal class SessionButton(context: Context, tap: () -> Unit, menu: () -> Unit) : FrameLayout(context) {
    private val art = context.illustration(SkyView.Scene.HOME)
    // This API 30+ activity uses the platform Material theme and a fully custom surface.
    @android.annotation.SuppressLint("AppCompatCustomView")
    private val action = object : Button(context) {
        override fun setPressed(pressed: Boolean) {
            super.setPressed(pressed)
            val scale = if (pressed) .94f else 1f
            this@SessionButton.animate().scaleX(scale).scaleY(scale)
                .setInterpolator(if (pressed) null else OvershootInterpolator())
                .setDuration(if (pressed) 80 else 240).start()
        }
    }.apply {
        background = null
        stateListAnimator = null
        filterTouchesWhenObscured = true
        isAllCaps = false
        letterSpacing = -.02f
        includeFontPadding = false
        setTextColor(Color.WHITE)
        textSize = 23f
        typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 600, false)
        gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
        setPadding(0, 0, 0, context.dp(32))
        setOnClickListener { tap() }
        setOnLongClickListener { menu(); true }
    }

    init {
        addView(art, -1, -1)
        addView(action, -1, -1)
    }

    fun render(active: Boolean, pending: Boolean) {
        (art.getChildAt(0) as? SkyView)?.setLive(active)
        action.text = if (active) "Stop" else "Start"
        action.contentDescription = if (active) "Stop session" else "Start with voice"
        action.isEnabled = active || !pending
        action.isLongClickable = !active && !pending
    }
}

// Only the most recent input level crosses the audio/UI boundary.
internal object VoiceLevel {
    @Volatile private var last = 0L
    @Volatile private var level = 0f
    fun sample(peak: Int) {
        level = kotlin.math.sqrt(peak / 16000f).coerceAtMost(1f)
        last = SystemClock.elapsedRealtime()
    }
    fun current() = if (SystemClock.elapsedRealtime() - last < 220) level else 0f
}

internal class VoiceBars(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff67b3ff.toInt() }
    private val history = FloatArray(7)
    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val mid = height / 2f
        for (i in history.lastIndex downTo 1) history[i] = history[i-1]
        history[0] = VoiceLevel.current()
        for (i in history.indices) {
            val x = width / 2f + (i - 3) * 5*d
            val h = 1.5f*d + history[i] * (mid - 2*d)
            canvas.drawRoundRect(x-1.5f*d, mid-h, x+1.5f*d, mid+h, 2*d, 2*d, paint)
        }
        if (isShown && android.animation.ValueAnimator.areAnimatorsEnabled()) postInvalidateDelayed(65)
    }
}
