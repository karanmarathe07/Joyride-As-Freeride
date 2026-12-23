package inc.`fun`.joyride.agent.engine

/**
 * Platform-neutral accessibility node used by [UiTreeBuilder]. Keeping this separate from
 * Android's AccessibilityNodeInfo lets the normalization rules run in plain JVM unit tests.
 */
data class RawNode(
    val sourceId: Int = 0,
    val windowId: Int = 0,
    val className: String = "",
    val packageName: String = "",
    val resourceId: String = "",
    val text: String = "",
    val description: String = "",
    val hint: String = "",
    val stateDescription: String = "",
    val bounds: IntRect = IntRect(0, 0, 0, 0),
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val editable: Boolean = false,
    val focusable: Boolean = false,
    val focused: Boolean = false,
    val scrollable: Boolean = false,
    val selected: Boolean = false,
    val checked: Boolean = false,
    val enabled: Boolean = true,
    val visible: Boolean = true,
    val password: Boolean = false,
    val actions: List<Int> = emptyList(),
    val labelForResource: String = "",
    val labeledByResource: String = "",
    val inputType: Int = 0,
    val maxLength: Int = -1,
    val errorText: String = "",
    val invalid: Boolean = false,
    val showingHint: Boolean = false,
    val selectedText: String = "",
    val children: List<RawNode> = emptyList(),
)

/**
 * Converts raw accessibility trees into a compact, coordinate-accurate element list.
 * Pure Kotlin: no Android dependencies, fully unit-testable.
 */
object UiTreeBuilder {
    data class Result(
        val elements: List<UiElement>,
        val signature: Long,
        val focusedElementId: String?,
        val focusedEditableId: String?,
        val sourceByElementId: Map<String, Int>,
    )

    const val MAX_DEPTH = 32
    const val MAX_CANDIDATES = 360
    private const val MAX_SOURCE_VISITS = 900

    private val whitespace = Regex("\\s+")

    /** Conservative check used both for redaction and for blocking automatic typing. */
    fun isSensitiveField(raw: RawNode): Boolean = SensitiveClassifier.classifyNode(
        label = raw.text,
        hint = raw.hint,
        resourceId = raw.resourceId,
        description = raw.description,
        password = raw.password || raw.className.contains("Password", ignoreCase = true),
        inputType = raw.inputType,
    ).sensitive

    fun clean(value: String): String = value.replace(whitespace, " ").trim()

    private fun roleFor(raw: RawNode): String {
        val cls = raw.className.lowercase()
        if (raw.editable) return "textbox"
        if (raw.scrollable && !raw.clickable && !raw.longClickable) return "scroll"
        return when {
            cls.contains("switch") || cls.contains("togglebutton") -> "switch"
            cls.contains("checkbox") -> "checkbox"
            cls.contains("radio") -> "radio"
            cls.contains("chip") -> "chip"
            cls.contains("tab") -> "tab"
            cls.contains("seekbar") || cls.contains("slider") -> "slider"
            cls.contains("spinner") || cls.contains("dropdown") -> "dropdown"
            cls.contains("imagebutton") || cls.contains("imageview") && (raw.clickable || raw.longClickable) ->
                "icon_button"
            cls.contains("button") -> "button"
            cls.contains("edittext") || cls.contains("autocompletetextview") -> "textbox"
            raw.clickable || raw.longClickable -> "button"
            else -> "view"
        }
    }

    private fun roleForText(raw: RawNode): String {
        val cls = raw.className.lowercase()
        return when {
            cls.contains("edittext") || cls.contains("autocompletetextview") -> "textbox"
            cls.contains("image") -> "image"
            cls.contains("webview") -> "webview"
            cls.contains("checkbox") -> "checkbox"
            cls.contains("switch") -> "switch"
            cls.contains("textview") -> "text"
            else -> "text"
        }
    }

    private fun descendantLabel(raw: RawNode, limit: Int = 3): String {
        val parts = ArrayList<String>()
        fun walk(node: RawNode, depth: Int) {
            if (parts.size >= limit || depth > 5) return
            for (field in listOf(node.description, node.text, node.hint)) {
                val v = clean(field)
                if (v.isNotEmpty() && v.length <= 100 && parts.none { it.equals(v, ignoreCase = true) }) {
                    parts += v
                    if (parts.size >= limit) return
                }
            }
            for (child in node.children) walk(child, depth + 1)
        }
        for (child in raw.children) walk(child, 0)
        return parts.joinToString(" | ").take(140)
    }

