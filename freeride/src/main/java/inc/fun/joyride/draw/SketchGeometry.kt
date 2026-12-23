package inc.`fun`.joyride.draw

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** How a generated sketch path participates in rendering. */
enum class SketchRole { OUTLINE, FILL_SKETCH, FILL_SOLID }

/** One generated path. Coordinates are screen pixels relative to the view origin. */
data class SketchPath(val d: String, val role: SketchRole, val widthScale: Float = 1f)

/** Deterministic sketch parameters. No global randomness is used anywhere. */
data class SketchOptions(
    val roughness: Float = 1.0f,
    val bowing: Float = 0.8f,
    val seed: Int = 1,
    val disableMultiStroke: Boolean = false,
    val fillStyle: String? = null,
    val hachureGapPx: Float = 0f,
    val hachureAngleDeg: Float = -41f,
    val unitPx: Float = 1f,
    val strokeWidthPx: Float = 4f,
    val maxRandomnessOffset: Float = 2f,
    val curveStepCount: Int = 9,
    val fillWeightScale: Float = 0.72f,
)

/**
 * Pure-Kotlin deterministic sketch geometry generator modelled on Rough.js primitives.
 * It is the native fallback when the on-device JavaScript engine is unavailable and it is
 * fully unit-testable on the JVM. Every generated path uses "M/L/Q/C/Z" with pixel coordinates.
 */
object SketchGeometry {
    private class Rng(seed: Int) {
        private var s: Int = if (seed == 0) 1 else seed
        fun next(): Float {
            s = s xor (s shl 13)
            s = s xor (s ushr 17)
            s = s xor (s shl 5)
            return (s and 0x7fffffff).toFloat() / 0x7fffffff.toFloat()
        }
        fun offset(scale: Float): Float = if (scale <= 0f) 0f else (next() * 2f - 1f) * scale
    }

    private data class P(val x: Float, val y: Float)

    private fun fmt(v: Float): String {
        val t = (v * 10f).roundToInt()
        val neg = t < 0
        val a = abs(t)
        val whole = a / 10
        val dec = a % 10
        return if (dec == 0) (if (neg) "-$whole" else "$whole") else (if (neg) "-$whole.$dec" else "$whole.$dec")
    }

    private fun move(p: P) = "M${fmt(p.x)} ${fmt(p.y)}"
    private fun lineTo(p: P) = "L${fmt(p.x)} ${fmt(p.y)}"
    private fun quadTo(c: P, p: P) = "Q${fmt(c.x)} ${fmt(c.y)} ${fmt(p.x)} ${fmt(p.y)}"

    /** Public deterministic output for tests and preview tooling. Points are normalized 0..1000. */
    fun generate(
        element: DrawElement,
        widthPx: Float,
        heightPx: Float,
        options: SketchOptions,
    ): List<SketchPath> {
        if (widthPx <= 0f || heightPx <= 0f) return emptyList()
        val rng = Rng(if (options.seed == 0) 1 else options.seed)
        val out = ArrayList<SketchPath>()
        fun px(p: DrawPoint) = P(p.x / 1000f * widthPx, p.y / 1000f * heightPx)
        val pts = element.points.map(::px)
        val fill = options.fillStyle?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "none" }
        val single = options.disableMultiStroke

        fun addFill(poly: List<P>, oval: Boolean = false, solidD: String? = null) {
            if (fill == null || poly.size < 3) return
            when (fill) {
                "solid" -> {
                    val d = solidD ?: polygonD(poly)
                    out += SketchPath(d, SketchRole.FILL_SOLID)
                }
                "hachure" -> hachure(poly, options, rng, out, angles = listOf(options.hachureAngleDeg))
                "cross-hatch", "crosshatch", "cross" ->
                    hachure(poly, options, rng, out, angles = listOf(options.hachureAngleDeg, options.hachureAngleDeg + 90f))
                "zigzag", "zig-zag" -> zigzag(poly, options, rng, out)
                "dots", "dot" -> dots(poly, options, rng, out)
                else -> Unit
            }
        }

