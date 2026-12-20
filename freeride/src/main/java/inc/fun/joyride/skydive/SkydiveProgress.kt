package inc.`fun`.joyride.skydive

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import inc.`fun`.joyride.agent.engine.AgentPhase
import inc.`fun`.joyride.agent.engine.TaskProgress
import kotlin.math.roundToInt

/**
 * Compact, non-interactive progress pill shown while a session is acting.
 * It sits below the announcement banner so it never hides the user's content for long.
 */
internal class SkydiveProgress(context: Context) : LinearLayout(context) {
    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private val phaseView = TextView(context).apply {
        textSize = 13f
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        setTextColor(Color.WHITE)
        includeFontPadding = false
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val latencyView = TextView(context).apply {
        textSize = 11f
        setTextColor(0xff9fb4d8.toInt())
        includeFontPadding = false
        maxLines = 1
    }
    private val planView = TextView(context).apply {
        textSize = 12f
        setTextColor(0xffd5deee.toInt())
        includeFontPadding = false
        maxLines = 6
        ellipsize = android.text.TextUtils.TruncateAt.END
        setLineSpacing(dp(2).toFloat(), 1f)
    }
    private val bars = inc.`fun`.joyride.art.VoiceBars(context)
    private val header = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(bars, LayoutParams(dp(44), dp(18)).apply { marginEnd = dp(6) })
        addView(phaseView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(latencyView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(10)
        })
    }

    init {
        orientation = VERTICAL
        visibility = View.GONE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        background = GradientDrawable().apply {
            setColor(0xe6141419.toInt())
            cornerRadius = dp(16).toFloat()
            setStroke(maxOf(1, dp(1)), 0x33ffffff)
        }
        setPadding(dp(14), dp(9), dp(14), dp(9))
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(planView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(5)
        })
    }

    fun render(progress: TaskProgress) {
        val hidden = progress.phase == AgentPhase.IDLE || progress.phase == AgentPhase.DONE || progress.phase == AgentPhase.ERROR
        if (hidden) {
            visibility = View.GONE
            return
        }
        val headline = buildString {
            append(progress.phaseLabel())
            val active = progress.activeStepText
            when {
                progress.phase == AgentPhase.ACTING && active != null -> append(" · ").append(active.take(48))
                progress.detail.isNotBlank() && progress.phase != AgentPhase.ACTING -> append(" · ").append(progress.detail.take(56))
                progress.title.isNotBlank() && progress.phase == AgentPhase.WAITING_CONFIRMATION -> append(" · ").append(progress.title.take(40))
            }
        }
        bars.visibility = if (progress.phase == AgentPhase.LISTENING) View.VISIBLE else View.GONE
        phaseView.text = headline
        val metrics = progress.metricsLine()
        latencyView.text = metrics
        latencyView.visibility = if (metrics.isBlank()) View.GONE else View.VISIBLE
        val plan = progress.planText()
        planView.text = plan
        planView.visibility = if (plan.isBlank()) View.GONE else View.VISIBLE
        visibility = View.VISIBLE
        // Gentle pulse while waiting for the user so the card is noticeable without being noisy.
        alpha = if (progress.phase == AgentPhase.WAITING_CONFIRMATION) 0.92f else 0.96f
    }
}
