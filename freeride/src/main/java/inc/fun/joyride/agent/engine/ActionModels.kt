package inc.`fun`.joyride.agent.engine

import inc.`fun`.joyride.draw.AnnotationShape
import inc.`fun`.joyride.draw.DrawElement
import inc.`fun`.joyride.draw.DrawPalette
import inc.`fun`.joyride.draw.DrawingPlan
import inc.`fun`.joyride.draw.DrawingPrivacy
import inc.`fun`.joyride.draw.DrawingSelector
import inc.`fun`.joyride.draw.DrawingValidator
import inc.`fun`.joyride.draw.NormalizedRect
import org.json.JSONObject
import kotlin.math.abs

enum class Expectation(val wire: String) {
    CHANGE("change"), KEYBOARD("keyboard"), DIALOG("dialog"), FOCUS("focus"), NO_CHANGE("no_change");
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
    fun loopKey(): String
    fun summary(): String
}

data class TapAction(val elementId: String? = null, val x: Double? = null, val y: Double? = null, val longPress: Boolean = false, val screenVersion: Int? = null, val expect: Expectation = Expectation.CHANGE) : AgentAction {
    override fun loopKey(): String = if (elementId != null) "${if (longPress) "long_press:" else "tap:"}$elementId" else "${if (longPress) "long_press_at:" else "tap_at:"}${x?.toInt()},${y?.toInt()}"
    override fun summary(): String = if (elementId != null) "${if (longPress) "Long-press " else "Tap "}$elementId" else "${if (longPress) "Long-press at " else "Tap at "}${x?.toInt()},${y?.toInt()}"
}
data class TypeTextAction(val text: String, val elementId: String? = null, val replace: Boolean = false, val screenVersion: Int? = null) : AgentAction {
    override fun loopKey(): String = "type:${elementId ?: "focused"}:${if (replace) "replace" else "insert"}:${text.hashCode()}"
    override fun summary(): String = "${if (replace) "Replace" else "Type"} text (${text.length} chars)${elementId?.let { " in $it" }.orEmpty()}"
}
data class PressKeyAction(val key: String, val screenVersion: Int? = null) : AgentAction { override fun loopKey() = "key:$key"; override fun summary() = "Press $key" }
data class ScrollAction(val direction: String, val elementId: String? = null, val screenVersion: Int? = null) : AgentAction { override fun loopKey() = "scroll:$direction:${elementId ?: "screen"}"; override fun summary() = "Scroll $direction${elementId?.let { " in $it" }.orEmpty()}" }
data class SwipeAction(val fromX: Double, val fromY: Double, val toX: Double, val toY: Double, val durationMs: Int = 240, val screenVersion: Int? = null) : AgentAction { override fun loopKey() = "swipe:${fromX.toInt()},${fromY.toInt()}->${toX.toInt()},${toY.toInt()}"; override fun summary() = "Swipe ${fromX.toInt()},${fromY.toInt()} to ${toX.toInt()},${toY.toInt()}" }
data class OpenAppAction(val app: String, val screenVersion: Int? = null) : AgentAction { override fun loopKey() = "open_app:" + app.trim().lowercase(); override fun summary() = "Open " + app.take(40) }
data class WaitAction(val ms: Int, val expect: Expectation? = null) : AgentAction { override fun loopKey() = "wait:$ms"; override fun summary() = "Wait up to $ms ms" }
data class ReadScreenAction(val includeOcr: Boolean = false) : AgentAction { override fun loopKey() = "read_screen"; override fun summary() = if (includeOcr) "Read screen (with OCR)" else "Read screen" }

/** Read-only form inspection. Never changes the device. */
data class InspectFormAction(val includeValues: Boolean = false, val includeOcr: Boolean = false) : AgentAction {
    override fun loopKey() = "inspect_form"
    override fun summary() = "Inspect form fields"
}

/** Single-field fill. [elementId] and [resolvedValue] are filled by the executor, never by the wire. */
data class FillFieldAction(
    val fieldId: String,
    val formVersion: Int,
    val value: String? = null,
    val valueRef: String? = null,
    val maxWords: Int? = null,
    val maxChars: Int? = null,
    val limitMode: String = "at_most",
    val replace: Boolean = true,
    val elementId: String? = null,
    val resolvedValue: String? = null,
    /** Set by the executor when an over-limit authorized value was shortened extractively. */
    val shortened: Boolean = false,
    val shortenedFromWords: Int? = null,
) : AgentAction {
    override fun loopKey(): String = "fill_field:" + fieldId + ":" + (value?.hashCode() ?: valueRef.orEmpty())
    override fun summary(): String {
        val length = (resolvedValue ?: value)?.length ?: 0
        return "Fill field $fieldId ($length chars)"
    }
}

data class GuidanceAction(val text: String = "", val points: List<Pair<Double, Double>> = emptyList(), val clear: Boolean = false, val color: String = "cyan", val shape: String = "freehand") : AgentAction {
    override fun loopKey() = "guidance"
    override fun summary() = if (clear) "Clear guidance" else if (text.isNotBlank()) "Show guidance" else "Draw guidance"
}

