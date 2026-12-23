package inc.`fun`.joyride.draw

import android.content.Context
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.JavaScriptIsolate
import androidx.javascriptengine.JavaScriptSandbox
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Maps validated [DrawElement] geometry into the tiny JSON request accepted by the trusted
 * `roughjs/harness.js` script. It never sends code, only primitives with pixel coordinates.
 * Shapes the harness does not need (labels, highlights, steps) return null and stay native.
 */
object RoughJsRequests {
    private fun fmt(v: Float): String {
        val t = (v * 10f).roundToInt()
        val neg = t < 0
        val a = kotlin.math.abs(t)
        val whole = a / 10
        val dec = a % 10
        return if (dec == 0) (if (neg) "-$whole" else "$whole") else (if (neg) "-$whole.$dec" else "$whole.$dec")
    }

    private fun A(): JSONArray = JSONArray()
    private fun JSONArray.p(x: Float, y: Float): JSONArray = put(JSONArray().put(round2(x)).put(round2(y)))
    private fun round2(v: Float): Double = Math.round(v * 10.0) / 10.0

    private fun px(p: DrawPoint, w: Float, h: Float): Pair<Float, Float> =
        (p.x / 1000f * w) to (p.y / 1000f * h)

    private fun pointsJson(points: List<Pair<Float, Float>>): JSONArray {
        val arr = JSONArray()
        for ((x, y) in points) arr.put(JSONObject().put("x", round2(x)).put("y", round2(y)))
        return arr
    }

    private fun roundedRectPoints(l: Float, t: Float, r: Float, b: Float, radius: Float): List<Pair<Float, Float>> {
        val rad = radius.coerceIn(0f, min(r - l, b - t) / 2f)
        if (rad <= 0.5f) return listOf(l to t, r to t, r to b, l to b)
        val out = ArrayList<Pair<Float, Float>>()
        val steps = 3
        fun arc(cx: Float, cy: Float, from: Float, to: Float) {
            for (i in 0..steps) {
                val a = from + (to - from) * i / steps
                out += (cx + cos(a) * rad) to (cy + sin(a) * rad)
            }
        }
        val pi = Math.PI.toFloat()
        arc(r - rad, t + rad, -pi / 2f, 0f)
        arc(r - rad, b - rad, 0f, pi / 2f)
        arc(l + rad, b - rad, pi / 2f, pi)
        arc(l + rad, t + rad, pi, 3f * pi / 2f)
        return out
    }

    /** Converts validated SVG commands (0..1000) to a pixel-space path string for Rough.js. */
    fun pixelPathData(commands: List<SvgCommand>, w: Float, h: Float): String {
        val sb = StringBuilder()
        for (c in commands) {
            if (sb.isNotEmpty()) sb.append(' ')
            when (c) {
                is SvgCommand.Move -> sb.append("M").append(fmt(c.x / 1000f * w)).append(' ').append(fmt(c.y / 1000f * h))
                is SvgCommand.Line -> sb.append("L").append(fmt(c.x / 1000f * w)).append(' ').append(fmt(c.y / 1000f * h))
                is SvgCommand.Quad -> sb.append("Q").append(fmt(c.x1 / 1000f * w)).append(' ').append(fmt(c.y1 / 1000f * h))
                    .append(' ').append(fmt(c.x / 1000f * w)).append(' ').append(fmt(c.y / 1000f * h))
                is SvgCommand.Cubic -> sb.append("C").append(fmt(c.x1 / 1000f * w)).append(' ').append(fmt(c.y1 / 1000f * h))
                    .append(' ').append(fmt(c.x2 / 1000f * w)).append(' ').append(fmt(c.y2 / 1000f * h))
                    .append(' ').append(fmt(c.x / 1000f * w)).append(' ').append(fmt(c.y / 1000f * h))
                SvgCommand.Close -> sb.append("Z")
            }
        }
        return sb.toString()
    }