        when (element.kind) {
            DrawKind.CIRCLE, DrawKind.OVAL, DrawKind.SPOTLIGHT -> {
                if (pts.size < 2) return emptyList()
                val l = min(pts[0].x, pts[1].x); val t = min(pts[0].y, pts[1].y)
                val r = max(pts[0].x, pts[1].x); val b = max(pts[0].y, pts[1].y)
                val cx = (l + r) / 2f; val cy = (t + b) / 2f
                val rx = max(1f, (r - l) / 2f); val ry = max(1f, (b - t) / 2f)
                val poly = (0 until 36).map { i ->
                    val a = Math.PI * 2.0 * i / 36.0
                    P(cx + rx * cos(a).toFloat(), cy + ry * sin(a).toFloat())
                }
                addFill(poly, oval = true, solidD = ellipseD(cx, cy, rx, ry))
                out += sketchEllipse(cx, cy, rx, ry, options, rng, single)
                if (element.kind == DrawKind.SPOTLIGHT) {
                    // Corner brackets keep the spotlight readable without dimming the whole screen.
                    val e = max(3f, min(max(rx, ry) * 0.28f, 14f * options.unitPx))
                    val ox = 5f * options.unitPx
                    val corners = listOf(
                        Triple(P(l - ox, t - ox), P(l - ox + e, t - ox), P(l - ox, t - ox + e)),
                        Triple(P(r + ox, t - ox), P(r + ox - e, t - ox), P(r + ox, t - ox + e)),
                        Triple(P(l - ox, b + ox), P(l - ox + e, b + ox), P(l - ox, b + ox - e)),
                        Triple(P(r + ox, b + ox), P(r + ox - e, b + ox), P(r + ox, b + ox - e)),
                    )
                    for ((corner, a, c) in corners) {
                        out += SketchPath("${move(corner)} ${lineTo(a)} M${fmt(corner.x)} ${fmt(corner.y)} ${lineTo(c)}", SketchRole.OUTLINE, 0.85f)
                    }
                }
            }

            DrawKind.RECT, DrawKind.ROUNDED_RECT -> {
                if (pts.size < 2) return emptyList()
                val l = min(pts[0].x, pts[1].x); val t = min(pts[0].y, pts[1].y)
                val r = max(pts[0].x, pts[1].x); val b = max(pts[0].y, pts[1].y)
                val w = r - l; val h = b - t
                val radius = when {
                    element.kind == DrawKind.RECT -> 0f
                    element.cornerRadius != null -> element.cornerRadius / 1000f * min(widthPx, heightPx)
                    else -> min(w, h) * 0.16f
                }.coerceIn(0f, min(w, h) / 2f)
                if (radius <= 0.5f) {
                    val corners = listOf(P(l, t), P(r, t), P(r, b), P(l, b))
                    addFill(corners, solidD = polygonD(corners))
                    out += sketchPolygon(corners, options, rng, single)
                } else {
                    val poly = roundedRectPoints(l, t, r, b, radius)
                    addFill(poly, solidD = roundedRectD(l, t, r, b, radius))
                    out += sketchPolygon(poly, options, rng, single)
                }
            }

            DrawKind.STAR, DrawKind.PARACHUTE -> {
                if (pts.size < 2) return emptyList()
                val l = min(pts[0].x, pts[1].x); val t = min(pts[0].y, pts[1].y)
                val r = max(pts[0].x, pts[1].x); val b = max(pts[0].y, pts[1].y)
                val lengths = if (element.kind == DrawKind.STAR) starPoints(l, t, r, b) else parachutePoints(l, t, r, b, options.unitPx)
                var i = 0
                while (i < lengths.size) {
                    val sub = lengths[i]
                    if (sub.size >= 2) {
                        if (sub.first().x == sub.last().x && sub.first().y == sub.last().y) {
                            addFill(sub)
                            out += sketchPolygon(sub.dropLast(1), options, rng, single)
                        } else {
                            for (j in 1 until sub.size) out += sketchLine(sub[j - 1], sub[j], options, rng, single = false)
                        }
                    }
                    i++
                }
                if (element.kind == DrawKind.PARACHUTE) {
                    val mid = (l + r) / 2f
                    val cy = t + (b - t) * 0.92f
                    val rad = min(r - l, b - t) * 0.065f
                    out += sketchEllipse(mid, cy, rad, rad, options, rng, single)
                }
            }

            DrawKind.ARROW -> {
                if (pts.size < 2) return emptyList()
                val a = pts.first(); val tip = pts.last()
                out += sketchLine(a, tip, options, rng, single)
                val dx = tip.x - a.x; val dy = tip.y - a.y
                val len = hypot(dx, dy)
                if (len > 1f) {
                    val head = min(len * 0.4f, max(12f * options.unitPx, options.strokeWidthPx * 4f))
                    val ux = dx / len; val uy = dy / len
                    val spread = 0.45f
                    val c = cos(spread); val s = sin(spread)
                    val h1 = P(tip.x - head * (ux * c - uy * s), tip.y - head * (ux * s + uy * c))
                    val h2 = P(tip.x - head * (ux * c + uy * s), tip.y - head * (-ux * s + uy * c))
                    out += sketchLine(tip, h1, options, rng, single = false)
                    out += sketchLine(tip, h2, options, rng, single = false)
                }
            }

            DrawKind.CONNECTOR -> {
                if (pts.size < 2) return emptyList()
                for (i in 1 until pts.size) out += sketchLine(pts[i - 1], pts[i], options, rng, single = false)
                val dotR = max(2.5f, options.strokeWidthPx * 0.9f)
                out += SketchPath(ellipseD(pts.first().x, pts.first().y, dotR, dotR), SketchRole.FILL_SOLID)
                out += SketchPath(ellipseD(pts.last().x, pts.last().y, dotR, dotR), SketchRole.FILL_SOLID)
            }

            DrawKind.LINE, DrawKind.UNDERLINE, DrawKind.STRIKE_THROUGH -> {
                if (pts.size < 2) return emptyList()
                out += sketchLine(pts[0], pts[1], options, rng, single)
                if (element.kind != DrawKind.LINE) {
                    // A second lighter pass gives chalk/marker underlines their hand-drawn character.
                    if (!single) out += sketchLine(pts[0], pts[1], options, rng, single = true, ampScale = 0.65f)
                }
            }

            DrawKind.CURVE, DrawKind.FREEHAND -> {
                if (pts.isEmpty()) return emptyList()
                if (pts.size == 1) return emptyList()
                val closed = element.kind == DrawKind.FREEHAND && element.closed == true
                val poly = if (closed) pts else emptyList()
                if (closed) addFill(poly, solidD = polygonD(poly))
                out += sketchCurve(pts, options, rng, closed = closed, passes = if (single) 1 else 2)
            }

            DrawKind.BRACKET -> {
                if (pts.size < 2) return emptyList()
                val l = min(pts[0].x, pts[1].x); val t = min(pts[0].y, pts[1].y)
                val r = max(pts[0].x, pts[1].x); val b = max(pts[0].y, pts[1].y)
                val tick = max(8f * options.unitPx, min(r - l, b - t) * 0.18f)
                val side = element.side ?: "left"
                val segs: List<Pair<P, P>> = when (side) {
                    "right" -> listOf(P(r, t) to P(r, b), P(r, t) to P(r - tick, t), P(r, b) to P(r - tick, b))
                    "top" -> listOf(P(l, t) to P(r, t), P(l, t) to P(l, t + tick), P(r, t) to P(r, t + tick))
                    "bottom" -> listOf(P(l, b) to P(r, b), P(l, b) to P(l, b - tick), P(r, b) to P(r, b - tick))
                    else -> listOf(P(l, t) to P(l, b), P(l, t) to P(l + tick, t), P(l, b) to P(l + tick, b))
                }
                for ((a, c) in segs) out += sketchLine(a, c, options, rng, single)
            }

            DrawKind.PATH -> {
                val cmds = element.commands
                if (cmds.isEmpty()) return emptyList()
                val closed = cmds.any { it is SvgCommand.Close }
                val raw = SvgPathParser.pointsOf(cmds)
                if (raw.size < 2) return emptyList()
                val poly = raw.map { p -> P(p.x / 1000f * widthPx, p.y / 1000f * heightPx) }
                if (closed) {
                    addFill(poly, solidD = polygonD(poly))
                    out += sketchPolygon(poly.dropLast(if (poly.size > 2 && poly.first() == poly.last()) 1 else 0), options, rng, single = true)
                } else {
                    if (cmds.any { it is SvgCommand.Cubic || it is SvgCommand.Quad }) {
                        out += sketchCurve(poly, options, rng, closed = false, passes = if (single) 1 else 2)
                    } else {
                        for (i in 1 until poly.size) out += sketchLine(poly[i - 1], poly[i], options, rng, single = false)
                    }
                }
            }

            DrawKind.CALLOUT -> {
                if (pts.size >= 2) out += sketchLine(pts[0], pts[1], options, rng, single)
            }

            DrawKind.HIGHLIGHT, DrawKind.LABEL, DrawKind.TEXT, DrawKind.STEP -> {
                // Highlights, labels, text and numbered steps are rendered by DrawingView.
                if (element.kind == DrawKind.HIGHLIGHT && pts.size >= 2) {
                    val l = min(pts[0].x, pts[1].x); val t = min(pts[0].y, pts[1].y)
                    val r = max(pts[0].x, pts[1].x); val b = max(pts[0].y, pts[1].y)
                    val rad = min(8f * options.unitPx, (b - t) * 0.35f)
                    out += SketchPath(roundedRectD(l, t, r, b, rad), SketchRole.FILL_SOLID)
                }
            }
        }
        return out
    }

    /** Builds only fill geometry for a polygon - used by previews and tests. */
    fun fillPathsForPolygon(
        polygon: List<DrawPoint>,
        widthPx: Float,
        heightPx: Float,
        options: SketchOptions,
    ): List<SketchPath> {
        val out = ArrayList<SketchPath>()
        val pts = polygon.map { P(it.x / 1000f * widthPx, it.y / 1000f * heightPx) }
        if (pts.size < 3) return out
        val fill = options.fillStyle?.lowercase() ?: return out
        val rng = Rng(if (options.seed == 0) 1 else options.seed)
        when (fill) {
            "solid" -> out += SketchPath(polygonD(pts), SketchRole.FILL_SOLID)
            "hachure" -> hachure(pts, options, rng, out, listOf(options.hachureAngleDeg))
            "cross-hatch", "crosshatch" -> hachure(pts, options, rng, out, listOf(options.hachureAngleDeg, options.hachureAngleDeg + 90f))
            "zigzag" -> zigzag(pts, options, rng, out)
            "dots" -> dots(pts, options, rng, out)
        }
        return out
    }

    // ------------------------------------------------------------------ outline primitives

    private fun sketchLine(
        a: P,
        b: P,
        o: SketchOptions,
        rng: Rng,
        single: Boolean,
        ampScale: Float = 1f,
    ): SketchPath {
        val passes = if (single || o.disableMultiStroke) 1 else 2
        val len = hypot(b.x - a.x, b.y - a.y)
        val sb = StringBuilder()
        for (pass in 0 until passes) {
            val amp = o.maxRandomnessOffset * o.roughness * o.unitPx * ampScale * (if (pass == 0) 1f else 0.72f)
            val ax = a.x + rng.offset(amp); val ay = a.y + rng.offset(amp)
            val bx = b.x + rng.offset(amp); val by = b.y + rng.offset(amp)
            val bow = o.bowing * o.roughness * o.unitPx * min(1f, len / 260f) * ampScale
            val mx = (ax + bx) / 2f + rng.offset(max(amp * 0.45f, bow * 0.35f))
            val my = (ay + by) / 2f + rng.offset(max(amp * 0.45f, bow))
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(move(P(ax, ay))).append(' ').append(quadTo(P(mx, my), P(bx, by)))
        }
        return SketchPath(sb.toString(), SketchRole.OUTLINE)
    }

    private fun sketchPolygon(points: List<P>, o: SketchOptions, rng: Rng, single: Boolean): List<SketchPath> {
        if (points.size < 2) return emptyList()
        val out = ArrayList<SketchPath>(points.size)
        for (i in points.indices) {
            val a = points[i]
            val b = points[(i + 1) % points.size]
            out += sketchLine(a, b, o, rng, single)
        }
        return out
    }

    private fun sketchCurve(
        points: List<P>,
        o: SketchOptions,
        rng: Rng,
        closed: Boolean,
        passes: Int,
    ): List<SketchPath> {
        if (points.size < 2) return emptyList()
        val out = ArrayList<SketchPath>(passes)
        for (pass in 0 until passes) {
            val amp = o.maxRandomnessOffset * o.roughness * o.unitPx * (if (pass == 0) 0.9f else 0.65f)
            val jittered = points.map { P(it.x + rng.offset(amp), it.y + rng.offset(amp)) }
            val sb = StringBuilder()
            sb.append(move(jittered[0]))
            if (jittered.size == 2 && !closed) {
                sb.append(' ').append(lineTo(jittered[1]))
            } else {
                val list = if (closed) jittered + jittered[0] else jittered
                for (i in 1 until list.size - 1) {
                    val cur = list[i]
                    val next = list[i + 1]
                    val mid = P((cur.x + next.x) / 2f, (cur.y + next.y) / 2f)
                    sb.append(' ').append(quadTo(cur, mid))
                }
                val last = list.last()
                if (closed) sb.append(" Z") else sb.append(' ').append(lineTo(last))
            }
            out += SketchPath(sb.toString(), SketchRole.OUTLINE)
        }
        return out
    }

    private fun sketchEllipse(
        cx: Float,
        cy: Float,
        rx: Float,
        ry: Float,
        o: SketchOptions,
        rng: Rng,
        single: Boolean,
    ): SketchPath {
        val passes = if (single || o.disableMultiStroke) 1 else 2
        val steps = o.curveStepCount.coerceIn(5, 16) + 2
        val sb = StringBuilder()
        for (pass in 0 until passes) {
            val amp = o.maxRandomnessOffset * o.roughness * o.unitPx * (if (pass == 0) 0.85f else 0.6f)
            val startAngle = rng.next() * (Math.PI * 2f).toFloat()
            val pts = (0 until steps).map { i ->
                val a = startAngle + (Math.PI * 2.0 * i / steps).toFloat()
                val wobble = 1f + rng.offset(min(0.06f, 0.025f * o.roughness))
                val px = cx + cos(a) * (rx + rng.offset(amp)) * wobble
                val py = cy + sin(a) * (ry + rng.offset(amp)) * wobble
                P(px, py)
            }
            // Smooth closed loop through jittered points.
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(move(pts[0]))
            val startMid = P((pts[0].x + pts[1].x) / 2f, (pts[0].y + pts[1].y) / 2f)
            for (i in 1 until pts.size) {
                val next = if (i == pts.size - 1) pts[0] else pts[i + 1]
                val mid = P((pts[i].x + next.x) / 2f, (pts[i].y + next.y) / 2f)
                sb.append(' ').append(quadTo(pts[i], mid))
            }
            sb.append(' ').append(quadTo(pts[0], startMid)).append(" Z")
        }
        return SketchPath(sb.toString(), SketchRole.OUTLINE)
    }

    private fun roundedRectPoints(l: Float, t: Float, r: Float, b: Float, radius: Float): List<P> {
        val out = ArrayList<P>()
        val steps = 3
        fun arc(cx: Float, cy: Float, from: Float, to: Float) {
            for (i in 0..steps) {
                val a = from + (to - from) * i / steps
                out += P(cx + cos(a) * radius, cy + sin(a) * radius)
            }
        }
        val pi = Math.PI.toFloat()
        arc(r - radius, t + radius, -pi / 2, 0f)
        arc(r - radius, b - radius, 0f, pi / 2)
        arc(l + radius, b - radius, pi / 2, pi)
        arc(l + radius, t + radius, pi, 3 * pi / 2)
        return out
    }

    private fun starPoints(l: Float, t: Float, r: Float, b: Float): List<List<P>> {
        val cx = (l + r) / 2f; val cy = (t + b) / 2f
        val w = (r - l) / 2f; val h = (b - t) / 2f
        val pts = ArrayList<P>(11)
        for (i in 0 until 10) {
            val angle = Math.PI * (i / 5.0 - 0.5)
            val radius = if (i % 2 == 0) 1f else 0.42f
            pts += P(cx + cos(angle).toFloat() * w * radius, cy + sin(angle).toFloat() * h * radius)
        }
        pts += pts.first()
        return listOf(pts)
    }

    private fun parachutePoints(l: Float, t: Float, r: Float, b: Float, unitPx: Float): List<List<P>> {
        val w = r - l; val h = b - t
        val seam = t + h * 0.48f
        val mid = (l + r) / 2f
        val out = ArrayList<List<P>>()
        // Canopy arc.
        val canopy = ArrayList<P>()
        for (i in 0..10) {
            val u = i / 10f
            val x = l + w * u
            val y = seam - sin(u * Math.PI.toFloat()) * h * 0.34f
            canopy += P(x, y)
        }
        out += canopy
        // Scalloped lower edge.
        for (panel in 0 until 3) {
            val x0 = l + w * panel / 3f
            val x1 = l + w * (panel + 1) / 3f
            val seg = ArrayList<P>()
            for (i in 0..4) {
                val u = i / 4f
                seg += P(x0 + (x1 - x0) * u, seam + sin(u * Math.PI.toFloat()) * h * 0.05f)
            }
            out += seg
        }
        // Suspension lines and harness dot.
        val harnessY = t + h * 0.85f
        for (i in 0..2) {
            val line = ArrayList<P>()
            line += P(l + w * i / 3f, seam)
            line += P(mid, harnessY)
            out += line
        }
        return out
    }

    private fun ellipseD(cx: Float, cy: Float, rx: Float, ry: Float): String {
        val k = 0.5522848f
        val ox = rx * k; val oy = ry * k
        return "M${fmt(cx + rx)} ${fmt(cy)} " +
            "C${fmt(cx + rx)} ${fmt(cy + oy)} ${fmt(cx + ox)} ${fmt(cy + ry)} ${fmt(cx)} ${fmt(cy + ry)} " +
            "C${fmt(cx - ox)} ${fmt(cy + ry)} ${fmt(cx - rx)} ${fmt(cy + oy)} ${fmt(cx - rx)} ${fmt(cy)} " +
            "C${fmt(cx - rx)} ${fmt(cy - oy)} ${fmt(cx - ox)} ${fmt(cy - ry)} ${fmt(cx)} ${fmt(cy - ry)} " +
            "C${fmt(cx + ox)} ${fmt(cy - ry)} ${fmt(cx + rx)} ${fmt(cy - oy)} ${fmt(cx + rx)} ${fmt(cy)} Z"
    }

    private fun polygonD(points: List<P>): String {
        if (points.isEmpty()) return ""
        val sb = StringBuilder(move(points[0]))
        for (i in 1 until points.size) sb.append(' ').append(lineTo(points[i]))
        return sb.append(" Z").toString()
    }

    private fun roundedRectD(l: Float, t: Float, r: Float, b: Float, radius: Float): String {
        val rad = radius.coerceAtMost(min(r - l, b - t) / 2f).coerceAtLeast(0f)
        if (rad <= 0.01f) return polygonD(listOf(P(l, t), P(r, t), P(r, b), P(l, b)))
        return "M${fmt(l + rad)} ${fmt(t)} L${fmt(r - rad)} ${fmt(t)} " +
            "Q${fmt(r)} ${fmt(t)} ${fmt(r)} ${fmt(t + rad)} L${fmt(r)} ${fmt(b - rad)} " +
            "Q${fmt(r)} ${fmt(b)} ${fmt(r - rad)} ${fmt(b)} L${fmt(l + rad)} ${fmt(b)} " +
            "Q${fmt(l)} ${fmt(b)} ${fmt(l)} ${fmt(b - rad)} L${fmt(l)} ${fmt(t + rad)} " +
            "Q${fmt(l)} ${fmt(t)} ${fmt(l + rad)} ${fmt(t)} Z"
    }

    // ------------------------------------------------------------------ fills

    private fun gapFor(o: SketchOptions): Float =
        if (o.hachureGapPx > 0f) o.hachureGapPx else max(4f * o.unitPx, o.strokeWidthPx * 2.2f).coerceIn(4f * o.unitPx, 16f * o.unitPx)

    private fun hachure(
        polygon: List<P>,
        o: SketchOptions,
        rng: Rng,
        out: MutableList<SketchPath>,
        angles: List<Float>,
    ) {
        val gap = gapFor(o)
        if (gap <= 0.5f) return
        for ((angleIndex, angleDeg) in angles.withIndex()) {
            val a = Math.toRadians(angleDeg.toDouble())
            val c = cos(a).toFloat(); val s = sin(a).toFloat()
            // Rotate into scanline frame: u along hachure, v across.
            val rot = polygon.map { P(it.x * c + it.y * s, -it.x * s + it.y * c) }
            var vmin = Float.MAX_VALUE; var vmax = -Float.MAX_VALUE
            for (p in rot) { if (p.y < vmin) vmin = p.y; if (p.y > vmax) vmax = p.y }
            val n = polygon.size
            val amp = 0.9f * o.roughness * o.unitPx
            val sb = StringBuilder()
            var v = floor(vmin / gap) * gap + gap * (0.35f + 0.3f * rng.next())
            while (v < vmax) {
                val xs = ArrayList<Float>()
                for (i in 0 until n) {
                    val p1 = rot[i]; val p2 = rot[(i + 1) % n]
                    if ((p1.y <= v && p2.y > v) || (p2.y <= v && p1.y > v)) {
                        val t = (v - p1.y) / (p2.y - p1.y)
                        xs += p1.x + t * (p2.x - p1.x)
                    }
                }
                xs.sort()
                var k = 0
                while (k + 1 < xs.size) {
                    val u0 = xs[k]; val u1 = xs[k + 1]
                    k += 2
                    if (u1 - u0 < 1.5f) continue
                    val vv = v + rng.offset(min(gap * 0.12f, 1.2f))
                    // margin slightly inwards so hachures do not poke outside the outline
                    val inset = min((u1 - u0) * 0.12f, 1.2f * o.unitPx)
                    val ra = P(u0 + inset + rng.offset(amp), vv + rng.offset(amp))
                    val rb = P(u1 - inset + rng.offset(amp), vv + rng.offset(amp))
                    // back to screen frame
                    val ax = ra.x * c - ra.y * s; val ay = ra.x * s + ra.y * c
                    val bx = rb.x * c - rb.y * s; val by = rb.x * s + rb.y * c
                    val len = hypot(bx - ax, by - ay)
                    if (len < 1.2f) continue
                    val bow = min(1.2f * o.unitPx, len * 0.04f) * o.bowing * o.roughness
                    val mx = (ax + bx) / 2f + rng.offset(bow)
                    val my = (ay + by) / 2f + rng.offset(bow)
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(move(P(ax, ay))).append(' ').append(quadTo(P(mx, my), P(bx, by)))
                }
                v += gap * (0.88f + 0.24f * rng.next())
            }
            if (sb.isNotEmpty()) out += SketchPath(sb.toString(), SketchRole.FILL_SKETCH, o.fillWeightScale)
            if (angleIndex == 0 && angles.size > 1) {
                // Second pass of cross-hatch uses a fresh phase so lines interleave naturally.
            }
        }
    }

    private fun zigzag(polygon: List<P>, o: SketchOptions, rng: Rng, out: MutableList<SketchPath>) {
        val gap = gapFor(o)
        val a = Math.toRadians(o.hachureAngleDeg.toDouble())
        val c = cos(a).toFloat(); val s = sin(a).toFloat()
        val rot = polygon.map { P(it.x * c + it.y * s, -it.x * s + it.y * c) }
        var vmin = Float.MAX_VALUE; var vmax = -Float.MAX_VALUE
        for (p in rot) { if (p.y < vmin) vmin = p.y; if (p.y > vmax) vmax = p.y }
        val rows = ArrayList<List<Pair<Float, Float>>>()
        var v = vmin + gap * 0.5f
        while (v < vmax) {
            val xs = ArrayList<Float>()
            for (i in rot.indices) {
                val p1 = rot[i]; val p2 = rot[(i + 1) % rot.size]
                if ((p1.y <= v && p2.y > v) || (p2.y <= v && p1.y > v)) {
                    xs += p1.x + (v - p1.y) / (p2.y - p1.y) * (p2.x - p1.x)
                }
            }
            xs.sort()
            val spans = ArrayList<Pair<Float, Float>>()
            var k = 0
            while (k + 1 < xs.size) { spans += xs[k] to xs[k + 1]; k += 2 }
            rows += spans
            v += gap
        }
        val sb = StringBuilder()
        fun toScreen(u: Float, vv: Float) = P(u * c - vv * s, u * s + vv * c)
        var reverse = false
        var open = false
        var currentRow = -1
        for ((rowIndex, spans) in rows.withIndex()) {
            if (spans.isEmpty()) { open = false; continue }
            val rowV = vmin + gap * 0.5f + gap * rowIndex
            if (!open || currentRow != rowIndex - 1) {
                reverse = false
            }
            for ((u0, u1) in spans) {
                val p0 = toScreen(if (reverse) u1 else u0, rowV)
                val p1 = toScreen(if (reverse) u0 else u1, rowV)
                if (sb.isNotEmpty()) sb.append(' ')
                if (!open) sb.append(move(p0)) else sb.append(lineTo(p0))
                sb.append(' ').append(lineTo(p1))
                open = true
                reverse = !reverse
            }
            currentRow = rowIndex
        }
        if (sb.isNotEmpty()) out += SketchPath(sb.toString(), SketchRole.FILL_SKETCH, o.fillWeightScale)
    }

    private fun dots(polygon: List<P>, o: SketchOptions, rng: Rng, out: MutableList<SketchPath>) {
        val gap = gapFor(o)
        val a = Math.toRadians(o.hachureAngleDeg.toDouble())
        val c = cos(a).toFloat(); val s = sin(a).toFloat()
        val rot = polygon.map { P(it.x * c + it.y * s, -it.x * s + it.y * c) }
        var vmin = Float.MAX_VALUE; var vmax = -Float.MAX_VALUE
        for (p in rot) { if (p.y < vmin) vmin = p.y; if (p.y > vmax) vmax = p.y }
        val sb = StringBuilder()
        var v = vmin + gap * 0.5f
        while (v < vmax) {
            val xs = ArrayList<Float>()
            for (i in rot.indices) {
                val p1 = rot[i]; val p2 = rot[(i + 1) % rot.size]
                if ((p1.y <= v && p2.y > v) || (p2.y <= v && p1.y > v)) {
                    xs += p1.x + (v - p1.y) / (p2.y - p1.y) * (p2.x - p1.x)
                }
            }
            xs.sort()
            var k = 0
            while (k + 1 < xs.size) {
                var u = xs[k] + gap * 0.5f
                val end = xs[k + 1]
                k += 2
                while (u < end) {
                    val uu = u + rng.offset(gap * 0.12f)
                    val vv = v + rng.offset(gap * 0.12f)
                    val x = uu * c - vv * s
                    val y = uu * s + vv * c
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(move(P(x, y))).append(" l0.6 0")
                    u += gap
                }
            }
            v += gap
        }
        if (sb.isNotEmpty()) out += SketchPath(sb.toString(), SketchRole.FILL_SKETCH, 1.25f)
    }
}
