package inc.`fun`.joyride.draw

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** A point on the 0..1000 normalized screen grid. */
data class DrawPoint(val x: Float, val y: Float) {
    fun clamped(): DrawPoint = DrawPoint(x.coerceIn(0f, 1000f), y.coerceIn(0f, 1000f))
    fun moved(dx: Float, dy: Float): DrawPoint = DrawPoint(x + dx, y + dy)
    fun distanceTo(other: DrawPoint): Float = hypot(x - other.x, y - other.y)
}

/** A rectangle on the 0..1000 normalized screen grid. */
data class NormalizedRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
    val area: Float get() = width * height

    fun normalized(): NormalizedRect =
        NormalizedRect(minOf(left, right), minOf(top, bottom), maxOf(left, right), maxOf(top, bottom))

    fun clamped(): NormalizedRect = NormalizedRect(
        left.coerceIn(0f, 1000f), top.coerceIn(0f, 1000f),
        right.coerceIn(0f, 1000f), bottom.coerceIn(0f, 1000f),
    ).normalized()

    fun expanded(by: Float): NormalizedRect =
        NormalizedRect(left - by, top - by, right + by, bottom + by).clamped()

    fun overlaps(other: NormalizedRect): Boolean =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom

    fun overlapArea(other: NormalizedRect): Float {
        val w = min(right, other.right) - max(left, other.left)
        val h = min(bottom, other.bottom) - max(top, other.top)
        return if (w > 0f && h > 0f) w * h else 0f
    }

    fun contains(x: Float, y: Float): Boolean = x in left..right && y in top..bottom

    fun translated(dx: Float, dy: Float): NormalizedRect = NormalizedRect(left + dx, top + dy, right + dx, bottom + dy)

    companion object {
        val FULL = NormalizedRect(0f, 0f, 1000f, 1000f)

        fun of(points: List<DrawPoint>): NormalizedRect? {
            if (points.isEmpty()) return null
            var l = Float.MAX_VALUE
            var t = Float.MAX_VALUE
            var r = -Float.MAX_VALUE
            var b = -Float.MAX_VALUE
            for (p in points) {
                if (p.x < l) l = p.x
                if (p.y < t) t = p.y
                if (p.x > r) r = p.x
                if (p.y > b) b = p.y
            }
            return NormalizedRect(l, t, r, b).normalized()
        }
    }
}

enum class DrawKind(val wire: String) {
    CIRCLE("circle"),
    OVAL("oval"),
    ROUNDED_RECT("rounded_rect"),
    RECT("rect"),
    ARROW("arrow"),
    LINE("line"),
    CURVE("curve"),
    UNDERLINE("underline"),
    STRIKE_THROUGH("strike_through"),
    HIGHLIGHT("highlight"),
    SPOTLIGHT("spotlight"),
    LABEL("label"),
    TEXT("text"),
    CALLOUT("callout"),
    STEP("step"),
    FREEHAND("freehand"),
    PATH("path"),
    BRACKET("bracket"),
    CONNECTOR("connector"),
    STAR("star"),
    PARACHUTE("parachute");

    val isFill: Boolean get() = this == HIGHLIGHT || this == LABEL || this == CALLOUT || this == STEP || this == TEXT

    val revealsByLength: Boolean get() = when (this) {
        LABEL, TEXT, CALLOUT, STEP, HIGHLIGHT -> false
        else -> true
    }

    companion object {
        fun parse(raw: String): DrawKind? = when (raw.trim().lowercase()) {
            "", "circle" -> CIRCLE
            "oval", "ellipse" -> OVAL
            "rounded_rect", "roundedrect", "rounded", "box" -> ROUNDED_RECT
            "rect", "rectangle" -> RECT
            "arrow" -> ARROW
            "line" -> LINE
            "curve", "arc" -> CURVE
            "underline" -> UNDERLINE
            "strike_through", "strikethrough", "strike" -> STRIKE_THROUGH
            "highlight" -> HIGHLIGHT
            "spotlight" -> SPOTLIGHT
            "label" -> LABEL
            "text", "handwritten_text", "write_text" -> TEXT
            "callout" -> CALLOUT
            "step", "numbered_step" -> STEP
            "freehand", "polyline", "stroke" -> FREEHAND
            "path", "svg", "svg_path" -> PATH
            "bracket" -> BRACKET
            "connector" -> CONNECTOR
            "star" -> STAR
            "parachute" -> PARACHUTE
            else -> null
        }
    }
}

/** Free-form scene nodes produced by `draw_scene`; compiled to normalized elements by [SceneCompiler]. */
enum class SceneNodeType(val wire: String) {
    RECT("rect"), ROUNDED_RECT("rounded_rect"), ELLIPSE("ellipse"), LINE("line"),
    POLYGON("polygon"), POLYLINE("polyline"), CURVE("curve"), PATH("path"), TEXT("text");