data class AnnotateElementAction(
    val elementId: String? = null,
    val targetLabel: String? = null,
    val rect: NormalizedRect? = null,
    val screenVersion: Int? = null,
    val shape: AnnotationShape = AnnotationShape.CIRCLE,
    val text: String = "",
    val color: String? = null,
    val strokeWidth: Float? = null,
    val auto: Boolean = false,
    val keep: Boolean = false,
    val durationMs: Long? = null,
    val targetText: String? = null,
    val occurrence: String? = null,
    val toolName: String = "annotate_element",
    val animationSpeed: Float? = null,
) : AgentAction {
    override fun loopKey() = "annotate:" + (elementId ?: targetLabel ?: targetText ?: "rect") + ":" + shape.wire
    override fun summary() = (if (auto) "Auto annotate " else "Annotate ") + (elementId ?: targetLabel?.take(24) ?: targetText?.take(24) ?: "screen")
}

data class DrawShapeAction(val element: DrawElement, val keep: Boolean = true, val durationMs: Long? = null, val toolName: String = "draw_shape") : AgentAction {
    override fun loopKey() = "draw_shape:" + element.kind.wire + ":" + element.points.hashCode()
    override fun summary() = "Draw " + element.kind.wire.replace('_', ' ')
}
data class DrawDiagramAction(val plan: DrawingPlan, val keep: Boolean = true, val durationMs: Long? = null, val toolName: String = "draw_diagram") : AgentAction {
    override fun loopKey() = "draw_diagram:" + plan.elements.size + ":" + plan.elements.hashCode()
    override fun summary() = "Draw diagram (" + plan.elements.size + " parts)"
}
data class StyleDrawingAction(val selector: DrawingSelector = DrawingSelector.LAST, val color: String? = null, val strokeWidth: Float? = null, val animationSpeed: Float? = null, val durationMs: Long? = null) : AgentAction { override fun loopKey() = "style_drawing:${selector.id ?: selector.kind ?: "last"}"; override fun summary() = "Change drawing style" }
data class TransformDrawingAction(val selector: DrawingSelector = DrawingSelector.LAST, val dx: Float = 0f, val dy: Float = 0f, val widthScale: Float = 1f, val heightScale: Float = 1f) : AgentAction { override fun loopKey() = "transform_drawing:${selector.id ?: selector.kind ?: "last"}"; override fun summary() = if (widthScale != 1f || heightScale != 1f) "Resize drawing" else "Move drawing" }
data class RemoveDrawingAction(val selector: DrawingSelector) : AgentAction { override fun loopKey() = "remove_drawing:${selector.id ?: selector.kind ?: "last"}"; override fun summary() = "Remove drawing" }
object ClearDrawingsAction : AgentAction { override fun loopKey() = "clear_drawings"; override fun summary() = "Clear drawings" }
object ClearAnnotationsAction : AgentAction { override fun loopKey() = "clear_annotations"; override fun summary() = "Clear annotations" }
object UndoAnnotationAction : AgentAction { override fun loopKey() = "undo_annotation"; override fun summary() = "Undo annotation" }
object RedoAnnotationAction : AgentAction { override fun loopKey() = "redo_annotation"; override fun summary() = "Redo annotation" }
object StopDrawingAction : AgentAction { override fun loopKey() = "stop_drawing"; override fun summary() = "Stop drawing" }
data class KeepDrawingAction(val selector: DrawingSelector = DrawingSelector.LAST) : AgentAction { override fun loopKey() = "keep_drawing:${selector.id ?: selector.kind ?: "last"}"; override fun summary() = "Keep drawing" }
data class PlanAction(val steps: List<String>, val activeStep: Int? = null) : AgentAction { override fun loopKey() = "plan"; override fun summary() = "Update plan" }
data class FinishAction(val summary: String) : AgentAction { override fun loopKey() = "finish"; override fun summary() = "Finish task" }

/** Lazy, on-demand personal memory actions. Summaries and loop keys never expose raw values. */
data class SearchMemoryAction(
    val query: String = "",
    val requestedFields: List<String> = emptyList(),
    val purpose: String = "",
    val localOnly: Boolean? = null,
) : AgentAction {
    override fun loopKey(): String = "search_memory:${requestedFields.sorted().joinToString(",")}:${query.hashCode()}"
    override fun summary(): String = if (requestedFields.isNotEmpty()) {
        "Search memory (${requestedFields.size} field${if (requestedFields.size == 1) "" else "s"})"
    } else {
        "Search memory"
    }
}

data class SaveMemoryAction(val key: String, val value: String) : AgentAction {
    override fun loopKey(): String = "save_memory:${key.trim().lowercase()}:${value.hashCode()}"
    override fun summary(): String = "Save memory (${key.take(40)})"
}

data class UpdateMemoryAction(val key: String, val value: String) : AgentAction {
    override fun loopKey(): String = "update_memory:${key.trim().lowercase()}:${value.hashCode()}"
    override fun summary(): String = "Update memory (${key.take(40)})"
}

data class ForgetMemoryAction(val key: String) : AgentAction {
    override fun loopKey(): String = "forget_memory:${key.trim().lowercase()}"
    override fun summary(): String = "Forget memory (${key.take(40)})"
}

