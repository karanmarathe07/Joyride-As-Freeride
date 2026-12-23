package inc.`fun`.joyride.draw

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** Strict validation of model-provided drawing plans, shapes, scenes and selectors. */
object DrawingValidator {
    const val MAX_ELEMENTS = 64
    const val MAX_POINTS = 200
    const val MAX_TOTAL_POINTS = 1200
    const val MAX_SCENE_POINTS = 2400
    const val MAX_TEXT = 120
    const val MAX_LAYERS = 12
    const val MAX_NODES = 120

    data class Result<T>(val value: T? = null, val error: String? = null) {
        val ok: Boolean get() = error == null && value != null
    }

    fun parsePlan(root: JSONObject): Result<DrawingPlan> {
        val planColorRaw = parseColor(root, "color")
        if (planColorRaw == ERROR) return Result(error = "Unknown color.")
        val planColor = planColorRaw.takeIf { it.isNotEmpty() }
        val width = parseStroke(root, "stroke_width")
        if (width == ERROR_FLOAT) return Result(error = "stroke_width must be 0.5..30.")
        val keep = if (root.has("keep")) optBool(root, "keep") else null
        val duration = optInt(root, "duration_ms")
        if (duration != null && duration !in 500..120_000) {
            return Result(error = "duration_ms must be 500..120000.")
        }
        val sceneObj = root.optJSONObject("scene")
        if (sceneObj != null) {
            val parsedScene = parseScene(sceneObj)
            val scene = parsedScene.value ?: return Result(error = parsedScene.error)
            val compiled = SceneCompiler.compile(scene, defaultColor = planColor, defaultWidth = width.takeIf { it > 0f })
            if (compiled.error != null) return Result(error = compiled.error)
            val elements = compiled.elements
            if (elements.isEmpty()) return Result(error = "scene produced no drawable elements.")
            if (elements.size > MAX_ELEMENTS) {
                return Result(error = "Scene is too dense (${elements.size} drawable parts; max $MAX_ELEMENTS).")
            }
            return Result(
                DrawingPlan(
                    elements = elements,
                    keep = keep,
                    color = planColor,
                    strokeWidth = width.takeIf { it > 0f },
                    durationMs = duration?.toLong(),
                    scene = scene,
                ),
            )
        }
        val arr = root.optJSONArray("elements") ?: return Result(error = "elements array or scene is required.")
        if (arr.length() !in 1..MAX_ELEMENTS) {
            return Result(error = "elements must contain 1..$MAX_ELEMENTS items.")
        }
        val elements = ArrayList<DrawElement>(arr.length())
        var total = 0
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: return Result(error = "elements[$i] must be an object.")
            val parsed = parseElement(
                obj,
                defaultColor = planColor,
                defaultWidth = width.takeIf { it != ERROR_FLOAT && it > 0f },
            )
            val element = parsed.value ?: return Result(error = "elements[$i]: ${parsed.error}")
            elements += element
            total += element.points.size + element.commands.size
            if (total > MAX_TOTAL_POINTS) return Result(error = "The drawing plan has too many points.")
        }
        return Result(
            DrawingPlan(
                elements = elements,
                keep = keep,
                color = planColor,
                strokeWidth = width.takeIf { it != ERROR_FLOAT && it > 0f },
                durationMs = duration?.toLong(),
            ),
        )
    }

    /** Parses and strictly validates a structured scene (layers, transforms, z-order, fills, text). */
    fun parseScene(root: JSONObject): Result<DrawScene> {
        val canvas = root.optJSONObject("canvas")
        val canvasW = (canvas?.let { optNumber(it, "width") } ?: 1000.0)
        val canvasH = (canvas?.let { optNumber(it, "height") } ?: 1000.0)
        if (!canvasW.isFinite() || !canvasH.isFinite() || canvasW !in 100.0..1000.0 || canvasH !in 100.0..1000.0) {
            return Result(error = "scene.canvas width/height must be 100..1000 local units.")
        }
        val fit = (root.optString("fit", "contain").trim().lowercase().ifEmpty { "contain" })
        if (fit !in setOf("contain", "cover", "stretch")) return Result(error = "scene.fit must be contain, cover or stretch.")
        val viewportRaw = root.optJSONObject("viewport")
        val viewport = if (viewportRaw != null) {
            val r = parseRect(viewportRaw)
            if (!r.ok) return Result(error = r.error ?: "Invalid scene viewport.")
            r.value
        } else {
            null
        }
        val arr = root.optJSONArray("layers") ?: return Result(error = "scene.layers array is required.")
        if (arr.length() == 0) return Result(error = "scene.layers must contain at least one layer.")
        if (arr.length() > MAX_LAYERS) return Result(error = "scene.layers exceeds $MAX_LAYERS layers.")
        val layers = ArrayList<DrawSceneLayer>(arr.length())
        var totalNodes = 0
        var totalPoints = 0
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: return Result(error = "scene.layers[$i] must be an object.")
            val nameRaw = obj.optString("name").trim()
            if (nameRaw.length > 40) return Result(error = "scene.layers[$i].name is too long.")
            val name = nameRaw.ifEmpty { "layer${i + 1}" }
            val z = optFloatIn(obj, "z", -1000f, 1000f)
            if (z != null && z.isNaN()) return Result(error = "scene.layers[$i].z must be -1000..1000.")
            val opacity = optFloatIn(obj, "opacity", 0f, 1f)
            if (opacity != null && opacity.isNaN()) return Result(error = "scene.layers[$i].opacity must be 0..1.")
            val visible = if (obj.has("visible")) optBool(obj, "visible") else true
            val transform = parseTransform(obj.optJSONObject("transform")) ?: return Result(error = "scene.layers[$i].transform is invalid.")
            val nodesArr = obj.optJSONArray("nodes") ?: JSONArray()
            val nodes = ArrayList<SceneNode>(nodesArr.length())
            for (j in 0 until nodesArr.length()) {
                val nodeObj = nodesArr.optJSONObject(j) ?: return Result(error = "scene.layers[$i].nodes[$j] must be an object.")
                val parsed = parseSceneNode(nodeObj, canvasW, canvasH)
                val node = parsed.value ?: return Result(error = "scene.layers[$i].nodes[$j]: ${parsed.error}")
                totalNodes++
                if (totalNodes > MAX_NODES) return Result(error = "Scene has too many nodes (max $MAX_NODES).")
                totalPoints += node.points.size + node.commands.size
                if (totalPoints > MAX_SCENE_POINTS) return Result(error = "Scene has too many points (max $MAX_SCENE_POINTS).")
                nodes += node
            }
            layers += DrawSceneLayer(
                name = name,
                z = z?.takeIf { !it.isNaN() } ?: 0f,
                opacity = opacity?.takeIf { !it.isNaN() } ?: 1f,
                visible = visible,
                transform = transform,
                nodes = nodes,
                locked = obj.has("locked") && optBool(obj, "locked"),
            )
        }
        return Result(
            DrawScene(
                canvasWidth = canvasW.toFloat(),
                canvasHeight = canvasH.toFloat(),
                layers = layers,
                viewport = viewport,
                fit = fit,
            ),
        )
    }

    private fun parseTransform(obj: JSONObject?): SceneTransform? {
        if (obj == null) return SceneTransform()
        fun f(vararg keys: String, min: Float, max: Float, default: Float): Float? {
            for (k in keys) {
                val v = optNumber(obj, k) ?: continue
                if (!v.isFinite() || v < min || v > max) return null
                return v.toFloat()
            }
            return default
        }
        val tx = f("translate_x", "tx", "x", min = -2000f, max = 2000f, default = 0f) ?: return null
        val ty = f("translate_y", "ty", "y", min = -2000f, max = 2000f, default = 0f) ?: return null
        val sx = f("scale_x", "sx", min = 0.05f, max = 20f, default = 1f) ?: return null
        val sy = f("scale_y", "sy", min = 0.05f, max = 20f, default = 1f) ?: return null
        val rot = f("rotate", "rotation", min = -360f, max = 360f, default = 0f) ?: return null
        return SceneTransform(tx, ty, sx, sy, rot)
    }

    private fun parseSceneNode(obj: JSONObject, canvasW: Double, canvasH: Double): Result<SceneNode> {
        val rawType = listOf("type", "kind", "shape").map { obj.optString(it).trim() }.firstOrNull { it.isNotEmpty() }
            ?: return Result(error = "node type is required.")
        val type = SceneNodeType.parse(rawType) ?: return Result(error = "unsupported node type: ${rawType.take(24)}")
        val colorRaw = parseColor(obj, "color") .ifEmpty { parseColor(obj, "stroke") }
        if (colorRaw == ERROR) return Result(error = "Unknown color.")
        val fillRaw = parseColor(obj, "fill_color").ifEmpty { parseColor(obj, "fillColor") }
        if (fillRaw == ERROR) return Result(error = "Unknown fill_color.")
        val fillStyle = parseFillStyle(obj.optString("fill_style").ifBlank { obj.optString("fill") })
        if (fillStyle == ERROR) return Result(error = "Unknown fill style (hachure, cross-hatch, zigzag, dots, solid, none).")
        val strokeWidth = optFloatIn(obj, "stroke_width", 0.5f, 30f)
        if (strokeWidth != null && strokeWidth.isNaN()) return Result(error = "stroke_width must be 0.5..30.")
        val roughness = optFloatIn(obj, "roughness", 0f, 3.5f)
        if (roughness != null && roughness.isNaN()) return Result(error = "roughness must be 0..3.5.")
        val bowing = optFloatIn(obj, "bowing", 0f, 3f)
        if (bowing != null && bowing.isNaN()) return Result(error = "bowing must be 0..3.")
        val opacity = optFloatIn(obj, "opacity", 0f, 1f)
        if (opacity != null && opacity.isNaN()) return Result(error = "opacity must be 0..1.")
        val rotation = optFloatIn(obj, "rotation", -360f, 360f)
        if (rotation != null && rotation.isNaN()) return Result(error = "rotation must be -360..360.")
        val corner = optFloatIn(obj, "corner_radius", 0f, 200f)
        if (corner != null && corner.isNaN()) return Result(error = "corner_radius must be 0..200.")
        val fontSize = optFloatIn(obj, "font_size", 6f, 160f)
        if (fontSize != null && fontSize.isNaN()) return Result(error = "font_size must be 6..160.")
        val maxWidth = optFloatIn(obj, "max_width", 10f, 1000f)
        if (maxWidth != null && maxWidth.isNaN()) return Result(error = "max_width must be 10..1000.")
        val font = obj.optString("font").trim().takeIf { it.isNotEmpty() }?.lowercase()
        if (font != null && font !in DrawingDefaults.fonts && font !in setOf("kalam_bold", "sans", "system", "fallback")) {
            return Result(error = "font must be kalam, caveat, patrick_hand or system.")
        }
        val anchor = obj.optString("anchor", "start").trim().lowercase()
        if (anchor !in setOf("start", "middle", "end", "center")) return Result(error = "anchor must be start, middle or end.")
        val closed = if (obj.has("closed")) optBool(obj, "closed") else true
        val textRaw = obj.optString("text").trim()
        if (textRaw.length > 500) return Result(error = "text is too long.")
        if (textRaw.isNotEmpty() && DrawingPrivacy.looksPrivate(textRaw)) {
            return Result(error = "Labels cannot include passwords, codes or private content.")
        }
        val text = DrawingPrivacy.sanitizeLabel(textRaw, MAX_TEXT)

        var x = 0f
        var y = 0f
        var width = 0f
        var height = 0f
        var points: List<DrawPoint> = emptyList()
        var commands: List<SvgCommand> = emptyList()
        var pathData = ""

        when (type) {
            SceneNodeType.RECT, SceneNodeType.ROUNDED_RECT, SceneNodeType.ELLIPSE -> {
                val nx = optNumber(obj, "x") ?: return Result(error = "x is required.")
                val ny = optNumber(obj, "y") ?: return Result(error = "y is required.")
                val nw = optNumber(obj, "width") ?: return Result(error = "width is required.")
                val nh = optNumber(obj, "height") ?: return Result(error = "height is required.")
                if (!nx.isFinite() || !ny.isFinite() || !nw.isFinite() || !nh.isFinite() ||
                    nw <= 0.0 || nh <= 0.0 || nx < -canvasW || ny < -canvasH || nx + nw > canvasW * 2 || ny + nh > canvasH * 2
                ) {
                    return Result(error = "shape bounds are outside the scene canvas.")
                }
                x = nx.toFloat(); y = ny.toFloat(); width = nw.toFloat(); height = nh.toFloat()
            }
            SceneNodeType.LINE -> {
                val arr = obj.optJSONArray("points")
                val from = obj.optJSONObject("from")
                val to = obj.optJSONObject("to")
                if (arr != null) {
                    points = parseScenePoints(arr, canvasW, canvasH).value ?: return Result(error = "Invalid scene points.")
                } else if (from != null && to != null) {
                    val a = scenePoint(from, canvasW, canvasH) ?: return Result(error = "Invalid from point.")
                    val b = scenePoint(to, canvasW, canvasH) ?: return Result(error = "Invalid to point.")
                    points = listOf(a, b)
                } else {
                    return Result(error = "line needs points or from/to.")
                }
                if (points.size != 2) return Result(error = "line needs exactly two points.")
            }
            SceneNodeType.POLYGON, SceneNodeType.POLYLINE, SceneNodeType.CURVE -> {
                val arr = obj.optJSONArray("points") ?: return Result(error = "points array is required for ${type.wire}.")
                points = parseScenePoints(arr, canvasW, canvasH).value ?: return Result(error = "Points must be inside the scene canvas.")
                if (points.size < 2) return Result(error = "${type.wire} needs at least two points.")
                if (points.size > MAX_POINTS) return Result(error = "${type.wire} has too many points (max $MAX_POINTS).")
            }
            SceneNodeType.PATH -> {
                val d = listOf("d", "path", "svg_path").map { obj.optString(it).trim() }.firstOrNull { it.isNotEmpty() }
                    ?: return Result(error = "path node needs d.")
                if (canvasW > 1000.0 || canvasH > 1000.0) return Result(error = "path nodes need canvas <= 1000.")
                val parsed = SvgPathParser.parse(d)
                if (!parsed.ok) return Result(error = parsed.error ?: "Invalid path data.")
                commands = parsed.commands.orEmpty()
                pathData = d
            }
            SceneNodeType.TEXT -> {
                val nx = optNumber(obj, "x")
                val ny = optNumber(obj, "y")
                if (nx == null || ny == null || !nx.isFinite() || !ny.isFinite() || nx < 0 || ny < 0 || nx > canvasW || ny > canvasH) {
                    return Result(error = "text needs x and y inside the scene canvas.")
                }
                if (text.isBlank()) return Result(error = "text node needs text.")
                x = nx.toFloat(); y = ny.toFloat()
            }
        }
        return Result(
            SceneNode(
                type = type,
                x = x,
                y = y,
                width = width,
                height = height,
                points = points,
                pathData = pathData,
                commands = commands,
                text = text,
                fontSize = fontSize?.takeIf { !it.isNaN() } ?: 16f,
                color = colorRaw.takeIf { it.isNotEmpty() },
                fillColor = fillRaw.takeIf { it.isNotEmpty() },
                fillStyle = fillStyle.takeIf { it.isNotEmpty() },
                strokeWidth = strokeWidth?.takeIf { !it.isNaN() },
                roughness = roughness?.takeIf { !it.isNaN() },
                bowing = bowing?.takeIf { !it.isNaN() },
                opacity = opacity?.takeIf { !it.isNaN() } ?: 1f,
                rotation = rotation?.takeIf { !it.isNaN() } ?: 0f,
                cornerRadius = corner?.takeIf { !it.isNaN() },
                font = font,
                anchor = if (anchor == "center") "middle" else anchor,
                maxWidth = maxWidth?.takeIf { !it.isNaN() },
                closed = closed,
            ),
        )
    }

    private fun parseScenePoints(arr: JSONArray, canvasW: Double, canvasH: Double): Result<List<DrawPoint>> {
        if (arr.length() > MAX_POINTS) return Result(error = "Too many points (max $MAX_POINTS).")
        val out = ArrayList<DrawPoint>(arr.length())
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: return Result(error = "Each point must be an object with x and y.")
            out += scenePoint(p, canvasW, canvasH) ?: return Result(error = "Point is outside the scene canvas.")
        }
        if (out.size < 2) return Result(error = "At least two points are required.")
        return Result(out)
    }

    private fun scenePoint(obj: JSONObject, canvasW: Double, canvasH: Double): DrawPoint? {
        val x = optNumber(obj, "x") ?: return null
        val y = optNumber(obj, "y") ?: return null
        if (!x.isFinite() || !y.isFinite()) return null
        if (x < -canvasW * 0.25 || y < -canvasH * 0.25 || x > canvasW * 1.25 || y > canvasH * 1.25) return null
        return DrawPoint(x.toFloat(), y.toFloat())
    }

    fun parseElement(
        obj: JSONObject,
        defaultColor: String? = null,
        defaultWidth: Float? = null,
    ): Result<DrawElement> {
        val rawKind = listOf("shape", "type", "kind")
            .map { obj.optString(it).trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: return Result(error = "shape is required.")
        val kind = DrawKind.parse(rawKind) ?: return Result(error = "Unknown drawing shape: ${rawKind.take(30)}")

        val rawText = obj.optString("text").trim()
        if (rawText.length > 500) return Result(error = "Label text is too long.")
        if (rawText.isNotEmpty() && DrawingPrivacy.looksPrivate(rawText)) {
            return Result(error = "Labels cannot include passwords, codes or private content.")
        }
        val text = DrawingPrivacy.sanitizeLabel(rawText, MAX_TEXT)

        val colorRaw = parseColor(obj, "color")
        if (colorRaw == ERROR) return Result(error = "Unknown color.")
        val leftColor = colorRaw.takeIf { it.isNotEmpty() }
        val fillRaw = parseColor(obj, "fill_color")
        if (fillRaw == ERROR) return Result(error = "Unknown fill_color.")
        val fillColor = fillRaw.takeIf { it.isNotEmpty() }
        val fillStyle = parseFillStyle(
            listOf("fill_style", "fill").map { obj.optString(it) }.firstOrNull { it.isNotBlank() }.orEmpty(),
        )
        if (fillStyle == ERROR) return Result(error = "Unknown fill style (hachure, cross-hatch, zigzag, dots, solid, none).")
        val stroke = parseStroke(obj, "stroke_width")
        if (stroke == ERROR_FLOAT) return Result(error = "stroke_width must be 0.5..30.")
        val delay = optInt(obj, "delay_ms")?.let {
            if (it !in 0..10_000) return Result(error = "delay_ms must be 0..10000.")
            it.toLong()
        } ?: 0L
        val animation = optInt(obj, "animation_ms")?.let {
            if (it !in 100..4000) return Result(error = "animation_ms must be 100..4000.")
            it.toLong()
        }

        var commands: List<SvgCommand> = emptyList()
        var svg: String? = null
        var points: List<DrawPoint> = emptyList()
        if (kind == DrawKind.PATH) {
            val d = listOf("svg_path", "path", "d").map { obj.optString(it).trim() }.firstOrNull { it.isNotEmpty() }
                ?: return Result(error = "path needs svg_path.")
            val parsed = SvgPathParser.parse(d)
            if (!parsed.ok) return Result(error = parsed.error ?: "Invalid SVG path.")
            commands = parsed.commands.orEmpty()
            svg = d
        } else {
            val parsed = parsePoints(obj, kind)
            points = parsed.value ?: return Result(error = parsed.error)
        }

        val corner = optFloatIn(obj, "corner_radius", 0f, 100f)
        if (corner != null && corner.isNaN()) return Result(error = "corner_radius must be 0..100.")
        val roughness = optFloatIn(obj, "roughness", 0f, 3.5f)
        if (roughness != null && roughness.isNaN()) return Result(error = "roughness must be 0..3.5.")
        val bowing = optFloatIn(obj, "bowing", 0f, 3f)
        if (bowing != null && bowing.isNaN()) return Result(error = "bowing must be 0..3.")
        val opacity = optFloatIn(obj, "opacity", 0f, 1f)
        if (opacity != null && opacity.isNaN()) return Result(error = "opacity must be 0..1.")
        val rotation = optFloatIn(obj, "rotation", -360f, 360f)
        if (rotation != null && rotation.isNaN()) return Result(error = "rotation must be -360..360.")
        val z = optFloatIn(obj, "z", -1000f, 1000f)
        if (z != null && z.isNaN()) return Result(error = "z must be -1000..1000.")
        val layer = optInt(obj, "layer")?.let {
            if (it !in 0..8) return Result(error = "layer must be 0..8.")
            it
        }
        val fontSize = optFloatIn(obj, "font_size", 8f, 96f)
        if (fontSize != null && fontSize.isNaN()) return Result(error = "font_size must be 8..96.")
        val maxWidth = optFloatIn(obj, "max_width", 20f, 1000f)
        if (maxWidth != null && maxWidth.isNaN()) return Result(error = "max_width must be 20..1000.")
        val font = obj.optString("font").trim().takeIf { it.isNotEmpty() }?.lowercase()
        if (font != null && font !in DrawingDefaults.fonts && font !in setOf("kalam_bold", "sans", "system", "fallback")) {
            return Result(error = "font must be kalam, caveat, patrick_hand or system.")
        }
        val side = obj.optString("side").trim().takeIf { it.isNotEmpty() }?.lowercase()
        if (side != null && side !in setOf("left", "right", "top", "bottom")) {
            return Result(error = "side must be left, right, top or bottom.")
        }
        val anchor = obj.optString("anchor").trim().takeIf { it.isNotEmpty() }?.lowercase()
        if (anchor != null && anchor !in setOf("start", "middle", "end", "center")) {
            return Result(error = "anchor must be start, middle or end.")
        }
        val group = obj.optString("group").trim().takeIf { it.isNotEmpty() }
        if (group != null && group.length > 40) return Result(error = "group name is too long.")
        val closed = if (obj.has("closed")) optBool(obj, "closed") else null

        validateGeometry(kind, points, text, commands)?.let { return Result(error = it) }

        return Result(
            DrawElement(
                kind = kind,
                points = points,
                text = text,
                color = leftColor ?: defaultColor,
                strokeWidth = stroke.takeIf { it > 0f } ?: defaultWidth,
                delayMs = delay,
                animationMs = animation,
                svgPath = svg,
                commands = commands,
                cornerRadius = corner?.takeIf { !it.isNaN() },
                fillStyle = fillStyle.takeIf { it.isNotEmpty() },
                fillColor = fillColor,
                roughness = roughness?.takeIf { !it.isNaN() },
                bowing = bowing?.takeIf { !it.isNaN() },
                opacity = opacity?.takeIf { !it.isNaN() },
                rotation = rotation?.takeIf { !it.isNaN() },
                layer = layer,
                group = group,
                z = z?.takeIf { !it.isNaN() },
                font = font,
                fontSizeSp = fontSize?.takeIf { !it.isNaN() },
                side = side,
                closed = closed,
                anchor = if (anchor == "center") "middle" else anchor,
                maxWidth = maxWidth?.takeIf { !it.isNaN() },
            ),
        )
    }

    fun parseSelector(args: JSONObject): DrawingSelector {
        val raw = listOf("target", "drawing_id", "id", "kind", "annotation_id")
            .map { args.optString(it).trim() }
            .firstOrNull { it.isNotEmpty() }
            ?.lowercase()
        if (optBool(args, "all") || raw == "all" || raw == "everything") return DrawingSelector.ALL
        if (raw == null || raw == "last" || raw == "that" || raw == "this" || raw == "it") return DrawingSelector.LAST
        if (raw.matches(Regex("d\\d{1,6}"))) return DrawingSelector(id = raw)
        val kind = DrawKind.parse(raw)
        if (kind != null) return DrawingSelector(kind = kind.wire)
        return DrawingSelector(id = raw.take(40))
    }

    fun boundsOf(element: DrawElement): NormalizedRect? {
        val pts = if (element.kind == DrawKind.PATH) SvgPathParser.pointsOf(element.commands) else element.points
        return NormalizedRect.of(pts)
    }

    fun parseRect(obj: JSONObject?): Result<NormalizedRect> {
        if (obj == null) return Result(error = "rect must be an object.")
        val x = optNumber(obj, "x") ?: return Result(error = "rect.x is required.")
        val y = optNumber(obj, "y") ?: return Result(error = "rect.y is required.")
        val w = optNumber(obj, "width") ?: return Result(error = "rect.width is required.")
        val h = optNumber(obj, "height") ?: return Result(error = "rect.height is required.")
        if (!validNorm(x) || !validNorm(y) || !w.isFinite() || !h.isFinite() || w <= 0.0 || h <= 0.0) {
            return Result(error = "rect must use 0..1000 coordinates with positive width and height.")
        }
        val right = x + w
        val bottom = y + h
        if (right > 1000.0 || bottom > 1000.0) return Result(error = "rect must stay inside 0..1000.")
        return Result(NormalizedRect(x.toFloat(), y.toFloat(), right.toFloat(), bottom.toFloat()))
    }

    fun parseColorValue(raw: String): Result<String> {
        val v = DrawPalette.normalize(raw) ?: return Result(error = "Unknown color: ${raw.take(20)}")
        return Result(v)
    }

    private fun parsePoints(obj: JSONObject, kind: DrawKind): Result<List<DrawPoint>> {
        val out = ArrayList<DrawPoint>()
        val arr = obj.optJSONArray("points") ?: obj.optJSONArray("xy")
        if (arr != null) {
            if (arr.length() > MAX_POINTS * 2) return Result(error = "Too many points (max $MAX_POINTS).")
            if (arr.length() > 0 && arr.opt(0) is Number) {
                if (arr.length() % 2 != 0) return Result(error = "xy needs x,y pairs.")
                for (i in 0 until arr.length() step 2) {
                    val x = arr.optDouble(i, Double.NaN)
                    val y = arr.optDouble(i + 1, Double.NaN)
                    if (!validNorm(x) || !validNorm(y)) return Result(error = "Points must be on the 0..1000 grid.")
                    out += DrawPoint(x.toFloat(), y.toFloat())
                }
            } else {
                for (i in 0 until arr.length()) {
                    val pair = arr.optJSONArray(i)
                    if (pair != null) {
                        if (pair.length() < 2) return Result(error = "Each point needs x and y.")
                        val x = pair.optDouble(0, Double.NaN)
                        val y = pair.optDouble(1, Double.NaN)
                        if (!validNorm(x) || !validNorm(y)) return Result(error = "Points must be on the 0..1000 grid.")
                        out += DrawPoint(x.toFloat(), y.toFloat())
                        continue
                    }
                    val p = arr.optJSONObject(i) ?: return Result(error = "Each point must be an object or pair.")
                    val x = optNumber(p, "x") ?: return Result(error = "Each point needs x and y.")
                    val y = optNumber(p, "y") ?: return Result(error = "Each point needs x and y.")
                    if (!validNorm(x) || !validNorm(y)) return Result(error = "Points must be on the 0..1000 grid.")
                    out += DrawPoint(x.toFloat(), y.toFloat())
                }
            }
            if (out.size > MAX_POINTS) return Result(error = "Too many points (max $MAX_POINTS).")
            return Result(out)
        }
        val x = optNumber(obj, "x")
        val y = optNumber(obj, "y")
        if (x != null && y != null) {
            if (!validNorm(x) || !validNorm(y)) return Result(error = "x and y must be 0..1000.")
            if (kind in setOf(
                    DrawKind.CIRCLE, DrawKind.OVAL, DrawKind.ROUNDED_RECT, DrawKind.RECT, DrawKind.HIGHLIGHT,
                    DrawKind.STRIKE_THROUGH, DrawKind.SPOTLIGHT, DrawKind.STAR, DrawKind.PARACHUTE,
                )
            ) {
                val w = optNumber(obj, "width") ?: return Result(error = "width is required for ${kind.wire}.")
                val h = optNumber(obj, "height") ?: return Result(error = "height is required for ${kind.wire}.")
                if (!w.isFinite() || !h.isFinite() || w <= 0.0 || h <= 0.0 || x + w > 1000.0 || y + h > 1000.0) {
                    return Result(error = "Shape bounds must stay inside 0..1000.")
                }
                if (kind == DrawKind.STRIKE_THROUGH) {
                    val y0 = (y + h / 2).toFloat()
                    return Result(listOf(DrawPoint(x.toFloat(), y0), DrawPoint((x + w).toFloat(), y0)))
                }
                return Result(listOf(DrawPoint(x.toFloat(), y.toFloat()), DrawPoint((x + w).toFloat(), (y + h).toFloat())))
            }
            if (kind in setOf(DrawKind.ARROW, DrawKind.LINE, DrawKind.UNDERLINE, DrawKind.CURVE, DrawKind.BRACKET, DrawKind.CONNECTOR)) {
                val x2 = optNumber(obj, "x2") ?: optNumber(obj, "to_x") ?: optNumber(obj, "end_x")
                val y2 = optNumber(obj, "y2") ?: optNumber(obj, "to_y") ?: optNumber(obj, "end_y")
                if (x2 != null && y2 != null) {
                    if (!validNorm(x2) || !validNorm(y2)) return Result(error = "Points must be on the 0..1000 grid.")
                    return Result(listOf(DrawPoint(x.toFloat(), y.toFloat()), DrawPoint(x2.toFloat(), y2.toFloat())))
                }
                if (kind == DrawKind.BRACKET) {
                    return Result(listOf(DrawPoint(x.toFloat(), y.toFloat()), DrawPoint(x.toFloat(), y.toFloat())))
                }
            }
            return Result(listOf(DrawPoint(x.toFloat(), y.toFloat())))
        }
        val from = obj.optJSONObject("from")
        val to = obj.optJSONObject("to")
        if (from != null && to != null) {
            val fx = optNumber(from, "x"); val fy = optNumber(from, "y")
            val tx = optNumber(to, "x"); val ty = optNumber(to, "y")
            if (fx == null || fy == null || tx == null || ty == null ||
                !validNorm(fx) || !validNorm(fy) || !validNorm(tx) || !validNorm(ty)
            ) return Result(error = "from/to points must be on the 0..1000 grid.")
            return Result(listOf(DrawPoint(fx.toFloat(), fy.toFloat()), DrawPoint(tx.toFloat(), ty.toFloat())))
        }
        return Result(error = "points are required.")
    }

    private fun validateGeometry(
        kind: DrawKind,
        points: List<DrawPoint>,
        text: String,
        commands: List<SvgCommand>,
    ): String? {
        val pts = if (kind == DrawKind.PATH) SvgPathParser.pointsOf(commands) else points
        if (pts.any { !validNorm(it.x.toDouble()) || !validNorm(it.y.toDouble()) }) {
            return "Points must be on the 0..1000 grid."
        }
        return when (kind) {
            DrawKind.CIRCLE, DrawKind.OVAL, DrawKind.ROUNDED_RECT, DrawKind.RECT,
            DrawKind.HIGHLIGHT, DrawKind.SPOTLIGHT, DrawKind.STAR, DrawKind.PARACHUTE, DrawKind.BRACKET -> {
                if (points.size != 2) return "${kind.wire} needs exactly two opposite corner points."
                val r = NormalizedRect.of(points) ?: return "${kind.wire} needs two points."
                if (r.width < 0.5f || r.height < 0.5f) return "${kind.wire} is too small."
                null
            }
            DrawKind.ARROW, DrawKind.LINE, DrawKind.UNDERLINE, DrawKind.STRIKE_THROUGH -> {
                if (points.size != 2) return "${kind.wire} needs exactly two points."
                val a = points[0]
                val b = points[1]
                if (abs(a.x - b.x) < 0.5f && abs(a.y - b.y) < 0.5f) {
                    return "${kind.wire} start and end are identical."
                }
                null
            }
            DrawKind.CONNECTOR -> {
                if (points.size !in 2..8) return "connector needs 2..8 points."
                if (points.size == 2 && points[0] == points[1]) return "connector start and end are identical."
                null
            }
            DrawKind.CURVE -> if (points.size !in 2..24) "curve needs 2..24 points." else null
            DrawKind.FREEHAND -> if (points.size !in 2..MAX_POINTS) "freehand needs 2..$MAX_POINTS points." else null
            DrawKind.LABEL -> when {
                points.size != 1 -> "label needs one anchor point."
                text.isBlank() -> "label needs text."
                else -> null
            }
            DrawKind.TEXT -> when {
                points.size != 1 -> "text needs one anchor point."
                text.isBlank() -> "text needs text."
                else -> null
            }
            DrawKind.STEP -> if (points.size != 1) "step needs one point." else null
            DrawKind.CALLOUT -> when {
                points.size !in 1..2 -> "callout needs one anchor point and an optional target point."
                text.isBlank() -> "callout needs text."
                else -> null
            }
            DrawKind.PATH -> when {
                commands.isEmpty() -> "path needs a valid svg_path."
                commands.none { it is SvgCommand.Move } -> "path must start with M."
                else -> null
            }
        }
    }

    private fun parseColor(obj: JSONObject, key: String): String {
        if (!obj.has(key) || obj.isNull(key)) return ""
        val raw = obj.optString(key).trim()
        if (raw.isEmpty()) return ""
        return DrawPalette.normalize(raw) ?: ERROR
    }

    private fun parseStroke(obj: JSONObject, key: String): Float {
        if (!obj.has(key) || obj.isNull(key)) return 0f
        val v = optNumber(obj, key) ?: return ERROR_FLOAT
        if (!v.isFinite() || v < 0.5 || v > 30.0) return ERROR_FLOAT
        return v.toFloat()
    }

    private fun parseFillStyle(raw: String): String {
        val v = raw.trim().lowercase().replace('_', '-')
        if (v.isEmpty()) return ""
        val normalized = when (v) {
            "crosshatch", "cross-hatch", "cross" -> "cross-hatch"
            "hachure", "hachures", "hatch" -> "hachure"
            "zigzag", "zig-zag" -> "zigzag"
            "dots", "dot" -> "dots"
            "solid", "fill" -> "solid"
            "none", "off", "no" -> "none"
            else -> return ERROR
        }
        return normalized
    }

    /** Returns null when absent, Float.NaN when present but invalid, otherwise the value. */
    private fun optFloatIn(a: JSONObject, key: String, min: Float, max: Float): Float? {
        if (!a.has(key) || a.isNull(key)) return null
        val v = optNumber(a, key) ?: return Float.NaN
        if (!v.isFinite() || v < min || v > max) return Float.NaN
        return v.toFloat()
    }

    private fun validNorm(v: Double): Boolean = !v.isNaN() && !v.isInfinite() && v in 0.0..1000.0

    private fun optBool(a: JSONObject, key: String): Boolean {
        if (!a.has(key)) return false
        return when (val v = a.opt(key)) {
            is Boolean -> v
            is String -> v.equals("true", true) || v == "1"
            is Number -> v.toInt() != 0
            else -> false
        }
    }

    fun optInt(a: JSONObject, key: String): Int? {
        if (!a.has(key) || a.isNull(key)) return null
        return when (val v = a.opt(key)) {
            is Number -> v.toDouble().let { if (it.isFinite()) it.toInt() else null }
            is String -> v.trim().toIntOrNull()
            else -> null
        }
    }

    fun optNumber(a: JSONObject, key: String): Double? {
        if (!a.has(key) || a.isNull(key)) return null
        return when (val v = a.opt(key)) {
            is Number -> v.toDouble()
            is String -> v.trim().toDoubleOrNull()
            else -> null
        }
    }

    private const val ERROR = "\u0000bad-color"
    private const val ERROR_FLOAT = Float.MIN_VALUE
    private const val BAD_FLOAT = Float.NaN
}