    companion object {
        fun parse(raw: String): SceneNodeType? = when (raw.trim().lowercase()) {
            "rect", "rectangle", "box" -> RECT
            "rounded_rect", "roundedrect", "rounded" -> ROUNDED_RECT
            "ellipse", "oval", "circle" -> ELLIPSE
            "line" -> LINE
            "polygon", "poly" -> POLYGON
            "polyline", "freehand", "linear_path" -> POLYLINE
            "curve", "bezier" -> CURVE
            "path", "svg_path" -> PATH
            "text", "label" -> TEXT
            else -> null
        }
    }
}

data class SceneTransform(
    val translateX: Float = 0f,
    val translateY: Float = 0f,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    val rotation: Float = 0f,
)

data class SceneNode(
    val type: SceneNodeType,
    val x: Float = 0f,
    val y: Float = 0f,
    val width: Float = 0f,
    val height: Float = 0f,
    val points: List<DrawPoint> = emptyList(),
    val pathData: String = "",
    val commands: List<SvgCommand> = emptyList(),
    val text: String = "",
    val fontSize: Float = 16f,
    val color: String? = null,
    val fillColor: String? = null,
    val fillStyle: String? = null,
    val strokeWidth: Float? = null,
    val roughness: Float? = null,
    val bowing: Float? = null,
    val opacity: Float = 1f,
    val rotation: Float = 0f,
    val cornerRadius: Float? = null,
    val font: String? = null,
    val anchor: String = "start",
    val maxWidth: Float? = null,
    val closed: Boolean = true,
)

data class DrawSceneLayer(
    val name: String,
    val z: Float = 0f,
    val opacity: Float = 1f,
    val visible: Boolean = true,
    val transform: SceneTransform = SceneTransform(),
    val nodes: List<SceneNode> = emptyList(),
    val locked: Boolean = false,
)

/** General-purpose local-coordinate scene with layers, groups, z-order, transforms and text. */
data class DrawScene(
    val canvasWidth: Float = 1000f,
    val canvasHeight: Float = 1000f,
    val layers: List<DrawSceneLayer> = emptyList(),
    val viewport: NormalizedRect? = null,
    val fit: String = "contain",
)

sealed interface SvgCommand {
    data class Move(val x: Float, val y: Float) : SvgCommand
    data class Line(val x: Float, val y: Float) : SvgCommand
    data class Cubic(
        val x1: Float, val y1: Float,
        val x2: Float, val y2: Float,
        val x: Float, val y: Float,
    ) : SvgCommand

    data class Quad(val x1: Float, val y1: Float, val x: Float, val y: Float) : SvgCommand
    data object Close : SvgCommand
}

/**
 * One validated drawing primitive. Geometry uses the normalized 0..1000 screen grid unless
 * compiled from a scene. Extra fields are optional so older plans stay valid.
 */
data class DrawElement(
    val kind: DrawKind,
    val points: List<DrawPoint> = emptyList(),
    val text: String = "",
    val color: String? = null,
    val strokeWidth: Float? = null,
    val delayMs: Long = 0L,
    val animationMs: Long? = null,
    val svgPath: String? = null,
    val commands: List<SvgCommand> = emptyList(),
    val cornerRadius: Float? = null,
    val fillStyle: String? = null,
    val fillColor: String? = null,
    val roughness: Float? = null,
    val bowing: Float? = null,
    val opacity: Float? = null,
    val rotation: Float? = null,
    val layer: Int? = null,
    val group: String? = null,
    val z: Float? = null,
    val font: String? = null,
    val fontSizeSp: Float? = null,
    val side: String? = null,
    val closed: Boolean? = null,
    val anchor: String? = null,
    val maxWidth: Float? = null,
)

data class DrawingPlan(
    val elements: List<DrawElement>,
    val keep: Boolean? = null,
    val color: String? = null,
    val strokeWidth: Float? = null,
    val durationMs: Long? = null,
    val scene: DrawScene? = null,
)

enum class AnnotationShape(val wire: String) {
    CIRCLE("circle"),
    OVAL("oval"),
    BOX("box"),
    UNDERLINE("underline"),
    STRIKE_THROUGH("strike_through"),
    HIGHLIGHT("highlight"),
    ARROW("arrow"),
    LABEL("label"),
    CALLOUT("callout"),
    SPOTLIGHT("spotlight");

