package inc.`fun`.joyride.agent.engine

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

enum class Expectation(val wire: String) {
    CHANGE("change"),
    KEYBOARD("keyboard"),
    DIALOG("dialog"),
    FOCUS("focus"),
    NO_CHANGE("no_change");

    companion object {
        fun parse(value: String?): Expectation? = when (value?.trim()?.lowercase()) {
            null, "", "any", "change" -> CHANGE
            "keyboard" -> KEYBOARD
            "dialog" -> DIALOG
            "focus" -> FOCUS
            "no_change", "none" -> NO_CHANGE
            else -> null
        }
    }
}

sealed interface AgentAction {
    /** Short, privacy-safe key used for duplicate/loop detection. */
    fun loopKey(): String
    /** Human readable, privacy-safe summary for progress UI and task memory. */
    fun summary(): String
}

data class TapAction(
    val elementId: String? = null,
    val x: Double? = null,
    val y: Double? = null,
    val longPress: Boolean = false,
    val screenVersion: Int? = null,
    val expect: Expectation = Expectation.CHANGE,
) : AgentAction {
    override fun loopKey(): String = if (elementId != null) {
        (if (longPress) "long_press:" else "tap:") + elementId
    } else {
        (if (longPress) "long_press_at:" else "tap_at:") + x?.toInt() + "," + y?.toInt()
    }

    override fun summary(): String = when {
        elementId != null -> (if (longPress) "Long-press " else "Tap ") + elementId
        else -> (if (longPress) "Long-press at " else "Tap at ") + x?.toInt() + "," + y?.toInt()
    }
}

data class TypeTextAction(
    val text: String,
    val elementId: String? = null,
    val replace: Boolean = false,
    val screenVersion: Int? = null,
) : AgentAction {
    override fun loopKey(): String =
        "type:" + (elementId ?: "focused") + ":" + (if (replace) "replace" else "insert") + ":" + text.hashCode()

    override fun summary(): String = buildString {
        append(if (replace) "Replace text (" else "Type text (")
        append(text.length).append(" chars)")
        if (elementId != null) append(" in ").append(elementId)
    }
}

data class PressKeyAction(
    val key: String,
    val screenVersion: Int? = null,
) : AgentAction {
    override fun loopKey(): String = "key:$key"
    override fun summary(): String = "Press $key"
}

data class ScrollAction(
    val direction: String,
    val elementId: String? = null,
    val screenVersion: Int? = null,
) : AgentAction {
    override fun loopKey(): String = "scroll:$direction:" + (elementId ?: "screen")
    override fun summary(): String = "Scroll $direction" + (elementId?.let { " in $it" } ?: "")
}

data class SwipeAction(
    val fromX: Double,
    val fromY: Double,
    val toX: Double,
    val toY: Double,
    val durationMs: Int = 240,
    val screenVersion: Int? = null,
) : AgentAction {
    override fun loopKey(): String = "swipe:${fromX.toInt()},${fromY.toInt()}->${toX.toInt()},${toY.toInt()}"
    override fun summary(): String = "Swipe ${fromX.toInt()},${fromY.toInt()} to ${toX.toInt()},${toY.toInt()}"
}

data class OpenAppAction(
    val app: String,
    val screenVersion: Int? = null,
) : AgentAction {
    override fun loopKey(): String = "open_app:" + app.trim().lowercase()
    override fun summary(): String = "Open " + app.take(40)
}

data class WaitAction(
    val ms: Int,
    val expect: Expectation? = null,
) : AgentAction {
    override fun loopKey(): String = "wait:$ms"
    override fun summary(): String = "Wait up to $ms ms"
}

data class ReadScreenAction(
    val includeOcr: Boolean = false,
) : AgentAction {
    override fun loopKey(): String = "read_screen"
    override fun summary(): String = if (includeOcr) "Read screen (with OCR)" else "Read screen"
}