sealed class ParseResult {
    data class Ok(val action: AgentAction) : ParseResult()
    data class Error(val message: String, val rawName: String = "") : ParseResult()
}

object ActionParser {
    private val elementIdRegex = Regex("^E\\d{1,4}$")
    private val allowedKeys = setOf("back", "escape", "home", "recents", "enter", "return", "tab", "delete", "backspace", "left", "right", "up", "down", "ctrl+a", "search", "done", "next", "previous")
    private val allowedDirections = setOf("up", "down", "left", "right")

    fun parseToolCall(name: String, args: JSONObject?): ParseResult {
        val a = args ?: JSONObject(); val fn = name.trim()
        return try { when (fn) {
            "read_screen" -> ParseResult.Ok(ReadScreenAction(optBool(a, "include_ocr")))
            "inspect_form" -> ParseResult.Ok(InspectFormAction(optBool(a, "include_values"), optBool(a, "include_ocr")))
            "fill_field" -> parseFillField(a, fn)
            "tap_element" -> parseElementTap(a, false, fn)
            "long_press_element" -> parseElementTap(a, true, fn)
            "tap_at" -> parseCoordinateTap(a, false, fn)
            "type_text" -> parseType(a, true, fn)
            "press_key" -> parseKey(a, fn)
            "scroll" -> parseScroll(a, fn)
            "swipe" -> parseSwipe(a, fn)
            "open_app" -> parseOpenApp(a, fn)
            "wait" -> parseWait(a, fn)
            "show_guidance" -> parseGuidance(a, fn)
            "annotate_element", "circle_text", "underline_text", "highlight_text", "strike_through", "spotlight_element" -> parseAnnotate(a, fn)
            "draw_shape", "draw_arrow", "draw_curve", "draw_connector", "draw_rectangle", "draw_bracket", "draw_freehand", "write_handwritten_text" -> parseAliasDrawShape(a, fn)
            "draw_diagram" -> parseDrawDiagram(a, fn)
            "draw_scene" -> parseDrawScene(a, fn)
            "style_drawing", "recolor_annotation" -> parseStyle(a, fn)
            "transform_drawing", "move_annotation", "resize_annotation" -> parseTransform(a, fn)
            "remove_drawing", "remove_annotation" -> parseRemove(a, fn)
            "clear_drawings" -> ParseResult.Ok(ClearDrawingsAction)
            "clear_annotations" -> ParseResult.Ok(ClearAnnotationsAction)
            "undo_annotation" -> ParseResult.Ok(UndoAnnotationAction)
            "redo_annotation" -> ParseResult.Ok(RedoAnnotationAction)
            "stop_drawing" -> ParseResult.Ok(StopDrawingAction)
            "keep_drawing" -> parseKeep(a, fn)
            "set_plan" -> parsePlan(a, fn)
            "search_memory" -> parseSearchMemory(a, fn)
            "save_memory" -> parseSaveMemory(a, fn, isUpdate = false)
            "update_memory" -> parseSaveMemory(a, fn, isUpdate = true)
            "forget_memory" -> parseForgetMemory(a, fn)
            "finish_task" -> ParseResult.Ok(FinishAction(a.optString("summary").trim().take(600)))
            else -> ParseResult.Error("Unknown tool: ${name.take(40)}", fn)
        } } catch (_: Exception) { ParseResult.Error("Invalid arguments for ${name.take(40)}.", fn) }
    }

    fun parseJsonAction(action: JSONObject): ParseResult {
        val type = action.optString("type").trim().lowercase()
        return try { when (type) {
            "tap", "click" -> legacyTap(action, false)
            "long_press", "longpress" -> legacyTap(action, true)
            "type", "type_text" -> parseType(action, false, type)
            "key", "press_key" -> parseKey(action, type)
            "scroll" -> legacyScroll(action)
            "swipe" -> parseSwipe(action, type)
            "open_app" -> parseOpenApp(action, type)
            "wait" -> parseWait(action, type)
            "read_screen", "observe" -> ParseResult.Ok(ReadScreenAction(optBool(action, "include_ocr")))
            "inspect_form" -> ParseResult.Ok(InspectFormAction(optBool(action, "include_values"), optBool(action, "include_ocr")))
            "fill_field" -> parseFillField(action, type)
            "draw", "ink", "guidance", "label", "point", "show_guidance" -> parseGuidance(action, type)
            "annotate_element", "annotate", "circle_text", "underline_text", "highlight_text", "strike_through", "spotlight_element" -> parseAnnotate(action, type)
            "draw_shape", "shape", "draw_arrow", "draw_curve", "draw_connector", "draw_rectangle", "draw_bracket", "draw_freehand", "write_handwritten_text" -> parseAliasDrawShape(action, type)
            "draw_diagram", "diagram" -> parseDrawDiagram(action, type)
            "draw_scene" -> parseDrawScene(action, type)
            "style_drawing", "style", "recolor_annotation" -> parseStyle(action, type)
            "transform_drawing", "transform", "move_drawing", "resize_drawing", "move_annotation", "resize_annotation" -> parseTransform(action, type)
            "remove_drawing", "remove", "remove_annotation" -> parseRemove(action, type)
            "clear_drawings", "clear" -> ParseResult.Ok(ClearDrawingsAction)
            "clear_annotations" -> ParseResult.Ok(ClearAnnotationsAction)
            "undo_annotation", "undo" -> ParseResult.Ok(UndoAnnotationAction)
            "redo_annotation", "redo" -> ParseResult.Ok(RedoAnnotationAction)
            "stop_drawing", "stop" -> ParseResult.Ok(StopDrawingAction)
            "keep_drawing", "keep" -> parseKeep(action, type)
            "set_plan", "plan" -> parsePlan(action, type)
            "search_memory" -> parseSearchMemory(action, type)
            "save_memory" -> parseSaveMemory(action, type, isUpdate = false)
            "update_memory" -> parseSaveMemory(action, type, isUpdate = true)
            "forget_memory" -> parseForgetMemory(action, type)
            "done", "answer", "finish", "finish_task" -> ParseResult.Ok(FinishAction(action.optString("summary").ifBlank { action.optString("say").ifBlank { action.optString("answer") } }.trim().take(600)))
            else -> ParseResult.Error("Unsupported action type: ${type.take(30)}", type)
        } } catch (_: Exception) { ParseResult.Error("Invalid action arguments.", type) }
    }

