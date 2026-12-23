package inc.`fun`.joyride.agent

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.agent.engine.ActionExecutor
import inc.`fun`.joyride.agent.engine.AgentPhase
import inc.`fun`.joyride.agent.engine.AgentUi
import inc.`fun`.joyride.agent.engine.AnnotationTracker
import inc.`fun`.joyride.agent.engine.DeviceController
import inc.`fun`.joyride.agent.engine.GuidanceAction
import inc.`fun`.joyride.agent.engine.InterruptionState
import inc.`fun`.joyride.agent.engine.PrivacyMaskPlan
import inc.`fun`.joyride.agent.engine.PrivacyMasker
import inc.`fun`.joyride.agent.engine.ScreenRuntime
import inc.`fun`.joyride.agent.engine.ScreenSnapshot
import inc.`fun`.joyride.agent.engine.SessionEnv
import inc.`fun`.joyride.agent.engine.TaskBudget
import inc.`fun`.joyride.agent.engine.TaskMemory
import inc.`fun`.joyride.agent.engine.TaskProgress
import inc.`fun`.joyride.draw.DrawElement
import inc.`fun`.joyride.draw.DrawKind
import inc.`fun`.joyride.draw.DrawPalette
import inc.`fun`.joyride.draw.DrawPoint
import inc.`fun`.joyride.draw.DrawingPlan
import inc.`fun`.joyride.draw.DrawingPrivacy
import inc.`fun`.joyride.draw.DrawingRequest
import inc.`fun`.joyride.draw.DrawingResult
import inc.`fun`.joyride.skydive.SkydiveGesture
import inc.`fun`.joyride.skydive.SkydiveOverlays
import inc.`fun`.joyride.skydive.SkydiveWindows
import inc.`fun`.joyride.wake.WakeEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * One live voice/screen session. Owns the microphone, screen capture, accessibility runtime,
 * progress/confirmation overlays and the selected AI engine (Gemini Live or REST providers).
 */
class AgentForeground : Service() {
    companion object {
        private val current = MutableStateFlow<AgentForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
        private val _progress = MutableStateFlow(TaskProgress())
        /** Live progress of the active session; safe to observe from the settings screen. */
        val progress: StateFlow<TaskProgress> = _progress.asStateFlow()
        private const val CHANNEL = "session"
        private const val NOTIFY_LOADING = 1
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var ax: SkydiveWindows
    private val screen = Rect()
    private var controls: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var capture: ScreenCapture? = null
    private var runtime: ScreenRuntime? = null
    private var controller: DeviceController? = null
    private var env: SessionEnv? = null
    private val island = inc.`fun`.joyride.island.IslandSession()
    private val interruption = InterruptionState()
    private var target: SkydiveWindows.Target? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var engineJob: Job? = null
    private var status = "Starting…"
    private var lastStatus = ""
    private var failPending = false
    private val finished = AtomicBoolean(false)
    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("Screen locked")
    }

    override fun onBind(intent: Intent?) = null