    private fun shapeOptions(shape: JSONObject, options: SketchOptions, index: Int): JSONObject = shape
        .put("roughness", options.roughness.coerceIn(0f, 3.5f))
        .put("bowing", options.bowing.coerceIn(0f, 3f))
        .put("seed", DrawSeed.forShape(options.seed, index))
        .put("disableMultiStroke", options.disableMultiStroke)
        .put("hachureGap", options.hachureGapPx.coerceIn(1f, 80f).toDouble())
        .put("hachureAngle", options.hachureAngleDeg.coerceIn(-180f, 180f).toDouble())
        .put("fillWeight", 0.72f)
        .put("maxRandomnessOffset", options.maxRandomnessOffset.coerceIn(0f, 6f).toDouble())
        .put("curveStepCount", options.curveStepCount.coerceIn(3, 24))

    private fun shape(
        kind: String,
        options: SketchOptions,
        index: Int,
        fill: Boolean,
    ): JSONObject = shapeOptions(JSONObject().put("kind", kind), options, index).also {
        if (fill) it.put("fill", true).put("fillStyle", options.fillStyle ?: "hachure")
    }

    /**
     * Returns `{shapes:[...], defaults:{...}}` in pixel coordinates, or null when the element
     * should use the native raster/text path instead of Rough.js geometry.
     */
    fun build(
        element: DrawElement,
        widthPx: Float,
        heightPx: Float,
        options: SketchOptions,
    ): JSONObject? {
        if (widthPx <= 0f || heightPx <= 0f) return null
        val fill = options.fillStyle?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "none" }
        val shapes = JSONArray()
        fun add(o: JSONObject) { shapes.put(o) }
        val pts = element.points.map { px(it, widthPx, heightPx) }
        when (element.kind) {
            DrawKind.CIRCLE, DrawKind.OVAL -> {
                if (pts.size < 2) return null
                val l = min(pts[0].first, pts[1].first); val t = min(pts[0].second, pts[1].second)
                val r = max(pts[0].first, pts[1].first); val b = max(pts[0].second, pts[1].second)
                add(shape("ellipse", options, 0, fill != null).apply {
                    put("x", round2((l + r) / 2f)); put("y", round2((t + b) / 2f))
                    put("w", round2(max(1f, r - l))); put("h", round2(max(1f, b - t)))
                })
            }
            DrawKind.RECT, DrawKind.ROUNDED_RECT -> {
                if (pts.size < 2) return null
                val l = min(pts[0].first, pts[1].first); val t = min(pts[0].second, pts[1].second)
                val r = max(pts[0].first, pts[1].first); val b = max(pts[0].second, pts[1].second)
                val radius = when {
                    element.kind == DrawKind.RECT -> 0f
                    element.cornerRadius != null -> element.cornerRadius / 1000f * min(widthPx, heightPx)
                    else -> min(r - l, b - t) * 0.16f
                }
                val poly = if (radius <= 0.5f) listOf(l to t, r to t, r to b, l to b)
                else roundedRectPoints(l, t, r, b, radius)
                add(shape("polygon", options, 0, fill != null).put("points", pointsJson(poly)))
            }
            DrawKind.STAR -> {
                if (pts.size < 2) return null
                val l = min(pts[0].first, pts[1].first); val t = min(pts[0].second, pts[1].second)
                val r = max(pts[0].first, pts[1].first); val b = max(pts[0].second, pts[1].second)
                val cx = (l + r) / 2f; val cy = (t + b) / 2f
                val w = (r - l) / 2f; val h = (b - t) / 2f
                val star = (0 until 10).map { i ->
                    val angle = Math.PI * (i / 5.0 - 0.5)
                    val radius = if (i % 2 == 0) 1f else 0.42f
                    (cx + cos(angle).toFloat() * w * radius) to (cy + sin(angle).toFloat() * h * radius)
                }
                add(shape("polygon", options, 0, fill != null).put("points", pointsJson(star)))
            }
            DrawKind.ARROW -> {
                if (pts.size < 2) return null
                val a = pts.first(); val tip = pts.last()
                add(shape("line", options, 0, false).apply {
                    put("x1", round2(a.first)); put("y1", round2(a.second))
                    put("x2", round2(tip.first)); put("y2", round2(tip.second))
                })
                val dx = tip.first - a.first; val dy = tip.second - a.second
                val len = kotlin.math.hypot(dx, dy)
                if (len > 1f) {
                    val head = min(len * 0.4f, max(12f * options.unitPx, options.strokeWidthPx * 4f))
                    val ux = dx / len; val uy = dy / len
                    val spread = 0.45f
                    val c = cos(spread); val s = sin(spread)
                    val h1x = tip.first - head * (ux * c - uy * s)
                    val h1y = tip.second - head * (ux * s + uy * c)
                    val h2x = tip.first - head * (ux * c + uy * s)
                    val h2y = tip.second - head * (-ux * s + uy * c)
                    add(shape("line", options, 1, false).apply {
                        put("x1", round2(tip.first)); put("y1", round2(tip.second))
                        put("x2", round2(h1x)); put("y2", round2(h1y))
                    })
                    add(shape("line", options, 2, false).apply {
                        put("x1", round2(tip.first)); put("y1", round2(tip.second))
                        put("x2", round2(h2x)); put("y2", round2(h2y))
                    })
                }
            }
            DrawKind.CONNECTOR -> {
                if (pts.size < 2) return null
                add(shape("linearPath", options, 0, false).put("points", pointsJson(pts)))
                val dotR = max(2.5f, options.strokeWidthPx * 0.9f)
                for ((i, p) in listOf(pts.first(), pts.last()).withIndex()) {
                    add(shape("ellipse", options, i + 1, true).apply {
                        put("fillStyle", "solid")
                        put("x", round2(p.first)); put("y", round2(p.second))
                        put("w", round2(dotR * 2f)); put("h", round2(dotR * 2f))
                    })
                }
            }
            DrawKind.LINE, DrawKind.UNDERLINE, DrawKind.STRIKE_THROUGH -> {
                if (pts.size < 2) return null
                val a = pts[0]; val b = pts[1]
                add(shape("line", options, 0, false).apply {
                    put("x1", round2(a.first)); put("y1", round2(a.second))
                    put("x2", round2(b.first)); put("y2", round2(b.second))
                })
            }
            DrawKind.CURVE, DrawKind.FREEHAND -> {
                if (pts.size < 2) return null
                val closed = element.kind == DrawKind.FREEHAND && element.closed == true
                if (element.kind == DrawKind.CURVE) {
                    add(shape("curve", options, 0, fill != null).put("points", pointsJson(pts)))
                } else if (closed) {
                    add(shape("polygon", options, 0, fill != null).put("points", pointsJson(pts)))
                } else {
                    add(shape("linearPath", options, 0, false).put("points", pointsJson(pts)))
                }
            }
            DrawKind.BRACKET -> {
                if (pts.size < 2) return null
                val l = min(pts[0].first, pts[1].first); val t = min(pts[0].second, pts[1].second)
                val r = max(pts[0].first, pts[1].first); val b = max(pts[0].second, pts[1].second)
                val tick = max(8f * options.unitPx, min(r - l, b - t) * 0.18f)
                val side = element.side ?: "left"
                val segs: List<Pair<Pair<Float, Float>, Pair<Float, Float>>> = when (side) {
                    "right" -> listOf((r to t) to (r to b), (r to t) to (r - tick to t), (r to b) to (r - tick to b))
                    "top" -> listOf((l to t) to (r to t), (l to t) to (l to t + tick), (r to t) to (r to t + tick))
                    "bottom" -> listOf((l to b) to (r to b), (l to b) to (l to b - tick), (r to b) to (r to b - tick))
                    else -> listOf((l to t) to (l to b), (l to t) to (l + tick to t), (l to b) to (l + tick to b))
                }
                for ((idx, seg) in segs.withIndex()) {
                    add(shape("line", options, idx, false).apply {
                        put("x1", round2(seg.first.first)); put("y1", round2(seg.first.second))
                        put("x2", round2(seg.second.first)); put("y2", round2(seg.second.second))
                    })
                }
            }
            DrawKind.PATH -> {
                val d = pixelPathData(element.commands, widthPx, heightPx)
                if (d.isBlank() || d.length > 4000) return null
                val closed = element.commands.any { it is SvgCommand.Close }
                add(shape("path", options, 0, fill != null && closed).put("d", d))
            }
            DrawKind.CALLOUT -> {
                if (pts.size < 2) return null
                val a = pts[0]; val b = pts[1]
                add(shape("line", options, 0, false).apply {
                    put("x1", round2(a.first)); put("y1", round2(a.second))
                    put("x2", round2(b.first)); put("y2", round2(b.second))
                })
            }
            DrawKind.SPOTLIGHT, DrawKind.PARACHUTE, DrawKind.HIGHLIGHT,
            DrawKind.LABEL, DrawKind.TEXT, DrawKind.STEP -> return null
        }
        if (shapes.length() == 0) return null
        return JSONObject()
            .put("shapes", shapes)
            .put("defaults", JSONObject().put("roughness", options.roughness.coerceIn(0f, 3.5f)).put("bowing", options.bowing.coerceIn(0f, 3f)))
    }
}