    private fun parseElementTap(a: JSONObject, longPress: Boolean, rawName: String): ParseResult { val id = optElementId(a) ?: return ParseResult.Error("element_id is required.", rawName); if (!elementIdRegex.matches(id)) return ParseResult.Error("element_id must look like E12.", rawName); val version = optVersion(a) ?: return ParseResult.Error("screen_version is required with element_id.", rawName); val expect = ensureExpect(a.optString("expect"), rawName) ?: return ParseResult.Error("expect must be change, keyboard, dialog, focus or no_change.", rawName); return ParseResult.Ok(TapAction(id, longPress = longPress, screenVersion = version, expect = expect)) }
    private fun parseCoordinateTap(a: JSONObject, longPress: Boolean, rawName: String): ParseResult { val x = optNumber(a, "x") ?: return ParseResult.Error("x is required.", rawName); val y = optNumber(a, "y") ?: return ParseResult.Error("y is required.", rawName); if (!validNormalized(x) || !validNormalized(y)) return ParseResult.Error("x and y must be 0..1000.", rawName); val expect = ensureExpect(a.optString("expect"), rawName) ?: return ParseResult.Error("Invalid expect value.", rawName); return ParseResult.Ok(TapAction(x = x, y = y, longPress = longPress, screenVersion = optVersion(a), expect = expect)) }
    private fun legacyTap(a: JSONObject, longPress: Boolean): ParseResult { val id = optElementId(a); if (id != null) { val version = optVersion(a); val expect = ensureExpect(a.optString("expect"), "tap") ?: return ParseResult.Error("Invalid expect value.", "tap"); return ParseResult.Ok(TapAction(elementId = id, longPress = longPress, screenVersion = version, expect = expect)) }; val x = optNumber(a, "x") ?: return ParseResult.Error("tap needs element_id or x,y.", "tap"); val y = optNumber(a, "y") ?: return ParseResult.Error("tap needs element_id or x,y.", "tap"); if (!validNormalized(x) || !validNormalized(y)) return ParseResult.Error("x and y must be 0..1000.", "tap"); val expect = ensureExpect(a.optString("expect"), "tap") ?: return ParseResult.Error("Invalid expect value.", "tap"); return ParseResult.Ok(TapAction(x = x, y = y, longPress = longPress, screenVersion = optVersion(a), expect = expect)) }
    private fun parseType(a: JSONObject, tool: Boolean, rawName: String): ParseResult { val text = a.optString("text"); if (text.isEmpty()) return ParseResult.Error("text is required.", rawName); if (text.length > 4000) return ParseResult.Error("text is too long.", rawName); val id = optElementId(a); val version = optVersion(a); if (id != null && version == null) return ParseResult.Error("screen_version is required with element_id.", rawName); return ParseResult.Ok(TypeTextAction(text, id, optBool(a, "replace"), version)) }
    private fun parseFillField(a: JSONObject, rawName: String): ParseResult {
        val fieldId = a.optString("field_id").ifBlank { a.optString("fieldId") }.trim().uppercase()
        if (fieldId.isEmpty()) return ParseResult.Error("field_id is required.", rawName)
        if (!fieldId.matches(Regex("^F\\d{1,3}$"))) return ParseResult.Error("field_id must look like F1.", rawName)
        val version = optInt(a, "form_version") ?: optInt(a, "formVersion")
            ?: return ParseResult.Error("form_version is required.", rawName)
        if (version < 0) return ParseResult.Error("form_version must be valid.", rawName)
        val rawValue = if (a.has("value") && !a.isNull("value")) a.opt("value") else null
        val literal = when (rawValue) {
            is String -> rawValue
            is Number -> rawValue.toString()
            null -> null
            else -> return ParseResult.Error("value must be text.", rawName)
        }
        val ref = a.optString("value_ref").ifBlank { a.optString("valueRef") }.trim().takeIf { it.isNotEmpty() }
        if (literal != null && ref != null) return ParseResult.Error("Give either value or value_ref, not both.", rawName)
        if (literal == null && ref == null) return ParseResult.Error("value or value_ref is required.", rawName)
        if (literal != null) {
            if (literal.isEmpty()) return ParseResult.Error("value is empty.", rawName)
            if (literal.length > TextEditPlanner.MAX_TYPED_CHARS) return ParseResult.Error("value is too long.", rawName)
        }
        val maxWords = optInt(a, "max_words")?.let {
            if (it !in 1..TextEditPlanner.MAX_TYPED_CHARS) return ParseResult.Error("max_words must be 1..4000.", rawName)
            it
        }
        val maxChars = optInt(a, "max_chars")?.let {
            if (it !in 1..TextEditPlanner.MAX_TYPED_CHARS) return ParseResult.Error("max_chars must be 1..4000.", rawName)
            it
        }
        val mode = a.optString("limit_mode", "at_most").trim().lowercase()
        if (mode !in setOf("at_most", "exactly")) return ParseResult.Error("limit_mode must be at_most or exactly.", rawName)
        val replace = if (a.has("replace")) optBool(a, "replace") else true
        return ParseResult.Ok(FillFieldAction(fieldId, version, literal, ref, maxWords, maxChars, mode, replace))
    }

