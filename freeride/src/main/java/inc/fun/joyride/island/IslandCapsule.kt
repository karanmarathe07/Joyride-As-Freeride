package inc.`fun`.joyride.island

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.*
import android.os.SystemClock
import inc.`fun`.joyride.agent.engine.*
import kotlin.math.*

internal class IslandCapsule(context: Context) : LinearLayout(context) {
    private fun dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
    private val shape = GradientDrawable()
    private val mark = Signal(context)
    val headline = TextView(context).apply {
        textSize = 14f; setTextColor(Color.WHITE); includeFontPadding = false
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val identity = TextView(context).apply { text = "FreeRide"; textSize = 12f; setTextColor(0xffa1a1aa.toInt()) }
    private val detail = TextView(context).apply { textSize = 13f; setTextColor(0xffa1a1aa.toInt()); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
    private val appIcon = ImageView(context).apply { visibility = GONE; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val trailing = Signal(context).apply { visibility = GONE }
    private var secondaryWave = false
    private var audioLevel = -1
    private var audioBands: FloatArray? = null
    private var lastPackage: String? = null
    fun application(pkg: String?) {
        if (pkg == lastPackage) return
        lastPackage = pkg
        val icon = pkg?.let { runCatching { context.packageManager.getApplicationIcon(it) }.getOrNull() }
        appIcon.setImageDrawable(icon)
        appIcon.visibility = if (icon == null) GONE else VISIBLE
    }
    private val header = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(appIcon, LayoutParams(dp(18),dp(18)).apply { marginEnd = dp(6) })
        addView(mark, LayoutParams(dp(32),dp(22)).apply { marginEnd = dp(7) })
        addView(headline, LayoutParams(-2,-2))
        addView(trailing,LayoutParams(dp(26),dp(16)).apply { marginStart = dp(5) })
    }
    var pause: () -> Unit = {}
    var stop: () -> Unit = {}
    var microphone: () -> Unit = {}
    private fun control(label: String, action: () -> Unit) = TextView(context).apply {
        text = label; textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; minimumHeight = dp(48)
        isFocusable = true; setOnClickListener { action() }
        background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x33ffffff),null,null)
    }
    private val pauseControl = control("Pause") { pause() }
    private val micControl = control("Mute") { microphone() }
    private val actions = LinearLayout(context).apply {
        listOf(micControl, pauseControl, control("Stop") { stop() }.apply { setTextColor(0xfffb7185.toInt()) }).forEach {
            addView(it, LayoutParams(0,-2,1f))
        }
    }
    init {
        orientation = VERTICAL; gravity = Gravity.CENTER; background = shape; clipToOutline = true; isFocusable = true
        addView(identity); addView(header); addView(detail); addView(actions,LayoutParams(-1,-2))
    }

