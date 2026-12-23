package inc.`fun`.joyride.agent.engine

import inc.`fun`.joyride.draw.DrawPoint
import inc.`fun`.joyride.draw.NormalizedRect
import org.json.JSONArray
import org.json.JSONObject

/** Screen rectangle in physical display pixels (Android accessibility bounds). */
data class IntRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val isEmpty: Boolean get() = width <= 0 || height <= 0

    fun intersect(other: IntRect): IntRect = IntRect(
        maxOf(left, other.left), maxOf(top, other.top),
        minOf(right, other.right), minOf(bottom, other.bottom),
    )

    fun contains(x: Int, y: Int): Boolean = x in left until right && y in top until bottom

    fun toJson(): JSONArray = JSONArray().put(left).put(top).put(right).put(bottom)
}

/** One OCR word with normalized 0..1000 bounds, optional pixel bounds and corners. */
data class OcrWord(
    val text: String,
    val rect: NormalizedRect,
    val confidence: Float = 0f,
    val frameRect: IntRect? = null,
    val cornerPoints: List<DrawPoint> = emptyList(),
)

/** One OCR text block with its normalized and pixel bounds and lines. */
data class OcrBlock(
    val index: Int,
    val text: String,
    val rect: NormalizedRect,
    val frameRect: IntRect? = null,
    val lines: List<OcrLine> = emptyList(),
)

/** An OCR line located by its center on a 0..1000 normalized screen grid. */
data class OcrLine(
    val text: String,
    val x: Int,
    val y: Int,
    val confidence: Float = 0f,
    val rect: NormalizedRect? = null,
    val words: List<OcrWord> = emptyList(),
    val frameRect: IntRect? = null,
    val cornerPoints: List<DrawPoint> = emptyList(),
    val blockIndex: Int = -1,
    val lineIndex: Int = -1,
) {
    fun toJson(): JSONObject = JSONObject().put("text", text.take(160)).put("x", x).put("y", y)
}

/**
 * One normalized accessibility element. Element ids are scoped to a single [ScreenSnapshot]:
 * they are never reused across a screen version, so a stale id is rejected instead of
 * silently resolving to a different widget.
 */