    private fun parseKey(a: JSONObject, rawName: String): ParseResult { val key = a.optString("key").trim().lowercase(); if (key.isEmpty()) return ParseResult.Error("key is required.", rawName); val normalized = if (key == "return") "enter" else key; if (normalized !in allowedKeys) return ParseResult.Error("Unsupported key: ${key.take(20)}", rawName); return ParseResult.Ok(PressKeyAction(normalized, optVersion(a))) }
    private fun parseScroll(a: JSONObject, rawName: String): ParseResult { val dir = a.optString("direction").trim().lowercase(); if (dir !in allowedDirections) return ParseResult.Error("direction must be up, down, left or right.", rawName); val id = optElementId(a); val version = optVersion(a); if (id != null && version == null) return ParseResult.Error("screen_version is required with element_id.", rawName); return ParseResult.Ok(ScrollAction(dir, id, version)) }
    private fun legacyScroll(a: JSONObject): ParseResult = if (a.has("direction") && !a.has("x1") && !a.has("to_x")) parseScroll(a, "scroll") else parseSwipe(a, "scroll")
    private fun parseSwipe(a: JSONObject, rawName: String): ParseResult { val fx = optNumber(a, "from_x") ?: optNumber(a, "x1") ?: optNumber(a, "x") ?: return ParseResult.Error("from_x is required.", rawName); val fy = optNumber(a, "from_y") ?: optNumber(a, "y1") ?: optNumber(a, "y") ?: return ParseResult.Error("from_y is required.", rawName); val tx = optNumber(a, "to_x") ?: optNumber(a, "x2") ?: return ParseResult.Error("to_x is required.", rawName); val ty = optNumber(a, "to_y") ?: optNumber(a, "y2") ?: return ParseResult.Error("to_y is required.", rawName); if (listOf(fx, fy, tx, ty).any { !validNormalized(it) }) return ParseResult.Error("Swipe coordinates must be 0..1000.", rawName); if (abs(fx-tx)<1 && abs(fy-ty)<1) return ParseResult.Error("Swipe start and end are identical.", rawName); return ParseResult.Ok(SwipeAction(fx, fy, tx, ty, optInt(a, "duration_ms")?.coerceIn(60,1500) ?: 240, optVersion(a))) }
    private fun parseOpenApp(a: JSONObject, rawName: String): ParseResult { val app = a.optString("app").ifBlank { a.optString("app_name") }.trim(); if (app.isEmpty()) return ParseResult.Error("app is required.", rawName); if (app.length > 100) return ParseResult.Error("app name is too long.", rawName); return ParseResult.Ok(OpenAppAction(app, optVersion(a))) }
    private fun parseWait(a: JSONObject, rawName: String): ParseResult { val ms = optInt(a, "ms") ?: return ParseResult.Error("ms is required.", rawName); if (ms !in 50..5000) return ParseResult.Error("ms must be between 50 and 5000.", rawName); val expect = if (a.has("expect")) ensureExpect(a.optString("expect"), rawName) else null; if (a.has("expect") && expect == null) return ParseResult.Error("Invalid expect value.", rawName); return ParseResult.Ok(WaitAction(ms, expect)) }

