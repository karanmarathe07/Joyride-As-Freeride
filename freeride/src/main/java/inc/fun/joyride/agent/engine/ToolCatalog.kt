package inc.`fun`.joyride.agent.engine

import org.json.JSONArray
import org.json.JSONObject

/** Native function declarations shared by the Gemini Live setup message and protocol tests. */
object ToolCatalog {
    const val MODEL_DEFAULT = "gemini-3.1-flash-live-preview"
    const val DELEGATE_REASONING = "delegate_reasoning"

    val memoryToolNames: Set<String> = setOf(
        "search_memory", "save_memory", "update_memory", "forget_memory",
    )

    val toolNames: List<String> = listOf(
        "read_screen", "inspect_form", "fill_field", "tap_element", "long_press_element", "tap_at", "type_text", "press_key",
        "scroll", "swipe", "open_app", "wait", "show_guidance", "annotate_element", "draw_shape",
        "draw_diagram", "style_drawing", "transform_drawing", "remove_drawing", "clear_drawings",
        "keep_drawing", "set_plan", "search_memory", "save_memory", "update_memory", "forget_memory",
        DELEGATE_REASONING, "finish_task",
    )

    /**
     * @param slim compact mode for free-tier models with tight TPM limits: top-level descriptions
     * are reduced to their first sentence and nested property descriptions are dropped, while
     * names, types, required lists, enums and numeric bounds stay intact.
     */
    fun functionDeclarations(slim: Boolean = false): JSONArray {
        val full = fullDeclarations()
        if (!slim) return full
        val out = JSONArray()
        for (i in 0 until full.length()) {
            val d = full.getJSONObject(i)
            val compact = JSONObject()
                .put("name", d.getString("name"))
                .put("description", firstSentence(d.optString("description")))
            compact.put("parameters", compactSchema(d.getJSONObject("parameters")))
            out.put(compact)
        }
        return out
    }

    private fun fullDeclarations(): JSONArray {
        val arr = JSONArray()
        arr.put(readScreen())
        arr.put(inspectForm())
        arr.put(fillField())
        arr.put(elementTap("tap_element", "Tap a visible element by its element id from the latest screen observation. Uses the accessibility click action or a fallback gesture at the element center.", false))
        arr.put(elementTap("long_press_element", "Long-press a visible element by its element id from the latest screen observation.", true))
        arr.put(coordinateTap())
        arr.put(typeText())
        arr.put(pressKey())
        arr.put(scroll())
        arr.put(swipe())
        arr.put(openApp())
        arr.put(wait())
        arr.put(showGuidance())
        arr.put(annotateElement())
        arr.put(drawShape())
        arr.put(drawDiagram())
        arr.put(styleDrawing())
        arr.put(transformDrawing())
        arr.put(removeDrawing())
        arr.put(clearDrawings())
        arr.put(keepDrawing())
        arr.put(setPlan())
        arr.put(searchMemory())
        arr.put(saveMemory())
        arr.put(updateMemory())
        arr.put(forgetMemory())
        arr.put(delegateReasoning())
        arr.put(finishTask())
        return arr
    }