    companion object {
        fun parse(raw: String): AnnotationShape? = when (raw.trim().lowercase()) {
            "", "circle" -> CIRCLE
            "oval", "ellipse" -> OVAL
            "box", "rounded_rect", "rect", "rectangle" -> BOX
            "underline" -> UNDERLINE
            "strike_through", "strikethrough", "strike" -> STRIKE_THROUGH
            "highlight" -> HIGHLIGHT
            "arrow", "point", "pointer" -> ARROW
            "label" -> LABEL
            "callout" -> CALLOUT
            "spotlight" -> SPOTLIGHT
            else -> null
        }
    }
}

/** A selector used by voice/tool corrections such as "make it blue" or "remove that arrow". */
data class DrawingSelector(
    val id: String? = null,
    val kind: String? = null,
    val last: Boolean = false,
    val all: Boolean = false,
) {
    companion object {
        val LAST = DrawingSelector(last = true)
        val ALL = DrawingSelector(all = true)
    }
}

/** Shared defaults for sketch style, settings and the preview. */
object DrawingDefaults {
    const val STYLE_SKETCH = "sketch"
    const val STYLE_CLASSIC = "classic"
    const val ROUGHNESS = 1.0f
    const val BOWING = 0.8f
    const val STROKE_WIDTH = 2f
    const val SPEED = 100
    const val DURATION_SECONDS = 10
    const val ENABLE = true
    const val AUTO = true
    const val HANDWRITTEN = true
    const val AUTO_CONTRAST = true
    const val DISABLE_MULTI_STROKE = false
    const val DEFAULT_PEN = "cyan"
    const val DEFAULT_FONT = "kalam"

    val colors: List<String> = listOf("cyan", "white", "yellow", "green", "red", "purple", "blue", "orange")
    val widths: List<Int> = listOf(1, 2, 3, 4, 6, 8)
    val roughnessChoices: List<Float> = listOf(0.6f, 0.8f, 1.0f, 1.2f, 1.5f)
    val speeds: List<Int> = listOf(50, 75, 100, 150, 200)
    val durations: List<Int> = listOf(4, 6, 8, 10, 15, 30)
    val fonts: List<String> = listOf("kalam", "caveat", "patrick_hand")
    val fillStyles: List<String> = listOf("hachure", "cross-hatch", "solid", "zigzag", "dots", "none")
}

/** Restrained palette shared by tool parsing, settings and rendering. */
object DrawPalette {
    /** Sketch default pen. */
    const val DEFAULT_COLOR = "#22D3EE"

    val named: Map<String, String> = mapOf(
        "cyan" to "#22D3EE",
        "white" to "#FFFFFF",
        "yellow" to "#FACC15",
        "green" to "#4ADE80",
        "red" to "#FB7185",
        "purple" to "#A78BFA",
        "blue" to "#3B82F6",
        "orange" to "#FB923C",
        "pink" to "#F472B6",
        "black" to "#111827",
    )

    fun normalize(raw: String?): String? {
        val value = raw?.trim()?.lowercase() ?: return null
        if (value.isEmpty()) return null
        named[value]?.let { return it }
        if (value.matches(Regex("#[0-9a-f]{6}"))) return value
        if (value.matches(Regex("#[0-9a-f]{3}"))) {
            val r = value[1]
            val g = value[2]
            val b = value[3]
            return "#$r$r$g$g$b$b"
        }
        return null
    }
}

/** Rejects private strings from annotation labels. */
object DrawingPrivacy {
    private val email = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val longDigits = Regex("(?<!\\d)\\d{12,19}(?!\\d)")
    private val phone = Regex("(?<!\\d)(?:\\+?\\d[\\d\\s-]{7,}\\d)(?!\\d)")
    private val secretAssignment = Regex(
        "(?i)\\b(password|passcode|\\bpin\\b|otp|cvv|cvc|secret|token|recovery\\s*code|verification\\s*code)\\b" +
            "\\s*[:=]\\s*\\S+",
    )
    private val secretCode = Regex(
        "(?i)\\b(otp|pin|code|passcode|verification\\s*code)\\b[^A-Za-z0-9]{0,12}\\d{4,10}\\b",
    )

    /** True when a label looks like it contains a credential, code or personal identifier. */
    fun looksPrivate(text: String): Boolean {
        val value = text.trim()
        if (value.isEmpty()) return false
        if (email.containsMatchIn(value)) return true
        if (longDigits.containsMatchIn(value)) return true
        if (phone.containsMatchIn(value) && value.count { it.isDigit() } >= 8) return true
        if (secretAssignment.containsMatchIn(value)) return true
        if (secretCode.containsMatchIn(value)) return true
        return false
    }

    /** Short single-line label; private content is replaced with a neutral placeholder. */
    fun sanitizeLabel(raw: String, maxChars: Int = 120): String {
        val clean = raw.replace(Regex("\\s+"), " ").trim().take(maxChars.coerceIn(1, 240))
        if (clean.isEmpty()) return ""
        return if (looksPrivate(clean)) "[hidden]" else clean
    }
}

