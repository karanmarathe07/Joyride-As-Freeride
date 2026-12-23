package inc.`fun`.joyride.agent.engine

/**
 * Scripted fake device used by the form flow integration tests. It models screen snapshots and
 * reacts to clicks, typing, scrolling and ticks exactly like the adapter in ActionExecutor calls
 * the flow engines, without Android.
 */
class FakeFormDevice(initial: ScreenSnapshot) : FormDeviceOps {
    private var version: Int = initial.version
    var state: ScreenState = wrap(withSignature(initial))
        private set

    val clicks = ArrayList<String>()
    val scrolls = ArrayList<String>()
    val typed = ArrayList<String>()
    var nowMs = 0L
    var interruptedFlag = false
    var onClick: (String) -> Boolean = { false }
    var onScroll: (String) -> Boolean = { false }
    var onType: (String) -> Boolean = { false }

    private fun wrap(snapshot: ScreenSnapshot): ScreenState = ScreenState(
        captured = CapturedScreen(snapshot, emptyMap()),
        frame = null,
        profileHints = "",
        capturedAtUptime = nowMs,
    )

    private fun withSignature(snapshot: ScreenSnapshot): ScreenSnapshot {
        val text = snapshot.packageName + "|" + snapshot.windowTitle + "|" +
            snapshot.keyboardVisible + "|" + snapshot.dialogVisible + "|" +
            snapshot.elements.joinToString(";") { it.signaturePart() }
        return snapshot.copy(signature = ScreenSnapshot.fnv1a64(text))
    }

    /** Publishes a new screen state; [bumpVersion] mirrors a real re-capture after a UI change. */
    fun publish(snapshot: ScreenSnapshot, bumpVersion: Boolean = true) {
        if (bumpVersion) version += 1
        state = wrap(withSignature(snapshot.copy(version = version)))
    }

    /** Publishes the same content without a version bump (for example after a text write). */
    fun updateState(snapshot: ScreenSnapshot) {
        state = wrap(withSignature(snapshot.copy(version = version)))
    }

    override suspend fun snapshot(): ScreenState = state

    override suspend fun capture(reason: String): ScreenState {
        nowMs += 10
        return state
    }

    override suspend fun click(elementId: String): Boolean {
        clicks += elementId
        return onClick(elementId)
    }

    override suspend fun typeIntoSearch(elementId: String, text: String): Boolean {
        typed += text
        return onType(text)
    }

    override suspend fun pressKey(key: String): Boolean = true

    override suspend fun scroll(direction: String, elementId: String?): Boolean {
        scrolls += direction
        return onScroll(direction)
    }

    override suspend fun awaitTick(ms: Long): Boolean {
        nowMs += ms.coerceAtLeast(1L)
        return false
    }

    override fun interrupted(): Boolean = interruptedFlag

    override fun now(): Long = nowMs
}

/** Snapshot builder helpers shared by the flow tests. */
object TestScreens {
    fun snap(
        elements: List<UiElement>,
        version: Int = 1,
        title: String = "Apply",
        packageName: String = "com.example.jobs",
        dialog: Boolean = false,
        keyboard: Boolean = false,
        keyboardTop: Int = 0,
        width: Int = 1080,
        height: Int = 2400,
        ocrLines: List<OcrLine> = emptyList(),
    ): ScreenSnapshot = ScreenSnapshot(
        version = version,
        packageName = packageName,
        appLabel = "Jobs",
        windowTitle = title,
        dialogVisible = dialog,
        keyboardVisible = keyboard,
        keyboardTop = keyboardTop,
        screenWidth = width,
        screenHeight = height,
        elements = elements,
        ocrLines = ocrLines,
    )

    fun label(id: String, text: String, top: Int, left: Int = 60, right: Int = 700): UiElement =
        UiElement(id = id, role = "text", text = text, bounds = IntRect(left, top, right, top + 40))

    fun textbox(
        id: String,
        hint: String,
        top: Int,
        value: String = "",
        resourceId: String = "com.example.jobs:id/et_$id",
        className: String = "android.widget.EditText",
        role: String = "textbox",
        clickable: Boolean = false,
        enabled: Boolean = true,
        sensitive: Boolean = false,
        maxLength: Int = -1,
        errorText: String = "",
        invalid: Boolean = false,
        inputType: Int = 1,
        topLeft: Int = 60,
        width: Int = 840,
    ): UiElement = UiElement(
        id = id,
        role = role,
        text = if (sensitive) "" else value,
        hint = hint,
        resourceId = resourceId,
        className = className,
        packageName = "com.example.jobs",
        bounds = IntRect(topLeft, top, topLeft + width, top + 100),
        clickable = clickable,
        editable = role == "textbox",
        enabled = enabled,
        sensitive = sensitive,
        inputType = inputType,
        maxLength = maxLength,
        errorText = errorText,
        invalid = invalid,
        valueLength = if (sensitive) 0 else value.length,
        valueTruncated = !sensitive && value.length > 300,
    )

    fun dropdown(
        id: String,
        label: String,
        top: Int,
        selected: String = "",
        resourceId: String = "com.example.jobs:id/sp_$id",
        className: String = "android.widget.Spinner",
        topLeft: Int = 60,
        width: Int = 840,
    ): UiElement = UiElement(
        id = id,
        role = "dropdown",
        text = if (selected.isBlank()) label else selected,
        description = label,
        hint = label,
        stateDescription = selected,
        resourceId = resourceId,
        className = className,
        packageName = "com.example.jobs",
        bounds = IntRect(topLeft, top, topLeft + width, top + 100),
        clickable = true,
        enabled = true,
    )

    fun option(id: String, text: String, top: Int, windowId: Int = 2, checked: Boolean = false, selected: Boolean = false): UiElement =
        UiElement(
            id = id,
            role = "button",
            text = text,
            description = text,
            packageName = "com.example.jobs",
            windowId = windowId,
            bounds = IntRect(60, top, 900, top + 90),
            clickable = true,
            checked = checked,
            selected = selected,
        )

    fun consentCheckbox(id: String = "E9", top: Int = 2100, checked: Boolean = false): UiElement =
        UiElement(
            id = id,
            role = "checkbox",
            text = "I agree to the terms and conditions",
            description = "I agree to the terms and conditions",
            className = "android.widget.CheckBox",
            resourceId = "com.example.jobs:id/cb_consent",
            bounds = IntRect(60, top, 1000, top + 80),
            clickable = true,
            checked = checked,
        )
}