    private fun firstSentence(text: String, maxChars: Int = 220): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        val sentences = Regex("(?<=[.!?])\\s+").split(trimmed)
        var out = sentences.firstOrNull().orEmpty()
        // Very short openers such as "Read-only." only make sense with the next sentence.
        if (out.length < 24 && sentences.size > 1) out = out + " " + sentences[1]
        out = out.trim()
        if (out.length <= maxChars) return out
        val cut = out.take(maxChars).substringBeforeLast(' ', out.take(maxChars)).trimEnd()
        return "$cut…"
    }

    /** Keeps schema structure and constraints but drops every description below the tool root. */
    private fun compactSchema(schema: JSONObject): JSONObject {
        val out = JSONObject()
        out.put("type", schema.optString("type", "OBJECT"))
        schema.optJSONArray("required")?.let { out.put("required", it) }
        val props = schema.optJSONObject("properties")
        if (props != null) {
            val compactProps = JSONObject()
            val keys = props.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val prop = props.optJSONObject(key) ?: continue
                compactProps.put(key, compactProperty(prop))
            }
            out.put("properties", compactProps)
        }
        return out
    }

    private fun compactProperty(schema: JSONObject): JSONObject {
        val out = JSONObject()
        out.put("type", schema.optString("type", "STRING"))
        schema.optJSONArray("enum")?.let { out.put("enum", it) }
        for (bound in listOf("minimum", "maximum")) {
            if (schema.has(bound)) out.put(bound, schema.get(bound))
        }
        val items = schema.optJSONObject("items")
        if (items != null) out.put("items", compactProperty(items))
        val props = schema.optJSONObject("properties")
        if (props != null) {
            val compactProps = JSONObject()
            val keys = props.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val prop = props.optJSONObject(key) ?: continue
                compactProps.put(key, compactProperty(prop))
            }
            out.put("properties", compactProps)
        }
        schema.optJSONArray("required")?.let { out.put("required", it) }
        return out
    }

    private fun obj(vararg pairs: Pair<String, Any?>): JSONObject {
        val o = JSONObject()
        for ((k, v) in pairs) if (v != null) o.put(k, v)
        return o
    }

    private fun str(description: String, enum: List<String>? = null): JSONObject = JSONObject()
        .put("type", "STRING").put("description", description).also { o ->
            if (!enum.isNullOrEmpty()) o.put("enum", JSONArray(enum))
        }

    private fun int(description: String, minimum: Int? = null, maximum: Int? = null): JSONObject =
        JSONObject().put("type", "INTEGER").put("description", description).also { o ->
            if (minimum != null) o.put("minimum", minimum)
            if (maximum != null) o.put("maximum", maximum)
        }

    private fun num(description: String): JSONObject = JSONObject().put("type", "NUMBER").put("description", description)
    private fun bool(description: String): JSONObject = JSONObject().put("type", "BOOLEAN").put("description", description)

    private fun schema(properties: JSONObject, required: List<String> = emptyList()): JSONObject =
        JSONObject().put("type", "OBJECT").put("properties", properties).also { o ->
            if (required.isNotEmpty()) o.put("required", JSONArray(required))
        }

    private fun fn(name: String, description: String, parameters: JSONObject? = null): JSONObject =
        JSONObject().put("name", name).put("description", description).also { o ->
            if (parameters != null) o.put("parameters", parameters)
        }

    private fun readScreen(): JSONObject {
        val props = obj("include_ocr" to bool("Run on-device OCR on the latest frame and include OCR lines with normalized 0-1000 centers."))
        return fn(
            "read_screen",
            "Capture the current screen and return a fresh screenVersion, structured accessibility elements with ids, app/package, keyboard/dialog state, focused element and optional OCR lines. Call before acting on a new user request and whenever you need fresh ids or OCR.",
            schema(props),
        )
    }

    private fun inspectForm(): JSONObject {
        val props = obj(
            "include_values" to bool("Include the full existing value of non-sensitive, non-truncated fields. Default false; enable only when the user authorized reading the current answer."),
            "include_ocr" to bool("Run on-device OCR when the accessibility tree is sparse."),
        )
        return fn(
            "inspect_form",
            "Read-only. List visible form fields with current field ids, labels, sections, kinds, value length, limits, validation errors and statuses. Call before fill_field. Never submits the form and never echoes hidden values.",
            schema(props),
        )
    }

    private fun fillField(): JSONObject {
        val props = obj(
            "field_id" to str("Current field id from the latest inspect_form result, for example F2."),
            "form_version" to int("The formVersion returned by the latest inspect_form result. Stale versions are rejected."),
            "value" to str("Approved text to write (max 4000 characters). Never include passwords, PINs, OTPs or card details."),
            "value_ref" to str("Reference to a value the user already approved in this session. Use instead of value."),
            "max_words" to int("Optional word limit. Checked locally before writing; the text is never truncated.", 1, 4000),
            "max_chars" to int("Optional character limit. Checked locally before writing; the text is never truncated.", 1, 4000),
            "limit_mode" to str("Limit rule: at_most (default) or exactly.", listOf("at_most", "exactly")),
            "replace" to bool("Replace the existing field content. Default true; leave existing user entries intact unless replacement was requested."),
        )
        return fn(
            "fill_field",
            "Fill ONE current form field and verify its resulting value. If the field is not visible, the executor scrolls to locate it with a bounded loop guard. Dropdowns, searchable pickers, option menus, radio/checkbox groups and date pickers are opened, matched against visible options and verified automatically; ambiguous or missing options are reported, never guessed. Checkbox, radio and switch controls change only when the target state differs; consent and legal controls are refused. Never submits the form: a request to fill ends at review.",
            schema(props, listOf("field_id", "form_version")),
        )
    }

    private fun elementTap(name: String, description: String, longPress: Boolean): JSONObject {
        val props = obj(
            "element_id" to str("Element id from the latest screen observation, for example E4."),
            "screen_version" to int("The screenVersion that element_id belongs to. Stale versions are rejected safely."),
            "expect" to str("What visible change to verify after the action. Default change.", listOf("change", "keyboard", "dialog", "focus", "no_change")),
        )
        return fn(name, description, schema(props, listOf("element_id", "screen_version")))
    }

    private fun coordinateTap(): JSONObject {
        val props = obj(
            "x" to num("Horizontal screen coordinate on a 0..1000 grid."),
            "y" to num("Vertical screen coordinate on a 0..1000 grid."),
            "screen_version" to int("Optional screenVersion observed before tapping."),
            "expect" to str("What visible change to verify. Default change.", listOf("change", "keyboard", "dialog", "focus", "no_change")),
        )
        return fn(
            "tap_at",
            "Tap a normalized coordinate. Use only as a fallback for OCR/visual grounding when no accessibility element is available.",
            schema(props, listOf("x", "y")),
        )
    }

    private fun typeText(): JSONObject {
        val props = obj(
            "text" to str("Text to type (max 4000 characters). Never type passwords, PINs, OTPs or card details."),
            "element_id" to str("Optional editable element id. If provided and not focused, it is tapped first; screen_version is required."),
            "screen_version" to int("Required when element_id is provided."),
            "replace" to bool("Replace existing content in the focused field instead of inserting at the cursor."),
        )
        return fn(
            "type_text",
            "Type into the focused editable field, or focus element_id first. Sensitive fields are blocked. Review text before sending anything.",
            schema(props, listOf("text")),
        )
    }

    private fun pressKey(): JSONObject {
        val props = obj("key" to str("Key or navigation action.", listOf("back", "home", "recents", "enter", "tab", "delete", "backspace", "escape")))
        return fn("press_key", "Press a navigation or editor key (back, home, recents, enter, tab, delete, backspace, escape).", schema(props, listOf("key")))
    }

    private fun scroll(): JSONObject {
        val props = obj(
            "direction" to str("Direction to reveal more content. 'down' reveals content below (finger swipes up); 'up' reveals content above.", listOf("up", "down", "left", "right")),
            "element_id" to str("Optional scrollable element id from the latest observation. If omitted, scrolls at the screen center."),
            "screen_version" to int("Required when element_id is provided."),
        )
        return fn("scroll", "Scroll a list or page using the accessibility scroll action with a gesture fallback.", schema(props, listOf("direction")))
    }

    private fun swipe(): JSONObject {
        val props = obj(
            "from_x" to num("Start x on 0..1000."), "from_y" to num("Start y on 0..1000."),
            "to_x" to num("End x on 0..1000."), "to_y" to num("End y on 0..1000."),
            "duration_ms" to int("Gesture duration in ms (60..1500). Default 240.", 60, 1500),
            "screen_version" to int("Optional screenVersion observed before swiping."),
        )
        return fn("swipe", "Perform a finger drag between two normalized points. Use scroll for ordinary lists.", schema(props, listOf("from_x", "from_y", "to_x", "to_y")))
    }

    private fun openApp(): JSONObject {
        val props = obj("app" to str("Installed app label or package name."))
        return fn("open_app", "Launch an installed app by label or package name. Do not open Freeride itself during a session.", schema(props, listOf("app")))
    }

    private fun wait(): JSONObject {
        val props = obj("ms" to int("Maximum wait in milliseconds (50..5000). Returns early when a meaningful screen change is observed.", 50, 5000))
        return fn("wait", "Wait for loading or animations to finish, returning early on a screen change.", schema(props, listOf("ms")))
    }

    private fun showGuidance(): JSONObject {
        val pointsSchema = JSONObject().put("type", "ARRAY").put("description", "Optional guidance points on the 0..1000 grid. Two or more points draw an ink line.")
            .put("items", JSONObject().put("type", "OBJECT")
                .put("properties", obj("x" to num("0..1000"), "y" to num("0..1000")))
                .put("required", JSONArray(listOf("x", "y"))))
        val props = obj(
            "text" to str("Optional note/label to show to the user."),
            "points" to pointsSchema,
            "clear" to bool("Clear existing guidance marks."),
            "color" to str("Ink color, e.g. blue, yellow or #ff8844."),
            "shape" to str("Freehand uses ordered points. For ellipse, rectangle, star or parachute give two opposite corners. For arrow give tail and tip.", listOf("freehand", "ellipse", "rectangle", "arrow", "star", "parachute")),
        )
        return fn("show_guidance", "Show non-interactive visual guidance to the user (caption, label or ink line). Does not touch apps.", schema(props))
    }

    private fun pointsArray(description: String): JSONObject = JSONObject()
        .put("type", "ARRAY")
        .put("description", description)
        .put("items", schema(obj(
            "x" to num("Horizontal position on the 0..1000 grid."),
            "y" to num("Vertical position on the 0..1000 grid."),
        ), listOf("x", "y")))

    private fun annotationRect(): JSONObject = schema(obj(
        "x" to num("Left edge on the 0..1000 grid."),
        "y" to num("Top edge on the 0..1000 grid."),
        "width" to num("Width on the 0..1000 grid."),
        "height" to num("Height on the 0..1000 grid."),
    ), listOf("x", "y", "width", "height"))

    private fun annotateElement(): JSONObject {
        val props = obj(
            "element_id" to str("Element id from the latest screen observation, for example E4. Preferred."),
            "target_label" to str("Exact visible label to match when no element id is available. Must match exactly one visible element."),
            "screen_version" to int("screenVersion that element_id or target_label belongs to. Stale versions are rejected."),
            "rect" to annotationRect(),
            "shape" to str("Annotation shape.", listOf("circle", "oval", "box", "underline", "highlight", "arrow", "label", "callout")),
            "text" to str("Short label or callout text (max 120 characters). Never include passwords, codes or private content."),
            "color" to str("Colour name (blue, cyan, green, yellow, orange, red, white) or #RRGGBB."),
            "stroke_width" to num("Optional stroke width 0.5..30."),
            "auto" to bool("True for a subtle, short-lived automatic annotation used occasionally when it clearly helps. Skipped when automatic annotations are disabled or the target is uncertain."),
            "keep" to bool("Keep until cleared instead of auto-expiring."),
            "duration_ms" to int("Optional visible duration in ms (500..120000). Automatic annotations stay short.", 500, 120000),
        )
        return fn(
            "annotate_element",
            "Draw an annotation on Freeride's overlay over a visible screen element: circle, oval, box, underline, highlight, arrow, label or callout. Use accessibility element_id with the latest screen_version when possible; target_label when the id is unavailable; rect only as a visual fallback. Automatic annotations must be occasional, short and skipped if uncertain.",
            schema(props),
        )
    }

    private fun drawShape(): JSONObject {
        val props = obj(
            "shape" to str("Shape type. circle/oval/rounded_rect/rect/highlight need two opposite corners. arrow/line/underline need two points (tail and tip, or start and end). curve/freehand need ordered points. label needs one point and text. callout needs one point, optional target point and text. step needs one point (numbered in order). path uses svg_path.", listOf("circle", "oval", "rounded_rect", "rect", "arrow", "line", "curve", "underline", "highlight", "freehand", "label", "callout", "step", "path")),
            "points" to pointsArray("Ordered points on the 0..1000 grid (max 200)."),
            "svg_path" to str("SVG path data for shape=path. Supported commands: M L H V C S Q T Z (absolute or relative). Coordinates use the 0..1000 grid; arcs are rejected."),
            "text" to str("Short label text (max 120 characters). Never include private content."),
            "color" to str("Colour name or #RRGGBB."),
            "stroke_width" to num("Stroke width 0.5..30."),
            "delay_ms" to int("Optional animation start delay in ms (0..10000).", 0, 10000),
            "animation_ms" to int("Optional stroke animation duration in ms (100..4000).", 100, 4000),
            "duration_ms" to int("Optional visible duration before auto-removal (500..120000). Standalone drawings stay until cleared when keep is true.", 500, 120000),
            "keep" to bool("Keep the drawing until it is cleared or the session ends. Default true."),
        )
        return fn(
            "draw_shape",
            "Draw one standalone shape, path, arrow, label, callout, highlight or numbered step on Freeride's overlay (never inside another app's canvas). The drawing is validated and animated before it appears. Use draw_diagram for multi-part artwork.",
            schema(props, listOf("shape")),
        )
    }

    private fun drawDiagram(): JSONObject {
        val elementSchema = schema(obj(
            "shape" to str("Shape type (same values as draw_shape)."),
            "points" to pointsArray("Points on the 0..1000 grid."),
            "svg_path" to str("Validated SVG path data for shape=path."),
            "text" to str("Short label or callout text."),
            "color" to str("Optional colour name or #RRGGBB."),
            "stroke_width" to num("Optional stroke width 0.5..30."),
            "delay_ms" to int("Optional start delay in ms (0..10000).", 0, 10000),
            "animation_ms" to int("Optional stroke animation duration in ms (100..4000).", 100, 4000),
        ), listOf("shape"))
        val props = obj(
            "elements" to JSONObject().put("type", "ARRAY")
                .put("description", "Ordered drawing plan (1..64 elements) of shapes, paths, text, colours and delays. Rendered in stages.")
                .put("items", elementSchema),
            "color" to str("Default colour for elements without one."),
            "stroke_width" to num("Default stroke width 0.5..30."),
            "duration_ms" to int("Optional visible duration before auto-removal (500..120000). Default persistent.", 500, 120000),
            "keep" to bool("Keep until cleared. Default true."),
        )
        return fn(
            "draw_diagram",
            "Draw a multi-part drawing, flowchart, labelled diagram, house or simple character as a structured plan of shapes, paths, text, colours and order. The plan is validated and rendered in stages. Complex artwork may not be exact: report uncertainty honestly instead of claiming accuracy.",
            schema(props, listOf("elements")),
        )
    }

    private fun styleDrawing(): JSONObject {
        val props = obj(
            "target" to str("Drawing id (for example d2), last, all, or a shape kind such as arrow, circle, label, highlight. Default last."),
            "color" to str("New colour name or #RRGGBB."),
            "stroke_width" to num("New stroke width 0.5..30."),
            "animation_speed" to num("Animation speed multiplier 0.25..3."),
            "duration_ms" to int("Visible duration before auto-removal (500..120000).", 500, 120000),
        )
        return fn("style_drawing", "Change colour, stroke width, animation speed or visibility duration of existing drawing(s), for example 'make it blue'.", schema(props))
    }

    private fun transformDrawing(): JSONObject {
        val props = obj(
            "target" to str("Drawing id, last, all, or a shape kind. Default last."),
            "move" to str("Quick move or scale: left, right, up, down, bigger or smaller.", listOf("left", "right", "up", "down", "bigger", "smaller")),
            "dx" to num("Horizontal offset on the 0..1000 grid (-1000..1000). Negative moves left."),
            "dy" to num("Vertical offset on the 0..1000 grid (-1000..1000). Negative moves up."),
            "scale" to num("Uniform scale multiplier 0.2..4."),
            "width_scale" to num("Horizontal scale multiplier 0.2..4."),
            "height_scale" to num("Vertical scale multiplier 0.2..4."),
        )
        return fn("transform_drawing", "Move or resize an existing standalone drawing or annotation by voice, for example 'move it to the left' or 'make it bigger'.", schema(props))
    }

    private fun removeDrawing(): JSONObject {
        val props = obj(
            "target" to str("Required. Drawing id, last, all, or a shape kind such as arrow, circle, label, callout, highlight."),
        )
        return fn("remove_drawing", "Remove one drawing or all drawings of a shape kind, for example 'remove that arrow'.", schema(props, listOf("target")))
    }

    private fun clearDrawings(): JSONObject = fn(
        "clear_drawings",
        "Remove every drawing and annotation from Freeride's overlay, for example 'clear everything'.",
        schema(obj()),
    )

    private fun keepDrawing(): JSONObject {
        val props = obj("target" to str("Drawing id, last, all, or a shape kind. Default last."))
        return fn("keep_drawing", "Keep a drawing visible until it is cleared explicitly, for example 'keep this drawing'.", schema(props))
    }

    private fun setPlan(): JSONObject {
        val stepsSchema = JSONObject().put("type", "ARRAY").put("description", "2 to 8 short steps for the progress display.")
            .put("items", JSONObject().put("type", "STRING"))
        val props = obj(
            "steps" to stepsSchema,
            "active_step" to int("Optional 1-based index of the current step.", 1, 8),
        )
        return fn(
            "set_plan",
            "Publish or update a short local plan shown in the progress UI. For multi-step tasks call before acting and again when moving to a different step.",
            schema(props, listOf("steps")),
        )
    }

    private fun searchMemory(): JSONObject {
        val props = obj(
            "query" to str("Short keyword if fields unknown."),
            "requested_fields" to JSONObject().put("type", "ARRAY").put("description", "Exact dot-path keys needed.")
                .put("items", JSONObject().put("type", "STRING")),
            "purpose" to str("Why the user's task requires them."),
            "local_only" to bool("Return value_ref for fill_field instead of raw values."),
        )
        return fn(
            "search_memory",
            "On-demand lookup of required personal facts only. Do not call unless the task cannot be completed without stored info.",
            schema(props, listOf("purpose")),
        )
    }

    private fun saveMemory(): JSONObject {
        val props = obj("key" to str("Dot-path key."), "value" to str("Value to store."))
        return fn("save_memory", "Save a personal fact requested by the user. Never store secrets.", schema(props, listOf("key", "value")))
    }

    private fun updateMemory(): JSONObject {
        val props = obj("key" to str("Existing dot-path key."), "value" to str("New value."))
        return fn("update_memory", "Update an existing memory fact when the user asks.", schema(props, listOf("key", "value")))
    }

    private fun forgetMemory(): JSONObject {
        val props = obj("key" to str("Dot-path key to delete."))
        return fn("forget_memory", "Delete a stored memory fact when the user asks.", schema(props, listOf("key")))
    }

    private fun delegateReasoning(): JSONObject {
        val props = obj(
            "task" to str("Self-contained question or sub-task for the text-only helper, with all details it needs because it cannot see the screen or conversation."),
            "mode" to str("answer (default) for questions and explanations; plan for ordered steps; decide for choosing between options; check for finding mistakes or missing details.", listOf("answer", "plan", "decide", "check")),
            "include_screen" to bool("Include a redacted text summary of the current screen (never an image). Default true."),
            "context" to str("Optional extra details or constraints the helper needs (max 900 chars). Never include passwords, PINs, OTPs or card secrets."),
        )
        return fn(
            DELEGATE_REASONING,
            "Ask a free text-only reasoning helper for advice or a plan when a task needs hard reasoning, planning, arithmetic, careful checking or summarising details already on screen. It sees only a redacted text summary (no image), cannot touch the phone and returns advice text only. You still speak the answer and call all phone tools yourself. Do not use it for simple commands, UI actions or facts already visible. If it returns ok=false (timeout, quota_exhausted, unavailable or cancelled_by_user), continue yourself or answer briefly without mentioning internal limits.",
            schema(props, listOf("task")),
        )
    }

    private fun finishTask(): JSONObject {
        val props = obj("summary" to str("Concise final result or reason the task could not continue."))
        return fn(
            "finish_task",
            "Call when the task is complete or cannot proceed. Include the final answer in summary and also speak it to the user.",
            schema(props, listOf("summary")),
        )
    }
}