data class GuidanceAction(
    val text: String = "",
    val points: List<Pair<Double, Double>> = emptyList(),
    val clear: Boolean = false,
    val color: String = "blue",
    val shape: String = "freehand",
) : AgentAction {
    override fun loopKey(): String = "guidance"
    override fun summary(): String = when {
        clear -> "Clear guidance"
        text.isNotBlank() && points.isNotEmpty() -> "Label " + text.take(24)
        text.isNotBlank() -> "Show note"
        else -> "Draw guidance"
    }
}

data class PlanAction(
    val steps: List<String>,
    val activeStep: Int? = null,
) : AgentAction {
    override fun loopKey(): String = "plan"
    override fun summary(): String = "Update plan"
}

data class FinishAction(
    val summary: String,
) : AgentAction {
    override fun loopKey(): String = "finish"
    override fun summary(): String = "Finish task"
}

sealed class ParseResult {
    data class Ok(val action: AgentAction) : ParseResult()
    data class Error(val message: String, val rawName: String = "") : ParseResult()
}

/** Parses native Gemini Live function calls and legacy REST JSON actions into [AgentAction]. */
object ActionParser {
    private val elementIdRegex = Regex("^E\\d{1,4}$")
    private val allowedKeys = setOf(
        "back", "escape", "home", "recents", "enter", "return", "tab", "delete", "backspace",
        "left", "right", "up", "down", "ctrl+a", "search", "done", "next", "previous",
    )
    private val allowedDirections = setOf("up", "down", "left", "right")

    fun parseToolCall(name: String, args: JSONObject?): ParseResult {
        val a = args ?: JSONObject()
        val fn = name.trim()
        return try {
            when (fn) {
                "read_screen" -> ParseResult.Ok(ReadScreenAction(includeOcr = optBool(a, "include_ocr")))
                "tap_element" -> parseElementTap(a, longPress = false, rawName = fn)
                "long_press_element" -> parseElementTap(a, longPress = true, rawName = fn)
                "tap_at" -> parseCoordinateTap(a, longPress = false, rawName = fn)
                "type_text" -> parseType(a, tool = true, rawName = fn)
                "press_key" -> parseKey(a, rawName = fn)
                "scroll" -> parseScroll(a, rawName = fn)
                "swipe" -> parseSwipe(a, rawName = fn)
                "open_app" -> parseOpenApp(a, rawName = fn)
                "wait" -> parseWait(a, rawName = fn)
                "show_guidance" -> parseGuidance(a, rawName = fn)
                "set_plan" -> parsePlan(a, rawName = fn)
                "finish_task" -> ParseResult.Ok(FinishAction(a.optString("summary").trim().take(600)))
                else -> ParseResult.Error("Unknown tool: ${name.take(40)}", fn)
            }
        } catch (e: Exception) {
            ParseResult.Error("Invalid arguments for ${name.take(40)}.", fn)
        }
    }

    /** Legacy REST actions; also accepts new element-id actions and tool-style names. */
    fun parseJsonAction(action: JSONObject): ParseResult {
        val type = action.optString("type").trim().lowercase()
        return try {
            when (type) {
                "tap", "click" -> legacyTap(action, longPress = false)
                "long_press", "longpress" -> legacyTap(action, longPress = true)
                "type", "type_text" -> parseType(action, tool = false, rawName = type)
                "key", "press_key" -> parseKey(action, rawName = type)
                "scroll" -> legacyScroll(action)
                "swipe" -> parseSwipe(action, rawName = type)
                "open_app" -> parseOpenApp(action, rawName = type)
                "wait" -> parseWait(action, rawName = type)
                "read_screen", "observe" -> ParseResult.Ok(ReadScreenAction(optBool(action, "include_ocr")))
                "draw", "ink", "guidance", "label", "point", "show_guidance" ->
                    parseGuidance(action, rawName = type)
                "set_plan", "plan" -> parsePlan(action, rawName = type)
                "done", "answer", "finish", "finish_task" ->
                    ParseResult.Ok(FinishAction(action.optString("summary").ifBlank {
                        action.optString("say").ifBlank { action.optString("answer") }
                    }.trim().take(600)))
                else -> ParseResult.Error("Unsupported action type: ${type.take(30)}", type)
            }
        } catch (e: Exception) {
            ParseResult.Error("Invalid action arguments.", type)
        }
    }