    private data class Candidate(val element: UiElement, val source: Int, val order: Int)

    fun build(
        packageName: String,
        windowTitle: String,
        roots: List<RawNode>,
        screenWidth: Int,
        screenHeight: Int,
        keyboardVisible: Boolean,
        dialogVisible: Boolean,
        permissionDialog: Boolean,
        maxElements: Int = 140,
    ): Result {
        val screen = IntRect(0, 0, screenWidth, screenHeight)
        val candidates = ArrayList<Candidate>(minOf(maxElements * 2, MAX_CANDIDATES))
        val seen = HashSet<String>()
        var visits = 0

        fun boundsFor(raw: RawNode): IntRect {
            val clipped = if (screenWidth > 0 && screenHeight > 0) raw.bounds.intersect(screen) else raw.bounds
            return if (clipped.isEmpty) raw.bounds else clipped
        }

        fun addCandidate(element: UiElement, sourceId: Int) {
            val order = candidates.size
            candidates += Candidate(element.copy(id = "T" + (order + 1)), sourceId, order)
        }

        fun visit(
            raw: RawNode,
            depth: Int,
            nearestParentId: String?,
            insideClickable: Boolean,
            scrollAncestorId: String?,
        ) {
            if (candidates.size >= MAX_CANDIDATES || depth > MAX_DEPTH || visits > MAX_SOURCE_VISITS) return
            visits++
            if (!raw.visible) return
            val bounds = boundsFor(raw)
            val sensitive = isSensitiveField(raw)
            val pinFamily = SensitiveClassifier.pinCandidate(
                SensitiveClassifier.haystack(raw.text, raw.hint, raw.resourceId, raw.description),
            ) != PinKind.NONE
            val interactive = raw.clickable || raw.longClickable || raw.editable || raw.scrollable
            val ownText = if (sensitive) "" else clean(raw.text)
            val ownDesc = clean(raw.description)
            val ownHint = clean(raw.hint)
            val ownState = clean(raw.stateDescription)

            if (interactive) {
                val role = roleFor(raw)
                val childLabel = if (raw.editable) "" else descendantLabel(raw)
                val labelText = when {
                    raw.editable -> ownText.take(300)
                    ownText.isNotBlank() -> ownText.take(300)
                    ownDesc.isBlank() && childLabel.isNotBlank() -> childLabel
                    else -> ""
                }
                val required = SensitiveClassifier.hasRequiredMarker("$ownHint $ownDesc $ownText") ||
                    SensitiveClassifier.hasRequiredMarker(raw.resourceId)
                val dedup = listOf(
                    role, labelText, ownDesc, ownHint, raw.resourceId.ifBlank { raw.resourceShort() },
                    bounds.left.toString(), bounds.top.toString(), bounds.right.toString(),
                    bounds.bottom.toString(), raw.editable.toString(),
                ).joinToString("|")
                if (bounds.width > 0 && bounds.height > 0 && seen.add(dedup)) {
                    val order = candidates.size
                    val tempId = "T" + (order + 1)
                    val element = UiElement(
                        id = tempId,
                        parentId = nearestParentId,
                        role = role,
                        text = labelText,
                        description = ownDesc,
                        hint = ownHint,
                        stateDescription = ownState,
                        resourceId = raw.resourceId,
                        className = raw.className,
                        packageName = raw.packageName,
                        windowId = raw.windowId,
                        bounds = bounds,
                        clickable = raw.clickable,
                        longClickable = raw.longClickable,
                        editable = raw.editable,
                        focusable = raw.focusable,
                        focused = raw.focused,
                        scrollable = raw.scrollable,
                        selected = raw.selected,
                        checked = raw.checked,
                        enabled = raw.enabled,
                        sensitive = sensitive && (raw.editable || raw.password),
                        actions = raw.actions,
                        depth = depth,
                        scrollableAncestorId = scrollAncestorId,
                        inputType = raw.inputType,
                        maxLength = raw.maxLength,
                        errorText = clean(raw.errorText).take(200),
                        invalid = raw.invalid,
                        showingHint = raw.showingHint,
                        required = required,
                        labeledBy = raw.labeledByResource,
                        selectedText = clean(raw.selectedText).take(80),
                        valueLength = if (sensitive) 0 else clean(raw.text).length,
                        valueTruncated = !sensitive && clean(raw.text).length > 300,
                        pinFamily = pinFamily,
                    )
                    addCandidate(element, raw.sourceId)
                    val childScroll = if (raw.scrollable) tempId else scrollAncestorId
                    val childInsideClickable = insideClickable || raw.clickable || raw.longClickable
                    for (child in raw.children) visit(child, depth + 1, tempId, childInsideClickable, childScroll)
                } else {
                    // Duplicate element (for example the same row surfaced twice in a list).
                    for (child in raw.children) visit(child, depth + 1, nearestParentId, insideClickable, scrollAncestorId)
                }
                return
            }

            // Non-interactive node: keep readable labels outside clickable containers.
            if (!insideClickable && !(sensitive && raw.password)) {
                val label = ownDesc.ifBlank { ownText }.ifBlank { ownHint }.ifBlank { ownState }
                if (label.isNotBlank() && label.length <= 300) {
                    val role = roleForText(raw)
                    val dedup = listOf(role, label, bounds.left, bounds.top, bounds.right, bounds.bottom).joinToString("|")
                    if (bounds.width > 0 && bounds.height > 0 && seen.add(dedup)) {
                        val order = candidates.size
                        val element = UiElement(
                            id = "T" + (order + 1),
                            parentId = nearestParentId,
                            role = role,
                            text = if (sensitive) "" else ownText.take(300),
                            description = ownDesc.take(300),
                            hint = ownHint,
                            stateDescription = ownState,
                            resourceId = raw.resourceId,
                            className = raw.className,
                            packageName = raw.packageName,
                            windowId = raw.windowId,
                            bounds = bounds,
                            focusable = raw.focusable,
                            focused = raw.focused,
                            selected = raw.selected,
                            checked = raw.checked,
                            enabled = raw.enabled,
                            sensitive = sensitive,
                            actions = raw.actions,
                            depth = depth,
                            scrollableAncestorId = scrollAncestorId,
                            labelFor = raw.labelForResource,
                            errorText = clean(raw.errorText).take(200),
                            invalid = raw.invalid,
                            maxLength = raw.maxLength,
                        )
                        addCandidate(element, raw.sourceId)
                    }
                }
            }
            for (child in raw.children) visit(child, depth + 1, nearestParentId, insideClickable, scrollAncestorId)
        }

        for (root in roots) visit(root, 0, null, false, null)

        val chosen: List<Candidate> = if (candidates.size <= maxElements) candidates else {
            candidates.sortedWith(
                compareByDescending<Candidate> { it.element.focused || it.element.editable }
                    .thenByDescending { it.element.interactive }
                    .thenByDescending { it.element.enabled }
                    .thenBy { it.order }
            ).take(maxElements).sortedBy { it.order }
        }
        val oldToNew = HashMap<String, String>()
        chosen.forEachIndexed { index, c -> oldToNew[c.element.id] = "E" + (index + 1) }
        val elements = chosen.mapIndexed { index, c ->
            c.element.copy(id = "E" + (index + 1), parentId = c.element.parentId?.let { oldToNew[it] })
        }
        val focusedElement = elements.firstOrNull { it.focused && it.enabled }
        val focusedEditable = elements.firstOrNull { it.editable && it.focused }
        val sourceMap = HashMap<String, Int>()
        chosen.forEachIndexed { index, c -> sourceMap["E" + (index + 1)] = c.source }
        val signature = computeSignature(packageName, windowTitle, keyboardVisible, dialogVisible, permissionDialog, elements)
        return Result(
            elements = elements,
            signature = signature,
            focusedElementId = focusedElement?.id,
            focusedEditableId = focusedEditable?.id,
            sourceByElementId = sourceMap,
        )
    }

    private fun RawNode.resourceShort(): String =
        resourceId.substringAfterLast('/').takeIf { it.isNotBlank() && it != resourceId } ?: resourceId

    fun computeSignature(
        packageName: String,
        windowTitle: String,
        keyboardVisible: Boolean,
        dialogVisible: Boolean,
        permissionDialog: Boolean,
        elements: List<UiElement>,
    ): Long {
        val sb = StringBuilder()
        sb.append(packageName).append('|').append(windowTitle).append('|')
        sb.append(if (keyboardVisible) 'K' else '-').append(if (dialogVisible) 'D' else '-')
        sb.append(if (permissionDialog) 'P' else '-').append('|')
        for (e in elements) sb.append(e.signaturePart()).append(';')
        return ScreenSnapshot.fnv1a64(sb.toString())
    }
}
