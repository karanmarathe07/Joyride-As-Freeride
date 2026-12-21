package inc.`fun`.joyride.agent.engine

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import inc.`fun`.joyride.skydive.SkydiveEditor
import inc.`fun`.joyride.skydive.SkydiveGesture
import inc.`fun`.joyride.skydive.SkydiveOverlays
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

sealed class NodeClickResult {
    data class Handled(val centerX: Int, val centerY: Int) : NodeClickResult()
    data class Fallback(val centerX: Int, val centerY: Int) : NodeClickResult()
    object Stale : NodeClickResult()
    data class Rejected(val reason: String) : NodeClickResult()
}

data class TypeOutcome(val ok: Boolean, val reason: String = "")

/** All device mutations run on the main thread. Accessibility clicks are preferred over gestures. */
internal class DeviceController(
    private val ax: SkydiveWindows,
    private val controls: SkydiveOverlays,
    private val gesture: SkydiveGesture,
    private val interruption: InterruptionState,
    private val island: inc.`fun`.joyride.island.IslandSession,
    private val openAppFn: (String) -> Boolean,
) {
    private val main = Handler(Looper.getMainLooper())

    private suspend fun <T> onMain(block: suspend () -> T): T = withContext(Dispatchers.Main.immediate) { block() }

    fun restoreIsland() = controls.island.restore()

    fun bounds(): IntRect = runCatching {
        val b = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        IntRect(b.left, b.top, b.right, b.bottom)
    }.getOrDefault(IntRect(0, 0, 1080, 1920))

    fun screenBounds(): IntRect = bounds()

    private fun windowRect(): Rect = runCatching {
        ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
    }.getOrDefault(Rect(0, 0, 1080, 1920))

    suspend fun clickNode(node: AccessibilityNodeInfo, longPress: Boolean): NodeClickResult = onMain {
        if (!runCatching { node.refresh() }.getOrDefault(false)) return@onMain NodeClickResult.Stale
        if (!runCatching { node.isEnabled }.getOrDefault(false)) return@onMain NodeClickResult.Rejected("disabled")
        if (!runCatching { node.isVisibleToUser }.getOrDefault(true)) return@onMain NodeClickResult.Rejected("not_visible")
        val wanted = if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        val supports = runCatching { node.actionList.any { it.id == wanted } }.getOrDefault(false)
        val clickable = if (longPress) runCatching { node.isLongClickable }.getOrDefault(false)
        else runCatching { node.isClickable }.getOrDefault(false)
        val rect = Rect()
        runCatching { node.getBoundsInScreen(rect) }
        if (rect.width() <= 0 || rect.height() <= 0) return@onMain NodeClickResult.Stale
        if (controls.island.uncover(rect)) {
            delay(40)
            if (!node.refresh() || ax.target()?.id != node.windowId) return@onMain NodeClickResult.Stale
        }
        if (island.paused.value) return@onMain NodeClickResult.Rejected("paused")
        if (supports && clickable) {
            controls.point(rect.exactCenterX(), rect.exactCenterY(), true, 90)
            val handled = runCatching { node.performAction(wanted) }.getOrDefault(false)
            if (handled) return@onMain NodeClickResult.Handled(rect.centerX(), rect.centerY())
        }
        NodeClickResult.Fallback(rect.centerX(), rect.centerY())
    }

    private suspend fun dispatchGesture(method: String, params: JSONObject, longPress: Boolean = false): Boolean =
        withContext(Dispatchers.Main.immediate) {
            val rect = windowRect()
            val startX = params.optInt("x", params.optInt("from_x", -1))
            val startY = params.optInt("y", params.optInt("from_y", -1))
            if (!rect.contains(startX, startY)) return@withContext false
            val endX = params.optInt("to_x", startX)
            val endY = params.optInt("to_y", startY)
            val path = Rect(minOf(startX,endX), minOf(startY,endY), maxOf(startX,endX)+1, maxOf(startY,endY)+1)
            if (controls.island.uncover(path)) {
                val target = ax.target() ?: return@withContext false
                delay(40)
                if (ax.target()?.id != target.id) return@withContext false
            }
            if (island.paused.value) return@withContext false
            suspendCancellableCoroutine<Boolean> { continuation ->
                val finished = AtomicBoolean(false)
                fun complete(ok: Boolean) {
                    if (finished.compareAndSet(false, true)) {
                        interruption.endInternalGesture()
                        if (continuation.isActive) continuation.resume(ok)
                    }
                }
                interruption.beginInternalGesture()
                continuation.invokeOnCancellation {
                    main.post {
                        runCatching { gesture.cancel() }
                        complete(false)
                    }
                }
                try {
                    gesture.apply(method, params, rect.width(), rect.height()) { ok -> complete(ok) }
                } catch (_: Exception) {
                    complete(false)
                }
            }
        }

    suspend fun tapPhysical(x: Int, y: Int, longPress: Boolean): Boolean {
        val rect = windowRect()
        if (!rect.contains(x, y)) return false
        val params = JSONObject().put("x", x).put("y", y)
        return dispatchGesture(if (longPress) "longpress" else "click", params, longPress)
    }

    suspend fun swipePhysical(fromX: Int, fromY: Int, toX: Int, toY: Int, durationMs: Int): Boolean {
        val rect = windowRect()
        if (!rect.contains(fromX, fromY) || !rect.contains(toX, toY)) return false
        val params = JSONObject()
            .put("x", fromX).put("y", fromY)
            .put("from_x", fromX).put("from_y", fromY)
            .put("to_x", toX).put("to_y", toY)
            .put("phase", "").put("duration", durationMs.coerceIn(60, 1500))
        return dispatchGesture("drag", params)
    }

    suspend fun scrollNode(node: AccessibilityNodeInfo, forward: Boolean): Boolean = onMain {
        if (!runCatching { node.refresh() }.getOrDefault(false)) return@onMain false
        if (!runCatching { node.isEnabled }.getOrDefault(false)) return@onMain false
        val wanted = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val supports = runCatching { node.actionList.any { it.id == wanted } }.getOrDefault(false)
        if (!supports || island.paused.value) return@onMain false
        runCatching { node.performAction(wanted) }.getOrDefault(false)
    }

    suspend fun typeText(text: String, replace: Boolean): TypeOutcome = onMain {
        controls.dismissGreeting()
        val first = runCatching { ax.target() }.getOrNull()
            ?: return@onMain TypeOutcome(false, "no_editable_focus")
        if (island.paused.value) return@onMain TypeOutcome(false, "paused")
        if (replace) {
            val selected = runCatching {
                SkydiveEditor.apply(ax, first, JSONObject().put("input_window", 0).put("key", "ctrl+a"), null)
            }.getOrDefault(false)
            if (!selected) return@onMain TypeOutcome(false, "select_all_failed")
            // Give IME-backed editors a moment to apply the select-all editor action.
            delay(120)
        }
        val target = (if (replace) runCatching { ax.target() }.getOrNull() else first)
            ?: return@onMain TypeOutcome(false, "no_editable_focus")
        if (island.paused.value) return@onMain TypeOutcome(false,"paused")
        val ok = runCatching {
            SkydiveEditor.apply(ax, target, JSONObject().put("input_window", 0), text)
        }.getOrDefault(false)
        TypeOutcome(ok, if (ok) "" else "commit_failed")
    }

    // search/done/next editor actions go through the IME connection (API 33+); below that they
    // report failure so the model can tap the visible button instead.
    @SuppressLint("NewApi")
    suspend fun pressKey(key: String): Boolean {
        controls.dismissGreeting()
        return withContext(Dispatchers.Main.immediate) {
            if (island.paused.value) return@withContext false
            when (key.lowercase()) {
                "back", "escape" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                "home" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                "recents" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                "search", "done", "next", "previous" -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@withContext false
                    val ime = ax.inputMethod ?: return@withContext false
                    val connection = ime.currentInputConnection ?: return@withContext false
                    val action = when (key.lowercase()) {
                        "search" -> EditorInfo.IME_ACTION_SEARCH
                        "done" -> EditorInfo.IME_ACTION_DONE
                        "next" -> EditorInfo.IME_ACTION_NEXT
                        else -> EditorInfo.IME_ACTION_PREVIOUS
                    }
                    connection.performEditorAction(action)
                    true
                }
                else -> {
                    val target = runCatching { ax.target() }.getOrNull() ?: return@withContext false
                    val chord = when (key.lowercase()) {
                        "return" -> "enter"
                        else -> key.lowercase()
                    }
                    runCatching {
                        SkydiveEditor.apply(ax, target, JSONObject().put("input_window", 0).put("key", chord), null)
                    }.getOrDefault(false)
                }
            }
        }
    }

    suspend fun openApp(packageOrLabel: String): Boolean = onMain {
        if (island.paused.value) return@onMain false
        runCatching { openAppFn(packageOrLabel) }.getOrDefault(false)
    }

    suspend fun cancelGesture() {
        withContext(Dispatchers.Main.immediate) { runCatching { gesture.cancel() } }
    }

    suspend fun pointerAt(x: Int, y: Int) {
        withContext(Dispatchers.Main.immediate) { runCatching { controls.point(x.toFloat(), y.toFloat(), true, 90) } }
    }
}