    private fun parseElementTap(a: JSONObject, longPress: Boolean, rawName: String): ParseResult {
        val id = a.optString("element_id").trim().uppercase()
        if (id.isBlank()) return ParseResult.Error("element_id is required.", rawName)
        if (!elementIdRegex.matches(id)) return ParseResult.Error("element_id must look like E12.", rawName)
        val version = optVersion(a)
        if (version == null) return ParseResult.Error("screen_version is required with element_id.", rawName)
        val expect = ensureExpect(a.optString("expect"), rawName) ?: return ParseResult.Error(
            "expect must be change, keyboard, dialog, focus or no_change.", rawName)
        return ParseResult.Ok(TapAction(elementId = id, longPress = longPress, screenVersion = version, expect = expect))
    }

    private fun parseCoordinateTap(a: JSONObject, longPress: Boolean, rawName: String): ParseResult {
        val x = optNumber(a, "x") ?: return ParseResult.Error("x is required.", rawName)
        val y = optNumber(a, "y") ?: return ParseResult.Error("y is required.", rawName)
        if (!validNormalized(x) || !validNormalized(y)) return ParseResult.Error("x and y must be 0..1000.", rawName)
        val expect = ensureExpect(a.optString("expect"), rawName) ?: return ParseResult.Error(
            "expect must be change, keyboard, dialog, focus or no_change.", rawName)
        return ParseResult.Ok(TapAction(x = x, y = y, longPress = longPress, screenVersion = optVersion(a), expect = expect))
    }

    private fun legacyTap(action: JSONObject, longPress: Boolean): ParseResult {
        val id = optElementId(action)
        if (id != null) {
            val version = optVersion(action)
            val expect = ensureExpect(action.optString("expect"), "tap")
                ?: return ParseResult.Error("Invalid expect value.", "tap")
            return ParseResult.Ok(TapAction(elementId = id, longPress = longPress, screenVersion = version, expect = expect))
        }
        val x = optNumber(action, "x") ?: return ParseResult.Error("tap needs element_id or x,y.", "tap")
        val y = optNumber(action, "y") ?: return ParseResult.Error("tap needs element_id or x,y.", "tap")
        if (!validNormalized(x) || !validNormalized(y)) return ParseResult.Error("x and y must be 0..1000.", "tap")
        val expect = ensureExpect(action.optString("expect"), "tap")
            ?: return ParseResult.Error("Invalid expect value.", "tap")
        return ParseResult.Ok(TapAction(x = x, y = y, longPress = longPress, screenVersion = optVersion(action), expect = expect))
    }

    private fun parseType(a: JSONObject, tool: Boolean, rawName: String): ParseResult {
        val text = a.optString("text")
        if (text.isEmpty()) return ParseResult.Error("text is required.", rawName)
        if (text.length > 4000) return ParseResult.Error("text is too long (max 4000 characters).", rawName)
        val id = optElementId(a)
        val version = optVersion(a)
        if (id != null && version == null) return ParseResult.Error("screen_version is required with element_id.", rawName)
        return ParseResult.Ok(TypeTextAction(text = text, elementId = id, replace = optBool(a, "replace"), screenVersion = version))
    }

    private fun parseKey(a: JSONObject, rawName: String): ParseResult {
        val key = a.optString("key").trim().lowercase()
        if (key.isEmpty()) return ParseResult.Error("key is required.", rawName)
        val normalized = when (key) {
            "return" -> "enter"
            "escape" -> "escape"
            "search", "done", "next", "previous" -> key
            else -> key
        }
        if (normalized !in allowedKeys) return ParseResult.Error("Unsupported key: ${key.take(20)}", rawName)
        return ParseResult.Ok(PressKeyAction(key = normalized, screenVersion = optVersion(a)))
    }