/** Timing and easing helpers shared by the store, renderer and stop/interruption handling. */
object DrawingAnimation {
    const val DEFAULT_STROKE_MS = 360L
    const val STAGGER_MS = 45L
    const val FILL_MS = 200L
    const val FADE_OUT_MS = 240L
    const val MIN_REVEAL_MS = 60L
    const val MAX_REVEAL_MS = 4000L

    /** Target durations: circle 200-400, underline/strike 150-300, arrow/connector 200-400. */
    fun baseDurationMs(element: DrawElement): Long = when (element.kind) {
        DrawKind.CIRCLE, DrawKind.OVAL, DrawKind.SPOTLIGHT -> 280L
        DrawKind.UNDERLINE, DrawKind.STRIKE_THROUGH -> 200L
        DrawKind.ARROW, DrawKind.CONNECTOR -> 280L
        DrawKind.HIGHLIGHT -> 220L
        DrawKind.LABEL, DrawKind.CALLOUT, DrawKind.STEP, DrawKind.TEXT -> {
            val chars = element.text.trim().length
            (180L + chars * 12L).coerceIn(180L, 900L)
        }
        DrawKind.BRACKET -> 240L
        DrawKind.PATH, DrawKind.FREEHAND, DrawKind.CURVE -> {
            val complexity = min(element.points.size, 48)
            (300L + complexity * 8L).coerceIn(300L, 900L)
        }
        else -> DEFAULT_STROKE_MS
    }

    fun animationMs(element: DrawElement, speed: Float): Long {
        val base = element.animationMs ?: baseDurationMs(element)
        return (base / speed.coerceIn(0.25f, 3f)).toLong().coerceIn(MIN_REVEAL_MS, MAX_REVEAL_MS)
    }

    fun elementStart(group: DrawGroup, index: Long): Long =
        group.revealStartedAt + group.elements.getOrNull(index.toInt())?.delayMs.orZero() +
            index * STAGGER_MS

    fun groupEnd(group: DrawGroup): Long {
        if (group.elements.isEmpty()) return group.revealStartedAt
        var end = group.revealStartedAt
        for (i in group.elements.indices) {
            val finish = elementStart(group, i.toLong()) + animationMs(group.elements[i], group.animationSpeed)
            if (finish > end) end = finish
        }
        return end
    }

    fun progress(group: DrawGroup, index: Int, now: Long, animationsEnabled: Boolean): Float {
        if (!animationsEnabled) return 1f
        val el = group.elements.getOrNull(index) ?: return 1f
        val start = elementStart(group, index.toLong())
        val ms = animationMs(el, group.animationSpeed).coerceAtLeast(1L)
        return ((now - start).toFloat() / ms).coerceIn(0f, 1f)
    }

    fun isDone(group: DrawGroup, now: Long, animationsEnabled: Boolean): Boolean =
        !animationsEnabled || now >= groupEnd(group)

    /** Fade-out alpha near expiry. Persistent (pinned) groups stay at 1. */
    fun fadeAlpha(group: DrawGroup, now: Long, fadeMs: Long = FADE_OUT_MS): Float {
        val expiry = group.expiresAt ?: return 1f
        val remaining = expiry - now
        if (remaining <= 0L) return 0f
        if (remaining >= fadeMs) return 1f
        return (remaining.toFloat() / fadeMs.coerceAtLeast(1L)).coerceIn(0f, 1f)
    }

    /** easeOutCubic: fast start, gentle landing. */
    fun ease(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        val inv = 1f - p
        return 1f - inv * inv * inv
    }

    private fun Long?.orZero(): Long = this ?: 0L
}

/** Deterministic, nonzero seeds; never uses a global random generator. */
object DrawSeed {
    fun forElement(groupId: String, index: Int, kind: DrawKind, explicit: Int? = null): Int {
        if (explicit != null && explicit > 0) return explicit
        var hash = -0x340d631b7bdddcdbL
        val key = "$groupId:$index:${kind.wire}"
        for (ch in key) {
            hash = hash xor (ch.code.toLong() and 0xff)
            hash *= 0x100000001b3L
        }
        hash = hash xor (hash ushr 33)
        val positive = (hash and 0x7fffffffL).toInt()
        return if (positive == 0) 1 else positive
    }

    fun forShape(seed: Int, shapeIndex: Int): Int {
        var mixed = seed * 1664525 + 1013904223 + shapeIndex * 7919
        if (mixed == 0) mixed = 1
        return (mixed and 0x7fffffff).let { if (it == 0) 1 else it }
    }
}

/** Color utilities for screen-aware readable labels and subtle contrast underlays. */
object Contrast {
    private fun channel(v: Int): Double {
        val c = v / 255.0
        return if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
    }