data class UiElement(
    val id: String,
    var parentId: String? = null,
    val role: String,
    val text: String = "",
    val description: String = "",
    val hint: String = "",
    val stateDescription: String = "",
    val resourceId: String = "",
    val className: String = "",
    val packageName: String = "",
    val windowId: Int = 0,
    val bounds: IntRect,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val editable: Boolean = false,
    val focusable: Boolean = false,
    val focused: Boolean = false,
    val scrollable: Boolean = false,
    val selected: Boolean = false,
    val checked: Boolean = false,
    val enabled: Boolean = true,
    val sensitive: Boolean = false,
    val actions: List<Int> = emptyList(),
    val depth: Int = 0,
    val scrollableAncestorId: String? = null,
    // Optional accessibility metadata. Unknown values keep their defaults.
    /** For a text label node: resource id of the control this label explicitly belongs to. */
    val labelFor: String = "",
    /** For a field node: resource id of its explicit label (labeledBy). */
    val labeledBy: String = "",
    val inputType: Int = 0,
    val maxLength: Int = -1,
    val errorText: String = "",
    val invalid: Boolean = false,
    val showingHint: Boolean = false,
    val required: Boolean = false,
    val selectedText: String = "",
    /** Full length of the editable value, even when the preview is truncated. */
    val valueLength: Int = 0,
    val valueTruncated: Boolean = false,
    /** PIN-family label detected at capture time; the value is redacted. */
    val pinFamily: Boolean = false,
) {
    /** Human readable primary label; never contains password field contents. */
    val label: String
        get() = when {
            description.isNotBlank() -> description
            editable && hint.isNotBlank() -> hint
            editable && stateDescription.isNotBlank() -> stateDescription
            text.isNotBlank() -> text
            hint.isNotBlank() -> hint
            stateDescription.isNotBlank() -> stateDescription
            else -> ""
        }

    /** Current editable value preview; sensitive values are never stored here. */
    val value: String get() = if (editable && !sensitive) text else ""

    /** True when the snapshot knows the complete editable value (not truncated, not redacted). */
    val valueKnown: Boolean get() = editable && !sensitive && !valueTruncated

    val interactive: Boolean get() = clickable || longClickable || editable || scrollable
    val resourceShort: String
        get() = resourceId.substringAfterLast('/').takeIf { it.isNotBlank() && it != resourceId } ?: resourceId

    fun matchesRole(value: String): Boolean {
        val wanted = value.lowercase()
        if (role.equals(wanted, true)) return true
        return when (wanted) {
            "field", "input", "edittext" -> editable
            "icon_button", "imagebutton" -> role == "button" && className.contains("Image", ignoreCase = true)
            "toggle" -> role == "switch" || role == "checkbox"
            else -> false
        }
    }

    fun toJson(includeBounds: Boolean = interactive, includeClassName: Boolean = false): JSONObject {
        val o = JSONObject().put("id", id).put("role", role)
        if (label.isNotBlank()) o.put("label", label.take(160))
        if (!editable && text.isNotBlank() && text != label) o.put("text", text.take(160))
        if (editable && !sensitive && text.isNotBlank()) {
            o.put("value", text.take(120))
            if (valueTruncated || text.length > 120) o.put("valueTruncated", true)
        }
        if (editable && !sensitive && text.isEmpty() && valueLength == 0) o.put("empty", true)
        if (description.isNotBlank() && !editable) o.put("description", description.take(160))
        if (hint.isNotBlank()) o.put("hint", hint.take(120))
        if (stateDescription.isNotBlank()) o.put("state", stateDescription.take(120))
        if (resourceShort.isNotBlank()) o.put("resId", resourceShort.take(80))
        if (sensitive) o.put("sensitive", true)
        if (invalid) o.put("invalid", true)
        if (errorText.isNotBlank()) o.put("error", errorText.take(80))
        if (maxLength > 0) o.put("maxLength", maxLength)
        if (required) o.put("required", true)
        if (showingHint) o.put("showingHint", true)
        if (selectedText.isNotBlank()) o.put("selectedOption", selectedText.take(60))
        if (clickable) o.put("clickable", true)
        if (longClickable) o.put("longClickable", true)
        if (editable) o.put("editable", true)
        if (scrollable) o.put("scrollable", true)
        if (focused) o.put("focused", true)
        if (checked) o.put("checked", true)
        if (selected) o.put("selected", true)
        if (!enabled) o.put("disabled", true)
        if (includeBounds && !bounds.isEmpty) o.put("bounds", bounds.toJson())
        if (includeClassName && className.isNotBlank()) o.put("class", className.substringAfterLast('.'))
        return o
    }

    /** Key used to coalesce duplicate accessibility nodes across overlapping windows. */
    fun dedupKey(): String = listOf(
        role, text, description, hint, resourceShort, bounds.left.toString(), bounds.top.toString(),
        bounds.right.toString(), bounds.bottom.toString(), clickable.toString(), editable.toString(),
    ).joinToString("|")

    fun signaturePart(): String = buildString {
        append(role).append('|').append(text).append('|').append(description).append('|')
        append(hint).append('|').append(resourceShort).append('|').append(bounds.left).append(',')
        append(bounds.top).append(',').append(bounds.right).append(',').append(bounds.bottom).append('|')
        append(if (clickable) '1' else '0').append(if (editable) '1' else '0')
        append(if (focused) '1' else '0').append(if (checked) '1' else '0')
        append(if (selected) '1' else '0').append(if (enabled) '1' else '0')
        append(if (scrollable) '1' else '0').append(if (sensitive) '1' else '0')
        append(if (invalid) '1' else '0').append('|').append(errorText.take(60)).append('|')
        append(maxLength).append('|').append(if (required) '1' else '0')
        append('|').append(selectedText.take(40))
    }
}

