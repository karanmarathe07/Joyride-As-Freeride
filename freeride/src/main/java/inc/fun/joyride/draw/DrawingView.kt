package inc.`fun`.joyride.draw

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathEffect
import android.graphics.PathMeasure
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.view.WindowInsets
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Parses the safe SVG path subset emitted by Rough.js and [SketchGeometry] into an Android
 * [Path]. Supports M/L/H/V/C/S/Q/T/Z (absolute and relative) and scientific notation.
 */
internal object SketchPathParser {
    private val tokenRegex = Regex("[MmLlHhVvCcSsQqTtZz]|[-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?")

    fun toPath(d: String): Path? {
        if (d.isBlank() || d.length > 400_000) return null
        return try {
            parse(d)
        } catch (_: Throwable) {
            null
        }
    }

    private fun parse(d: String): Path? {
        val tokens = tokenRegex.findAll(d).map { it.value }.toList()
        if (tokens.isEmpty() || tokens.size > 220_000) return null
        val path = Path()
        var i = 0
        var cmd = ' '
        var cx = 0f
        var cy = 0f
        var startX = 0f
        var startY = 0f
        var lastCtrlX = 0f
        var lastCtrlY = 0f
        var prevCmd = ' '
        var segments = 0
        fun num(): Float = tokens[i++].toFloat()
        while (i < tokens.size) {
            val t = tokens[i]
            if (t.length == 1 && t[0].isLetter()) {
                cmd = t[0]
                i++
                if (cmd == 'Z' || cmd == 'z') {
                    path.close()
                    cx = startX
                    cy = startY
                    prevCmd = cmd
                    if (++segments > 40_000) return null
                    continue
                }
            }
            if (cmd == ' ' || cmd == 'Z' || cmd == 'z') return null
            if (++segments > 40_000) return null
            when (cmd) {
                'M', 'm' -> {
                    val x = num()
                    val y = num()
                    if (cmd == 'm') { cx += x; cy += y } else { cx = x; cy = y }
                    path.moveTo(cx, cy)
                    startX = cx
                    startY = cy
                    cmd = if (cmd == 'm') 'l' else 'L'
                    prevCmd = cmd
                }
                'L', 'l' -> {
                    val x = num()
                    val y = num()
                    if (cmd == 'l') { cx += x; cy += y } else { cx = x; cy = y }
                    path.lineTo(cx, cy)
                    prevCmd = cmd
                }
                'H', 'h' -> {
                    val x = num()
                    cx = if (cmd == 'h') cx + x else x
                    path.lineTo(cx, cy)
                    prevCmd = cmd
                }
                'V', 'v' -> {
                    val y = num()
                    cy = if (cmd == 'v') cy + y else y
                    path.lineTo(cx, cy)
                    prevCmd = cmd
                }
                'C', 'c' -> {
                    val x1 = num(); val y1 = num(); val x2 = num(); val y2 = num(); val x = num(); val y = num()
                    val ax1: Float; val ay1: Float; val ax2: Float; val ay2: Float; val ax: Float; val ay: Float
                    if (cmd == 'c') {
                        ax1 = cx + x1; ay1 = cy + y1; ax2 = cx + x2; ay2 = cy + y2; ax = cx + x; ay = cy + y
                    } else {
                        ax1 = x1; ay1 = y1; ax2 = x2; ay2 = y2; ax = x; ay = y
                    }
                    path.cubicTo(ax1, ay1, ax2, ay2, ax, ay)
                    lastCtrlX = ax2; lastCtrlY = ay2; cx = ax; cy = ay
                    prevCmd = cmd
                }
                'S', 's' -> {
                    val x2 = num(); val y2 = num(); val x = num(); val y = num()
                    val rx = if (prevCmd == 'C' || prevCmd == 'c' || prevCmd == 'S' || prevCmd == 's') 2 * cx - lastCtrlX else cx
                    val ry = if (prevCmd == 'C' || prevCmd == 'c' || prevCmd == 'S' || prevCmd == 's') 2 * cy - lastCtrlY else cy
                    val ax2: Float; val ay2: Float; val ax: Float; val ay: Float
                    if (cmd == 's') { ax2 = cx + x2; ay2 = cy + y2; ax = cx + x; ay = cy + y } else { ax2 = x2; ay2 = y2; ax = x; ay = y }
                    path.cubicTo(rx, ry, ax2, ay2, ax, ay)
                    lastCtrlX = ax2; lastCtrlY = ay2; cx = ax; cy = ay
                    prevCmd = cmd
                }
                'Q', 'q' -> {
                    val x1 = num(); val y1 = num(); val x = num(); val y = num()
                    val ax1: Float; val ay1: Float; val ax: Float; val ay: Float
                    if (cmd == 'q') { ax1 = cx + x1; ay1 = cy + y1; ax = cx + x; ay = cy + y } else { ax1 = x1; ay1 = y1; ax = x; ay = y }
                    path.quadTo(ax1, ay1, ax, ay)
                    lastCtrlX = ax1; lastCtrlY = ay1; cx = ax; cy = ay
                    prevCmd = cmd
                }
                'T', 't' -> {
                    val x = num(); val y = num()
                    val rx = if (prevCmd == 'Q' || prevCmd == 'q' || prevCmd == 'T' || prevCmd == 't') 2 * cx - lastCtrlX else cx
                    val ry = if (prevCmd == 'Q' || prevCmd == 'q' || prevCmd == 'T' || prevCmd == 't') 2 * cy - lastCtrlY else cy
                    val ax: Float; val ay: Float
                    if (cmd == 't') { ax = cx + x; ay = cy + y } else { ax = x; ay = y }
                    path.quadTo(rx, ry, ax, ay)
                    lastCtrlX = rx; lastCtrlY = ry; cx = ax; cy = ay
                    prevCmd = cmd
                }
                else -> return null
            }
        }
        return path
    }
}

/**
 * Transparent, non-interactive renderer for the drawing layer.
 * Supports the sketch pipeline (local Rough.js via JavaScriptEngine with deterministic native
 * fallback), classic clean shapes, progressive stroke reveal, handwritten typography, smart
 * labels, contrast underlays and fade-out. Geometry and text layouts are cached and frames are
 * only scheduled while something is animating or fading.
 */
internal class DrawingView(context: Context, private val store: DrawingStore) : View(context) {
    private val density = resources.displayMetrics.density
    private val scaled = density * resources.configuration.fontScale
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private var safeLeft = 0
    private var safeTop = 0
    private var safeRight = 0
    private var safeBottom = 0

    private class SketchEntry(val path: Path, val role: SketchRole, val widthScale: Float)

    private class LabelCache {
        var layout: StaticLayout? = null
        var textPaint: TextPaint? = null
        var left = 0f
        var top = 0f
        var right = 0f
        var bottom = 0f
        var side = 0f
        var pad = 0f
        var radius = 0f
        var wrapWidth = 0
        var targetX: Float? = null
        var targetY: Float? = null
        var connector = false
    }