    fun luminance(color: Int): Double {
        val r = channel((color shr 16) and 0xff)
        val g = channel((color shr 8) and 0xff)
        val b = channel(color and 0xff)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    fun ratio(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        val hi = max(la, lb)
        val lo = min(la, lb)
        return (hi + 0.05) / (lo + 0.05)
    }

    /** Picks tint ink when readable on paper, otherwise a dark ink. */
    fun readableInk(tint: Int, background: Int, darkInk: Int = 0xFF1F2937.toInt()): Int =
        if (ratio(tint, background) >= 4.5) tint else darkInk

    /** True when a bright stroke benefits from a subtle dark under-stroke. */
    fun prefersDarkUnderlay(tint: Int): Boolean = luminance(tint) > 0.45

    fun parseColor(hex: String?, fallback: Int = 0xFF22D3EE.toInt()): Int = runCatching {
        android.graphics.Color.parseColor(hex?.takeIf { it.isNotBlank() } ?: return fallback)
    }.getOrDefault(fallback)
}

/** Handwriting font selection with honest fallback information. */
enum class HandwrittenFont(val key: String, val asset: String, val label: String, val devanagari: Boolean) {
    KALAM("kalam", "fonts/Kalam-Regular.ttf", "Kalam", true),
    KALAM_BOLD("kalam_bold", "fonts/Kalam-Bold.ttf", "Kalam Bold", true),
    CAVEAT("caveat", "fonts/Caveat-Variable.ttf", "Caveat", false),
    PATRICK_HAND("patrick_hand", "fonts/PatrickHand-Regular.ttf", "Patrick Hand", false);

    companion object {
        fun parse(raw: String?, bold: Boolean = false): HandwrittenFont {
            if (bold) return KALAM_BOLD
            return when (raw?.trim()?.lowercase()) {
                "caveat" -> CAVEAT
                "patrick_hand", "patrickhand", "patrick" -> PATRICK_HAND
                else -> KALAM
            }
        }
    }
}

data class FontSelection(val font: HandwrittenFont, val fallback: Boolean, val fallbackReason: String = "")

/**
 * Chooses a bundled handwriting typeface only when its glyph coverage matches the text.
 * Devanagari works with Kalam; math symbols, emoji, CJK and other scripts fall back to
 * the platform sans-serif typeface instead of rendering tofu or misrepresenting glyphs.
 */
object FontSelector {
    fun select(text: String, requested: String?, bold: Boolean = false): FontSelection {
        val font = HandwrittenFont.parse(requested, bold)
        val value = text.trim()
        if (value.isEmpty()) return FontSelection(font, false)
        var needsDevanagari = false
        for (ch in value) {
            val code = ch.code
            if (ch.isWhitespace()) continue
            if (code in 0x0900..0x097F) {
                needsDevanagari = true
                continue
            }
            if (code < 0x80) continue
            // Latin-1 letters and common punctuation are safe in all bundled fonts.
            if (code in 0x00A0..0x00FF) continue
            if (code in 0x2000..0x206F || code == 0x20B9) continue // typographic punctuation, rupee
            if (needsDevanagari && code in 0x0900..0x097F) continue
            if (needsDevanagari && font.devanagari && code in 0x0964..0x0965) continue
            if (code in 0x1F000..0x1FAFF) {
                return FontSelection(font, fallback = true, fallbackReason = "emoji")
            }
            if (code in 0x0370..0x03FF || code in 0x2200..0x22FF || code == 0x2212 || code == 0x00D7 || code == 0x00F7) {
                return FontSelection(font, fallback = true, fallbackReason = "math")
            }
            if (!font.devanagari && !needsDevanagari) {
                return FontSelection(font, fallback = true, fallbackReason = "unsupported_glyphs")
            }
            if (font.devanagari) {
                if (code in 0x0900..0x097F) continue
                return FontSelection(font, fallback = true, fallbackReason = "unsupported_glyphs")
            }
            return FontSelection(font, fallback = true, fallbackReason = "unsupported_glyphs")
        }
        if (needsDevanagari && !font.devanagari) {
            // Kalam covers Devanagari; Caveat / Patrick Hand do not.
            return FontSelection(HandwrittenFont.KALAM, fallback = true, fallbackReason = "devanagari_fallback")
        }
        return FontSelection(font, false)
    }
}

/** Smart placement constraints in the 0..1000 grid. */
data class LayoutConstraints(
    val safeLeft: Float = 18f,
    val safeTop: Float = 56f,
    val safeRight: Float = 18f,
    val safeBottom: Float = 46f,
    val dynamicIsland: NormalizedRect? = NormalizedRect(392f, 4f, 608f, 46f),
    val obstacles: List<NormalizedRect> = emptyList(),
    val existingLabels: List<NormalizedRect> = emptyList(),
) {
    val safeRect: NormalizedRect get() = NormalizedRect(safeLeft, safeTop, 1000f - safeRight, 1000f - safeBottom).normalized()

    companion object {
        val DEFAULT = LayoutConstraints()
    }
}

data class LabelPlacement(
    val label: NormalizedRect,
    val connectorStart: DrawPoint,
    val connectorEnd: DrawPoint,
    val placement: String,
    val score: Float,
)

/** Pure label placement that avoids the target, controls, cutout/island, edges and other labels. */
object AnnotationLayout {
    data class LabelSize(val width: Float, val height: Float, val lines: Int)

