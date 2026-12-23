package inc.`fun`.joyride.draw

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Compiles a validated [DrawScene] in local canvas coordinates into overlay-grid elements. */
object SceneCompiler {
    data class Result(val elements: List<DrawElement> = emptyList(), val error: String? = null)

    /** Default viewport leaves room for the status bar, dynamic island and bottom controls. */
    val DEFAULT_VIEWPORT = NormalizedRect(42f, 86f, 958f, 924f)

    fun compile(
        scene: DrawScene,
        defaultColor: String? = null,
        defaultWidth: Float? = null,
        viewport: NormalizedRect = scene.viewport ?: DEFAULT_VIEWPORT,
    ): Result {
        val vp = viewport.clamped()
        if (vp.width < 40f || vp.height < 40f) return Result(error = "Scene viewport is too small.")
        val cw = scene.canvasWidth.coerceAtLeast(1f)
        val ch = scene.canvasHeight.coerceAtLeast(1f)
        val kx = vp.width / cw
        val ky = vp.height / ch
        val sx: Float
        val sy: Float
        when (scene.fit) {
            "cover" -> { val s = max(kx, ky); sx = s; sy = s }
            "stretch" -> { sx = kx; sy = ky }
            else -> { val s = min(kx, ky); sx = s; sy = s }
        }
        val offX = vp.left + (vp.width - cw * sx) / 2f
        val offY = vp.top + (vp.height - ch * sy) / 2f

        fun mapPoint(p: DrawPoint): DrawPoint =
            DrawPoint((offX + p.x * sx).coerceIn(0f, 1000f), (offY + p.y * sy).coerceIn(0f, 1000f))

        val out = ArrayList<DrawElement>()
        val layers = scene.layers.withIndex().filter { it.value.visible }
        for ((layerIndex, layer) in layers) {
            if (layer.locked) continue
            val layerOpacity = layer.opacity.coerceIn(0f, 1f)
            if (layerOpacity <= 0f) continue
            val t = layer.transform
            val ccx = cw / 2f
            val ccy = ch / 2f

            fun transformLayer(p: DrawPoint): DrawPoint {
                // scale around canvas centre, rotate around canvas centre, then translate
                var x = (p.x - ccx) * t.scaleX + ccx
                var y = (p.y - ccy) * t.scaleY + ccy
                if (t.rotation != 0f) {
                    val r = Math.toRadians(t.rotation.toDouble())
                    val c = cos(r).toFloat()
                    val s = sin(r).toFloat()
                    val dx = x - ccx
                    val dy = y - ccy
                    x = ccx + dx * c - dy * s
                    y = ccy + dx * s + dy * c
                }
                return DrawPoint(x + t.translateX, y + t.translateY)
            }

            for (node in layer.nodes) {
                val opacity = (layerOpacity * node.opacity).coerceIn(0f, 1f)
                val fill = resolveFill(node)
                val rotation = ((node.rotation + t.rotation) % 360f + 360f) % 360f
                val commonColor = node.color ?: defaultColor
                val commonWidth = node.strokeWidth ?: defaultWidth
                val nodeBounds = nodeBounds(node)
                val pointRotation = if (node.rotation != 0f && nodeBounds != null) nodeBounds else null
                fun rotateNode(p: DrawPoint, box: NormalizedRect?): DrawPoint {
                    if (node.rotation == 0f || box == null) return p
                    val r = Math.toRadians(node.rotation.toDouble())
                    val c = cos(r).toFloat()
                    val s = sin(r).toFloat()
                    val dx = p.x - box.centerX
                    val dy = p.y - box.centerY
                    return DrawPoint(box.centerX + dx * c - dy * s, box.centerY + dx * s + dy * c)
                }
                fun layerNoRotate(p: DrawPoint): DrawPoint {
                    val x = (p.x - ccx) * t.scaleX + ccx + t.translateX
                    val y = (p.y - ccy) * t.scaleY + ccy + t.translateY
                    return DrawPoint(x, y)
                }
                fun mappedPoint(p: DrawPoint): DrawPoint =
                    mapPoint(transformLayer(rotateNode(p, pointRotation)))
                fun base(kind: DrawKind, points: List<DrawPoint>, text: String = "") = DrawElement(
                    kind = kind,
                    points = points,
                    text = text,
                    color = commonColor,
                    strokeWidth = commonWidth,
                    fillStyle = fill,
                    fillColor = node.fillColor,
                    roughness = node.roughness,
                    bowing = node.bowing,
                    opacity = opacity,
                    rotation = rotation.takeIf { it != 0f },
                    layer = layerIndex,
                    group = layer.name,
                    z = layer.z,
                    font = node.font,
                    cornerRadius = node.cornerRadius?.let { it * min(sx, sy) },
                    closed = node.closed,
                    anchor = node.anchor,
                    maxWidth = node.maxWidth?.let { it * sx },
                )

                when (node.type) {
                    SceneNodeType.RECT, SceneNodeType.ROUNDED_RECT, SceneNodeType.ELLIPSE -> {
                        // Axis-aligned shapes keep rotation as a renderer property so the box stays exact.
                        val a = layerNoRotate(DrawPoint(node.x, node.y))
                        val b = layerNoRotate(DrawPoint(node.x + node.width, node.y + node.height))
                        val tl = mapPoint(DrawPoint(min(a.x, b.x), min(a.y, b.y)))
                        val br = mapPoint(DrawPoint(max(a.x, b.x), max(a.y, b.y)))
                        val kind = when (node.type) {
                            SceneNodeType.RECT -> DrawKind.RECT
                            SceneNodeType.ROUNDED_RECT -> DrawKind.ROUNDED_RECT
                            else -> DrawKind.OVAL
                        }
                        out += base(kind, listOf(tl, br))
                    }
                    SceneNodeType.LINE -> {
                        val pts = node.points.take(2).map { mappedPoint(it) }
                        out += base(DrawKind.LINE, pts).copy(rotation = null)
                    }
                    SceneNodeType.POLYGON, SceneNodeType.POLYLINE -> {
                        val pts = node.points.map { mappedPoint(it) }
                        val cmds = ArrayList<SvgCommand>(pts.size + 2)
                        cmds += SvgCommand.Move(pts[0].x, pts[0].y)
                        for (i in 1 until pts.size) cmds += SvgCommand.Line(pts[i].x, pts[i].y)
                        if (node.type == SceneNodeType.POLYGON && node.closed) cmds += SvgCommand.Close
                        out += base(DrawKind.PATH, pts).copy(
                            commands = cmds,
                            closed = node.type == SceneNodeType.POLYGON && node.closed,
                            rotation = null,
                        )
                    }
                    SceneNodeType.CURVE -> {
                        val pts = node.points.map { mappedPoint(it) }
                        out += base(DrawKind.CURVE, pts).copy(rotation = null)
                    }
                    SceneNodeType.PATH -> {
                        val mapped = mapCommands(node.commands) { x, y -> mappedPoint(DrawPoint(x, y)) }
                        val pts = SvgPathParser.pointsOf(mapped)
                        if (pts.isEmpty()) return Result(error = "A scene path produced no geometry.")
                        out += base(DrawKind.PATH, pts).copy(commands = mapped, svgPath = null, rotation = null)
                    }
                    SceneNodeType.TEXT -> {
                        val anchor = mapPoint(transformLayer(DrawPoint(node.x, node.y)))
                        val sp = (node.fontSize * min(sx, sy) * 0.8f).coerceIn(9f, 64f)
                        out += base(DrawKind.TEXT, listOf(anchor), node.text).copy(fontSizeSp = sp)
                    }
                }
            }
        }
        return Result(elements = out)
    }

