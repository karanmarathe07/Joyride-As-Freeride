package inc.`fun`.joyride.draw

import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import org.json.JSONArray
import org.json.JSONObject

/**
 * Owns drawing state, expiry scheduling and the renderer view for one overlay session.
 * All methods must be called on the main thread.
 */
internal class DrawingLayer(context: Context) : AutoCloseable {
    private val store = DrawingStore()
    private val view = DrawingView(context, store)
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    @Volatile private var cachedRects: List<Rect> = emptyList()

    private val prune = Runnable {
        val now = SystemClock.uptimeMillis()
        val changed = store.prune(now)
        if (changed) notifyChanged()
        schedulePrune()
    }

    init {
        view.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) refreshMaskRects()
        }
    }

    val viewForLayer: View get() = view

    private fun notifyChanged() {
        view.onStoreChanged()
        refreshMaskRects()
    }

    private fun refreshMaskRects() {
        cachedRects = view.visibleScreenRects()
    }

    private fun defaultColor(): String? = DrawPalette.normalize(prefs.getString("draw_color", DrawingDefaults.DEFAULT_PEN))
    private fun defaultWidth(): Float = prefs.getInt("draw_width", DrawingDefaults.STROKE_WIDTH.toInt()).coerceIn(1, 12).toFloat()
    private fun defaultSpeed(): Float = prefs.getInt("draw_speed", DrawingDefaults.SPEED).coerceIn(25, 300) / 100f
    private fun defaultVisibleMs(): Long = prefs.getInt("draw_duration", DrawingDefaults.DURATION_SECONDS).coerceIn(2, 120) * 1000L
    private fun enabled(): Boolean = prefs.getBoolean("draw_enabled", DrawingDefaults.ENABLE)
    private fun autoAllowed(): Boolean = prefs.getBoolean("auto_annotate", DrawingDefaults.AUTO)

    private fun schedulePrune() {
        handler.removeCallbacks(prune)
        val next = store.nextExpiry() ?: return
        val delay = (next - SystemClock.uptimeMillis()).coerceAtLeast(1L)
        handler.postDelayed(prune, delay)
    }

    fun apply(request: DrawingRequest): DrawingResult {
        val now = SystemClock.uptimeMillis()
        return when (request) {
            is DrawingRequest.Annotate -> annotate(request, now)
            is DrawingRequest.Draw -> draw(request, now)
            is DrawingRequest.Style -> style(request, now)
            is DrawingRequest.Transform -> transform(request)
            is DrawingRequest.Remove -> remove(request)
            is DrawingRequest.Clear -> clear(request)
            is DrawingRequest.Keep -> keep(request)
            is DrawingRequest.Reconcile -> reconcile(request)
            is DrawingRequest.Undo -> undo()
            is DrawingRequest.Redo -> redo()
            DrawingRequest.Stop -> stop(now)
        }
    }

    private fun annotate(request: DrawingRequest.Annotate, now: Long): DrawingResult {
        if (!enabled()) return DrawingResult(false, "disabled", "Drawing & annotations are disabled in settings.")
        if (request.auto && !autoAllowed()) {
            return DrawingResult(false, "auto_disabled", "Automatic annotations are turned off in settings.")
        }
        val elements = AnnotationGeometry.build(request.shape, request.rect, request.text)
        val speed = request.animationSpeed?.coerceIn(0.25f, 3f) ?: defaultSpeed()
        val expires = if (request.persistent) null else now + (request.visibleMs ?: defaultVisibleMs())
        val group = store.add(
            elements = elements,
            now = now,
            persistent = request.persistent,
            expiresAt = expires,
            auto = request.auto,
            target = true,
            annotationShape = request.shape,
            annotationText = request.text,
            annotationPackage = request.packageName,
            annotationRole = request.role,
            annotationLabel = request.label,
            annotationResource = request.resourceShort,
            annotationRect = request.rect,
            color = request.color,
            strokeWidth = request.strokeWidth,
            animationSpeed = speed,
        )
        notifyChanged()
        schedulePrune()
        val data = JSONObject()
            .put("drawing_id", group.id)
            .put("auto", request.auto)
            .put("persistent", request.persistent)
            .put("shape", request.shape.wire)
            .put("color", group.colorOverride ?: DrawPalette.DEFAULT_COLOR)
        return DrawingResult(
            ok = true,
            status = if (request.auto) "annotated_auto" else "annotated",
            message = if (request.auto) "Automatic annotation shown briefly." else "Annotation drawn.",
            drawingId = group.id,
            ids = listOf(group.id),
            count = 1,
            data = data,
        )
    }

    private fun draw(request: DrawingRequest.Draw, now: Long): DrawingResult {
        if (!enabled()) return DrawingResult(false, "disabled", "Drawing & annotations are disabled in settings.")
        val plan = request.plan
        val compiled = if (plan.scene != null) {
            val result = SceneCompiler.compile(plan.scene, plan.color ?: defaultColor(), plan.strokeWidth ?: defaultWidth())
            if (result.error != null) return DrawingResult(false, "invalid", result.error)
            result.elements
        } else emptyList()
        val elements = compiled + plan.elements
        if (elements.isEmpty()) return DrawingResult(false, "invalid", "The drawing plan has no elements.")
        val persistent = plan.keep ?: request.persistent
        val visible = request.visibleMs ?: plan.durationMs ?: defaultVisibleMs()
        val expires = if (persistent) null else now + visible.coerceIn(500L, 120_000L)
        val group = store.add(
            elements = elements,
            now = now,
            persistent = persistent,
            expiresAt = expires,
            auto = false,
            color = plan.color,
            strokeWidth = plan.strokeWidth,
            animationSpeed = defaultSpeed(),
        )
        notifyChanged()
        schedulePrune()
        val data = JSONObject()
            .put("drawing_id", group.id)
            .put("elements", elements.size)
            .put("persistent", persistent)
        if (plan.scene != null) data.put("compiled_scene_elements", compiled.size)
        return DrawingResult(
            ok = true,
            status = "drawn",
            message = "Drawing added with ${elements.size} part" + if (elements.size == 1) "." else "s.",
            drawingId = group.id,
            ids = listOf(group.id),
            count = elements.size,
            data = data,
        )
    }

    private fun style(request: DrawingRequest.Style, now: Long): DrawingResult {
        val visible = request.visibleMs
        val count = store.style(
            selector = request.selector,
            color = request.color,
            strokeWidth = request.strokeWidth,
            animationSpeed = request.animationSpeed,
            visibleMs = visible,
            now = now,
        )
        if (count == 0) return DrawingResult(false, "not_found", "No matching drawing was found to restyle.")
        notifyChanged()
        schedulePrune()
        val data = JSONObject().put("updated", count)
        if (visible != null) data.put("visible_ms", visible)
        return DrawingResult(true, "styled", "Updated $count drawing" + if (count == 1) "." else "s.", data = data)
    }

    private fun transform(request: DrawingRequest.Transform): DrawingResult {
        val count = store.transform(
            selector = request.selector,
            dx = request.dx,
            dy = request.dy,
            widthScale = request.widthScale,
            heightScale = request.heightScale,
        )
        if (count == 0) return DrawingResult(false, "not_found", "No matching drawing was found to move or resize.")
        notifyChanged()
        val moved = request.dx != 0f || request.dy != 0f
        val resized = request.widthScale != 1f || request.heightScale != 1f
        val status = when {
            moved && resized -> "transformed"
            resized -> "resized"
            else -> "moved"
        }
        val data = JSONObject().put("updated", count)
        return DrawingResult(true, status, "Drawing $status.", data = data)
    }

    private fun remove(request: DrawingRequest.Remove): DrawingResult {
        val summary = store.remove(request.selector)
        if (summary.removed == 0) return DrawingResult(false, "not_found", "No matching drawing was found to remove.")
        notifyChanged()
        val data = JSONObject().put("groups", summary.groups).put("elements", summary.elements)
        return DrawingResult(true, "removed", "Removed ${summary.removed} drawing part(s).", count = summary.removed, data = data)
    }

    private fun clear(request: DrawingRequest.Clear): DrawingResult {
        val count = if (request.elementOnly) store.clearElementAnnotations() else store.clear()
        notifyChanged()
        schedulePrune()
        val data = JSONObject().put("count", count)
        return DrawingResult(
            ok = true,
            status = "cleared",
            message = if (count == 0) "Nothing to clear." else "Cleared $count drawing(s).",
            count = count,
            data = data,
        )
    }

    private fun keep(request: DrawingRequest.Keep): DrawingResult {
        val count = store.keep(request.selector)
        if (count == 0) return DrawingResult(false, "not_found", "No matching drawing was found to keep.")
        notifyChanged()
        schedulePrune()
        return DrawingResult(true, "kept", "Kept $count drawing(s) until cleared.", count = count, data = JSONObject().put("count", count))
    }

    private fun reconcile(request: DrawingRequest.Reconcile): DrawingResult {
        val changed = store.reconcile(request.updates)
        if (changed > 0) notifyChanged()
        schedulePrune()
        return DrawingResult(true, "updated", "Updated $changed annotation(s).", count = changed)
    }

    private fun undo(): DrawingResult {
        if (!store.undo()) return DrawingResult(false, "nothing_to_undo", "Nothing to undo.")
        notifyChanged()
        // Expiry is recalculated from the restored entries; a restored absolute expiry in the past prunes.
        schedulePrune()
        val data = JSONObject().put("can_undo", store.canUndo).put("can_redo", store.canRedo).put("groups", store.groups().size)
        return DrawingResult(true, "undone", "Undid the last drawing change.", count = store.groups().size, data = data)
    }

    private fun redo(): DrawingResult {
        if (!store.redo()) return DrawingResult(false, "nothing_to_redo", "Nothing to redo.")
        notifyChanged()
        schedulePrune()
        val data = JSONObject().put("can_undo", store.canUndo).put("can_redo", store.canRedo).put("groups", store.groups().size)
        return DrawingResult(true, "redone", "Redid the drawing change.", count = store.groups().size, data = data)
    }

    private fun stop(now: Long): DrawingResult {
        val animationsEnabled = runCatching { android.animation.ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)
        val stopped = store.abortAnimating(now, animationsEnabled)
        notifyChanged()
        return DrawingResult(true, "stopped", if (stopped == 0) "No drawing was in progress." else "Stopped drawing.", count = stopped)
    }

    fun annotationTargets(): List<AnnotationTarget> = store.annotationTargets()

    fun clearElementAnnotations(): Int {
        val count = store.clearElementAnnotations()
        if (count > 0) notifyChanged()
        schedulePrune()
        return count
    }

    fun reconcileUpdates(updates: List<ReconcileUpdate>): Int {
        val changed = store.reconcile(updates)
        if (changed > 0) notifyChanged()
        schedulePrune()
        return changed
    }

    fun stopDrawing() {
        stop(SystemClock.uptimeMillis())
    }

    /** Thread-safe snapshot updated on the main thread for capture/OCR masking. */
    fun visibleScreenRects(): List<Rect> = cachedRects

    override fun close() {
        handler.removeCallbacksAndMessages(null)
        store.clear()
        cachedRects = emptyList()
        view.close()
    }
}

/** Small JSON helper used by tool results and diagnostics. */
internal fun drawingIdsJson(ids: List<String>): JSONArray = JSONArray().also { arr -> ids.forEach { arr.put(it) } }