/**
 * Process-wide wrapper around one AndroidX JavaScriptEngine sandbox/isolate with the pinned
 * Rough.js 4.6.6 bundle and our trusted harness. Initialization and every evaluation happen on
 * one background worker with a bounded queue and timeout; an unavailable engine simply reports
 * a non-ready status and callers keep their native geometry.
 */
object RoughJsEngine {
    enum class Status { IDLE, STARTING, READY, UNSUPPORTED, FAILED }

    @Volatile var status: Status = Status.IDLE
        private set
    @Volatile var lastError: String = ""
        private set

    private val lock = Any()
    private var started = false
    private var context: Context? = null
    private var sandbox: JavaScriptSandbox? = null
    private var isolate: JavaScriptIsolate? = null

    private fun newWorker(): ThreadPoolExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(24),
        { r -> Thread(r, "freeride-roughjs").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )

    private var worker: ThreadPoolExecutor = newWorker()

    /** Idempotent; safe to call from the UI thread. Never blocks. */
    fun ensureStarted(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(lock) {
            if (started) return
            if (worker.isShutdown) worker = newWorker()
            started = true
            context = app
            if (!runCatching { JavaScriptSandbox.isSupported() }.getOrDefault(false)) {
                status = Status.UNSUPPORTED
                lastError = "JavaScriptEngine is not supported on this device"
                return
            }
            status = Status.STARTING
        }
        worker.execute {
            if (status == Status.STARTING) initialize()
        }
    }