    private fun parseGuidance(a: JSONObject, rawName: String): ParseResult {
        val text = a.optString("text").ifBlank { a.optString("say") }.trim().take(300); val clear = optBool(a, "clear")
        val points = ArrayList<Pair<Double, Double>>(); val arr = a.optJSONArray("points") ?: a.optJSONArray("xy")
        if (arr != null) {
            if (arr.opt(0) is Number) {
                for (i in 0 until arr.length().coerceAtMost(1200) step 2) {
                    if (i + 1 < arr.length()) {
                        val x = arr.optDouble(i); val y = arr.optDouble(i + 1)
                        if (validNormalized(x) && validNormalized(y)) points += x to y
                    }
                }
            } else {
                for (i in 0 until arr.length()) {
                    val pair = arr.optJSONArray(i)
                    if (pair != null && pair.length() >= 2) {
                        val x = pair.optDouble(0, Double.NaN); val y = pair.optDouble(1, Double.NaN)
                        if (validNormalized(x) && validNormalized(y)) points += x to y
                    } else {
                        val obj = arr.optJSONObject(i) ?: continue
                        val x = optNumber(obj, "x") ?: continue; val y = optNumber(obj, "y") ?: continue
                        if (validNormalized(x) && validNormalized(y)) points += x to y
                    }
                }
            }
        }
        if (points.isEmpty()) { val x = optNumber(a, "x"); val y = optNumber(a, "y"); if (x != null && y != null && validNormalized(x) && validNormalized(y)) points += x to y }
        val shape = a.optString("shape", "freehand").lowercase(); if (points.isEmpty() && !(clear || text.isNotEmpty())) return ParseResult.Error("Guidance needs text or at least one point.", rawName); if (!clear && shape !in setOf("freehand", "ellipse", "rectangle", "arrow", "star", "parachute")) return ParseResult.Error("Unknown drawing shape.", rawName)
        if (!clear) {
            when (shape) {
                "ellipse", "rectangle", "star", "parachute" ->
                    if (points.size != 2) return ParseResult.Error("$shape needs two opposite corners.", rawName)
                "arrow" -> if (points.size < 2) return ParseResult.Error("arrow needs a tail and a tip.", rawName)
                // A single point is valid only as the caption anchor of a text-only label.
                "freehand" -> if (points.size == 1 && text.isEmpty()) return ParseResult.Error("freehand needs at least two points.", rawName)
            }
        }
        val color = a.optString("color", "cyan").lowercase(); val normalized = DrawPalette.normalize(color) ?: "#22D3EE"
        return ParseResult.Ok(GuidanceAction(text, points, clear, normalized, shape))
    }

    private fun parseAnnotate(a: JSONObject, rawName: String): ParseResult {
        val id = optElementId(a); if (id != null && !elementIdRegex.matches(id)) return ParseResult.Error("element_id must look like E12.", rawName)
        val targetLabel = a.optString("target_label").trim().take(80).takeIf { it.isNotEmpty() }; val targetText = a.optString("target_text").trim().take(120).takeIf { it.isNotEmpty() }; val occurrence = a.optString("occurrence").trim().take(20).takeIf { it.isNotEmpty() }; if (occurrence != null && TextTargetResolver.parseOccurrence(occurrence) == null) return ParseResult.Error("occurrence must be first, second, last, or a number 1-50.", rawName)
        val version = optVersion(a); if ((id != null || targetLabel != null || targetText != null) && version == null) return ParseResult.Error("screen_version is required with element_id, target_label or target_text.", rawName)
        val defaultShape = when (rawName) { "circle_text" -> "circle"; "underline_text" -> "underline"; "highlight_text" -> "highlight"; "strike_through" -> "strike_through"; "spotlight_element" -> "spotlight"; else -> "circle" }
        val shape = AnnotationShape.parse(a.optString("shape", defaultShape)) ?: return ParseResult.Error("Unknown annotation shape.", rawName)
        var rect: NormalizedRect? = null; val rectObj = a.optJSONObject("rect"); if (rectObj != null) { val p = DrawingValidator.parseRect(rectObj); rect = p.value ?: return ParseResult.Error(p.error ?: "Invalid rect.", rawName) } else if (a.has("x") && a.has("y") && a.has("width") && a.has("height")) { val p = DrawingValidator.parseRect(JSONObject().put("x", a.opt("x")).put("y", a.opt("y")).put("width", a.opt("width")).put("height", a.opt("height"))); rect = p.value ?: return ParseResult.Error(p.error ?: "Invalid rect.", rawName) }
        if (id == null && targetLabel == null && targetText == null && rect == null) return ParseResult.Error("element_id, target_label, target_text or rect is required.", rawName)
        val text = DrawingPrivacy.sanitizeLabel(a.optString("text").trim(), 120); if (text.isNotEmpty() && text.length > 500) return ParseResult.Error("Label text is too long.", rawName); if (DrawingPrivacy.looksPrivate(a.optString("text").trim())) return ParseResult.Error("Labels cannot include passwords, codes or private content.", rawName)
        val color = a.optString("color").trim().takeIf { it.isNotEmpty() }?.let { DrawPalette.normalize(it) ?: return ParseResult.Error("Unknown color.", rawName) }
        val stroke = optNumber(a, "stroke_width")?.let { if (!it.isFinite() || it < .5 || it > 30) return ParseResult.Error("stroke_width must be 0.5..30.", rawName); it.toFloat() }
        val speed = optNumber(a, "animation_speed")?.let { if (!it.isFinite() || it < .25 || it > 3) return ParseResult.Error("animation_speed must be 0.25..3.", rawName); it.toFloat() }
        val duration = optInt(a, "duration_ms")?.let { if (it !in 500..120000) return ParseResult.Error("duration_ms must be 500..120000.", rawName); it.toLong() }
        return ParseResult.Ok(AnnotateElementAction(id, targetLabel, rect, version, shape, text, color, stroke, optBool(a, "auto"), optBool(a, "keep"), duration, targetText, occurrence, rawName, speed))
    }