    fun estimateLabelSize(text: String, maxWidth: Float = 380f): LabelSize {
        val clean = text.replace(Regex("\\s+"), " ").trim().ifEmpty { " " }
        val pad = 16f
        val charWidth = 17.5f
        val lineHeight = 34f
        val usable = (maxWidth - 2f * pad).coerceAtLeast(charWidth)
        val maxChars = max(1, (usable / charWidth).toInt())
        var lines = 1
        var lineLen = 0
        var longest = 0
        for (word in clean.split(' ')) {
            val w = word.length
            if (lineLen == 0) {
                lineLen = min(w, maxChars)
                if (w > maxChars) {
                    lines += (w - 1) / maxChars
                    lineLen = w % maxChars
                }
            } else if (lineLen + 1 + w <= maxChars) {
                lineLen += 1 + w
            } else {
                lines++
                lineLen = min(w, maxChars)
                if (w > maxChars) {
                    lines += (w - 1) / maxChars
                    lineLen = w % maxChars
                }
            }
            longest = max(longest, lineLen)
        }
        val w = (longest * charWidth + 2f * pad).coerceIn(70f, maxWidth)
        val h = (lines * lineHeight + 2f * pad).coerceAtLeast(56f)
        return LabelSize(w, h, lines)
    }

    fun clampLabel(rect: NormalizedRect, constraints: LayoutConstraints): NormalizedRect {
        val safe = constraints.safeRect
        val w = min(rect.width, safe.width)
        val h = min(rect.height, safe.height)
        val l = rect.left.coerceIn(safe.left, max(safe.left, safe.right - w))
        val t = rect.top.coerceIn(safe.top, max(safe.top, safe.bottom - h))
        return NormalizedRect(l, t, l + w, t + h)
    }

    private fun avoidRects(target: NormalizedRect?, constraints: LayoutConstraints, extra: List<NormalizedRect>): List<NormalizedRect> {
        val out = ArrayList<NormalizedRect>(4 + constraints.obstacles.size + constraints.existingLabels.size + extra.size)
        if (target != null) out += target.expanded(12f)
        constraints.dynamicIsland?.let { out += it.expanded(6f) }
        out += constraints.obstacles
        out += constraints.existingLabels
        out += extra
        return out
    }

    private fun score(
        candidate: NormalizedRect,
        target: NormalizedRect?,
        avoid: List<NormalizedRect>,
        safe: NormalizedRect,
        connectorTarget: DrawPoint?,
    ): Float {
        var score = 0f
        for (r in avoid) {
            val overlap = candidate.overlapArea(r)
            if (overlap > 0f) score += overlap / max(1f, candidate.area) * 120f + 30f
        }
        if (target != null) {
            val dist = candidate.centerDistanceTo(target.centerX, target.centerY)
            score += (dist / 1000f) * 8f
        }
        // Prefer staying away from the very edge of the safe region.
        val edgeGap = minOf(
            candidate.left - safe.left, safe.right - candidate.right,
            candidate.top - safe.top, safe.bottom - candidate.bottom,
        )
        if (edgeGap < 8f) score += (8f - edgeGap) * 1.5f
        if (connectorTarget != null) {
            // Slight preference for label above or below target over far corners.
            val dx = abs(candidate.centerX - connectorTarget.x)
            val dy = abs(candidate.centerY - connectorTarget.y)
            if (dx < candidate.width * 0.6f || dy < candidate.height * 0.6f) score -= 2f
        }
        return score
    }

    private fun NormalizedRect.centerDistanceTo(x: Float, y: Float): Float = hypot(centerX - x, centerY - y)