    private fun nodeBounds(node: SceneNode): NormalizedRect? = when (node.type) {
        SceneNodeType.RECT, SceneNodeType.ROUNDED_RECT, SceneNodeType.ELLIPSE ->
            NormalizedRect(node.x, node.y, node.x + node.width, node.y + node.height)
        SceneNodeType.LINE, SceneNodeType.POLYGON, SceneNodeType.POLYLINE, SceneNodeType.CURVE ->
            NormalizedRect.of(node.points)
        else -> null
    }

    private fun resolveFill(node: SceneNode): String? {
        val style = node.fillStyle?.trim()?.lowercase().orEmpty()
        if (style.isEmpty() || style == "none") return null
        return style
    }

    private fun mapCommands(
        commands: List<SvgCommand>,
        map: (Float, Float) -> DrawPoint,
    ): List<SvgCommand> = commands.map { cmd ->
        when (cmd) {
            is SvgCommand.Move -> { val p = map(cmd.x, cmd.y); SvgCommand.Move(p.x, p.y) }
            is SvgCommand.Line -> { val p = map(cmd.x, cmd.y); SvgCommand.Line(p.x, p.y) }
            is SvgCommand.Quad -> {
                val c = map(cmd.x1, cmd.y1)
                val p = map(cmd.x, cmd.y)
                SvgCommand.Quad(c.x, c.y, p.x, p.y)
            }
            is SvgCommand.Cubic -> {
                val c1 = map(cmd.x1, cmd.y1)
                val c2 = map(cmd.x2, cmd.y2)
                val p = map(cmd.x, cmd.y)
                SvgCommand.Cubic(c1.x, c1.y, c2.x, c2.y, p.x, p.y)
            }
            SvgCommand.Close -> SvgCommand.Close
        }
    }
}