    private fun parseAliasDrawShape(a: JSONObject, rawName: String): ParseResult { val copy = JSONObject(a.toString()); if (copy.optString("shape").trim().isEmpty()) { val kind = when (rawName) { "draw_arrow" -> "arrow"; "draw_curve" -> "curve"; "draw_connector" -> "connector"; "draw_rectangle" -> "rect"; "draw_bracket" -> "bracket"; "draw_freehand" -> "freehand"; "write_handwritten_text" -> "text"; else -> "" }; if (kind.isNotEmpty()) copy.put("shape", kind) }; val p = parseDrawShape(copy, rawName); return if (p is ParseResult.Ok) ParseResult.Ok((p.action as DrawShapeAction).copy(toolName = rawName)) else p }
    private fun parseDrawShape(a: JSONObject, rawName: String): ParseResult { val p = DrawingValidator.parseElement(a); val element = p.value ?: return ParseResult.Error(p.error ?: "Invalid drawing shape.", rawName); val keep = if (a.has("keep")) optBool(a, "keep") else true; val duration = optInt(a, "duration_ms")?.let { if (it !in 500..120000) return ParseResult.Error("duration_ms must be 500..120000.", rawName); it.toLong() }; return ParseResult.Ok(DrawShapeAction(element, keep, duration, rawName)) }
    private fun parseDrawDiagram(a: JSONObject, rawName: String): ParseResult { val p = DrawingValidator.parsePlan(a); val plan = p.value ?: return ParseResult.Error(p.error ?: "Invalid drawing diagram.", rawName); return ParseResult.Ok(DrawDiagramAction(plan, plan.keep ?: true, plan.durationMs, rawName)) }
    private fun parseDrawScene(a: JSONObject, rawName: String): ParseResult { val p = DrawingValidator.parseScene(a); val scene = p.value ?: return ParseResult.Error(p.error ?: "Invalid drawing scene.", rawName); val keep = if (a.has("keep")) optBool(a, "keep") else true; val duration = optInt(a, "duration_ms")?.let { if (it !in 500..120000) return ParseResult.Error("duration_ms must be 500..120000.", rawName); it.toLong() }; return ParseResult.Ok(DrawDiagramAction(DrawingPlan(emptyList(), keep, durationMs = duration, scene = scene), keep, duration, rawName)) }

    private fun parseStyle(a: JSONObject, rawName: String): ParseResult { val selector = DrawingValidator.parseSelector(a); val color = a.optString("color").trim().takeIf { it.isNotEmpty() }?.let { DrawPalette.normalize(it) ?: return ParseResult.Error("Unknown color.", rawName) }; val stroke = optNumber(a, "stroke_width")?.let { if (!it.isFinite() || it < .5 || it > 30) return ParseResult.Error("stroke_width must be 0.5..30.", rawName); it.toFloat() }; val speed = optNumber(a, "animation_speed")?.let { if (!it.isFinite() || it < .25 || it > 3) return ParseResult.Error("animation_speed must be 0.25..3.", rawName); it.toFloat() }; val duration = optInt(a, "duration_ms")?.let { if (it !in 500..120000) return ParseResult.Error("duration_ms must be 500..120000.", rawName); it.toLong() }; if (color == null && stroke == null && speed == null && duration == null) return ParseResult.Error("Set color, stroke_width, animation_speed or duration_ms.", rawName); return ParseResult.Ok(StyleDrawingAction(selector, color, stroke, speed, duration)) }
    private fun parseTransform(a: JSONObject, rawName: String): ParseResult { val selector = DrawingValidator.parseSelector(a); var dx = 0f; var dy = 0f; var sx = 1f; var sy = 1f; optNumber(a, "dx")?.let { if (!it.isFinite() || it < -1000 || it > 1000) return ParseResult.Error("dx must be -1000..1000.", rawName); dx += it.toFloat() }; optNumber(a, "dy")?.let { if (!it.isFinite() || it < -1000 || it > 1000) return ParseResult.Error("dy must be -1000..1000.", rawName); dy += it.toFloat() }; optNumber(a, "scale")?.let { if (!it.isFinite() || it < .2 || it > 4) return ParseResult.Error("scale must be 0.2..4.", rawName); sx *= it.toFloat(); sy *= it.toFloat() }; optNumber(a, "width_scale")?.let { if (!it.isFinite() || it < .2 || it > 4) return ParseResult.Error("width_scale must be 0.2..4.", rawName); sx *= it.toFloat() }; optNumber(a, "height_scale")?.let { if (!it.isFinite() || it < .2 || it > 4) return ParseResult.Error("height_scale must be 0.2..4.", rawName); sy *= it.toFloat() }; when (a.optString("move").trim().lowercase()) { "", "none" -> Unit; "left" -> dx -= 90f; "right" -> dx += 90f; "up" -> dy -= 90f; "down" -> dy += 90f; "bigger", "larger" -> { sx *= 1.25f; sy *= 1.25f }; "smaller" -> { sx *= .8f; sy *= .8f }; else -> return ParseResult.Error("move must be left, right, up, down, bigger or smaller.", rawName) }; if (sx !in .2f..4f || sy !in .2f..4f) return ParseResult.Error("Combined scale must be 0.2..4.", rawName); if (dx == 0f && dy == 0f && sx == 1f && sy == 1f) return ParseResult.Error("Give a move, offset or scale to apply.", rawName); return ParseResult.Ok(TransformDrawingAction(selector, dx, dy, sx, sy)) }
    private fun parseRemove(a: JSONObject, rawName: String): ParseResult { val hasTarget = listOf("target", "drawing_id", "kind", "id").any { a.optString(it).isNotBlank() }; if (!hasTarget && !optBool(a, "all")) return ParseResult.Error("target is required (drawing id, last, all, or shape kind).", rawName); return ParseResult.Ok(RemoveDrawingAction(DrawingValidator.parseSelector(a))) }
    private fun parseKeep(a: JSONObject, rawName: String): ParseResult = ParseResult.Ok(KeepDrawingAction(DrawingValidator.parseSelector(a)))
    private fun parsePlan(a: JSONObject, rawName: String): ParseResult { val arr = a.optJSONArray("steps") ?: return ParseResult.Error("steps array is required.", rawName); val steps = ArrayList<String>(); for (i in 0 until minOf(arr.length(), 8)) { val s = arr.optString(i).trim().replace(Regex("\\s+"), " "); if (s.isNotEmpty()) steps += s.take(90) }; if (steps.isEmpty()) return ParseResult.Error("steps must contain at least one non-empty step.", rawName); val active = optInt(a, "active_step")?.let { if (it >= 1) it - 1 else 0 }; val legacy = optInt(a, "step")?.let { if (it >= 0) it else null }; return ParseResult.Ok(PlanAction(steps, active ?: legacy)) }

