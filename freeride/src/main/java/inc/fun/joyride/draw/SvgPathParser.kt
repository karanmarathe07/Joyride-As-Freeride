package inc.`fun`.joyride.draw

/**
 * Validated parser for a small, safe subset of SVG path commands.
 * Supported commands: M/m, L/l, H/h, V/v, C/c, S/s, Q/q, T/t, Z/z.
 * All resolved coordinates must stay on the normalized 0..1000 screen grid.
 * Arcs (A/a) and other commands are rejected honestly.
 */
object SvgPathParser {
    data class Result(val commands: List<SvgCommand>? = null, val error: String? = null) {
        val ok: Boolean get() = error == null && commands != null
    }

    private const val MAX_COMMANDS = 400
    private const val MAX_LENGTH = 4000
    private val tokenRegex = Regex("[MmLlHhVvCcSsQqTtAaZz]|[-+]?(?:\\d*\\.\\d+|\\d+\\.?)(?:[eE][-+]?\\d+)?")
    private val separators = Regex("[\\s,]+")

    fun parse(d: String): Result {
        if (d.isBlank()) return Result(error = "Path is empty.")
        if (d.length > MAX_LENGTH) return Result(error = "Path is too long.")
        val tokens = tokenRegex.findAll(d).map { it.value }.toList()
        val leftovers = d.replace(tokenRegex, "").replace(separators, "")
        if (leftovers.isNotEmpty()) return Result(error = "Unsupported SVG path command or character.")
        if (tokens.isEmpty()) return Result(error = "Path is empty.")
        val out = ArrayList<SvgCommand>()
        var i = 0
        var command = '\u0000'
        var cx = 0f
        var cy = 0f
        var sx = 0f
        var sy = 0f
        var lastCubicX = 0f
        var lastCubicY = 0f
        var lastQuadX = 0f
        var lastQuadY = 0f
        var previous = '\u0000'
        var moved = false

        fun isCommand(t: String) = t.length == 1 && t[0].isLetter()
        fun nextNumber(): Float? {
            if (i >= tokens.size) return null
            val t = tokens[i]
            if (isCommand(t)) return null
            val v = t.toFloatOrNull()
            if (v == null || !v.isFinite()) return null
            i++
            return v
        }
        fun check(x: Float, y: Float): Boolean =
            x.isFinite() && y.isFinite() && x in -0.01f..1000.01f && y in -0.01f..1000.01f
        fun add(cmd: SvgCommand): Boolean {
            out += cmd
            return out.size <= MAX_COMMANDS
        }

        while (i < tokens.size) {
            val token = tokens[i]
            if (isCommand(token)) {
                command = token[0]
                i++
                if (command == 'A' || command == 'a') {
                    return Result(error = "SVG arc commands are not supported.")
                }
            } else if (command == '\u0000') {
                return Result(error = "Path must start with a command.")
            }
            val rel = command.isLowerCase()
            when (command.uppercaseChar()) {
                'M' -> {
                    val x = nextNumber() ?: return Result(error = "M needs two numbers.")
                    val y = nextNumber() ?: return Result(error = "M needs two numbers.")
                    val nx = if (rel) cx + x else x
                    val ny = if (rel) cy + y else y
                    if (!check(nx, ny)) return Result(error = "Path coordinates must be 0..1000.")
                    cx = nx; cy = ny; sx = nx; sy = ny; moved = true
                    if (!add(SvgCommand.Move(cx, cy))) return Result(error = "Path has too many commands.")
                    // Subsequent coordinate pairs after M/m are implicit lineto commands.
                    command = if (rel) 'l' else 'L'
                }
                'L' -> {
                    val x = nextNumber() ?: return Result(error = "L needs two numbers.")
                    val y = nextNumber() ?: return Result(error = "L needs two numbers.")
                    val nx = if (rel) cx + x else x
                    val ny = if (rel) cy + y else y
                    if (!check(nx, ny)) return Result(error = "Path coordinates must be 0..1000.")
                    if (!moved) { return Result(error = "Path must start with M.") }
                    cx = nx; cy = ny
                    if (!add(SvgCommand.Line(cx, cy))) return Result(error = "Path has too many commands.")
                }
                'H' -> {
                    val x = nextNumber() ?: return Result(error = "H needs one number.")
                    val nx = if (rel) cx + x else x
                    if (!check(nx, cy)) return Result(error = "Path coordinates must be 0..1000.")
                    cx = nx
                    if (!add(SvgCommand.Line(cx, cy))) return Result(error = "Path has too many commands.")
                }
                'V' -> {
                    val y = nextNumber() ?: return Result(error = "V needs one number.")
                    val ny = if (rel) cy + y else y
                    if (!check(cx, ny)) return Result(error = "Path coordinates must be 0..1000.")
                    cy = ny
                    if (!add(SvgCommand.Line(cx, cy))) return Result(error = "Path has too many commands.")
                }
                'C' -> {
                    val x1 = nextNumber() ?: return Result(error = "C needs six numbers.")
                    val y1 = nextNumber() ?: return Result(error = "C needs six numbers.")
                    val x2 = nextNumber() ?: return Result(error = "C needs six numbers.")
                    val y2 = nextNumber() ?: return Result(error = "C needs six numbers.")
                    val x = nextNumber() ?: return Result(error = "C needs six numbers.")
                    val y = nextNumber() ?: return Result(error = "C needs six numbers.")
                    val ax1 = if (rel) cx + x1 else x1
                    val ay1 = if (rel) cy + y1 else y1
                    val ax2 = if (rel) cx + x2 else x2
                    val ay2 = if (rel) cy + y2 else y2
                    val ax = if (rel) cx + x else x
                    val ay = if (rel) cy + y else y
                    if (!check(ax1, ay1) || !check(ax2, ay2) || !check(ax, ay)) {
                        return Result(error = "Path coordinates must be 0..1000.")
                    }
                    lastCubicX = ax2; lastCubicY = ay2
                    cx = ax; cy = ay
                    if (!add(SvgCommand.Cubic(ax1, ay1, ax2, ay2, ax, ay))) {
                        return Result(error = "Path has too many commands.")
                    }
                    previous = 'C'
                }
                'S' -> {
                    val x2 = nextNumber() ?: return Result(error = "S needs four numbers.")
                    val y2 = nextNumber() ?: return Result(error = "S needs four numbers.")
                    val x = nextNumber() ?: return Result(error = "S needs four numbers.")
                    val y = nextNumber() ?: return Result(error = "S needs four numbers.")
                    val ax2 = if (rel) cx + x2 else x2
                    val ay2 = if (rel) cy + y2 else y2
                    val ax = if (rel) cx + x else x
                    val ay = if (rel) cy + y else y
                    val ax1 = if (previous == 'C') 2 * cx - lastCubicX else cx
                    val ay1 = if (previous == 'C') 2 * cy - lastCubicY else cy
                    if (!check(ax1, ay1) || !check(ax2, ay2) || !check(ax, ay)) {
                        return Result(error = "Path coordinates must be 0..1000.")
                    }
                    lastCubicX = ax2; lastCubicY = ay2
                    cx = ax; cy = ay
                    if (!add(SvgCommand.Cubic(ax1, ay1, ax2, ay2, ax, ay))) {
                        return Result(error = "Path has too many commands.")
                    }
                    previous = 'S'
                }
                'Q' -> {
                    val x1 = nextNumber() ?: return Result(error = "Q needs four numbers.")
                    val y1 = nextNumber() ?: return Result(error = "Q needs four numbers.")
                    val x = nextNumber() ?: return Result(error = "Q needs four numbers.")
                    val y = nextNumber() ?: return Result(error = "Q needs four numbers.")
                    val ax1 = if (rel) cx + x1 else x1
                    val ay1 = if (rel) cy + y1 else y1
                    val ax = if (rel) cx + x else x
                    val ay = if (rel) cy + y else y
                    if (!check(ax1, ay1) || !check(ax, ay)) return Result(error = "Path coordinates must be 0..1000.")
                    lastQuadX = ax1; lastQuadY = ay1
                    cx = ax; cy = ay
                    if (!add(SvgCommand.Quad(ax1, ay1, ax, ay))) return Result(error = "Path has too many commands.")
                    previous = 'Q'
                }
                'T' -> {
                    val x = nextNumber() ?: return Result(error = "T needs two numbers.")
                    val y = nextNumber() ?: return Result(error = "T needs two numbers.")
                    val ax = if (rel) cx + x else x
                    val ay = if (rel) cy + y else y
                    val ax1 = if (previous == 'Q' || previous == 'T') 2 * cx - lastQuadX else cx
                    val ay1 = if (previous == 'Q' || previous == 'T') 2 * cy - lastQuadY else cy
                    if (!check(ax1, ay1) || !check(ax, ay)) return Result(error = "Path coordinates must be 0..1000.")
                    lastQuadX = ax1; lastQuadY = ay1
                    cx = ax; cy = ay
                    if (!add(SvgCommand.Quad(ax1, ay1, ax, ay))) return Result(error = "Path has too many commands.")
                    previous = 'T'
                }
                'Z' -> {
                    if (!moved) return Result(error = "Path must start with M.")
                    cx = sx; cy = sy
                    if (!add(SvgCommand.Close)) return Result(error = "Path has too many commands.")
                    previous = 'Z'
                    // Z closes the current subpath. A following command other than M starts at the start point.
                    command = '\u0000'
                }
                else -> return Result(error = "Unsupported SVG path command.")
            }
            if (command != '\u0000' && command.uppercaseChar() != 'Z') {
                // Keep implicit repeat semantics for all commands; previous is tracked where needed.
                if (command.uppercaseChar() !in setOf('C', 'S', 'Q', 'T')) previous = command.uppercaseChar()
                else if (command.uppercaseChar() == 'C' || command.uppercaseChar() == 'S') previous = 'C'
            }
            // Stop a repeated Z from consuming the next token as a parameter.
            if (command == 'Z' || command == 'z') command = '\u0000'
        }
        if (out.isEmpty()) return Result(error = "Path has no commands.")
        if (out.none { it is SvgCommand.Move }) return Result(error = "Path must start with M.")
        return Result(commands = out)
    }

    /** All anchor and control points for bounds and validation. */
    fun pointsOf(commands: List<SvgCommand>): List<DrawPoint> {
        val out = ArrayList<DrawPoint>()
        for (c in commands) {
            when (c) {
                is SvgCommand.Move -> out += DrawPoint(c.x, c.y)
                is SvgCommand.Line -> out += DrawPoint(c.x, c.y)
                is SvgCommand.Quad -> {
                    out += DrawPoint(c.x1, c.y1)
                    out += DrawPoint(c.x, c.y)
                }
                is SvgCommand.Cubic -> {
                    out += DrawPoint(c.x1, c.y1)
                    out += DrawPoint(c.x2, c.y2)
                    out += DrawPoint(c.x, c.y)
                }
                SvgCommand.Close -> Unit
            }
        }
        return out
    }
}