    private class ElementCache {
        var pathKey = ""
        var classicPath: Path? = null
        var sketch: List<SketchEntry> = emptyList()
        var label: LabelCache? = null
        var labelKey = ""
    }

    private val caches = HashMap<String, ElementCache>()
    private val jsCache = HashMap<String, List<SketchPath>>()
    private val jsRequested = HashSet<String>()
    private var cacheWidth = -1
    private var cacheHeight = -1
    private var frameScheduled = false
    private var closed = false

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val selectPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val stepTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
    }
    private val pathMeasure = PathMeasure()
    private val partialPath = Path()
    private val scratch = RectF()
    private val selectRect = RectF()
    private val boundsScratch = RectF()
    private val dash: PathEffect = DashPathEffect(floatArrayOf(7 * density, 5 * density), 0f)

    private val frame = object : Runnable {
        override fun run() {
            frameScheduled = false
            invalidate()
            scheduleFrames()
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    private fun styleSketch(): Boolean =
        prefs.getString("draw_style", DrawingDefaults.STYLE_SKETCH) != DrawingDefaults.STYLE_CLASSIC

    private fun handwrittenEnabled(): Boolean =
        prefs.getBoolean("draw_handwritten_text", DrawingDefaults.HANDWRITTEN)

    private fun autoContrast(): Boolean =
        prefs.getBoolean("draw_auto_contrast", DrawingDefaults.AUTO_CONTRAST)

    private fun defaultRoughness(): Float =
        prefs.getFloat("draw_roughness", DrawingDefaults.ROUGHNESS).coerceIn(0.3f, 3.5f)

    private fun defaultStrokeDp(): Float =
        prefs.getInt("draw_width", DrawingDefaults.STROKE_WIDTH.toInt()).coerceIn(1, 12).toFloat()

    private fun defaultFontKey(): String =
        prefs.getString("draw_font", DrawingDefaults.DEFAULT_FONT) ?: DrawingDefaults.DEFAULT_FONT

    fun onStoreChanged() {
        caches.clear()
        invalidate()
        scheduleFrames()
    }

    fun close() {
        closed = true
        removeCallbacks(frame)
        frameScheduled = false
        caches.clear()
        jsCache.clear()
        jsRequested.clear()
    }

    private fun animationsEnabled(): Boolean =
        prefs.getBoolean("draw_live_preview", true) &&
            runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)

    private fun needsFrames(now: Long): Boolean {
        for (g in store.groups()) {
            if (!DrawingAnimation.isDone(g, now, true)) return true
            val exp = g.expiresAt
            if (exp != null && exp - now <= DrawingAnimation.FADE_OUT_MS) return true
        }
        return false
    }

    private fun scheduleFrames() {
        if (closed || width <= 0 || height <= 0) return
        if (!animationsEnabled()) return
        if (needsFrames(SystemClock.uptimeMillis()) && !frameScheduled) {
            frameScheduled = true
            postOnAnimation(frame)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        rootWindowInsets?.let { applyInsets(it) }
        scheduleFrames()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frame)
        frameScheduled = false
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != cacheWidth || h != cacheHeight) {
            cacheWidth = w
            cacheHeight = h
            caches.clear()
            jsCache.clear()
            jsRequested.clear()
        }
        rootWindowInsets?.let { applyInsets(it) }
        scheduleFrames()
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        applyInsets(insets)
        return insets
    }

    private fun applyInsets(insets: WindowInsets) {
        val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        if (safe.left != safeLeft || safe.top != safeTop || safe.right != safeRight || safe.bottom != safeBottom) {
            safeLeft = safe.left
            safeTop = safe.top
            safeRight = safe.right
            safeBottom = safe.bottom
            caches.clear()
            invalidate()
        }
    }

    private fun cacheKey(group: DrawGroup, index: Int): String = group.id + ":" + index

    private fun baseBounds(group: DrawGroup): NormalizedRect? {
        var l = Float.MAX_VALUE
        var t = Float.MAX_VALUE
        var r = -Float.MAX_VALUE
        var b = -Float.MAX_VALUE
        var any = false
        for (el in group.elements) {
            val pts = if (el.points.isNotEmpty()) el.points else SvgPathParser.pointsOf(el.commands)
            for (p in pts) {
                if (p.x < l) l = p.x
                if (p.y < t) t = p.y
                if (p.x > r) r = p.x
                if (p.y > b) b = p.y
                any = true
            }
        }
        return if (any) NormalizedRect(l, t, r, b).normalized() else null
    }

    private fun mapX(group: DrawGroup, cx: Float, px: Float): Float =
        (cx + (px - cx) * group.scaleX + group.offsetX).coerceIn(0f, 1000f) / 1000f * width

    private fun mapY(group: DrawGroup, cy: Float, py: Float): Float =
        (cy + (py - cy) * group.scaleY + group.offsetY).coerceIn(0f, 1000f) / 1000f * height

    private fun parseColor(hex: String?): Int = runCatching {
        Color.parseColor(hex?.takeIf { it.isNotBlank() } ?: DrawPalette.DEFAULT_COLOR)
    }.getOrDefault(0xFF22D3EE.toInt())

    private fun resolveColor(group: DrawGroup, el: DrawElement): Int =
        parseColor(group.colorOverride ?: el.color)

    private fun strokeWidthPx(group: DrawGroup, el: DrawElement): Float =
        ((group.strokeWidthOverride ?: el.strokeWidth ?: defaultStrokeDp()) * density)
            .coerceIn(1f * density, 28f * density)

    private fun withGroupTransform(canvas: Canvas, group: DrawGroup, bounds: NormalizedRect, block: () -> Unit) {
        val changed = group.offsetX != 0f || group.offsetY != 0f || group.scaleX != 1f || group.scaleY != 1f
        if (!changed) {
            block()
            return
        }
        val save = canvas.save()
        canvas.translate(group.offsetX / 1000f * width, group.offsetY / 1000f * height)
        canvas.scale(group.scaleX, group.scaleY, bounds.centerX / 1000f * width, bounds.centerY / 1000f * height)
        block()
        canvas.restoreToCount(save)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val now = SystemClock.uptimeMillis()
        val animate = animationsEnabled()
        val sketch = styleSketch()
        if (caches.size > 700) caches.clear()
        for (group in store.groups()) {
            val bounds = baseBounds(group) ?: continue
            val cx = bounds.centerX
            val cy = bounds.centerY
            val fade = when {
                !animate -> if (group.expiresAt != null && group.expiresAt!! <= now) 0f else 1f
                else -> DrawingAnimation.fadeAlpha(group, now)
            }
            if (fade <= 0f) continue
            val stepNumbers = HashMap<Int, Int>()
            var running = 0
            for (i in group.elements.indices) {
                if (group.elements[i].kind == DrawKind.STEP) stepNumbers[i] = ++running
            }
            val order = group.elements.indices.sortedWith(
                compareBy({ group.elements[it].z ?: 0f }, { group.elements[it].layer ?: 0 }, { it }),
            )
            for (index in order) {
                val el = group.elements[index]
                val raw = if (!animate) 1f else DrawingAnimation.progress(group, index, now, true)
                if (raw <= 0f) continue
                val progress = if (raw >= 1f) 1f else DrawingAnimation.ease(raw)
                val elementAlpha = fade * (el.opacity ?: 1f).coerceIn(0f, 1f)
                if (elementAlpha <= 0f) continue
                when (el.kind) {
                    DrawKind.LABEL, DrawKind.CALLOUT -> drawLabelElement(canvas, group, index, el, progress, elementAlpha, cx, cy)
                    DrawKind.STEP -> drawStep(canvas, group, index, el, progress, elementAlpha, cx, cy, stepNumbers[index] ?: 1)
                    DrawKind.HIGHLIGHT -> drawHighlight(canvas, group, el, progress, elementAlpha, cx, cy)
                    DrawKind.TEXT -> drawTextElement(canvas, group, index, el, progress, elementAlpha, cx, cy)
                    else -> withGroupTransform(canvas, group, bounds) {
                        if (sketch) drawSketchElement(canvas, group, index, el, progress, elementAlpha, cx, cy)
                        else drawClassicElement(canvas, group, index, el, progress, elementAlpha, cx, cy)
                    }
                }
            }
            if (group.selected) drawSelection(canvas, group, bounds, cx, cy)
        }
        if (animate && needsFrames(now)) scheduleFrames()
    }

    // ---------------------------------------------------------------------------------------
    // Sketch pipeline (Rough.js via JavaScriptEngine, native SketchGeometry fallback)
    // ---------------------------------------------------------------------------------------

    private fun sketchOptions(group: DrawGroup, index: Int, el: DrawElement, strokePx: Float): SketchOptions {
        val roughness = (el.roughness ?: defaultRoughness()).coerceIn(0.3f, 3.5f)
        val fillStyle = el.fillStyle?.trim()?.lowercase()?.takeIf { it in DrawingDefaults.fillStyles && it != "none" }
            ?: if (el.fillColor != null) "hachure" else null
        return SketchOptions(
            roughness = roughness,
            bowing = (el.bowing ?: DrawingDefaults.BOWING).coerceIn(0f, 3f),
            seed = DrawSeed.forElement(group.id, index, el.kind),
            disableMultiStroke = prefs.getBoolean("draw_single_stroke", DrawingDefaults.DISABLE_MULTI_STROKE),
            fillStyle = fillStyle,
            hachureGapPx = max(5.5f * density, strokePx * 2.2f),
            hachureAngleDeg = -41f,
            unitPx = density,
            strokeWidthPx = strokePx,
            maxRandomnessOffset = 2f * density,
            curveStepCount = 9,
            fillWeightScale = 0.72f,
        )
    }

    private fun buildSketchEntries(
        group: DrawGroup,
        index: Int,
        el: DrawElement,
        pkey: String,
        strokePx: Float,
    ): List<SketchEntry> {
        val options = sketchOptions(group, index, el, strokePx)
        val w = width.toFloat()
        val h = height.toFloat()
        val cached = jsCache[pkey]
        val raw: List<SketchPath> = when {
            cached != null -> cached
            else -> {
                requestSketchGeometry(group.id, index, el, options, pkey, w, h)
                runCatching { SketchGeometry.generate(el, w, h, options) }.getOrDefault(emptyList())
            }
        }
        val out = ArrayList<SketchEntry>(raw.size)
        for (sp in raw) {
            val path = SketchPathParser.toPath(sp.d) ?: continue
            out += SketchEntry(path, sp.role, sp.widthScale)
        }
        return out
    }

    private fun requestSketchGeometry(
        groupId: String,
        index: Int,
        el: DrawElement,
        options: SketchOptions,
        pkey: String,
        w: Float,
        h: Float,
    ) {
        if (closed || jsRequested.size >= 24) return
        if (el.kind == DrawKind.SPOTLIGHT || el.kind == DrawKind.PARACHUTE) return
        RoughJsEngine.ensureStarted(context)
        if (!RoughJsEngine.canRequest()) return
        val request = runCatching { RoughJsRequests.build(el, w, h, options) }.getOrNull() ?: return
        if (!jsRequested.add(pkey)) return
        val queued = try {
            RoughJsEngine.request(context, request.toString()) { paths ->
                post {
                    jsRequested.remove(pkey)
                    if (closed) return@post
                    if (paths != null && paths.isNotEmpty()) {
                        if (jsCache.size > 160) jsCache.clear()
                        jsCache[pkey] = paths
                        caches.remove(cacheKeyById(groupId, index))
                        invalidate()
                    }
                }
            }
        } catch (_: Throwable) {
            false
        }
        if (!queued) jsRequested.remove(pkey)
    }

    private fun cacheKeyById(groupId: String, index: Int): String = "$groupId:$index"

    private fun drawSketchElement(
        canvas: Canvas,
        group: DrawGroup,
        index: Int,
        el: DrawElement,
        progress: Float,
        alpha: Float,
        cx: Float,
        cy: Float,
    ) {
        val key = cacheKey(group, index)
        val cache = caches.getOrPut(key) { ElementCache() }
        val strokePx = strokeWidthPx(group, el)
        val pkey = "s:$width:$height:$strokePx:${el.hashCode()}"
        val hasJs = jsCache.containsKey(pkey)
        val dataKey = (if (hasJs) "$pkey|js" else "$pkey|native") + "|r${defaultRoughness()}|w${defaultStrokeDp()}|f${fillSignature(el)}"
        if (cache.sketch.isEmpty() || cache.pathKey != dataKey) {
            cache.sketch = buildSketchEntries(group, index, el, pkey, strokePx)
            cache.classicPath = null
            cache.pathKey = dataKey
        }
        val entries = cache.sketch
        if (entries.isEmpty()) return
        val tint = resolveColor(group, el)
        val fillTint = el.fillColor?.let { runCatching { Color.parseColor(it) }.getOrNull() } ?: tint
        val center = elementBoundsPx(el)
        val rot = el.rotation ?: 0f
        val save = if (rot != 0f) canvas.save() else -1
        if (rot != 0f) canvas.rotate(rot, center.centerX(), center.centerY())
        val accent = autoContrast() && Contrast.luminance(tint) > 0.38f
        for (pass in 0..1) {
            for (entry in entries) {
                val isOutline = entry.role == SketchRole.OUTLINE
                if ((pass == 0) == isOutline) continue
                when (entry.role) {
                    SketchRole.FILL_SOLID -> {
                        val a = ((if (el.fillColor != null) 168 else 84) * alpha * progress).roundToInt().coerceIn(0, 255)
                        if (a <= 0) continue
                        fillPaint.color = fillTint
                        fillPaint.alpha = a
                        canvas.drawPath(entry.path, fillPaint)
                    }
                    SketchRole.FILL_SKETCH -> {
                        val a = (208 * alpha * progress).roundToInt().coerceIn(0, 255)
                        if (a <= 0) continue
                        strokePaint.color = fillTint
                        strokePaint.alpha = a
                        strokePaint.strokeWidth = max(1f, strokePx * entry.widthScale)
                        canvas.drawPath(entry.path, strokePaint)
                    }
                    SketchRole.OUTLINE -> {
                        val width = max(1f, strokePx * entry.widthScale)
                        val a = (255 * alpha).roundToInt().coerceIn(0, 255)
                        if (a <= 0) continue
                        strokePaint.color = tint
                        strokePaint.alpha = a
                        strokePaint.strokeWidth = width
                        val underlay = accent
                        if (underlay) {
                            rimPaint.color = 0xAA0B1220.toInt()
                            rimPaint.alpha = (150 * alpha).roundToInt().coerceIn(0, 255)
                            rimPaint.strokeWidth = width + 1.6f * density
                        }
                        if (progress >= 0.999f) {
                            if (underlay) canvas.drawPath(entry.path, rimPaint)
                            canvas.drawPath(entry.path, strokePaint)
                        } else {
                            partialPath.reset()
                            pathMeasure.setPath(entry.path, false)
                            val length = pathMeasure.length
                            if (length <= 0f) continue
                            val end = (length * progress).coerceAtLeast(0.5f)
                            if (!pathMeasure.getSegment(0f, end, partialPath, true)) continue
                            if (underlay) canvas.drawPath(partialPath, rimPaint)
                            canvas.drawPath(partialPath, strokePaint)
                        }
                    }
                }
            }
        }
        if (save >= 0) canvas.restoreToCount(save)
    }

    private fun fillSignature(el: DrawElement): String =
        "${el.fillStyle}:${el.fillColor}"

    // ---------------------------------------------------------------------------------------
    // Classic pipeline (clean native paths)
    // ---------------------------------------------------------------------------------------

    private fun drawClassicElement(
        canvas: Canvas,
        group: DrawGroup,
        index: Int,
        el: DrawElement,
        progress: Float,
        alpha: Float,
        cx: Float,
        cy: Float,
    ) {
        val key = cacheKey(group, index)
        val cache = caches.getOrPut(key) { ElementCache() }
        val strokePx = strokeWidthPx(group, el)
        val pkey = "c:$width:$height:${el.hashCode()}"
        if (cache.classicPath == null || cache.pathKey != pkey) {
            cache.classicPath = runCatching { buildClassicPath(el) }.getOrNull()
            cache.sketch = emptyList()
            cache.pathKey = pkey
        }
        val path = cache.classicPath ?: return
        val tint = resolveColor(group, el)
        val width = when (el.kind) {
            DrawKind.UNDERLINE -> strokePx * 1.15f
            DrawKind.STRIKE_THROUGH -> strokePx * 1.1f
            else -> strokePx
        }
        val center = elementBoundsPx(el)
        val rot = el.rotation ?: 0f
        val save = if (rot != 0f) canvas.save() else -1
        if (rot != 0f) canvas.rotate(rot, center.centerX(), center.centerY())
        val a = (255 * alpha).roundToInt().coerceIn(0, 255)
        strokePaint.color = tint
        strokePaint.alpha = a
        strokePaint.strokeWidth = width
        if (progress >= 0.999f) {
            canvas.drawPath(path, strokePaint)
        } else {
            partialPath.reset()
            pathMeasure.setPath(path, false)
            val length = pathMeasure.length
            if (length > 0f) {
                if (pathMeasure.getSegment(0f, (length * progress).coerceAtLeast(0.5f), partialPath, true)) {
                    canvas.drawPath(partialPath, strokePaint)
                }
            }
        }
        if (save >= 0) canvas.restoreToCount(save)
    }

    private fun buildClassicPath(el: DrawElement): Path {
        val path = Path()
        val w = width.toFloat()
        val h = height.toFloat()
        fun px(p: DrawPoint) = p.x / 1000f * w
        fun py(p: DrawPoint) = p.y / 1000f * h
        fun rectOf(): RectF? {
            if (el.points.size < 2) return null
            val x1 = px(el.points[0]); val y1 = py(el.points[0])
            val x2 = px(el.points[1]); val y2 = py(el.points[1])
            return RectF(min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2))
        }
        when (el.kind) {
            DrawKind.CIRCLE, DrawKind.OVAL, DrawKind.SPOTLIGHT -> {
                val r = rectOf() ?: return path
                path.addOval(r, Path.Direction.CW)
                if (el.kind == DrawKind.SPOTLIGHT) {
                    val e = min(r.width(), r.height()) * 0.22f
                    val ox = 5f * density
                    val l = r.left - ox; val t = r.top - ox; val rr = r.right + ox; val b = r.bottom + ox
                    path.moveTo(l, t + e); path.lineTo(l, t); path.lineTo(l + e, t)
                    path.moveTo(rr - e, t); path.lineTo(rr, t); path.lineTo(rr, t + e)
                    path.moveTo(l, b - e); path.lineTo(l, b); path.lineTo(l + e, b)
                    path.moveTo(rr - e, b); path.lineTo(rr, b); path.lineTo(rr, b - e)
                }
            }
            DrawKind.RECT, DrawKind.ROUNDED_RECT -> {
                val r = rectOf() ?: return path
                if (el.kind == DrawKind.RECT) {
                    path.addRect(r, Path.Direction.CW)
                } else {
                    val radius = el.cornerRadius?.let { it / 1000f * min(w, h) }
                        ?: (min(r.width(), r.height()) * 0.2f).coerceIn(8 * density, 30 * density)
                    val rad = radius.coerceAtMost(min(r.width(), r.height()) / 2f)
                    path.addRoundRect(r, rad, rad, Path.Direction.CW)
                }
            }
            DrawKind.STAR -> {
                val r = rectOf() ?: return path
                val bx = r.centerX(); val by = r.centerY()
                val bw = r.width(); val bh = r.height()
                for (i in 0 until 10) {
                    val angle = Math.PI * (i / 5.0 - 0.5)
                    val radius = if (i % 2 == 0) 0.5f else 0.21f
                    val x = bx + bw * radius * cos(angle).toFloat()
                    val y = by + bh * radius * sin(angle).toFloat()
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
            }
            DrawKind.PARACHUTE -> {
                val r = rectOf() ?: return path
                val left = r.left; val top = r.top; val bw = r.width(); val bh = r.height()
                val seam = top + bh * 0.48f
                val middle = (left + r.right) / 2f
                val right = r.right
                path.moveTo(left, seam)
                path.cubicTo(left, top - bh * 0.12f, right, top - bh * 0.12f, right, seam)
                for (panel in 3 downTo 1) {
                    val pl = left + bw * (panel - 1) / 3
                    path.quadTo(pl + bw / 6, seam - bh * 0.12f, pl, seam)
                }
                for (line in 0..3) {
                    path.moveTo(left + bw * line / 3, seam)
                    path.lineTo(middle, top + bh * 0.85f)
                }
                path.addCircle(middle, top + bh * 0.92f, min(bw, bh) * 0.065f, Path.Direction.CW)
            }
            DrawKind.ARROW -> {
                if (el.points.size < 2) return path
                val sx = px(el.points.first()); val sy = py(el.points.first())
                val ex = px(el.points.last()); val ey = py(el.points.last())
                path.moveTo(sx, sy)
                path.lineTo(ex, ey)
                val dx = ex - sx; val dy = ey - sy
                val length = hypot(dx, dy)
                if (length > 0f) {
                    val scale = min(length * 0.4f, max(12 * density, 4 * strokeWidthPxFallback())) / length
                    val hx = dx * scale; val hy = dy * scale
                    path.moveTo(ex - hx - hy / 2, ey - hy + hx / 2)
                    path.lineTo(ex, ey)
                    path.lineTo(ex - hx + hy / 2, ey - hy - hx / 2)
                }
            }
            DrawKind.LINE, DrawKind.UNDERLINE, DrawKind.STRIKE_THROUGH -> {
                if (el.points.isEmpty()) return path
                path.moveTo(px(el.points[0]), py(el.points[0]))
                for (i in 1 until el.points.size) path.lineTo(px(el.points[i]), py(el.points[i]))
            }
            DrawKind.CURVE, DrawKind.FREEHAND -> {
                if (el.points.isEmpty()) return path
                path.moveTo(px(el.points[0]), py(el.points[0]))
                if (el.points.size == 2) {
                    path.lineTo(px(el.points[1]), py(el.points[1]))
                } else {
                    for (i in 1 until el.points.size - 1) {
                        val x = px(el.points[i]); val y = py(el.points[i])
                        val nx = px(el.points[i + 1]); val ny = py(el.points[i + 1])
                        path.quadTo(x, y, (x + nx) / 2f, (y + ny) / 2f)
                    }
                    path.lineTo(px(el.points.last()), py(el.points.last()))
                }
                if (el.kind == DrawKind.FREEHAND && el.closed == true) path.close()
            }
            DrawKind.BRACKET -> {
                val r = rectOf() ?: return path
                val tick = max(8f * density, min(r.width(), r.height()) * 0.18f)
                when (el.side ?: "left") {
                    "right" -> {
                        path.moveTo(r.left, r.top); path.lineTo(r.right, r.top); path.lineTo(r.right, r.bottom); path.lineTo(r.left, r.bottom)
                    }
                    "top" -> {
                        path.moveTo(r.left, r.bottom); path.lineTo(r.left, r.top); path.lineTo(r.right, r.top); path.lineTo(r.right, r.bottom)
                    }
                    "bottom" -> {
                        path.moveTo(r.left, r.top); path.lineTo(r.left, r.bottom); path.lineTo(r.right, r.bottom); path.lineTo(r.right, r.top)
                    }
                    else -> {
                        path.moveTo(r.right, r.top); path.lineTo(r.left, r.top); path.lineTo(r.left, r.bottom); path.lineTo(r.right, r.bottom)
                    }
                }
            }
            DrawKind.CONNECTOR -> {
                if (el.points.isEmpty()) return path
                path.moveTo(px(el.points[0]), py(el.points[0]))
                for (i in 1 until el.points.size) path.lineTo(px(el.points[i]), py(el.points[i]))
                val dotR = max(2.5f * density, strokeWidthPxFallback() * 0.9f)
                path.addCircle(px(el.points.first()), py(el.points.first()), dotR, Path.Direction.CW)
                path.addCircle(px(el.points.last()), py(el.points.last()), dotR, Path.Direction.CW)
            }
            DrawKind.PATH -> {
                for (cmd in el.commands) {
                    when (cmd) {
                        is SvgCommand.Move -> path.moveTo(cmd.x / 1000f * w, cmd.y / 1000f * h)
                        is SvgCommand.Line -> path.lineTo(cmd.x / 1000f * w, cmd.y / 1000f * h)
                        is SvgCommand.Quad -> path.quadTo(
                            cmd.x1 / 1000f * w, cmd.y1 / 1000f * h,
                            cmd.x / 1000f * w, cmd.y / 1000f * h,
                        )
                        is SvgCommand.Cubic -> path.cubicTo(
                            cmd.x1 / 1000f * w, cmd.y1 / 1000f * h,
                            cmd.x2 / 1000f * w, cmd.y2 / 1000f * h,
                            cmd.x / 1000f * w, cmd.y / 1000f * h,
                        )
                        SvgCommand.Close -> path.close()
                    }
                }
            }
            else -> Unit
        }
        return path
    }

    private fun strokeWidthPxFallback(): Float = 2f * density

    private fun elementBoundsPx(el: DrawElement): RectF {
        val w = width.toFloat()
        val h = height.toFloat()
        val pts = if (el.points.isNotEmpty()) el.points else SvgPathParser.pointsOf(el.commands)
        if (pts.isEmpty()) return RectF(w / 2f, h / 2f, w / 2f, h / 2f)
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        for (p in pts) {
            val x = p.x / 1000f * w
            val y = p.y / 1000f * h
            if (x < l) l = x
            if (y < t) t = y
            if (x > r) r = x
            if (y > b) b = y
        }
        return RectF(l, t, r, b)
    }

    // ---------------------------------------------------------------------------------------
    // Highlight, text, labels, steps
    // ---------------------------------------------------------------------------------------

    private fun drawHighlight(
        canvas: Canvas,
        group: DrawGroup,
        el: DrawElement,
        progress: Float,
        alpha: Float,
        cx: Float,
        cy: Float,
    ) {
        if (el.points.size < 2) return
        val x1 = mapX(group, cx, el.points[0].x); val y1 = mapY(group, cy, el.points[0].y)
        val x2 = mapX(group, cx, el.points[1].x); val y2 = mapY(group, cy, el.points[1].y)
        scratch.set(min(x1, x2), min(y1, y2), maxOf(x1, x2), maxOf(y1, y2))
        val radius = 10f * density
        val tint = resolveColor(group, el)
        val a = alpha.coerceIn(0f, 1f) * progress.coerceIn(0f, 1f)
        fillPaint.color = tint
        fillPaint.alpha = (0x52 * a).roundToInt().coerceIn(0, 255)
        canvas.drawRoundRect(scratch, radius, radius, fillPaint)
        if (autoContrast() && Contrast.luminance(tint) > 0.38f) {
            borderPaint.color = 0x660B1220
        } else {
            borderPaint.color = tint
        }
        borderPaint.alpha = (0x8C * a).roundToInt().coerceIn(0, 255)
        borderPaint.strokeWidth = 1.5f * density
        canvas.drawRoundRect(scratch, radius, radius, borderPaint)
    }

    private fun typefaceFor(font: HandwrittenFont): Typeface {
        typefaceCache[font.asset]?.let { return it }
        val tf = runCatching { Typeface.createFromAsset(context.assets, font.asset) }.getOrNull()
            ?: Typeface.create("sans-serif-medium", Typeface.NORMAL)
        typefaceCache[font.asset] = tf
        return tf
    }

    private fun configureTextPaint(paint: TextPaint, text: String, requestedFont: String?, sizeSp: Float) {
        if (handwrittenEnabled() && requestedFont != CLASSIC_FONT && requestedFont != "sans") {
            val sel = FontSelector.select(text, requestedFont ?: defaultFontKey(), false)
            paint.typeface = when {
                sel.fallback && sel.fallbackReason == "devanagari_fallback" -> typefaceFor(HandwrittenFont.KALAM)
                sel.fallback -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
                else -> typefaceFor(sel.font)
            }
            paint.textSize = sizeSp * scaled
        } else {
            paint.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            paint.textSize = (sizeSp - 1.5f).coerceAtLeast(9f) * scaled
        }
    }

    private fun buildLabelCache(
        el: DrawElement,
        anchorX: Float,
        anchorY: Float,
        targetX: Float?,
        targetY: Float?,
        tint: Int,
    ): LabelCache {
        val cache = LabelCache()
        val text = el.text.ifBlank { el.kind.wire }
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
        configureTextPaint(paint, text, el.font, el.fontSizeSp ?: 15f)
        val bg = LABEL_BG
        paint.color = if (autoContrast()) {
            if (Contrast.ratio(tint, bg) >= 3.2) tint else Color.WHITE
        } else {
            if (Color.luminance(tint) > .25f) tint else Color.WHITE
        }
        val side = 9f * density
        val pad = 6f * density
        val margin = 8f * density
        val maxBubble = min((width - safeLeft - safeRight) * 0.76f, width * 0.62f)
            .coerceAtLeast(64f * density)
        val configuredMax = el.maxWidth?.takeIf { it > 0f }?.let { it / 1000f * width }
        val maxText = (min(maxBubble, configuredMax ?: maxBubble) - 2 * side).toInt().coerceAtLeast(32)
        val desired = ceil(Layout.getDesiredWidth(text, paint)).toInt().coerceIn(1, maxText)
        val align = when (el.anchor) {
            "center", "middle" -> Layout.Alignment.ALIGN_CENTER
            "end", "right" -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_NORMAL
        }
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, desired)
            .setIncludePad(false)
            .setAlignment(align)
            .setLineSpacing(3f * scaled, 1f)
            .setMaxLines(5)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        val w = desired + 2 * side
        val h = layout.height + 2 * pad
        var left = anchorX
        var top = anchorY
        val minL = safeLeft + margin
        val maxL = (width - safeRight - margin - w).coerceAtLeast(minL)
        val minT = safeTop + margin
        val maxT = (height - safeBottom - margin - h).coerceAtLeast(minT)
        left = left.coerceIn(minL, maxL)
        top = top.coerceIn(minT, maxT)
        // Keep clear of the Dynamic Island / top cutout band when possible.
        val island = islandRectPx()
        if (island != null) {
            val overlaps = left < island.right && island.left < left + w && top < island.bottom && island.top < top + h
            if (overlaps) {
                val below = island.bottom + margin
                if (below <= maxT) top = below
                else if (left + w <= island.left) left = max(minL, island.left - margin - w)
                else if (left >= island.right) left = min(maxL, island.right + margin)
            }
        }
        cache.layout = layout
        cache.textPaint = paint
        cache.left = left
        cache.top = top
        cache.right = left + w
        cache.bottom = top + h
        cache.side = side
        cache.pad = pad
        cache.radius = if (layout.lineCount <= 1 && !handwrittenEnabled()) h / 2f else 11f * density
        cache.wrapWidth = desired
        cache.targetX = targetX
        cache.targetY = targetY
        cache.connector = targetX != null && targetY != null
        return cache
    }

    private fun islandRectPx(): RectF? {
        if (width <= 0 || height <= 0) return null
        return RectF(392f / 1000f * width, 0f, 608f / 1000f * width, 46f / 1000f * height)
    }

    private fun drawBubble(canvas: Canvas, cache: LabelCache, tint: Int, alpha: Float) {
        val layout = cache.layout ?: return
        val a = alpha.coerceIn(0f, 1f)
        if (a <= 0f) return
        val tx = cache.targetX
        val ty = cache.targetY
        if (cache.connector && tx != null && ty != null) {
            val sx = tx.coerceIn(cache.left, cache.right)
            val sy = ty.coerceIn(cache.top, cache.bottom)
            strokePaint.color = tint
            strokePaint.alpha = (225 * a).roundToInt().coerceIn(0, 255)
            strokePaint.strokeWidth = 2f * density
            if (autoContrast() && Contrast.luminance(tint) > 0.38f) {
                rimPaint.color = 0x990B1220.toInt()
                rimPaint.alpha = (135 * a).roundToInt().coerceIn(0, 255)
                rimPaint.strokeWidth = 2f * density + 1.6f * density
                canvas.drawLine(sx, sy, tx, ty, rimPaint)
                canvas.drawCircle(tx, ty, 5.2f * density, rimPaint)
            }
            canvas.drawLine(sx, sy, tx, ty, strokePaint)
            fillPaint.color = tint
            fillPaint.alpha = (240 * a).roundToInt().coerceIn(0, 255)
            canvas.drawCircle(tx, ty, 4.5f * density, fillPaint)
        }
        shadowPaint.color = 0x55000000
        shadowPaint.alpha = (0x55 * a).roundToInt().coerceIn(0, 255)
        canvas.drawRoundRect(cache.left - density, cache.top + 3f * density, cache.right + density, cache.bottom + 3f * density, cache.radius, cache.radius, shadowPaint)
        fillPaint.color = LABEL_BG
        fillPaint.alpha = (0xF0 * a).roundToInt().coerceIn(0, 255)
        canvas.drawRoundRect(cache.left, cache.top, cache.right, cache.bottom, cache.radius, cache.radius, fillPaint)
        borderPaint.color = if (autoContrast()) tint else 0x55FFFFFF
        borderPaint.alpha = ((if (autoContrast()) 0x66 else 0x55) * a).roundToInt().coerceIn(0, 255)
        borderPaint.strokeWidth = 1f * density
        canvas.drawRoundRect(cache.left, cache.top, cache.right, cache.bottom, cache.radius, cache.radius, borderPaint)
        val tp = cache.textPaint ?: return
        val baseColor = tp.color
        tp.alpha = (255 * a).roundToInt().coerceIn(0, 255)
        canvas.save()
        canvas.translate(cache.left + cache.side, cache.top + cache.pad)
        layout.draw(canvas)
        canvas.restore()
        tp.color = baseColor
    }

    private fun drawLabelElement(
        canvas: Canvas,
        group: DrawGroup,
        index: Int,
        el: DrawElement,
        progress: Float,
        alpha: Float,
        cx: Float,
        cy: Float,
    ) {
        if (el.points.isEmpty()) return
        val ax = mapX(group, cx, el.points[0].x)
        val ay = mapY(group, cy, el.points[0].y)
        val hasTarget = el.kind == DrawKind.CALLOUT && el.points.size >= 2
        val tx = if (hasTarget) mapX(group, cx, el.points[1].x) else null
        val ty = if (hasTarget) mapY(group, cy, el.points[1].y) else null
        val tint = resolveColor(group, el)
        val key = cacheKey(group, index) + ":label"
        val pkey = "label:$width:$height:$ax:$ay:$tx:$ty:$tint:${el.text}:${el.font}:${el.fontSizeSp}:${el.maxWidth}:${el.anchor}:${styleSketch()}:${handwrittenEnabled()}:${autoContrast()}"
        val ec = caches.getOrPut(key) { ElementCache() }
        if (ec.label == null || ec.labelKey != pkey) {
            ec.label = buildLabelCache(el, ax, ay, tx, ty, tint)
            ec.labelKey = pkey
        }
        drawBubble(canvas, ec.label ?: return, tint, alpha * progress.coerceIn(0f, 1f))
    }

    private fun buildTextLayout(el: DrawElement, tint: Int, alpha: Float): Pair<StaticLayout, TextPaint>? {
        val text = el.text
        if (text.isBlank()) return null
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
        configureTextPaint(paint, text, el.font, el.fontSizeSp ?: 16f)
        paint.color = tint
        paint.alpha = (255 * alpha).roundToInt().coerceIn(0, 255)
        if (autoContrast()) {
            paint.setShadowLayer(3.2f * density, 0f, 1.2f * density, 0xC00B1220.toInt())
        }
        val maxWidthPx = el.maxWidth?.takeIf { it > 0f }?.let { it / 1000f * width }
            ?: min(width * 0.74f, 760f * density)
        val desired = if (el.maxWidth != null) maxWidthPx.toInt().coerceAtLeast(48)
        else ceil(Layout.getDesiredWidth(text, paint)).toInt().coerceIn(48, maxWidthPx.toInt().coerceAtLeast(48))
        val align = when (el.anchor) {
            "center", "middle" -> Layout.Alignment.ALIGN_CENTER
            "end", "right" -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_NORMAL
        }
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, desired)
            .setIncludePad(false)
            .setAlignment(align)
            .setLineSpacing(2f * scaled, 1f)
            .setMaxLines(8)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        return layout to paint
    }

    private class TextCache(val layout: StaticLayout, val paint: TextPaint)

    private fun drawTextElement(
        canvas: Canvas,
        group: DrawGroup,
        index: Int,
        el: DrawElement,
        progress: Float,
        alpha: Float,
        cx: Float,
        cy: Float,
    ) {
        if (el.points.isEmpty()) return
        val anchorX = mapX(group, cx, el.points[0].x)
        val anchorY = mapY(group, cy, el.points[0].y)
        val tint = resolveColor(group, el)
        val key = cacheKey(group, index) + ":text"
        val ec = caches.getOrPut(key) { ElementCache() }
        val pkey = "text:$width:$height:$tint:${el.text}:${el.font}:${el.fontSizeSp}:${el.maxWidth}:${el.anchor}:${handwrittenEnabled()}:${autoContrast()}"
        // Text layouts are cached through the label slot to keep a single cache shape; alpha is applied per frame.
        if (ec.label == null || ec.labelKey != pkey) {
            val built = buildTextLayout(el, tint, 1f)
            val lc = LabelCache()
            if (built != null) {
                lc.layout = built.first
                lc.textPaint = built.second
            }
            ec.label = lc
            ec.labelKey = pkey
        }
        val layout = ec.label?.layout ?: return
        val paint = ec.label?.textPaint ?: return
        val a = alpha.coerceIn(0f, 1f) * progress.coerceIn(0f, 1f)
        if (a <= 0f) return
        val lw = layout.width.toFloat()
        val lh = layout.height.toFloat()
        val align = when (el.anchor) {
            "center", "middle" -> 0.5f
            "end", "right" -> 1f
            else -> 0f
        }
        var left = anchorX - lw * align
        // First baseline sits on the anchor point for single-line / start-anchored text.
        var top = anchorY - paint.ascent()
        val margin = 6f * density
        left = left.coerceIn(safeLeft + margin, (width - safeRight - margin - lw).coerceAtLeast(safeLeft + margin))
        top = top.coerceIn(safeTop + margin, (height - safeBottom - margin - lh).coerceAtLeast(safeTop + margin))
        val rot = el.rotation ?: 0f
        val save = if (rot != 0f) canvas.save() else -1
        if (rot != 0f) canvas.rotate(rot, anchorX, anchorY)
        paint.alpha = (255 * a).roundToInt().coerceIn(0, 255)
        canvas.save()
        canvas.translate(left, top)
        layout.draw(canvas)
        canvas.restore()
        if (save >= 0) canvas.restoreToCount(save)
    }

    private fun drawStep(
        canvas: Canvas,
        group: DrawGroup,
        index: Int,
        el: DrawElement,
        progress: Float,
        alpha: Float,
        cx: Float,
        cy: Float,
        number: Int,
    ) {
        if (el.points.isEmpty()) return
        val x = mapX(group, cx, el.points[0].x)
        val y = mapY(group, cy, el.points[0].y)
        val tint = resolveColor(group, el)
        val a = alpha.coerceIn(0f, 1f)
        val radius = 15f * density * (0.65f + 0.35f * progress)
        fillPaint.color = tint
        fillPaint.alpha = (255 * progress * a).roundToInt().coerceIn(0, 255)
        rimPaint.color = if (autoContrast()) 0xE60B1220.toInt() else 0xCCFFFFFF.toInt()
        rimPaint.alpha = (200 * a).roundToInt().coerceIn(0, 255)
        rimPaint.strokeWidth = 1.5f * density
        canvas.drawCircle(x, y, radius, fillPaint)
        canvas.drawCircle(x, y, radius, rimPaint)
        stepTextPaint.textSize = 13f * scaled
        stepTextPaint.color = if (autoContrast() && Contrast.ratio(Color.WHITE, tint) < 2.2) 0xFF111827.toInt() else Color.WHITE
        stepTextPaint.alpha = (255 * progress * a).roundToInt().coerceIn(0, 255)
        val baseline = y - (stepTextPaint.descent() + stepTextPaint.ascent()) / 2f
        canvas.drawText(number.coerceIn(1, 99).toString(), x, baseline, stepTextPaint)
        if (el.text.isNotBlank()) {
            val key = cacheKey(group, index) + ":step"
            val ax = x + radius + 4f * density
            val ay = y - 13f * density
            val pkey = "label:$width:$height:$ax:$ay:$tint:${el.text}:${el.font}:${el.fontSizeSp}:${styleSketch()}:${handwrittenEnabled()}:${autoContrast()}"
            val ec = caches.getOrPut(key) { ElementCache() }
            if (ec.label == null || ec.labelKey != pkey) {
                ec.label = buildLabelCache(el.copy(kind = DrawKind.LABEL), ax, ay, null, null, tint)
                ec.labelKey = pkey
            }
            drawBubble(canvas, ec.label ?: return, tint, progress * a)
        }
    }

    private fun drawSelection(canvas: Canvas, group: DrawGroup, bounds: NormalizedRect, cx: Float, cy: Float) {
        val x1 = mapX(group, cx, bounds.left)
        val y1 = mapY(group, cy, bounds.top)
        val x2 = mapX(group, cx, bounds.right)
        val y2 = mapY(group, cy, bounds.bottom)
        val pad = 10f * density
        selectRect.set(
            min(x1, x2) - pad, min(y1, y2) - pad,
            maxOf(x1, x2) + pad, maxOf(y1, y2) + pad,
        )
        selectRect.intersect(safeLeft + 2f, safeTop + 2f, width - safeRight - 2f, height - safeBottom - 2f)
        selectPaint.color = parseColor(group.colorOverride ?: DrawPalette.DEFAULT_COLOR)
        selectPaint.alpha = 0xCC
        selectPaint.strokeWidth = 1.5f * density
        selectPaint.pathEffect = dash
        val r = 10f * density
        canvas.drawRoundRect(selectRect, r, r, selectPaint)
        selectPaint.pathEffect = null
    }

    // ---------------------------------------------------------------------------------------
    // Masking rects for capture/OCR isolation
    // ---------------------------------------------------------------------------------------

    /** Screen-coordinate rectangles of visible drawings so capture/OCR can mask them. */
    fun visibleScreenRects(): List<Rect> {
        if (width <= 0 || height <= 0) return emptyList()
        val location = IntArray(2)
        getLocationOnScreen(location)
        val out = ArrayList<Rect>()
        val padding = 10f * density
        for (group in store.groups()) {
            val bounds = baseBounds(group) ?: continue
            val cx = bounds.centerX
            val cy = bounds.centerY
            for ((index, el) in group.elements.withIndex()) {
                val rect = elementScreenRect(group, index, el, cx, cy, location, padding) ?: continue
                if (out.size >= 64) return out
                if (out.none { it.left == rect.left && it.top == rect.top && it.right == rect.right && it.bottom == rect.bottom }) {
                    out += rect
                }
            }
        }
        return out
    }

    private fun elementScreenRect(
        group: DrawGroup,
        index: Int,
        el: DrawElement,
        cx: Float,
        cy: Float,
        location: IntArray,
        padding: Float,
    ): Rect? {
        val left: Float
        val top: Float
        val right: Float
        val bottom: Float
        if (el.kind == DrawKind.LABEL || el.kind == DrawKind.CALLOUT || el.kind == DrawKind.STEP) {
            if (el.points.isEmpty()) return null
            val cached = caches[cacheKey(group, index) + if (el.kind == DrawKind.STEP) ":step" else ":label"]?.label
            if (cached != null && el.kind != DrawKind.STEP) {
                left = cached.left + location[0]
                top = cached.top + location[1]
                right = cached.right + location[0]
                bottom = cached.bottom + location[1]
            } else {
                val ax = mapX(group, cx, el.points[0].x) + location[0]
                val ay = mapY(group, cy, el.points[0].y) + location[1]
                val textLen = el.text.ifBlank { "1" }.length.coerceAtMost(60)
                val w = min(width * 0.62f, textLen * 9f * density + 40f * density)
                val h = if (el.kind == DrawKind.STEP && el.text.isBlank()) 32f * density else 46f * density
                left = ax
                top = ay - if (el.kind == DrawKind.STEP) 0f else 0f
                right = left + w
                bottom = top + h
            }
        } else if (el.kind == DrawKind.TEXT) {
            if (el.points.isEmpty()) return null
            val ax = mapX(group, cx, el.points[0].x) + location[0]
            val ay = mapY(group, cy, el.points[0].y) + location[1]
            val textLen = el.text.length.coerceAtMost(80)
            val w = min(width * 0.74f, textLen * 10f * density + 24f * density)
            val h = 34f * density
            val align = when (el.anchor) {
                "center", "middle" -> 0.5f
                "end", "right" -> 1f
                else -> 0f
            }
            left = ax - w * align
            top = ay - h * 0.75f
            right = left + w
            bottom = top + h
        } else {
            val pts = if (el.points.isNotEmpty()) el.points else SvgPathParser.pointsOf(el.commands)
            if (pts.isEmpty()) return null
            var l = Float.MAX_VALUE
            var t = Float.MAX_VALUE
            var r = -Float.MAX_VALUE
            var b = -Float.MAX_VALUE
            for (p in pts) {
                val x = mapX(group, cx, p.x) + location[0]
                val y = mapY(group, cy, p.y) + location[1]
                if (x < l) l = x
                if (y < t) t = y
                if (x > r) r = x
                if (y > b) b = y
            }
            val sw = strokeWidthPx(group, el) / 2f + 6f * density
            left = l - sw; top = t - sw; right = r + sw; bottom = b + sw
        }
        val rect = Rect(
            (left - padding).roundToInt(),
            (top - padding).roundToInt(),
            (right + padding).roundToInt(),
            (bottom + padding).roundToInt(),
        )
        if (rect.right <= location[0] || rect.bottom <= location[1] ||
            rect.left >= location[0] + width || rect.top >= location[1] + height
        ) return null
        rect.intersect(location[0], location[1], location[0] + width, location[1] + height)
        return if (rect.isEmpty) null else rect
    }

    companion object {
        private const val CLASSIC_FONT = "classic"
        private const val LABEL_BG = 0xF0151A22.toInt()
        private val typefaceCache = HashMap<String, Typeface>()
    }
}