    private val ui = object : AgentUi {
        override fun phase(text: String) {
            main.post { if (active === this@AgentForeground) status(text) }
        }

        override fun announce(text: String) {
            main.post { if (active === this@AgentForeground) controls?.announce(text) }
        }

        override fun toast(text: String) {
            main.post { Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show() }
        }

        override fun fail(text: String) {
            main.post {
                if (active !== this@AgentForeground) return@post
                failPending = true
                Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()
                status(text)
                val base = _progress.value
                _progress.value = base.copy(
                    phase = AgentPhase.ERROR,
                    detail = text.take(140),
                    updatedAt = SystemClock.elapsedRealtime(),
                )
                controls?.updateProgress(_progress.value)
                main.postDelayed({ end(text) }, 3500)
            }
        }

        override fun endSession(reason: String?) {
            main.post { end(reason) }
        }

        override fun onProgress(progress: TaskProgress) {
            main.post {
                if (active !== this@AgentForeground || failPending) return@post
                _progress.value = progress
                controls?.updateProgress(progress)
                status(progress.oneLine())
            }
        }

        override suspend fun confirm(title: String, detail: String): Boolean =
            confirmation(title, detail)

        override suspend fun continueSession(minutes: Int): Boolean {
            while (controls?.isConfirming == true) delay(200)
            return confirmation("Session ending soon",
                "Continue for another $minutes minutes? Voice and screen sharing stay active.",
                "Continue session", "End session")
        }

        private suspend fun confirmation(title: String, detail: String,
            positiveLabel: String = "Confirm", negativeLabel: String = "Cancel"): Boolean =
            withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine { continuation ->
                    val handle = controls?.confirm(title, detail, positiveLabel, negativeLabel) { approved ->
                        if (continuation.isActive) continuation.resume(approved)
                    }
                    if (handle == null) {
                        if (continuation.isActive) continuation.resume(false)
                        return@suspendCancellableCoroutine
                    }
                    continuation.invokeOnCancellation {
                        main.post { handle.close() }
                    }
                }
            }

        override fun showGuidance(action: GuidanceAction): Boolean = showGuidanceOnMain(action)

        override suspend fun draw(request: DrawingRequest): DrawingResult =
            withContext(Dispatchers.Main.immediate) { applyDrawing(request) }