    private fun parseSearchMemory(a: JSONObject, rawName: String): ParseResult {
        val query = a.optString("query").trim().take(160)
        val purpose = a.optString("purpose").trim().take(200)
        val fields = ArrayList<String>()
        val arr = a.optJSONArray("requested_fields") ?: a.optJSONArray("requestedFields")
        if (arr != null) {
            for (i in 0 until minOf(arr.length(), 16)) {
                val f = arr.optString(i).trim().take(80)
                if (f.isNotEmpty()) fields += f
            }
        }
        if (query.isEmpty() && fields.isEmpty()) {
            return ParseResult.Error("requested_fields or query is required.", rawName)
        }
        val localOnly = when {
            a.has("local_only") && !a.isNull("local_only") -> optBool(a, "local_only")
            a.has("localOnly") && !a.isNull("localOnly") -> optBool(a, "localOnly")
            else -> null
        }
        return ParseResult.Ok(SearchMemoryAction(query, fields, purpose, localOnly))
    }

    private fun parseSaveMemory(a: JSONObject, rawName: String, isUpdate: Boolean): ParseResult {
        val key = a.optString("key").trim().take(80)
        if (key.isEmpty()) return ParseResult.Error("key is required.", rawName)
        val value = a.optString("value").trim()
        if (value.isEmpty()) return ParseResult.Error("value is required.", rawName)
        if (value.length > 2000) return ParseResult.Error("value is too long (max 2000 chars).", rawName)
        return ParseResult.Ok(if (isUpdate) UpdateMemoryAction(key, value) else SaveMemoryAction(key, value))
    }

    private fun parseForgetMemory(a: JSONObject, rawName: String): ParseResult {
        val key = a.optString("key").trim().take(80)
        if (key.isEmpty()) return ParseResult.Error("key is required.", rawName)
        return ParseResult.Ok(ForgetMemoryAction(key))
    }

    private fun optElementId(a: JSONObject): String? = a.optString("element_id").ifBlank { a.optString("elementId") }.ifBlank { a.optString("element") }.trim().uppercase().takeIf { it.isNotEmpty() }
    private fun optVersion(a: JSONObject): Int? = optInt(a, "screen_version") ?: optInt(a, "screenVersion") ?: optInt(a, "version")
    private fun ensureExpect(value: String, rawName: String): Expectation? = Expectation.parse(value)
    private fun validNormalized(v: Double) = !v.isNaN() && !v.isInfinite() && v in 0.0..1000.0
    private fun optBool(a: JSONObject, key: String): Boolean = when (val v = a.opt(key)) { is Boolean -> v; is String -> v.equals("true", true) || v == "1"; is Number -> v.toInt() != 0; else -> false }
    private fun optInt(a: JSONObject, key: String): Int? = if (!a.has(key) || a.isNull(key)) null else when (val v = a.opt(key)) { is Number -> v.toDouble().let { if (it.isFinite()) it.toInt() else null }; is String -> v.trim().toIntOrNull(); else -> null }
    private fun optNumber(a: JSONObject, key: String): Double? = if (!a.has(key) || a.isNull(key)) null else when (val v = a.opt(key)) { is Number -> v.toDouble(); is String -> v.trim().toDoubleOrNull(); else -> null }
}