    /** True when requests can currently be queued. */
    fun canRequest(): Boolean = status == Status.STARTING || status == Status.READY

    private fun initialize() {
        var sb: JavaScriptSandbox? = null
        var iso: JavaScriptIsolate? = null
        try {
            val ctx = context ?: error("no context")
            sb = JavaScriptSandbox.createConnectedInstanceAsync(ctx).get(12, TimeUnit.SECONDS)
            val params = IsolateStartupParameters()
            params.maxHeapSizeBytes = 16L * 1024L * 1024L
            params.maxEvaluationReturnSizeBytes = 4 * 1024 * 1024
            iso = sb.createIsolate(params)
            val roughJs = readAsset(ctx, "roughjs/rough.js")
            val harness = readAsset(ctx, "roughjs/harness.js")
            val roughResult = iso.evaluateJavaScriptAsync(roughJs).get(12, TimeUnit.SECONDS)
            val ready = iso.evaluateJavaScriptAsync(harness).get(12, TimeUnit.SECONDS)
            if (ready.trim().trim('"') != "ready") error("harness did not become ready: ${ready.take(80)}")
            synchronized(lock) {
                sandbox = sb
                isolate = iso
                status = Status.READY
                lastError = ""
            }
        } catch (e: Throwable) {
            val message = (e.cause?.message ?: e.message ?: e.javaClass.simpleName).take(160)
            lastError = message
            status = if (lastError.contains("not supported", true)) Status.UNSUPPORTED else Status.FAILED
            runCatching { iso?.close() }
            runCatching { sb?.close() }
        }
    }