    private fun parseScroll(a: JSONObject, rawName: String): ParseResult {
        val dir = a.optString("direction").trim().lowercase()
        if (dir !in allowedDirections) return ParseResult.Error("direction must be up, down, left or right.", rawName)
        val id = optElementId(a)
        val version = optVersion(a)
        if (id != null && version == null) return ParseResult.Error("screen_version is required with element_id.", rawName)
        return ParseResult.Ok(ScrollAction(direction = dir, elementId = id, screenVersion = version))
    }

    private fun legacyScroll(a: JSONObject): ParseResult {
        // Old clients sent {"type":"scroll","x1":..,"y1":..,"x2":..,"y2":..} as a swipe.
        if (a.has("direction") && !a.has("x1") && !a.has("to_x")) return parseScroll(a, "scroll")
        return parseSwipe(a, rawName = "scroll")
    }

    private fun parseSwipe(a: JSONObject, rawName: String): ParseResult {
        val fx = optNumber(a, "from_x") ?: optNumber(a, "x1") ?: optNumber(a, "x")
            ?: return ParseResult.Error("from_x is required.", rawName)
        val fy = optNumber(a, "from_y") ?: optNumber(a, "y1") ?: optNumber(a, "y")
            ?: return ParseResult.Error("from_y is required.", rawName)
        val tx = optNumber(a, "to_x") ?: optNumber(a, "x2")
            ?: return ParseResult.Error("to_x is required.", rawName)
        val ty = optNumber(a, "to_y") ?: optNumber(a, "y2")
            ?: return ParseResult.Error("to_y is required.", rawName)
        if (listOf(fx, fy, tx, ty).any { !validNormalized(it) }) {
            return ParseResult.Error("Swipe coordinates must be 0..1000.", rawName)
        }
        if (abs(fx - tx) < 1.0 && abs(fy - ty) < 1.0) return ParseResult.Error("Swipe start and end are identical.", rawName)
        val duration = optInt(a, "duration_ms")?.coerceIn(60, 1500) ?: 240
        return ParseResult.Ok(SwipeAction(fx, fy, tx, ty, duration, optVersion(a)))
    }

    private fun parseOpenApp(a: JSONObject, rawName: String): ParseResult {
        val app = a.optString("app").ifBlank { a.optString("app_name") }.trim()
        if (app.isEmpty()) return ParseResult.Error("app is required.", rawName)
        if (app.length > 100) return ParseResult.Error("app name is too long.", rawName)
        return ParseResult.Ok(OpenAppAction(app, optVersion(a)))
    }

    private fun parseWait(a: JSONObject, rawName: String): ParseResult {
        val ms = optInt(a, "ms") ?: return ParseResult.Error("ms is required.", rawName)
        if (ms !in 50..5000) return ParseResult.Error("ms must be between 50 and 5000.", rawName)
        val expect = if (a.has("expect")) ensureExpect(a.optString("expect"), rawName) else null
        if (a.has("expect") && expect == null) return ParseResult.Error("Invalid expect value.", rawName)
        return ParseResult.Ok(WaitAction(ms, expect))
    }

