package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.accessibility.*
import android.view.inputmethod.EditorInfo
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.agent.AgentForeground
import inc.`fun`.joyride.wake.WakeEngine
import inc.`fun`.joyride.wake.WakeIsland

class SkydiveWindows : AccessibilityService() {
    companion object {
        var instance: SkydiveWindows? = null
            private set
    }
    override fun onServiceConnected() {
        instance = this
        MainActivity.update("")
        WakeEngine.syncIsland(this)
    }
    override fun onUnbind(intent: Intent): Boolean {
        dismissEndAlert()
        binding = null
        instance = null
        WakeIsland.release()
        AgentForeground.active?.end()
        MainActivity.update()
        return super.onUnbind(intent)
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        WakeEngine.syncIsland(this)
    }
    // The system also calls onInterrupt when another accessibility client (e.g. UiAutomation)
    // connects. Never end the user's session here; sessions end from Stop or screen sharing.
    override fun onInterrupt() = Unit
    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val active = AgentForeground.active ?: return
        // Touches on Joyride's own overlay/settings must not count as user interruptions.
        if (event.packageName?.toString() == packageName) return
        if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) active.onUserTouch()
        active.onAccessibilityEvent(event)
    }

    // The non-interactive pill outlives the foreground session.
    private var endAlert: View? = null

    internal fun dismissEndAlert() {
        val banner = endAlert ?: return
        endAlert = null
        if (banner.parent != null) getSystemService(WindowManager::class.java)?.removeViewImmediate(banner)
    }

    internal fun keepEndPill(pill: View, durationMs: Long) {
        dismissEndAlert()
        endAlert = pill
        pill.postDelayed({ if (endAlert === pill) dismissEndAlert() }, durationMs)
    }

    // Some editors offer an Android input connection without exposing a view tree.
    // A new input session retires old pictures, even for two fields in the same window.
    class Binding(val window: Int, val app: String) {
        fun matches(id: Int, pkg: String?, type: Int) =
            window == id && app.isNotBlank() && app == pkg &&
                type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT && !SkydiveEditor.sensitive(type)
    }
    private var binding: Binding? = null

    internal fun clearBinding() { binding = null }

    // API 33+ only: the framework never calls this below Android 13, so the keyboard-only
    // editor binding (target.input) simply stays unused on API 30-32.
    @SuppressLint("NewApi")
    override fun onCreateInputMethod() = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            val active = AgentForeground.active ?: return
            val window = windows.firstOrNull { it.isFocused }
            binding = if (window != null && window.isActive && attribute.packageName != null)
                Binding(window.id, attribute.packageName) else null
            active.observe()
        }
        override fun onFinishInput() {
            super.onFinishInput()
            binding = null
            AgentForeground.active?.observe()
        }
    }

    /** Text of visible nodes for text-only models. Password and sensitive fields are skipped. */
    fun snapshotText(limit: Int = 3500): String? {
        if (instance !== this || getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked) return null
        val root = windows.firstOrNull { it.isFocused }?.root ?: return null
        val out = StringBuilder()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || out.length >= limit || depth > 24) return
            if (!node.isVisibleToUser) return
            if (node.isPassword || SkydiveEditor.sensitive(node.inputType)) return
            val label = listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
                .map { it.trim() }.firstOrNull { it.isNotEmpty() }
            if (label != null && out.length + label.length < limit) {
                if (out.isNotEmpty()) out.append(" | ")
                out.append(label.take(160))
            }
            for (i in 0 until minOf(node.childCount, 80)) {
                if (out.length >= limit) break
                walk(node.getChild(i), depth + 1)
            }
        }
        walk(root, 0)
        return out.toString().ifBlank { null }
    }

    data class Target(val id: Int, val app: String, val keyboard: Int?, val editor: AccessibilityNodeInfo?,
                      val input: Binding? = null)
    @SuppressLint("NewApi") // inputMethod block is version-guarded below
    fun target(): Target? {
        if (instance !== this || getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked ||
            !getSystemService(PowerManager::class.java)!!.isInteractive) return null
        val all = windows
        val focused = all.firstOrNull { it.isFocused } ?: return null
        if (focused.displayId != 0) return null
        if (binding?.window != focused.id) binding = null
        val root = focused.root
        // A system window must identify itself through its tree, never a stale editor binding.
        if (focused.type != AccessibilityWindowInfo.TYPE_APPLICATION && root == null) return null
        val input = if (root == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val bound = binding ?: return null
            val ime = inputMethod ?: return null
            val info = ime.currentInputEditorInfo ?: return null
            if (!focused.isActive || !ime.currentInputStarted || ime.currentInputConnection == null ||
                !bound.matches(focused.id, info.packageName, info.inputType)) return null
            bound
        } else null
        val pkg = root?.packageName?.toString() ?: input?.app ?: return null
        if (pkg == packageName || !navigationAllowed(focused.type, pkg, root)) return null
        val field = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (field != null && (field.isPassword || SkydiveEditor.sensitive(field.inputType))) return null
        return Target(focused.id, pkg, all.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }?.id,
            field?.takeIf { it.isEditable }, input)
    }
}

// Match specific panel contents because System UI also owns confirmation dialogs.
private val systemPanelIds = listOf(
    "notification_stack_scroller", "qs_panel", "quick_settings_panel",
    "volume_panel_expand_view_contents"
)

private fun AccessibilityNodeInfo.isNavigationPanel(): Boolean {
    if (systemPanelIds.any { findAccessibilityNodeInfosByViewId("com.android.systemui:id/$it").isNotEmpty() })
        return true

    // Compose exposes VolumePanel on a virtual node that Android's ID search can miss.
    // Look only near the root so unrelated dialogs never require a full tree walk.
    val pending = ArrayDeque<AccessibilityNodeInfo>()
    pending.add(this)
    var remaining = 24
    while (pending.isNotEmpty()) {
        val node = pending.removeFirst()
        if (node.viewIdResourceName == "com.android.systemui:id/VolumePanel") return true
        for (i in 0 until minOf(node.childCount, remaining)) {
            remaining--
            node.getChild(i)?.let(pending::addLast)
        }
    }
    return false
}

internal fun navigationAllowed(type: Int, pkg: String, root: AccessibilityNodeInfo?): Boolean {
    if (type != AccessibilityWindowInfo.TYPE_APPLICATION && type != AccessibilityWindowInfo.TYPE_SYSTEM) return false
    return when (pkg) {
        "com.android.systemui" -> root?.isNavigationPanel() == true
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.packageinstaller", "com.google.android.packageinstaller" -> false
        else -> type == AccessibilityWindowInfo.TYPE_APPLICATION
    }
}
