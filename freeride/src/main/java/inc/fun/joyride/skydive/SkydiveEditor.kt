package inc.`fun`.joyride.skydive

import android.annotation.SuppressLint
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import inc.`fun`.joyride.agent.engine.EditorReading
import inc.`fun`.joyride.agent.engine.SensitiveClassifier
import org.json.JSONObject

/** Commit one edit to the focused editor. Never use the clipboard or retry an uncertain edit. */
internal object SkydiveEditor {
    // password, visible password, web password, numeric password
    fun sensitive(type: Int): Boolean = SensitiveClassifier.isPasswordInputType(type)

    /** Local full reading of one editor node. Never stored in snapshots or sent to the model. */
    fun readNode(node: AccessibilityNodeInfo): EditorReading {
        val refreshed = runCatching { node.refresh() }.getOrDefault(false)
        if (!refreshed) return EditorReading(text = null, fieldPresent = false, focused = false)
        val focused = runCatching { node.isFocused }.getOrDefault(false)
        val secured = runCatching { node.isPassword || sensitive(node.inputType) }.getOrDefault(true)
        val showingHint = runCatching {
            Build.VERSION.SDK_INT >= 26 && node.isShowingHintText
        }.getOrDefault(false)
        val error = runCatching { node.error?.toString().orEmpty() }.getOrDefault("")
        val invalid = runCatching { node.isContentInvalid }.getOrDefault(false)
        if (secured) {
            return EditorReading(
                text = null, secured = true, fieldPresent = true, focused = focused,
                validationError = error, invalid = invalid,
            )
        }
        val raw = runCatching { node.text?.toString() }.getOrNull()
        val start = runCatching { node.textSelectionStart }.getOrDefault(-1)
        val end = runCatching { node.textSelectionEnd }.getOrDefault(-1)
        // A confirmed empty editor with cursor 0..0 can report null text; anything else with
        // null text is unreadable and must not be guessed from a snapshot.
        val text: String? = when {
            showingHint -> ""
            raw != null -> raw
            start == 0 && end == 0 -> ""
            else -> null
        }
        val selectionKnown = text != null && (showingHint || (start >= 0 && end >= start))
        return EditorReading(
            text = text,
            hintOnly = showingHint,
            selectionStart = if (showingHint) 0 else start,
            selectionEnd = if (showingHint) 0 else end,
            selectionKnown = selectionKnown,
            secured = false,
            fieldPresent = true,
            focused = focused,
            validationError = error,
            invalid = invalid,
        )
    }