/** Immutable observation of the phone UI at one screen version. */
data class ScreenSnapshot(
    val version: Int = 0,
    val sequence: Long = 0,
    val capturedAtMs: Long = 0,
    val packageName: String = "",
    val appLabel: String = "",
    val windowTitle: String = "",
    val keyboardVisible: Boolean = false,
    val keyboardTop: Int = 0,
    val dialogVisible: Boolean = false,
    val permissionDialog: Boolean = false,
    val screenWidth: Int = 0,
    val screenHeight: Int = 0,
    val focusedElementId: String? = null,
    val focusedEditableId: String? = null,
    val elements: List<UiElement> = emptyList(),
    val ocrLines: List<OcrLine> = emptyList(),
    val signature: Long = 0,
    val frameId: String = "",
    val ocrBlocks: List<OcrBlock> = emptyList(),
) {
    val ocrText: String get() = ocrLines.joinToString("\n") { it.text }

    fun element(id: String?): UiElement? = if (id.isNullOrBlank()) null else elements.firstOrNull { it.id == id }

    val interactiveCount: Int get() = elements.count { it.interactive }

    /** Compact structured state for the model. Bounded in size on purpose. */
    fun briefJson(includeElements: Boolean = true, maxElements: Int = 24, appHints: String? = null): JSONObject {
        val o = JSONObject()
            .put("screenVersion", version)
            .put("package", packageName)
            .put("screen", JSONObject().put("width", screenWidth).put("height", screenHeight))
            .put("keyboard", keyboardVisible)
            .put("dialog", dialogVisible)
            .put("elementCount", elements.size)
        if (appLabel.isNotBlank()) o.put("app", appLabel)
        if (windowTitle.isNotBlank()) o.put("window", windowTitle.take(80))
        if (permissionDialog) o.put("permissionDialog", true)
        if (keyboardTop > 0) o.put("keyboardTop", keyboardTop)
        element(focusedElementId)?.let { f ->
            o.put("focusedElement", JSONObject().put("id", f.id).put("role", f.role)
                .put("label", f.label.take(80)).put("editable", f.editable))
        }
        if (includeElements) {
            val list = prioritizedElements(maxElements)
            val arr = JSONArray()
            for (e in list) arr.put(e.toJson(includeBounds = e.interactive))
            o.put("elements", arr)
            if (elements.size > list.size) o.put("elementsTruncated", elements.size - list.size)
        }
        if (ocrLines.isNotEmpty()) {
            val arr = JSONArray()
            for (line in ocrLines.take(20)) arr.put(line.toJson())
            o.put("ocr", arr)
            if (ocrLines.size > 20) o.put("ocrTruncated", ocrLines.size - 20)
        }
        if (!appHints.isNullOrBlank()) o.put("appHints", appHints.take(500))
        return o
    }

    /** Elements ordered for model attention: focused/editable, interactive, then readable text. */
    fun prioritizedElements(limit: Int): List<UiElement> {
        if (elements.size <= limit) return elements
        val indexed = elements.withIndex()
        val sorted = indexed.sortedWith(
            compareByDescending<IndexedValue<UiElement>> { it.value.id == focusedEditableId || it.value.id == focusedElementId }
                .thenByDescending { it.value.interactive }
                .thenByDescending { it.value.enabled }
                .thenBy { it.value.depth }
        )
        // Preserve original reading order in the output so coordinates make spatial sense.
        return sorted.take(limit).sortedBy { it.index }.map { it.value }
    }

    fun promptText(maxElements: Int = 32, appHints: String? = null): String {
        val sb = StringBuilder()
        sb.append("screenVersion=").append(version)
        sb.append(" package=").append(packageName.ifBlank { "unknown" })
        if (appLabel.isNotBlank()) sb.append(" app=").append(appLabel)
        if (windowTitle.isNotBlank()) sb.append(" window=").append(windowTitle.take(80))
        sb.append(" keyboard=").append(keyboardVisible)
        sb.append(" dialog=").append(dialogVisible)
        if (permissionDialog) sb.append(" permissionDialog=true")
        sb.append(" screen=").append(screenWidth).append('x').append(screenHeight)
        sb.append('\n')
        val focused = element(focusedElementId)
        if (focused != null) {
            sb.append("focused=").append(focused.id).append(' ').append(focused.role).append(" \"")
                .append(focused.label.take(60)).append("\" editable=").append(focused.editable).append('\n')
        }
        for (e in prioritizedElements(maxElements)) {
            sb.append(e.id).append(' ').append(e.role)
            if (e.label.isNotBlank()) sb.append(" \"").append(e.label.take(90)).append('"')
            if (e.editable) sb.append(" [editable")
            else sb.append(if (e.interactive) " [" else "")
            val flags = ArrayList<String>(3)
            if (e.editable && !e.sensitive && e.text.isNotBlank()) {
                flags += "value=\"" + e.text.take(60) + "\""
                if (e.valueTruncated || e.text.length > 60) flags += "valueTruncated"
            }
            if (e.editable && !e.sensitive && e.text.isEmpty() && e.valueLength == 0) flags += "empty"
            if (e.sensitive) flags += "sensitive/redacted"
            if (e.invalid) flags += "invalid"
            if (e.errorText.isNotBlank()) flags += "error=\"" + e.errorText.take(40) + "\""
            if (e.maxLength > 0) flags += "maxLength=" + e.maxLength
            if (e.required) flags += "required"
            if (e.hint.isNotBlank() && e.hint != e.label) flags += "hint=\"" + e.hint.take(40) + "\""
            if (e.resourceShort.isNotBlank()) flags += "res=" + e.resourceShort.take(40)
            if (e.checked) flags += "checked"
            if (e.selected) flags += "selected"
            if (e.scrollable) flags += "scrollable"
            if (e.focused) flags += "focused"
            if (!e.enabled) flags += "disabled"
            if (e.scrollableAncestorId != null) flags += "inScroll=" + e.scrollableAncestorId
            if (!e.bounds.isEmpty && e.interactive) {
                flags += "bounds=" + e.bounds.left + "," + e.bounds.top + "," + e.bounds.right + "," + e.bounds.bottom
            }
            if (flags.isNotEmpty()) sb.append(flags.joinToString(" "))
            if (e.interactive) sb.append(']')
            sb.append('\n')
        }
        if (ocrLines.isNotEmpty()) {
            sb.append("OCR lines (center x,y on 0-1000 grid):\n")
            for (line in ocrLines.take(20)) {
                sb.append("  (").append(line.x).append(',').append(line.y).append(") \"")
                    .append(line.text.take(120)).append("\"\n")
            }
        }
        if (!appHints.isNullOrBlank()) sb.append("App hints: ").append(appHints.take(400)).append('\n')
        return sb.toString().trimEnd()
    }

    companion object {
        fun fnv1a64(text: String): Long {
            var hash = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
            for (ch in text) {
                hash = hash xor (ch.code.toLong() and 0xff)
                hash *= 0x100000001b3L
            }
            return hash
        }
    }
}