    private fun parseGuidance(a: JSONObject, rawName: String): ParseResult {
        val text = a.optString("text").ifBlank { a.optString("say") }.trim().take(300)
        val clear = optBool(a, "clear")
        val points = ArrayList<Pair<Double, Double>>()
        val arr = a.optJSONArray("points") ?: a.optJSONArray("xy")
        if (arr?.opt(0) is Number) {
            for (i in 0 until minOf(arr.length() - 1, 120) step 2) {
                val x = arr.optDouble(i)
                val y = arr.optDouble(i + 1)
                if (validNormalized(x) && validNormalized(y)) points += x to y
            }
        } else if (arr != null) {
            for (i in 0 until minOf(arr.length(), 60)) {
                val pair = arr.optJSONArray(i)
                if (pair != null && pair.length() >= 2) {
                    val x = pair.optDouble(0, Double.NaN)
                    val y = pair.optDouble(1, Double.NaN)
                    if (validNormalized(x) && validNormalized(y)) points += x to y
                    continue
                }
                val obj = arr.optJSONObject(i) ?: continue
                val x = optNumber(obj, "x") ?: continue
                val y = optNumber(obj, "y") ?: continue
                if (validNormalized(x) && validNormalized(y)) points += x to y
            }
        }
        // Legacy label/point with x,y.
        if (points.isEmpty()) {
            val x = optNumber(a, "x")
            val y = optNumber(a, "y")
            if (x != null && y != null && validNormalized(x) && validNormalized(y)) points += x to y
        }
        val shape = a.optString("shape", "freehand").lowercase()
        if (points.isEmpty() && !(clear || text.isNotEmpty())) {
            return ParseResult.Error("Guidance needs text or at least one point.", rawName)
        }
        if (!clear && shape !in setOf("freehand", "ellipse", "rectangle", "arrow", "star", "parachute")) {
            return ParseResult.Error("Unknown drawing shape.", rawName)
        }
        if (!clear && shape != "freehand" && points.size != 2) {
            return ParseResult.Error("A shape needs exactly two points.", rawName)
        }
        if (!clear && rawName in setOf("draw", "ink") && points.size < 2) {
            return ParseResult.Error("Drawing needs at least two points.", rawName)
        }
        val color = a.optString("color", "blue").lowercase().takeIf { it in setOf("blue", "red", "green", "white", "yellow", "cyan", "magenta", "black") || it.matches(Regex("#[0-9a-f]{6}")) } ?: "blue"
        return ParseResult.Ok(GuidanceAction(text = text, points = points, clear = clear, color = color, shape = shape))
    }

    private fun parsePlan(a: JSONObject, rawName: String): ParseResult {
        val arr = a.optJSONArray("steps") ?: return ParseResult.Error("steps array is required.", rawName)
        val steps = ArrayList<String>()
        for (i in 0 until minOf(arr.length(), 8)) {
            val s = arr.optString(i).trim().replace(Regex("\\s+"), " ")
            if (s.isNotEmpty()) steps += s.take(90)
        }
        if (steps.isEmpty()) return ParseResult.Error("steps must contain at least one non-empty step.", rawName)
        val active = optInt(a, "active_step")?.let { if (it >= 1) it - 1 else 0 }
        val legacyStep = optInt(a, "step")?.let { if (it >= 0) it else null }
        return ParseResult.Ok(PlanAction(steps = steps, activeStep = active ?: legacyStep))
    }

    private fun optElementId(a: JSONObject): String? {
        val raw = a.optString("element_id").ifBlank { a.optString("elementId") }.ifBlank { a.optString("element") }.trim().uppercase()
        return raw.takeIf { it.isNotEmpty() }
    }

    private fun optVersion(a: JSONObject): Int? = optInt(a, "screen_version") ?: optInt(a, "screenVersion") ?: optInt(a, "version")

    private fun ensureExpect(value: String, rawName: String): Expectation? = Expectation.parse(value)

    private fun validNormalized(v: Double): Boolean = !v.isNaN() && !v.isInfinite() && v in 0.0..1000.0

    private fun optBool(a: JSONObject, key: String): Boolean {
        if (!a.has(key)) return false
        val v = a.opt(key)
        return when (v) {
            is Boolean -> v
            is String -> v.equals("true", true) || v == "1"
            is Number -> v.toInt() != 0
            else -> false
        }
    }

    private fun optInt(a: JSONObject, key: String): Int? {
        if (!a.has(key) || a.isNull(key)) return null
        val v = a.opt(key)
        return when (v) {
            is Number -> v.toDouble().let { if (it.isFinite()) it.toInt() else null }
            is String -> v.trim().toIntOrNull()
            else -> null
        }
    }

    private fun optNumber(a: JSONObject, key: String): Double? {
        if (!a.has(key) || a.isNull(key)) return null
        val v = a.opt(key)
        return when (v) {
            is Number -> v.toDouble()
            is String -> v.trim().toDoubleOrNull()
            else -> null
        }
    }
}