    private fun readAsset(ctx: Context, name: String): String =
        ctx.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun failAndClose(reason: String) {
        lastError = reason.take(160)
        status = Status.FAILED
        val sb: JavaScriptSandbox?
        val iso: JavaScriptIsolate?
        synchronized(lock) {
            iso = isolate
            sb = sandbox
            isolate = null
            sandbox = null
        }
        runCatching { iso?.close() }
        runCatching { sb?.close() }
    }

    private fun evaluate(requestJson: String, timeoutMs: Long): List<SketchPath>? {
        if (status == Status.UNSUPPORTED || status == Status.FAILED) return null
        if (status != Status.READY) return null
        val iso = isolate ?: return null
        val script = "__roughRender(" + JSONObject.quote(requestJson) + ")"
        val raw = try {
            iso.evaluateJavaScriptAsync(script).get(timeoutMs.coerceIn(100L, 4000L), TimeUnit.MILLISECONDS)
        } catch (e: Throwable) {
            // A terminated isolate or timeout is not recoverable in place; fall back permanently.
            failAndClose("Rough.js evaluation failed: ${e.cause?.message ?: e.message ?: e.javaClass.simpleName}")
            return null
        }
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (!json.optBoolean("ok")) return null
        val result = json.optJSONArray("result") ?: return null
        val out = ArrayList<SketchPath>()
        for (i in 0 until result.length()) {
            val paths = result.optJSONObject(i)?.optJSONArray("paths") ?: continue
            for (j in 0 until paths.length()) {
                val p = paths.optJSONObject(j) ?: continue
                val d = p.optString("d")
                if (d.isBlank() || d.length > 120_000) continue
                val role = when (p.optString("role")) {
                    "fill" -> SketchRole.FILL_SOLID
                    "sketch_fill" -> SketchRole.FILL_SKETCH
                    else -> SketchRole.OUTLINE
                }
                val widthScale = p.optDouble("width", 1.0).toFloat().coerceIn(0.25f, 3f)
                out += SketchPath(d, role, widthScale)
            }
        }
        return out.takeIf { it.isNotEmpty() }
    }

    /**
     * Queues geometry generation. [callback] runs on the worker thread (never the caller's
     * thread) with the generated paths, or null when unavailable/rejected/failed. Returns false
     * when the request could not be queued.
     */
    fun request(ctx: Context, requestJson: String, timeoutMs: Long = 1200L, callback: (List<SketchPath>?) -> Unit): Boolean {
        ensureStarted(ctx)
        if (!canRequest()) {
            callback(null)
            return false
        }
        val task = Runnable {
            val paths = evaluate(requestJson, timeoutMs)
            callback(paths)
        }
        return try {
            worker.execute(task)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Closes the sandbox. Called when the overlay owner is torn down. */
    fun shutdown() {
        val sb: JavaScriptSandbox?
        val iso: JavaScriptIsolate?
        synchronized(lock) {
            iso = isolate
            sb = sandbox
            isolate = null
            sandbox = null
            context = null
            started = false
            status = Status.IDLE
        }
        worker.shutdownNow()
        runCatching { iso?.close() }
        runCatching { sb?.close() }
    }
}
