package inc.`fun`.joyride.agent.engine

import org.json.JSONArray
import org.json.JSONObject

/** Native function declarations shared by the Gemini Live setup message and protocol tests. */
object ToolCatalog {
    const val MODEL_DEFAULT = "gemini-3.1-flash-live-preview"

    val toolNames: List<String> = listOf(
        "read_screen", "tap_element", "long_press_element", "tap_at", "type_text", "press_key",
        "scroll", "swipe", "open_app", "wait", "show_guidance", "set_plan", "finish_task",
    )

    fun functionDeclarations(): JSONArray {
        val arr = JSONArray()
        arr.put(readScreen())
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
        arr.put(setPlan())
        arr.put(finishTask())
        return arr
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

    private fun finishTask(): JSONObject {
        val props = obj("summary" to str("Concise final result or reason the task could not continue."))
        return fn(
            "finish_task",
            "Call when the task is complete or cannot proceed. Include the final answer in summary and also speak it to the user.",
            schema(props, listOf("summary")),
        )
    }
}
