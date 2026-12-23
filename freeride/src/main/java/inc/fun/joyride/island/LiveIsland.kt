package inc.`fun`.joyride.island

import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.*
import android.os.Build
import android.os.PowerManager
import android.view.*
import android.view.WindowManager.LayoutParams.*
import android.widget.FrameLayout
import inc.`fun`.joyride.agent.engine.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlin.math.*

internal class LiveIsland(private val context: Context, private val layer: FrameLayout, private val session: IslandSession,
    private val togglePause: () -> Unit, private val stop: () -> Unit) : AutoCloseable {
    private val wm = context.getSystemService(WindowManager::class.java)!!
    private val settings = IslandSettings(context)
    private val capsule = IslandCapsule(context)
    // Inside the OS-reported cutout column only. The bridge has no input window or content.
    private val bridge = View(context).apply { setBackgroundColor(Color.BLACK); visibility = View.GONE }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val params = WindowManager.LayoutParams(1,1,if (context is android.app.Activity) TYPE_APPLICATION_PANEL else TYPE_ACCESSIBILITY_OVERLAY,
        FLAG_NOT_FOCUSABLE or FLAG_NOT_TOUCH_MODAL or FLAG_WATCH_OUTSIDE_TOUCH or FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT).apply {
        if (context is android.app.Activity) token = context.window.decorView.windowToken
        gravity = Gravity.TOP or Gravity.LEFT; title = "FreeRide Live Island"
        setFitInsetsTypes(0); layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
    private var progress = TaskProgress()
    private var recent: String? = null
    private var expanded = false
    private var closed = false
    private var hiddenForAction = false
    private var animation: ValueAnimator? = null
    private var destination: IslandBox? = null
    private var current: IslandBox? = null
    private var display = Rect()
    private var currentRegion = Rect()
    private val location = IntArray(2)
    private var action: AgentAction? = null
    private var mic = -1
    private var output = -1
    private var micBands: FloatArray? = null
    private var outputBands: FloatArray? = null
    private data class Audio(val mic: Int, val micBands: FloatArray?, val speaker: Int, val speakerBands: FloatArray?)
    private val refresh = Runnable { if (!closed) redraw() }
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _,_ -> schedule() }
    private var bridgeTop = 0
    private var bridgeWidth = 0
    private var bridgeCenter = 0
    private fun dp(n: Int) = (n * context.resources.displayMetrics.density).roundToInt()
    private fun feedback() { if (settings.flag("haptic",true)) capsule.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK) }
    private fun expand(value: Boolean) { expanded = value; redraw() }
    private fun pause() { feedback(); togglePause(); redraw() }

    init {
        layer.addView(bridge,FrameLayout.LayoutParams(1,1))
        layer.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> schedule() }
        layer.setOnApplyWindowInsetsListener { _, insets -> schedule(); insets }
        capsule.setOnClickListener { feedback(); expand(!expanded) }
        capsule.setOnLongClickListener { feedback(); stop(); true }
        capsule.pause = ::pause; capsule.stop = { feedback(); stop() }
        capsule.microphone = { feedback(); session.muted = !session.muted; redraw() }
        val gestures = GestureDetector(context,object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapConfirmed(e: MotionEvent) = capsule.performClick()
            override fun onDoubleTap(e: MotionEvent): Boolean { pause(); return true }
            override fun onLongPress(e: MotionEvent) { capsule.performLongClick() }
            override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float): Boolean {
                if (a == null || abs(b.y-a.y) < dp(18) || abs(vy) < abs(vx)) return false
                expand(vy > 0); return true
            }
        })
        capsule.setOnTouchListener { _,e ->
            if (e.action == MotionEvent.ACTION_OUTSIDE) { if (expanded) expand(false); false }
            else gestures.onTouchEvent(e)
        }
        capsule.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> updateRegion() }
        capsule.viewTreeObserver.addOnGlobalLayoutListener { updateRegion() }
        settings.prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        scope.launch { session.application.collect { capsule.application(it) } }
        scope.launch { session.action.collect { action = it; redraw() } }
        scope.launch {
            combine(session.mic, session.micBands, session.speaker, session.speakerBands) { a, ab, b, bb ->
                Audio(a, ab, b, bb)
            }.collect { audio ->
                mic = audio.mic; micBands = audio.micBands
                output = audio.speaker; outputBands = audio.speakerBands
                if (capsule.isShown) meterAudio()
            }
        }
    }
    private fun meterAudio() {
        val speaking = presented().phase == AgentPhase.SPEAKING
        val level = if (speaking) output else if (output >= 0) output else if (session.muted) -1 else mic
        val bands = when {
            speaking -> if (output >= 0) outputBands else null
            output >= 0 -> outputBands
            session.muted -> null
            else -> micBands
        }
        capsule.meter(level, bands)
    }
    private fun schedule() { layer.removeCallbacks(refresh); layer.post(refresh) }
    private var deferredAudio: TaskProgress? = null
    private var holdCompletion = false
    private val collapseCompletion = Runnable {
        holdCompletion = false; expanded = false
        progress = deferredAudio ?: TaskProgress()
        deferredAudio = null; redraw()
    }
    fun update(value: TaskProgress) {
        if (closed || progress.phase == AgentPhase.ERROR && value.phase != AgentPhase.ERROR) return
        if (holdCompletion && value.phase in listOf(AgentPhase.LISTENING, AgentPhase.IDLE)) {
            deferredAudio = value
            return
        }
        layer.removeCallbacks(collapseCompletion)
        holdCompletion = value.phase == AgentPhase.DONE
        deferredAudio = null
        if (holdCompletion) layer.postDelayed(collapseCompletion, settings.value(Dial.HOLD)*1000L)
        progress = value
        if (value.phase == AgentPhase.ACTING) recent = value.islandLabel(settings.flag("privacy"))
        redraw()
    }
    private fun presented(): TaskProgress {
        val a = action ?: return progress
        if (progress.phase !in listOf(AgentPhase.SPEAKING,AgentPhase.LISTENING)) return progress
        return progress.copy(phase = AgentPhase.ACTING, detail = a.summary())
    }
    private fun detach() {
        animation?.cancel(); destination = null; current = null; bridge.visibility = View.GONE
        if (capsule.parent != null) runCatching { wm.removeViewImmediate(capsule) }
        currentRegion.setEmpty(); session.region(null,display)
    }
    fun redraw() {
        if (closed) return
        val metrics = wm.currentWindowMetrics
        display = wm.maximumWindowMetrics.bounds
        val bounds = metrics.bounds
        val ins = layer.rootWindowInsets ?: metrics.windowInsets
        val safe = ins.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val ime = ins.getInsets(WindowInsets.Type.ime())
        val p = presented()
        if (hiddenForAction || !settings.flag("enabled",true) || !layer.isAttachedToWindow ||
            context.getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
            !context.getSystemService(PowerManager::class.java).isInteractive ||
            (!settings.flag("idle") && p.phase == AgentPhase.IDLE) ||
            (!settings.flag("landscape",true) && bounds.width() > bounds.height()) ||
            (settings.flag("fullscreen") && !ins.isVisible(WindowInsets.Type.statusBars()))) { detach(); return }
        val cut = ins.displayCutout?.boundingRectTop?.takeUnless { it.isEmpty }
        val center = cut?.centerX() ?: bounds.centerX()
        val safeTop = bounds.top + maxOf(safe.top,cut?.bottom ?: 0)
        val corner = if (Build.VERSION.SDK_INT >= 31)
            maxOf(ins.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0,
                ins.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)?.radius ?: 0) else 0
        val edge = maxOf(dp(6),corner - safe.top)
        val left = bounds.left + safe.left + edge
        val right = bounds.right - safe.right - edge
        val manual = !settings.automatic
        // Keep the capsule below system decorations when a cutout cannot be
        // incorporated without drawing a visible bridge into the status bar.
        bridgeWidth = 0
        bridgeCenter = center
        bridgeTop = safeTop
        val top = safeTop + dp(4)
        val bottom = bounds.bottom - max(safe.bottom,ime.bottom) - dp(6)
        meterAudio()
        capsule.render(p, settings, expanded, session.paused.value, session.muted,recent)
        val compact = when (p.phase) {
            AgentPhase.IDLE,AgentPhase.DONE -> 88
            AgentPhase.SPEAKING,AgentPhase.LISTENING,AgentPhase.STOPPING -> 142
            else -> 174
        }
        val w = if (expanded) ((right-left)*.91f).toInt() else
            max(dp(compact + if (manual) settings.value(Dial.WIDTH) else 0),
                ceil(capsule.headline.paint.measureText(capsule.headline.text.toString())).toInt()+dp(if (session.application.value != null) 96 else 64))
        capsule.measure(View.MeasureSpec.makeMeasureSpec(minOf(w,right-left).coerceAtLeast(1),View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
        val h = if (expanded) capsule.measuredHeight + dp(8) else
            max(capsule.measuredHeight,dp((if (compact < 100) 32 else 38) + if (manual) settings.value(Dial.HEIGHT) else 0))
        val target = IslandGeometry.place(left,top,right,bottom,center,if (manual) dp(settings.value(Dial.X)) else 0,
            if (manual) dp(settings.value(Dial.Y)) else 0,w,h)
        if (destination == target && capsule.parent != null) { updateRegion(); return }
        animation?.cancel(); destination = target
        val from = current
        if (from == null || !ValueAnimator.areAnimatorsEnabled() || from.y != target.y) apply(target)
        else animation = ValueAnimator.ofFloat(0f,1f).apply {
            duration = (if (expanded) 30000L else 22000L) / settings.value(Dial.SPEED)
            interpolator = android.animation.TimeInterpolator { t -> (1 - (1 + 7*t)*exp(-7*t)) / .992705f }
            addUpdateListener {
                val t = it.animatedValue as Float
                fun mix(a: Int,b: Int) = (a+(b-a)*t).roundToInt()
                apply(IslandBox(mix(from.x,target.x),target.y,mix(from.w,target.w),mix(from.h,target.h)))
            }; start()
        }
    }
    private fun apply(box: IslandBox) {
        if (current == box && capsule.parent != null) return
        params.x = box.x; params.y = box.y; params.width = box.w; params.height = box.h
        try {
            if (capsule.parent == null) wm.addView(capsule,params) else wm.updateViewLayout(capsule,params)
            current = box
        } catch (_: RuntimeException) { detach() }
    }
    private fun updateRegion() {
        if (closed || !capsule.isAttachedToWindow || capsule.width == 0) return
        capsule.getLocationOnScreen(location)
        currentRegion.set(location[0],location[1],location[0]+capsule.width,location[1]+capsule.height)
        val visibleBridge = bridgeWidth > 0 && currentRegion.top == current?.y && currentRegion.top > bridgeTop
        bridge.visibility = if (visibleBridge) View.VISIBLE else View.GONE
        if (visibleBridge) {
            val lp = bridge.layoutParams as FrameLayout.LayoutParams
            val x = bridgeCenter-bridgeWidth/2
            val h = currentRegion.top-bridgeTop
            if (lp.width != bridgeWidth || lp.height != h || lp.leftMargin != x || lp.topMargin != bridgeTop) {
                lp.width = bridgeWidth; lp.height = h; lp.leftMargin = x; lp.topMargin = bridgeTop; bridge.layoutParams = lp
            }
        }
        session.region(Rect(currentRegion).apply { if (visibleBridge) top = bridgeTop },display)
    }
    fun uncover(rect: Rect): Boolean {
        if (!Rect.intersects(currentRegion,rect)) return false
        hiddenForAction = true; detach(); return true
    }
    fun restore() { if (hiddenForAction) { hiddenForAction = false; redraw() } }
    override fun close() {
        closed = true; scope.cancel(); layer.removeCallbacks(refresh); layer.removeCallbacks(collapseCompletion)
        settings.prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        detach(); layer.removeView(bridge)
    }
}