/** Structured result of one executed action; also the payload returned to the model. */
data class ActionResult(
    val success: Boolean,
    val action: String,
    val status: String,
    val message: String = "",
    val dispatched: Boolean = false,
    val screenChanged: Boolean = false,
    val verified: Boolean = false,
    val previousVersion: Int = 0,
    val newVersion: Int = 0,
    val durationMs: Long = 0,
    val verifyMs: Long = 0,
    val recoveryAttempts: Int = 0,
    val stale: Boolean = false,
    val interrupted: Boolean = false,
    val finish: Boolean = false,
    val hint: String = "",
    val ocrUsed: Boolean = false,
    val data: JSONObject? = null,
    /** True when a budget or hard stop means the model should stop and report. */
    val failure: Boolean = false,
)

/** Configurable task budgets replacing fixed global step caps. */
data class TaskBudget(
    val maxDurationMs: Long = 240_000L,
    val maxToolCalls: Int = 80,
    val maxMutations: Int = 60,
    val maxRecoveryAttempts: Int = 6,
    val maxConsecutiveFailures: Int = 4,
    val maxSameActionOnSameScreen: Int = 2,
) {
    companion object {
        fun ofSeconds(seconds: Int, calls: Int, recoveries: Int = 6): TaskBudget = TaskBudget(
            maxDurationMs = seconds.coerceIn(30, 900) * 1000L,
            maxToolCalls = calls.coerceIn(10, 300),
            maxMutations = calls.coerceIn(10, 300),
            maxRecoveryAttempts = recoveries.coerceIn(0, 30),
        )
    }
}