    /** Places a label near a target rect (used for callouts and element annotations). */
    fun placeLabel(
        target: NormalizedRect,
        labelWidth: Float,
        labelHeight: Float,
        constraints: LayoutConstraints = LayoutConstraints.DEFAULT,
        extraAvoid: List<NormalizedRect> = emptyList(),
    ): LabelPlacement {
        val safe = constraints.safeRect
        val w = labelWidth.coerceAtMost(safe.width)
        val h = labelHeight.coerceAtMost(safe.height)
        val gap = 18f
        val candidates = listOf(
            "above" to NormalizedRect(target.centerX - w / 2f, target.top - gap - h, target.centerX + w / 2f, target.top - gap),
            "below" to NormalizedRect(target.centerX - w / 2f, target.bottom + gap, target.centerX + w / 2f, target.bottom + gap + h),
            "right" to NormalizedRect(target.right + gap, target.centerY - h / 2f, target.right + gap + w, target.centerY + h / 2f),
            "left" to NormalizedRect(target.left - gap - w, target.centerY - h / 2f, target.left - gap, target.centerY + h / 2f),
            "top_right" to NormalizedRect(target.right - w * 0.35f, target.top - gap - h, target.right + w * 0.65f, target.top - gap),
            "bottom_right" to NormalizedRect(target.right - w * 0.35f, target.bottom + gap, target.right + w * 0.65f, target.bottom + gap + h),
            "top_left" to NormalizedRect(target.left - w * 0.65f, target.top - gap - h, target.left + w * 0.35f, target.top - gap),
            "bottom_left" to NormalizedRect(target.left - w * 0.65f, target.bottom + gap, target.left + w * 0.35f, target.bottom + gap + h),
        )
        val avoid = avoidRects(target, constraints, extraAvoid)
        val targetPoint = DrawPoint(target.centerX, target.centerY)
        var best: Pair<String, NormalizedRect>? = null
        var bestScore = Float.MAX_VALUE
        for ((name, raw) in candidates) {
            val placed = clampLabel(raw, constraints)
            val s = score(placed, target, avoid, safe, targetPoint) + if (name == "above") -1f else 0f
            if (s < bestScore) {
                bestScore = s
                best = name to placed
            }
        }
        val (name, label) = best ?: ("above" to clampLabel(candidates[0].second, constraints))
        val end = nearestEdgePoint(label, target.centerX, target.centerY)
        return LabelPlacement(label, end, targetPoint, name, bestScore)
    }

    /** Places a label near a free anchor point (standalone labels, step bubbles). */
    fun placeAtAnchor(
        anchor: DrawPoint,
        labelWidth: Float,
        labelHeight: Float,
        constraints: LayoutConstraints = LayoutConstraints.DEFAULT,
        extraAvoid: List<NormalizedRect> = emptyList(),
    ): LabelPlacement {
        val safe = constraints.safeRect
        val w = labelWidth.coerceAtMost(safe.width)
        val h = labelHeight.coerceAtMost(safe.height)
        val gap = 10f
        val candidates = listOf(
            "right" to NormalizedRect(anchor.x + gap, anchor.y - 8f, anchor.x + gap + w, anchor.y - 8f + h),
            "below" to NormalizedRect(anchor.x - w / 2f, anchor.y + gap, anchor.x + w / 2f, anchor.y + gap + h),
            "left" to NormalizedRect(anchor.x - gap - w, anchor.y - 8f, anchor.x - gap, anchor.y - 8f + h),
            "above" to NormalizedRect(anchor.x - w / 2f, anchor.y - gap - h, anchor.x + w / 2f, anchor.y - gap),
        )
        val avoid = avoidRects(null, constraints, extraAvoid)
        var best: Pair<String, NormalizedRect>? = null
        var bestScore = Float.MAX_VALUE
        for ((name, raw) in candidates) {
            val placed = clampLabel(raw, constraints)
            val distance = hypot(placed.centerX - anchor.x, placed.centerY - anchor.y)
            val s = score(placed, null, avoid, safe, null) + distance / 400f
            if (s < bestScore) {
                bestScore = s
                best = name to placed
            }
        }
        val (name, label) = best ?: ("below" to clampLabel(candidates[1].second, constraints))
        val end = nearestEdgePoint(label, anchor.x, anchor.y)
        return LabelPlacement(label, end, DrawPoint(anchor.x, anchor.y), name, bestScore)
    }

    fun placementFromRect(rect: NormalizedRect, placement: String, score: Float = 0f): LabelPlacement =
        LabelPlacement(rect, DrawPoint(rect.centerX, rect.centerY), DrawPoint(rect.centerX, rect.centerY), placement, score)

