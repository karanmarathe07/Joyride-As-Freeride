package inc.`fun`.joyride.island

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.widget.*
import inc.`fun`.joyride.agent.engine.AgentPhase
import inc.`fun`.joyride.agent.engine.TaskProgress
import kotlin.math.roundToInt

internal enum class Dial(val title: String, val low: Int, val high: Int, val initial: Int, val unit: String) {
    X("Horizontal offset", -140, 140, 0, "dp"), Y("Vertical offset", 0, 220, 0, "dp"),
    WIDTH("Width adjustment", -36, 84, 0, "dp"), HEIGHT("Height adjustment", -6, 32, 0, "dp"),
    RADIUS("Corner radius", 12, 52, 32, "dp"), GAIN("Waveform sensitivity", 30, 200, 100, "%"),
    SPEED("Animation speed", 50, 175, 100, "%"), OPACITY("Background opacity", 60, 100, 100, "%"),
    HOLD("Completion duration", 1, 8, 3, "s")
}

internal class IslandSettings(context: Context) {
    val prefs = context.getSharedPreferences("live_island", Context.MODE_PRIVATE)
    fun value(d: Dial) = prefs.getInt(d.name, d.initial).coerceIn(d.low, d.high)
    fun flag(key: String, default: Boolean = false) = prefs.getBoolean(key, default)
    val automatic get() = flag("auto", true)
    val accent get() = prefs.getInt("accent", 0xff67e8f9.toInt())
}

internal fun showIslandSettings(host: Activity) {
    val settings = IslandSettings(host)
    fun dp(n: Int) = (host.resources.displayMetrics.density * n).roundToInt()
    val column = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16),0,dp(16),dp(12)) }
    val preview = IslandCapsule(host)
    val stage = FrameLayout(host).apply { setBackgroundColor(0xff34444a.toInt()); addView(preview) }
    val form = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
    val panel = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        addView(stage, -1, dp(156))
        addView(ScrollView(host).apply { addView(column) })
    }
    val phases = listOf(AgentPhase.LISTENING, AgentPhase.THINKING, AgentPhase.ACTING, AgentPhase.VERIFYING,
        AgentPhase.SPEAKING, AgentPhase.RECOVERING, AgentPhase.STOPPING, AgentPhase.DONE, AgentPhase.ERROR, AgentPhase.IDLE)
    var index = 0
    var expanded = false
    fun draw() {
        val progress = TaskProgress(phase = phases[index], detail = "Open application", actions = 2)
        preview.render(progress, settings, expanded, false, false, null)
        val active = phases[index] in listOf(AgentPhase.SPEAKING, AgentPhase.LISTENING)
        preview.meter(if (active) 64 else -1, if (active) floatArrayOf(.62f,.86f,1f,.92f,.78f,.58f,.4f) else null)
        val manual = !settings.automatic
        val w = if (expanded) stage.width * 9 / 10 else dp(148 + if (manual) settings.value(Dial.WIDTH) else 0)
        val h = if (expanded) dp(144) else dp(38 + if (manual) settings.value(Dial.HEIGHT) else 0)
        val box = IslandGeometry.place(0, 0, stage.width, stage.height, stage.width / 2,
            if (manual) dp(settings.value(Dial.X)) else 0,
            dp(8 + if (manual) settings.value(Dial.Y) else 0), w, h)
        preview.layoutParams = FrameLayout.LayoutParams(box.w, box.h).apply { leftMargin = box.x; topMargin = box.y }
    }
    preview.setOnClickListener { expanded = !expanded; draw() }
    stage.addOnLayoutChangeListener { _, l,t,r,b,ol,ot,orr,ob -> if (r-l != orr-ol || b-t != ob-ot) draw() }
    column.addView(Button(host).apply { text = "Next preview state"; setOnClickListener { index = (index + 1) % phases.size; draw() } })
    column.addView(form)
    fun fields() {
        form.removeAllViews()
        fun toggle(title: String, key: String, default: Boolean) {
            form.addView(Switch(host).apply {
                text = title; minHeight = dp(48); isChecked = settings.flag(key, default)
                setOnCheckedChangeListener { _, on -> settings.prefs.edit().putBoolean(key,on).apply(); draw() }
            })
        }
        toggle("Enable Live Island","enabled",true); toggle("Automatic calibration","auto",true)
        toggle("Show while idle","idle",false); toggle("Hide in fullscreen","fullscreen",false)
        toggle("Show in landscape","landscape",true); toggle("Private action labels","privacy",false)
        toggle("Interaction haptics","haptic",true)
        for (d in Dial.entries) {
            val label = TextView(host)
            form.addView(label)
            val row = LinearLayout(host).apply { gravity = Gravity.CENTER_VERTICAL }
            val slider = SeekBar(host).apply { max = d.high - d.low; progress = settings.value(d) - d.low; contentDescription = d.title }
            fun refresh(v: Int) { label.text = "${d.title}  ·  $v ${d.unit}" }
            slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                    val v = value + d.low
                    val edit = settings.prefs.edit().putInt(d.name,v)
                    if (d.ordinal <= Dial.HEIGHT.ordinal && settings.automatic) {
                        edit.putBoolean("auto",false)
                        (form.getChildAt(1) as Switch).isChecked = false
                    }
                    edit.apply(); refresh(v); draw()
                }
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
            fun step(symbol: String, delta: Int) = Button(host).apply {
                text = symbol; contentDescription = (if (delta < 0) "Decrease " else "Increase ") + d.title
                setOnClickListener { slider.progress += delta }
            }
            refresh(settings.value(d)); row.addView(step("−",-1),dp(48),dp(48))
            row.addView(slider, LinearLayout.LayoutParams(0,dp(48),1f)); row.addView(step("+",1),dp(48),dp(48)); form.addView(row)
        }
        form.addView(Button(host).apply { text = "Listening accent"; setOnClickListener {
            val colors = listOf("#67E8F9","#A78BFA","#60A5FA","#34D399","#FFFFFF")
            AlertDialog.Builder(host).setItems(arrayOf("Cyan","Violet","Blue","Mint","White")) { _, i ->
                settings.prefs.edit().putInt("accent",Color.parseColor(colors[i])).apply(); draw()
            }.show()
        } })
    }
    fields()
    column.addView(Button(host).apply { text = "Reset to automatic calibration"; setOnClickListener {
        settings.prefs.edit().clear().apply(); fields(); draw()
    } })
    AlertDialog.Builder(host).setTitle("Live Island").setView(panel).setPositiveButton("Done",null)
        .setNeutralButton("Try placement") { _, _ ->
            val root = host.findViewById<FrameLayout>(android.R.id.content)
            val layer = FrameLayout(host)
            root.addView(layer,FrameLayout.LayoutParams(-1,-1))
            val sample = IslandSession()
            lateinit var island: LiveIsland
            var ended = false
            fun finish() {
                if (ended) return
                ended = true
                island.close(); root.removeView(layer)
            }
            island = LiveIsland(host,layer,sample,{ sample.paused.value = !sample.paused.value },::finish)
            island.update(TaskProgress(phase=phases[index],detail="Open application"))
            layer.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: android.view.View) {}
                override fun onViewDetachedFromWindow(v: android.view.View) = finish()
            })
            layer.postDelayed({ finish() },6000L)
        }.show()
}