        override fun stopDrawing() {
            main.post { if (active === this@AgentForeground) controls?.stopDrawing() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            end()
            stopSelf()
            return START_NOT_STICKY
        }
        if (active != null) return START_NOT_STICKY
        @Suppress("DEPRECATION")
        val projectionData = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra("projection", Intent::class.java)
        else intent?.getParcelableExtra<Intent>("projection")
        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW),
        )
        try {
            startForeground(
                NOTIFY_LOADING, buildNotification(status),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } catch (e: RuntimeException) {
            Log.w("JoyrideFree", "Could not start foreground session: " + e.javaClass.simpleName)
            WakeEngine.onSessionEnded(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }
        val access = SkydiveWindows.instance
        if (access == null || projectionData == null) {
            Toast.makeText(
                applicationContext,
                "Turn on Freeride Controls in Accessibility and try again.", Toast.LENGTH_LONG,
            ).show()
            WakeEngine.onSessionEnded(applicationContext)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        ax = access
        ax.dismissEndAlert()
        current.value = this
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF))
        }
        _progress.value = TaskProgress(updatedAt = SystemClock.elapsedRealtime())
        inc.`fun`.joyride.agent.realtime.RealtimeMetrics.reset()
        inc.`fun`.joyride.agent.memory.MemoryMetrics.reset()
        try {
            screen.set(ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds)
            val provider = AgentSettings.provider(applicationContext)
            val live = Providers.usesGeminiLive(applicationContext)
            val answerOnly = AgentSettings.answerOnly(applicationContext)
            val model = AgentSettings.model(applicationContext, provider.id)
            val key = AgentSettings.apiKey(applicationContext, provider.id)
            val installed = launchableApps(applicationContext)
            val overlays = SkydiveOverlays(ax, 4000L, island, {
                island.paused.value = !island.paused.value
                interruption.interruptForced()
                gesture?.cancel()
            }) { end() }
            controls = overlays
            val gestures = SkydiveGesture(ax, screen, overlays, 8000L)
            gesture = gestures
            overlays.connected(false)
            val projectionManager = getSystemService(MediaProjectionManager::class.java)!!
            val projection = projectionManager.getMediaProjection(Activity.RESULT_OK, projectionData)
                ?: throw IllegalStateException("No screen capture")
            var runtimeRef: ScreenRuntime? = null
            val memoryCache = inc.`fun`.joyride.agent.memory.TaskMemoryCache()
            fun privacyPlan(): PrivacyMaskPlan? {
                val raw = runtimeRef?.current()?.snapshot ?: return null
                val snap = PrivacyMasker.redactLocalValues(raw, memoryCache.localOnlyValues())
                return PrivacyMasker.plan(snap)
            }
            val cap = ScreenCapture(
                applicationContext, projection, island::mask,
                extraOverlayMasks = {
                    val drawing = controls?.drawingMaskRects().orEmpty()
                    val plan = privacyPlan()
                    if (plan == null || plan.withholdFrame) drawing
                    else drawing + plan.screenRects.map { r -> Rect(r.left, r.top, r.right, r.bottom) }
                },
                privacyWithhold = { fw, fh ->
                    val raw = runtimeRef?.current()?.snapshot
                    if (raw == null) true
                    else {
                        val snap = PrivacyMasker.redactLocalValues(raw, memoryCache.localOnlyValues())
                        PrivacyMasker.mustWithhold(PrivacyMasker.plan(snap), snap, fw, fh)
                    }
                },
            ) {
                main.post { end("Screen sharing stopped") }
            }
            capture = cap
            cap.start()
            val device = DeviceController(ax, overlays, gestures, interruption, island) { name -> openApp(name) }
            controller = device
            val screenRuntime = ScreenRuntime(
                context = applicationContext,
                ax = ax,
                capture = cap,
                scope = scope,
                screenBounds = { device.screenBounds() },
            )
            runtimeRef = screenRuntime
            runtime = screenRuntime
            scope.launch {
                screenRuntime.state.collect { st ->
                    if (st != null) main.post {
                        if (active === this@AgentForeground) reconcileDrawings(st.snapshot)
                    }
                }
            }
            // The Live engine owns the session deadline, including user-approved extensions.
            val budget = if (live) TaskBudget(maxDurationMs = Long.MAX_VALUE) else TaskBudget()
            val tempDisabled = AgentSettings.consumeTempNoMemory(applicationContext)
            val memEnabled = AgentSettings.memoryEnabled(applicationContext) && !tempDisabled
            // Strictly lazy: no Keystore, file, or database access happens here.
            val personalMemory = if (memEnabled) {
                inc.`fun`.joyride.agent.memory.PersonalMemoryStore(
                    inc.`fun`.joyride.agent.memory.KeystoreMemoryBackend(
                        java.io.File(applicationContext.filesDir, "personal_memory.enc"),
                    ),
                )
            } else null
            var executorRef: ActionExecutor? = null
            val memory = TaskMemory(
                budget = budget,
                startedAtMs = SystemClock.elapsedRealtime(),
                clock = { SystemClock.elapsedRealtime() },
                onObjectiveChanged = { _, _ -> executorRef?.clearTaskMemory("objective_changed") },
                onTaskCleared = { reason -> executorRef?.clearTaskMemory(reason) },
            )
            val executor = ActionExecutor(
                island = island,
                runtime = screenRuntime,
                controller = device,
                memory = memory,
                ui = ui,
                interruption = interruption,
                providerLabel = provider.label,
                live = live,
                answerOnly = answerOnly,
                installedApps = { installed },
                selfPackages = setOf(packageName),
                autoAnnotate = { AgentSettings.autoAnnotate(applicationContext) },
                annotationDurationMs = { AgentSettings.annotationDurationMs(applicationContext) },
                personalMemory = personalMemory,
                memoryCache = memoryCache,
            )
            executorRef = executor
            val sessionEnv = SessionEnv(
                island = island,
                context = applicationContext,
                capture = cap,
                runtime = screenRuntime,
                controller = device,
                interruption = interruption,
                memory = memory,
                executor = executor,
                ui = ui,
                installedApps = installed,
                providerLabel = provider.label,
                live = live,
                answerOnly = answerOnly,
                scope = scope,
                personalMemory = personalMemory,
                memoryCache = memoryCache,
            )
            env = sessionEnv
            observe()
            engineJob = scope.launch {
                var waited = 0
                while (capture?.latest() == null && waited < 60) {
                    delay(100)
                    waited++
                }
                try {
                    if (live) {
                        GeminiLiveEngine(sessionEnv, model, key).run()
                    } else {
                        AgentEngine(sessionEnv).run()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("JoyrideFree", "Engine stopped: " + e.javaClass.simpleName)
                    ui.fail("Session stopped: " + (e.message ?: e.javaClass.simpleName).take(140))
                }
            }
        } catch (e: Exception) {
            Log.w("JoyrideFree", "Session start failed: " + e.javaClass.simpleName)
            end("Could not start screen sharing. Check permissions and try again.")
            return START_NOT_STICKY
        }
        // Move off this app so the model sees the phone screen, not the settings screen.
        main.postDelayed({
            runCatching { ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) }
        }, 250)
        return START_NOT_STICKY
    }

    private fun buildNotification(text: String): Notification {
        val stop = PendingIntent.getService(
            this, 0, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE,
        )
        val open = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.notification_cursor)
            .setColor(0xff459dff.toInt())
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentTitle(getString(R.string.session_active))
            .setContentText(text)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.notification_cursor), "Stop", stop,
                ).build(),
            )
            .setOngoing(true)
            .build()
    }

    private fun status(text: String) {
        status = text
        if (text != lastStatus) {
            lastStatus = text
            val manager = getSystemService(NotificationManager::class.java)
            if (manager != null) runCatching { manager.notify(NOTIFY_LOADING, buildNotification(text)) }
        }
        MainActivity.update()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::ax.isInitialized) { observe(); controls?.island?.redraw() }
    }

    /** Updates overlay target visibility and capture size after window/config changes. */
    fun observe() {
        if (active !== this || !::ax.isInitialized) return
        val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val resized = bounds != screen
        val next = runCatching { ax.target() }.getOrNull()
        val changed = target?.id != next?.id || target?.app != next?.app || (target == null) != (next == null)
        if (!resized && !changed) return
        if (resized) {
            screen.set(bounds)
            capture?.resize(bounds.width(), bounds.height())
            controls?.clearElementAnnotations()
        }
        if (changed || resized) {
            controls?.targetChanged(next != null)
            target = next
        }
    }

    /** Accessibility event forwarded by [SkydiveWindows] for event-driven observation. */
    fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (active !== this) return
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && event.windowId == target?.id) {
            controls?.clearInk()
        }
        runtime?.onAccessibilityEvent(event.packageName?.toString())
        observe()
    }

    /** Physical user touch on the screen; ignored while Joyride itself is dispatching a gesture. */
    fun onUserTouch() {
        if (active !== this) return
        if (controls?.isConfirming == true) return
        interruption.interrupt()
    }

    /** Kept for callers that explicitly ask the session to cancel pending input. */
    fun interruptInput() {
        interruption.interrupt()
    }

    private fun applyDrawing(request: DrawingRequest): DrawingResult {
        val overlay = controls ?: return DrawingResult(false, "unavailable", "The drawing overlay is not ready.")
        return overlay.applyDrawing(request)
    }

    private fun reconcileDrawings(snapshot: ScreenSnapshot) {
        val overlay = controls ?: return
        val targets = overlay.annotationTargets()
        if (targets.isEmpty()) return
        val updates = AnnotationTracker.reconcile(targets, snapshot)
        if (updates.isNotEmpty()) overlay.applyReconcile(updates)
    }

    private fun showGuidanceOnMain(action: GuidanceAction): Boolean {
        if (action.clear) return applyDrawing(DrawingRequest.Clear()).ok
        val pts = action.points
        if (pts.isEmpty()) {
            return if (action.text.isNotBlank()) controls?.announce(action.text.take(240)) == true else false
        }
        val color = DrawPalette.normalize(action.color) ?: DrawPalette.normalize("blue")
        val elements = ArrayList<DrawElement>()
        if (pts.size >= 2) {
            val points = pts.take(60).map {
                DrawPoint(it.first.toFloat().coerceIn(0f, 1000f), it.second.toFloat().coerceIn(0f, 1000f))
            }
            val kind = when (action.shape.lowercase()) {
                "ellipse" -> DrawKind.OVAL
                "rectangle" -> DrawKind.ROUNDED_RECT
                "arrow" -> DrawKind.ARROW
                "star" -> DrawKind.STAR
                "parachute" -> DrawKind.PARACHUTE
                else -> DrawKind.FREEHAND
            }
            val chosen = when (kind) {
                DrawKind.OVAL, DrawKind.ROUNDED_RECT, DrawKind.STAR, DrawKind.PARACHUTE, DrawKind.ARROW ->
                    listOf(points.first(), points.last())
                else -> points
            }
            val distinct = chosen.size >= 2 && chosen[0] != chosen[1]
            if (distinct) elements += DrawElement(kind = kind, points = chosen, color = color, strokeWidth = 6f)
        } else {
            val p = pts[0]
            val point = DrawPoint(p.first.toFloat().coerceIn(0f, 1000f), p.second.toFloat().coerceIn(0f, 1000f))
            if (action.text.isNotBlank()) {
                elements += DrawElement(
                    DrawKind.LABEL, listOf(point),
                    text = DrawingPrivacy.sanitizeLabel(action.text, 120), color = color, strokeWidth = 6f,
                )
            } else {
                val r = 10f
                val x = point.x.coerceIn(r, 1000f - r)
                val y = point.y.coerceIn(r, 1000f - r)
                elements += DrawElement(
                    DrawKind.CIRCLE,
                    listOf(DrawPoint(x - r, y - r), DrawPoint(x + r, y + r)),
                    color = color, strokeWidth = 5f,
                )
            }
        }
        if (elements.isEmpty()) return false
        val result = applyDrawing(DrawingRequest.Draw(DrawingPlan(elements = elements), persistent = true))
        if (action.text.isNotBlank() && pts.size >= 2) controls?.announce(action.text.take(240))
        return result.ok
    }

    private fun openApp(name: String): Boolean {
        val raw = name.trim()
        if (raw.isEmpty()) return false
        packageManager.getLaunchIntentForPackage(raw)?.let {
            ax.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return true
        }
        val query = raw.lowercase()
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val matches = packageManager.queryIntentActivities(launcher, 0)
        val best = matches.firstOrNull { it.activityInfo.packageName.equals(raw, true) }
            ?: matches.firstOrNull { it.loadLabel(packageManager).toString().equals(raw, true) }
            ?: matches.firstOrNull { it.loadLabel(packageManager).toString().lowercase().contains(query) }
            ?: matches.firstOrNull { it.activityInfo.packageName.lowercase().contains(query) }
            ?: return false
        ax.startActivity(
            Intent(launcher)
                .setClassName(best.activityInfo.packageName, best.activityInfo.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        return true
    }

    fun end(reason: String? = null) {
        if (active !== this || !finished.compareAndSet(false, true)) return
        current.value = null
        ax.clearBinding()
        engineJob?.cancel()
        scope.cancel()
        main.removeCallbacksAndMessages(null)
        runCatching { gesture?.cancel() }
        runCatching { unregisterReceiver(locked) }
        runCatching { env?.close() }
        env = null
        Log.i("JoyrideMem", "session metrics: " + inc.`fun`.joyride.agent.memory.MemoryMetrics.summaryLine())
        runCatching { capture?.close() }
        capture = null
        controls?.close()
        controls = null
        val message = reason.orEmpty()
        if (message.isNotBlank()) Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        val finalProgress = _progress.value
        _progress.value = finalProgress.copy(
            phase = if (finalProgress.phase == AgentPhase.ERROR) AgentPhase.ERROR else AgentPhase.DONE,
            updatedAt = SystemClock.elapsedRealtime(),
        )
        MainActivity.update(message)
        WakeEngine.onSessionEnded(applicationContext)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        end()
        super.onDestroy()
    }
}