    private fun nearestEdgePoint(rect: NormalizedRect, x: Float, y: Float): DrawPoint {
        val cx = x.coerceIn(rect.left, rect.right)
        val cy = y.coerceIn(rect.top, rect.bottom)
        // Project toward the outside point when it is outside the rect.
        if (rect.contains(x, y)) return DrawPoint(rect.centerX, rect.centerY)
        val dx = x - rect.centerX
        val dy = y - rect.centerY
        if (abs(dx) * rect.height > abs(dy) * rect.width) {
            return DrawPoint(if (dx >= 0f) rect.right else rect.left, cy)
        }
        return DrawPoint(cx, if (dy >= 0f) rect.bottom else rect.top)
    }
}

/** Builds overlay geometry for element-targeted annotations. Pure and unit-testable. */
object AnnotationGeometry {
    fun build(
        shape: AnnotationShape,
        rect: NormalizedRect,
        text: String,
        constraints: LayoutConstraints = LayoutConstraints.DEFAULT,
    ): List<DrawElement> {
        val r = rect.normalized().clamped()
        val pad = maxOf(10f, minOf(r.width, r.height) * 0.12f).coerceAtMost(28f)
        val box = r.expanded(pad)
        val label = DrawingPrivacy.sanitizeLabel(text)
        return when (shape) {
            AnnotationShape.CIRCLE -> listOf(
                DrawElement(DrawKind.CIRCLE, listOf(DrawPoint(box.left, box.top), DrawPoint(box.right, box.bottom))),
            )
            AnnotationShape.OVAL -> listOf(
                DrawElement(DrawKind.OVAL, listOf(DrawPoint(box.left, box.top), DrawPoint(box.right, box.bottom))),
            )
            AnnotationShape.BOX -> listOf(
                DrawElement(
                    DrawKind.ROUNDED_RECT,
                    listOf(DrawPoint(box.left, box.top), DrawPoint(box.right, box.bottom)),
                    cornerRadius = 16f,
                ),
            )
            AnnotationShape.UNDERLINE -> {
                val y = (r.bottom + maxOf(6f, pad * 0.4f)).coerceIn(8f, 992f)
                listOf(
                    DrawElement(
                        DrawKind.UNDERLINE,
                        listOf(DrawPoint(r.left.coerceIn(8f, 992f), y), DrawPoint(r.right.coerceIn(8f, 992f), y)),
                    ),
                )
            }
            AnnotationShape.STRIKE_THROUGH -> {
                val y = r.centerY.coerceIn(8f, 992f)
                listOf(
                    DrawElement(
                        DrawKind.STRIKE_THROUGH,
                        listOf(
                            DrawPoint((r.left - 6f).coerceIn(8f, 992f), y),
                            DrawPoint((r.right + 6f).coerceIn(8f, 992f), y),
                        ),
                    ),
                )
            }
            AnnotationShape.HIGHLIGHT -> listOf(
                DrawElement(
                    DrawKind.HIGHLIGHT,
                    listOf(
                        DrawPoint((r.left - 4f).coerceIn(0f, 1000f), (r.top - 2f).coerceIn(0f, 1000f)),
                        DrawPoint((r.right + 4f).coerceIn(0f, 1000f), (r.bottom + 2f).coerceIn(0f, 1000f)),
                    ),
                ),
            )
            AnnotationShape.SPOTLIGHT -> listOf(
                DrawElement(
                    DrawKind.SPOTLIGHT,
                    listOf(DrawPoint(box.left, box.top), DrawPoint(box.right, box.bottom)),
                ),
            )
            AnnotationShape.ARROW -> {
                val tailX = if (r.left > 130f) r.left - 95f else r.right + 95f
                val below = r.bottom + 115f <= constraints.safeRect.bottom
                val tailY = if (below) r.bottom + 115f else r.top - 115f
                val tipY = if (below) r.bottom else r.top
                listOf(
                    DrawElement(
                        DrawKind.ARROW,
                        listOf(
                            DrawPoint(tailX.coerceIn(15f, 985f), tailY.coerceIn(15f, 985f)),
                            DrawPoint(r.centerX.coerceIn(15f, 985f), tipY.coerceIn(15f, 985f)),
                        ),
                    ),
                )
            }
            AnnotationShape.LABEL -> {
                val size = AnnotationLayout.estimateLabelSize(label.ifBlank { "Here" })
                val placement = AnnotationLayout.placeLabel(r, size.width, size.height, constraints)
                listOf(
                    DrawElement(
                        DrawKind.LABEL,
                        listOf(DrawPoint(placement.label.left, placement.label.top)),
                        text = label.ifBlank { "Here" },
                    ),
                )
            }
            AnnotationShape.CALLOUT -> {
                val size = AnnotationLayout.estimateLabelSize(label.ifBlank { "Here" })
                val placement = AnnotationLayout.placeLabel(r, size.width, size.height, constraints)
                listOf(
                    DrawElement(
                        DrawKind.CALLOUT,
                        listOf(
                            DrawPoint(placement.label.left, placement.label.top),
                            DrawPoint(r.centerX.coerceIn(10f, 990f), r.centerY.coerceIn(10f, 990f)),
                        ),
                        text = label.ifBlank { "Here" },
                    ),
                )
            }
        }
    }
}

internal fun Float.near(other: Float, tolerance: Float = 1f): Boolean = abs(this - other) <= tolerance
