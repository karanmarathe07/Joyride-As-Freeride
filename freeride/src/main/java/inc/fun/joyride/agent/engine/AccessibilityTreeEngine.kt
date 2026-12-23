package inc.`fun`.joyride.agent.engine

import android.app.KeyguardManager
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import inc.`fun`.joyride.skydive.SkydiveEditor
import inc.`fun`.joyride.skydive.SkydiveWindows

/** Snapshot plus the transient node lookup used by the executor for immediate actions. */
class CapturedScreen(
    val snapshot: ScreenSnapshot,
    val nodes: Map<String, AccessibilityNodeInfo>,
)

/** Captures the active windows through AccessibilityService and normalizes them. */
class AccessibilityTreeEngine {
    private class Budget(var nodes: Int = 560)

    private class Allocator {
        private var next = 1
        private val nodes = HashMap<Int, AccessibilityNodeInfo>()
        private val nextSource get() = nodes.size + 1
        fun add(node: AccessibilityNodeInfo): Int {
            val id = next++
            nodes[id] = node
            return id
        }
        fun node(id: Int): AccessibilityNodeInfo? = nodes[id]
    }

    fun capture(
        ax: SkydiveWindows,
        screenWidth: Int,
        screenHeight: Int,
        version: Int = 0,
        sequence: Long = 0,
    ): CapturedScreen {
        val locked = runCatching {
            ax.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        }.getOrDefault(false)
        if (locked) {
            return CapturedScreen(
                ScreenSnapshot(
                    version = version, sequence = sequence, capturedAtMs = System.currentTimeMillis(),
                    packageName = "lockscreen", windowTitle = "Lock screen", screenWidth = screenWidth,
                    screenHeight = screenHeight,
                ),
                emptyMap(),
            )
        }
        val windows: List<AccessibilityWindowInfo> = runCatching { ax.windows }.getOrNull().orEmpty()
        val externalWindows = windows.filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
        val imeWindow = externalWindows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val keyboardVisible = imeWindow != null
        val keyboardTop = imeWindow?.let { windowTop(it) }.orZeroIfKeyboardHidden(keyboardVisible)
        val focusedWindow = externalWindows.firstOrNull { it.isFocused } ?: externalWindows.firstOrNull { it.isActive }
        val focusedRoot = runCatching { focusedWindow?.root }.getOrNull()
        val focusedPackage = focusedRoot?.packageName?.toString().orEmpty()
        val ownPackage = ax.packageName
        val activePackage = focusedPackage.takeIf { it.isNotBlank() && it != ownPackage }
        val permissionFocused = activePackage != null && activePackage in PERMISSION_PACKAGES

        val selected = ArrayList<Pair<AccessibilityWindowInfo, AccessibilityNodeInfo>>()
        runCatching {
            val ordered = ArrayList<AccessibilityWindowInfo>()
            if (focusedWindow != null) ordered += focusedWindow
            for (w in externalWindows) if (w !== focusedWindow && w.isActive) ordered += w
            for (w in externalWindows) if (w !== focusedWindow && ordered.none { it === w }) ordered += w

            for (window in ordered) {
                if (selected.size >= 4) break
                if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                val root = runCatching { window.root }.getOrNull() ?: continue
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg == ownPackage || pkg == "com.android.systemui") continue
                if (permissionFocused) {
                    // Keep a permission dialog isolated from the activity behind it.
                    if (pkg in PERMISSION_PACKAGES && selected.size < 2) selected += window to root
                    continue
                }
                if (pkg in PERMISSION_PACKAGES) {
                    // A permission dialog can be a separate, non-focused window briefly.
                    if (selected.none { it.first.id == window.id }) selected += window to root
                    continue
                }
                val take = window.isFocused || (window.isActive && selected.isEmpty()) ||
                    (pkg == activePackage && selected.none { it.first.id == window.id } && window.type != AccessibilityWindowInfo.TYPE_SYSTEM)
                if (take) selected += window to root
            }
        }
        if (selected.isEmpty()) {
            // Fallback: focused root even if the window list was not readable.
            focusedRoot?.let { root ->
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg.isNotBlank() && pkg != ownPackage && pkg != "com.android.systemui") {
                    val win = focusedWindow
                    if (win != null) selected += win to root
                }
            }
        }

        val budget = Budget()
        val allocator = Allocator()
        val rawRoots = ArrayList<RawNode>()
        for ((window, root) in selected) {
            val pkg = root.packageName?.toString().orEmpty()
            val converted = convert(root, window.id, pkg, 0, budget, allocator) ?: continue
            rawRoots += converted
        }

        val packages = selected.mapNotNull { it.second.packageName?.toString() }
            .filter { it.isNotBlank() && it != ownPackage }.distinct()
        val permissionDialog = packages.any { it in PERMISSION_PACKAGES }
        val dialogVisible = permissionDialog || selected.size > 1
        val packageName = when {
            permissionDialog -> packages.firstOrNull { it in PERMISSION_PACKAGES }.orEmpty()
            activePackage != null && activePackage !in PERMISSION_PACKAGES -> activePackage
            else -> packages.firstOrNull { it !in PERMISSION_PACKAGES }.orEmpty().ifBlank { packages.firstOrNull().orEmpty() }
        }
        val appLabel = when {
            packageName.isBlank() -> ""
            permissionDialog -> "Permission controller"
            else -> AppKnowledge.labelFor(ax, packageName)
        }
        val windowTitle = runCatching { focusedWindow?.title?.toString().orEmpty() }.getOrDefault("")
            .ifBlank { if (permissionDialog) "Permission request" else "" }

        val built = UiTreeBuilder.build(
            packageName = packageName,
            windowTitle = windowTitle,
            roots = rawRoots,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            keyboardVisible = keyboardVisible,
            dialogVisible = dialogVisible,
            permissionDialog = permissionDialog,
        )
        val nodesById = HashMap<String, AccessibilityNodeInfo>()
        for ((id, source) in built.sourceByElementId) allocator.node(source)?.let { nodesById[id] = it }
        return CapturedScreen(
            ScreenSnapshot(
                version = version,
                sequence = sequence,
                capturedAtMs = System.currentTimeMillis(),
                packageName = packageName,
                appLabel = appLabel,
                windowTitle = windowTitle,
                keyboardVisible = keyboardVisible,
                keyboardTop = keyboardTop,
                dialogVisible = dialogVisible,
                permissionDialog = permissionDialog,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                focusedElementId = built.focusedElementId,
                focusedEditableId = built.focusedEditableId,
                elements = built.elements,
                signature = built.signature,
            ),
            nodesById,
        )
    }

    private fun Int?.orZeroIfKeyboardHidden(visible: Boolean): Int = if (visible) this ?: 0 else 0

    private fun windowTop(window: AccessibilityWindowInfo): Int = runCatching {
        val rect = Rect()
        window.getBoundsInScreen(rect)
        rect.top
    }.getOrDefault(0)

    private fun convert(
        node: AccessibilityNodeInfo,
        windowId: Int,
        windowPackage: String,
        depth: Int,
        budget: Budget,
        allocator: Allocator,
    ): RawNode? {
        if (budget.nodes <= 0 || depth > 30) return null
        val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
        if (!visible) return null
        budget.nodes--
        val sourceId = allocator.add(node)
        val className = runCatching { node.className?.toString().orEmpty() }.getOrDefault("")
        val packageName = runCatching { node.packageName?.toString().orEmpty() }.getOrDefault("").ifBlank { windowPackage }
        val bounds = runCatching {
            val r = Rect()
            node.getBoundsInScreen(r)
            IntRect(r.left, r.top, r.right, r.bottom)
        }.getOrDefault(IntRect(0, 0, 0, 0))
        val inputType = runCatching { node.inputType }.getOrDefault(0)
        val editable = runCatching { node.isEditable }.getOrDefault(false) ||
            className.contains("EditText", ignoreCase = true) || className.contains("AutoCompleteTextView", ignoreCase = true)
        val password = runCatching { node.isPassword }.getOrDefault(false) ||
            runCatching { SkydiveEditor.sensitive(inputType) }.getOrDefault(false)
        val text = runCatching { node.text?.toString().orEmpty() }.getOrDefault("")
        val description = runCatching { node.contentDescription?.toString().orEmpty() }.getOrDefault("")
        val hint = runCatching {
            if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString().orEmpty() else ""
        }.getOrDefault("")
        val state = runCatching {
            if (Build.VERSION.SDK_INT >= 30) node.stateDescription?.toString().orEmpty() else ""
        }.getOrDefault("")
        val inputTypeValue = runCatching { node.inputType }.getOrDefault(0)
        val maxLength = runCatching { node.maxTextLength }.getOrDefault(-1)
        val errorText = runCatching { node.error?.toString().orEmpty() }.getOrDefault("")
        val contentInvalid = runCatching { node.isContentInvalid }.getOrDefault(false)
        val showingHint = runCatching {
            if (Build.VERSION.SDK_INT >= 26) node.isShowingHintText else false
        }.getOrDefault(false)
        val labeledByResource = runCatching {
            node.labeledBy?.viewIdResourceName.orEmpty()
        }.getOrDefault("")
        val actions = runCatching { node.actionList.map { it.id }.take(16) }.getOrDefault(emptyList())
        val children = ArrayList<RawNode>()
        val count = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until minOf(count, 60)) {
            if (budget.nodes <= 0) break
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            val converted = convert(child, windowId, windowPackage, depth + 1, budget, allocator) ?: continue
            children += converted
        }
        return RawNode(
            sourceId = sourceId,
            windowId = windowId,
            className = className,
            packageName = packageName,
            resourceId = runCatching { node.viewIdResourceName.orEmpty() }.getOrDefault(""),
            text = text,
            description = description,
            hint = hint,
            stateDescription = state,
            bounds = bounds,
            clickable = runCatching { node.isClickable }.getOrDefault(false),
            longClickable = runCatching { node.isLongClickable }.getOrDefault(false),
            editable = editable,
            focusable = runCatching { node.isFocusable }.getOrDefault(false),
            focused = runCatching { node.isFocused }.getOrDefault(false),
            scrollable = runCatching { node.isScrollable }.getOrDefault(false),
            selected = runCatching { node.isSelected }.getOrDefault(false),
            checked = runCatching { node.isChecked }.getOrDefault(false),
            enabled = runCatching { node.isEnabled }.getOrDefault(true),
            visible = visible,
            password = password,
            actions = actions,
            labeledByResource = labeledByResource,
            inputType = inputTypeValue,
            maxLength = maxLength,
            errorText = errorText,
            invalid = contentInvalid,
            showingHint = showingHint,
            children = children,
        )
    }

    companion object {
        val PERMISSION_PACKAGES = setOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
        )
    }
}