    fun render(p: TaskProgress, settings: IslandSettings, expanded: Boolean, paused: Boolean, muted: Boolean, last: String?) {
        val label = if (paused && p.phase != AgentPhase.ERROR) "Paused" else p.islandLabel(settings.flag("privacy"))
        header.gravity = if (expanded) Gravity.CENTER_VERTICAL else Gravity.CENTER
        val changed = headline.text != label
        headline.text = label
        contentDescription = "$label. " + if (expanded) "Collapse FreeRide controls" else "Expand FreeRide controls"
        val accent = when (p.phase) {
            AgentPhase.LISTENING -> settings.accent
            AgentPhase.THINKING, AgentPhase.OBSERVING -> 0xffa78bfa.toInt()
            AgentPhase.SPEAKING -> IslandWaveStyle.speaking
            AgentPhase.DONE -> 0xff34d399.toInt()
            AgentPhase.ERROR -> 0xfffb7185.toInt()
            AgentPhase.RECOVERING, AgentPhase.WAITING_CONFIRMATION, AgentPhase.STOPPING -> 0xfffbbf24.toInt()
            else -> 0xffd4d4d8.toInt()
        }
        secondaryWave = !paused && p.phase in setOf(AgentPhase.ACTING,AgentPhase.OBSERVING,AgentPhase.VERIFYING,AgentPhase.THINKING)
        mark.configure(p.phase, paused, accent, settings.value(Dial.GAIN), settings.value(Dial.SPEED), label)
        trailing.configure(AgentPhase.LISTENING,false,settings.accent,settings.value(Dial.GAIN),settings.value(Dial.SPEED),"")
        meter(audioLevel, audioBands)
        shape.setColor(Color.argb(settings.value(Dial.OPACITY)*255/100,0,0,0))
        shape.cornerRadius = dp(settings.value(Dial.RADIUS)).toFloat().coerceAtMost(if (expanded) dp(28).toFloat() else Float.MAX_VALUE)
        val side = dp(if (expanded) 16 else 6)
        setPadding(side,dp(if (expanded) 8 else 0),side,dp(if (expanded) 4 else 0))
        identity.visibility = if (expanded) VISIBLE else GONE
        detail.text = when {
            p.phase == AgentPhase.ERROR -> "Session interrupted. Open FreeRide for details."
            p.phase == AgentPhase.STOPPING -> "Stopped by voice"
            p.phase == AgentPhase.RECOVERING -> "Checking the screen before retrying"
            p.phase == AgentPhase.WAITING_CONFIRMATION -> "Waiting for your approval"
            !settings.flag("privacy") && p.activeStepText != null -> p.activeStepText
            !settings.flag("privacy") && p.title.isNotBlank() -> p.title
            else -> last ?: ""
        }
        detail.visibility = if (expanded && detail.text.isNotBlank()) VISIBLE else GONE
        actions.visibility = if (expanded) VISIBLE else GONE
        pauseControl.text = if (paused) "Resume" else "Pause"
        micControl.text = if (muted) "Unmute" else "Mute"
        if (p.phase == AgentPhase.DONE || p.phase == AgentPhase.ERROR) mark.sample(-1)
        if (changed && isShown && ValueAnimator.areAnimatorsEnabled()) {
            headline.animate().cancel(); headline.alpha = .35f
            headline.animate().alpha(1f).setDuration(14500L / settings.value(Dial.SPEED)).start()
        }
    }
    private val touchPath = Path()
    private val touchRegion = Region()
    private val touchClip = Region()
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w,h,oldw,oldh)
        if (android.os.Build.VERSION.SDK_INT >= 33 && w > 0 && h > 0) {
            val r = shape.cornerRadius.coerceAtMost(h/2f)
            touchPath.reset(); touchPath.addRoundRect(0f,0f,w.toFloat(),h.toFloat(),r,r,Path.Direction.CW)
            touchClip.set(0,0,w,h); touchRegion.setPath(touchPath,touchClip)
            if (parent !is android.view.ViewGroup) rootSurfaceControl?.setTouchableRegion(touchRegion)
        }
    }
    fun meter(level: Int, bands: FloatArray? = null) {
        audioLevel = level
        audioBands = bands
        trailing.visibility = if (secondaryWave && level >= 0) VISIBLE else GONE
        if (secondaryWave) { trailing.sample(level, bands); mark.sample(-1, null) } else mark.sample(level, bands)
    }

    private class Signal(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        private val targets = FloatArray(IslandWaveStyle.BANDS)
        private val rendered = FloatArray(IslandWaveStyle.BANDS)
        private val waveColors = IntArray(15) { index ->
            val fraction = index / 14f
            val start = Color.rgb(158, 241, 182)
            val end = Color.rgb(255, 192, 102)
            Color.rgb(
                (Color.red(start) + (Color.red(end) - Color.red(start)) * fraction).roundToInt(),
                (Color.green(start) + (Color.green(end) - Color.green(start)) * fraction).roundToInt(),
                (Color.blue(start) + (Color.blue(end) - Color.blue(start)) * fraction).roundToInt(),
            )
        }
        private var lastFrameAt = 0L
        private var phase = AgentPhase.IDLE
        private var paused = false
        private var accent = Color.WHITE
        private var gain = 1f
        private var speed = 1f
        private var start = 0L
        private var audio = false
        private var label = ""
        fun configure(value: AgentPhase, hold: Boolean, color: Int, sensitivity: Int, rate: Int, text: String) {
            label = text
            if (phase != value) { start = SystemClock.uptimeMillis(); lastFrameAt = 0L }
            phase = value; paused = hold; accent = color; gain = sensitivity / 100f; speed = rate / 100f; invalidate()
        }
        fun sample(level: Int, bands: FloatArray? = null) {
            audio = level >= 0
            when {
                !audio -> targets.fill(0f)
                bands != null && bands.size == targets.size ->
                    for (i in targets.indices) targets[i] = (bands[i] * gain).coerceIn(0f, 1f)
                else -> {
                    val value = (level * gain / 100f).coerceIn(0f, 1f)
                    for (i in targets.indices) targets[i] = value * IslandWaveStyle.profile[i]
                }
            }
            invalidate()
        }
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat(); val cy = h / 2
            val animated = ValueAnimator.areAnimatorsEnabled() && isShown && windowVisibility == VISIBLE
            val elapsed = if (animated) (SystemClock.uptimeMillis() - start) * speed else 1000f
            paint.color = accent; paint.strokeWidth = h * .12f; paint.style = Paint.Style.FILL
            when {
                paused -> { c.drawLine(w*.4f,h*.3f,w*.4f,h*.7f,paint); c.drawLine(w*.6f,h*.3f,w*.6f,h*.7f,paint) }
                phase == AgentPhase.DONE -> {
                    val t = (elapsed / 220).coerceIn(0f,1f)
                    c.drawLine(w*.24f,cy,w*(.24f+.18f*min(1f,t*2)),h*(.5f+.18f*min(1f,t*2)),paint)
                    if (t > .5f) c.drawLine(w*.42f,h*.68f,w*(.42f+.34f*(t*2-1)),h*(.68f-.4f*(t*2-1)),paint)
                    if (t < 1 && animated) postInvalidateOnAnimation()
                }
                phase == AgentPhase.ERROR -> { c.drawLine(w*.5f,h*.24f,w*.5f,h*.55f,paint); c.drawCircle(w*.5f,h*.76f,h*.065f,paint) }
                phase == AgentPhase.STOPPING -> c.drawRoundRect(w*.33f,h*.33f,w*.67f,h*.67f,h*.09f,h*.09f,paint)
                phase == AgentPhase.LISTENING || phase == AgentPhase.SPEAKING -> {
                    val now = SystemClock.uptimeMillis()
                    val frameMs = if (lastFrameAt == 0L) 16f else (now - lastFrameAt).coerceIn(1L, 50L).toFloat()
                    lastFrameAt = now
                    val attack = if (animated) 1f - exp(-frameMs / 26f) else 1f
                    val release = if (animated) 1f - exp(-frameMs / 130f) else 1f
                    var settling = false
                    for (i in targets.indices) {
                        val target = targets[i]
                        val amount = if (target > rendered[i]) attack else release
                        val value = rendered[i] + (target - rendered[i]) * amount
                        rendered[i] = value
                        if (abs(target - value) > .004f) settling = true
                    }
                    paint.strokeWidth = w / 32f
                    for (i in waveColors.indices) {
                        val position = i.toFloat() * (rendered.size - 1) / (waveColors.size - 1)
                        val lower = position.toInt()
                        val upper = minOf(lower + 1, rendered.lastIndex)
                        val value = rendered[lower] + (rendered[upper] - rendered[lower]) * (position - lower)
                        val half = h * (.055f + value * .25f)
                        val x = w * (i + 1) / (waveColors.size + 1)
                        paint.color = waveColors[i]
                        c.drawLine(x, cy - half, x, cy + half, paint)
                    }
                    if (settling && animated) postInvalidateOnAnimation()
                }
                phase == AgentPhase.IDLE -> c.drawCircle(w/2,cy,h*.14f,paint)
                label == "Selecting" -> {
                    val t = (elapsed/210f).coerceIn(0f,1f); c.drawCircle(w/2,cy,h*(.12f+.12f*(1-t)),paint)
                    if (animated && t < 1) postInvalidateOnAnimation()
                }
                label == "Scrolling" -> {
                    val y = cy + h*.12f*sin(elapsed/310f); c.drawLine(w*.34f,y-h*.08f,w*.5f,y+h*.08f,paint); c.drawLine(w*.5f,y+h*.08f,w*.66f,y-h*.08f,paint)
                    if (animated) postInvalidateOnAnimation()
                }
                phase == AgentPhase.THINKING || phase == AgentPhase.OBSERVING || label == "Typing" -> {
                    for (i in 0..2) {
                        paint.alpha = (157+90*cos(elapsed/310.0-i*1.5)).toInt()
                        c.drawCircle(w*(.28f+i*.22f),cy,h*.09f,paint)
                    }
                    if (animated) postInvalidateOnAnimation()
                }
                else -> {
                    paint.style = Paint.Style.STROKE
                    c.drawArc(w/2-h*.28f,h*.22f,w/2+h*.28f,h*.78f,elapsed*.22f%360,235f,false,paint)
                    if (animated) postInvalidateOnAnimation()
                }
            }
        }
    }
}