    /** Local reading of the focused editor, used by the text postcondition loop. */
    fun readFocused(ax: SkydiveWindows): EditorReading {
        val target = runCatching { ax.target() }.getOrNull()
            ?: return EditorReading(text = null, fieldPresent = false, focused = false)
        if (target.input != null) {
            return EditorReading(
                text = null, imeOnly = true, selectionKnown = false, fieldPresent = true, focused = true,
            )
        }
        val node = runCatching { ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            ?: return EditorReading(text = null, fieldPresent = false, focused = false)
        if (node.windowId != target.id) return EditorReading(text = null, fieldPresent = false, focused = false)
        return readNode(node)
    }

    // A Tab may advance the form, but must never activate Send, Go, or Done.
    fun navigation(key: String, options: Int): Int? {
        val action = options and EditorInfo.IME_MASK_ACTION
        return when (key.lowercase()) {
            "tab" -> EditorInfo.IME_ACTION_NEXT.takeIf {
                action == it || options and EditorInfo.IME_FLAG_NAVIGATE_NEXT != 0
            }
            "enter", "return" -> action.takeIf {
                options and EditorInfo.IME_FLAG_NO_ENTER_ACTION == 0 &&
                    (it == EditorInfo.IME_ACTION_NEXT || it == EditorInfo.IME_ACTION_PREVIOUS)
            }
            else -> null
        }
    }

    // The IME-backed path needs API 33 (AccessibilityService.getInputMethod). On API 30-32 the
    // node ACTION_SET_TEXT / ACTION_SET_SELECTION fallbacks below are used instead.
    @SuppressLint("NewApi")
    fun apply(ax: SkydiveWindows, target: SkydiveWindows.Target, params: JSONObject, text: String?): Boolean {
        if (text != null && (text.isEmpty() || text.length > 8192)) return false
        // dispatch() just rechecked the window and binding against the picture.
        // A keyboard-only editor can accept text and explicit field navigation.
        // There is no node to verify a selection or infer the destination of a tap.
        if (target.input != null) {
            if (params.optBoolean("require_selection")) return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
            val ime = ax.inputMethod ?: return false
            val connection = ime.currentInputConnection ?: return false
            if (text != null) connection.commitText(text, 1, null)
            else {
                val info = ime.currentInputEditorInfo ?: return false
                val action = navigation(params.getString("key"), info.imeOptions) ?: return false
                connection.performEditorAction(action)
            }
            return true
        }
        val node = ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (!node.refresh() || node.windowId != target.id || !node.isEnabled || !node.isFocused ||
            !node.isEditable || node.isPassword || sensitive(node.inputType)) return false
        val ime = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) ax.inputMethod else null
        val info = ime?.currentInputEditorInfo
        if (info != null && (info.packageName != node.packageName?.toString() || sensitive(info.inputType))) return false
        val connection = if (info != null && ime.currentInputStarted) ime.currentInputConnection else null
        val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val start = minOf(node.textSelectionStart, node.textSelectionEnd)
        val end = maxOf(node.textSelectionStart, node.textSelectionEnd)
        if (params.optBoolean("require_selection")) {
            if (params.optBoolean("after_delete")) {
                if (existing.isNotEmpty()) return false
            } else if (existing.isEmpty() || start != 0 || end != existing.length) return false
        }
        // Only for a confirmed empty or hint-only field: abort if the field changed in between.
        if (text != null && params.optBoolean("replace_empty") && existing.isNotEmpty()) return false
        if (text != null) {
            if (connection != null) {
                connection.commitText(text, 1, null)
                return true
            }
            // Editors without an IME can still implement ACTION_SET_TEXT. Never
            // replace unknown or truncated content when selection isn't available.
            if (start < 0 || end > existing.length || (node.text == null && end != 0)) return false
            val result = existing.replaceRange(start, end, text)
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, result)
            })
            if (ok && end < existing.length) node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start + text.length)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, start + text.length)
            })
            return ok
        }
        val chord = params.getString("key")
        if (chord == "ctrl+a") {
            if (existing.isEmpty()) return false
            if (connection != null) { connection.performContextMenuAction(android.R.id.selectAll); return true }
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existing.length)
            })
        }
        if (connection == null || info == null) return false
        if (chord.equals("tab", ignoreCase = true)) {
            val action = navigation(chord, info.imeOptions) ?: return false
            connection.performEditorAction(action)
            return true
        }
        val key = chord.substringAfterLast('+').lowercase()
        val code = when (key) {
            "backspace" -> KeyEvent.KEYCODE_DEL
            "delete" -> KeyEvent.KEYCODE_FORWARD_DEL
            "left" -> KeyEvent.KEYCODE_DPAD_LEFT
            "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "up" -> KeyEvent.KEYCODE_DPAD_UP
            "down" -> KeyEvent.KEYCODE_DPAD_DOWN
            "home" -> KeyEvent.KEYCODE_MOVE_HOME
            "end" -> KeyEvent.KEYCODE_MOVE_END
            "enter", "return" -> {
                val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
                if (action in EditorInfo.IME_ACTION_GO..EditorInfo.IME_ACTION_PREVIOUS) {
                    connection.performEditorAction(action)
                    return true
                }
                KeyEvent.KEYCODE_ENTER
            }
            else -> {
                if (!chord.matches(Regex("[a-zA-Z0-9]"))) return false
                connection.commitText(chord, 1, null)
                return true
            }
        }
        val meta = (if ("ctrl+" in chord) KeyEvent.META_CTRL_ON else 0) or
            (if ("shift+" in chord) KeyEvent.META_SHIFT_ON else 0)
        val now = android.os.SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP))
            connection.sendKeyEvent(KeyEvent(now, now, action, code, 0, meta))
        return true
    }
}
