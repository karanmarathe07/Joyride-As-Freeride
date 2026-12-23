package inc.`fun`.joyride.agent.engine

import java.util.Locale

/** Session-local status of one form field. Only references and safe metadata are kept. */
enum class FieldState(val wire: String) {
    PENDING("pending"),
    VERIFIED("verified"),
    NEEDS_INPUT("needs_input"),
    BLOCKED("blocked"),
    INVALID("invalid"),
    UNVERIFIED("unverified"),
}

enum class FieldKind { TEXT, CHECKBOX, RADIO, SWITCH, DROPDOWN, DATE }

/** Stable field identity scoped to app, window, form step, section and control role. */
data class FieldKey(
    val app: String,
    val window: String,
    val section: String,
    val role: String,
    val label: String,
    val resourceShort: String,
)

data class FormField(
    val ref: String,
    val elementId: String,
    val key: FieldKey,
    val label: String,
    val section: String,
    val displayLabel: String,
    val role: String,
    val kind: FieldKind,
    val required: Boolean,
    val enabled: Boolean,
    val filled: Boolean,
    val valueKnown: Boolean,
    val valuePreview: String,
    val valueLength: Int,
    val valueTruncated: Boolean,
    val maxLength: Int,
    val inputType: Int,
    val error: String,
    val invalid: Boolean,
    val selectedOptions: List<String>,
    val ambiguous: Boolean,
    val sensitive: Boolean,
    val postalPin: Boolean,
    val redacted: Boolean,
    val consent: Boolean,
    val status: FieldState = FieldState.PENDING,
) {
    val fillable: Boolean get() = enabled && !ambiguous && !consent
    val needsHelp: Boolean
        get() = status == FieldState.NEEDS_INPUT || status == FieldState.INVALID || status == FieldState.BLOCKED
}

data class FormIndex(
    val version: Int,
    val packageName: String,
    val windowTitle: String,
    val fields: List<FormField>,
    val orphanErrors: List<String> = emptyList(),
) {
    fun field(ref: String): FormField? = fields.firstOrNull { it.ref.equals(ref.trim(), ignoreCase = true) }

    fun jsonFields(): List<FormField> = fields
}

sealed class FieldResolution {
    data class Found(val field: FormField) : FieldResolution()
    data class Rejected(val status: String, val message: String) : FieldResolution()
}

/**
 * Builds a small field index from one snapshot. No Android dependency: label relationships,
 * sections, error mapping and ambiguity rules are deterministic and unit-testable.
 */
object FormFieldIndex {
    private val whitespace = Regex("\\s+")
    // Anchored section-heading phrases only, so field labels like "Email address" or
    // "Remote work" are never mistaken for headings.
    private val sectionHeading = Regex(
        "(?i)^(job\\s+|login\\s+|sign[-\\s]?in\\s+)?" +
            "(current|permanent|mailing|residential|office|home|work|contact|personal|educational|" +
            "academic|employment|professional|additional)?\\s*" +
            "(address|addresses|details|information|info|experience|education|employment|work|" +
            "history|contact|personal|profile|documents|declaration|additional|qualifications|skills|" +
            "projects|references|family|about\\s+you|application|form)" +
            "(\\s+(details|information|info))?$",
    )
    private val errorWords = Regex(
        "(?i)(required|invalid|cannot|can't|must|enter\\s+a\\s+valid|please\\s+(enter|select|provide|choose)|" +
            "not\\s+valid|error|too\\s+(long|short|many|few)|minimum|maximum|exceed|missing|correct)",
    )
    private val resourcePrefixes = setOf(
        "tv", "label", "lbl", "txt", "text", "et", "edt", "edit", "input", "field", "til", "inputlayout", "form",
    )
    private val resourceSuffixes = setOf("label", "field", "input", "edit", "text", "box", "value", "layout")
    private val fieldRoles = setOf("textbox", "checkbox", "radio", "switch", "dropdown", "chip")

    fun norm(text: String): String = text.replace(whitespace, " ").trim().lowercase(Locale.ROOT).trimEnd(':', '*').trim()

    private fun normalizeResource(resourceId: String): String {
        val short = resourceId.substringAfterLast('/')
        val tokens = short.lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }.toMutableList()
        while (tokens.size > 1 && tokens.first() in resourcePrefixes) tokens.removeAt(0)
        while (tokens.size > 1 && tokens.last() in resourceSuffixes) tokens.removeAt(tokens.lastIndex)
        return tokens.joinToString("_")
    }

    private fun isTextElement(el: UiElement): Boolean =
        !el.editable && el.role == "text" && !el.clickable && !el.longClickable && !el.bounds.isEmpty &&
            el.label.isNotBlank()

    private fun isHeadingText(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty() || clean.length > 48) return false
        if (sectionHeading.matches(clean)) return true
        // All-caps headings need more than a short acronym; "PIN", "OTP" and "CVV" are labels.
        val letters = clean.filter { it.isLetter() }
        val looksLikeAcronymHeading = letters.length >= 4 && letters.all { it.isUpperCase() } &&
            clean.length <= 40 && (clean.contains(' ') || clean.length >= 8)
        return looksLikeAcronymHeading
    }

    private fun textElements(snapshot: ScreenSnapshot): List<UiElement> =
        snapshot.elements.filter { isTextElement(it) }.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))

    public fun headings(snapshot: ScreenSnapshot): List<UiElement> =
        textElements(snapshot).filter { isHeadingText(it.label) }

    private fun headingAbove(elements: List<UiElement>, field: UiElement): UiElement? =
        elements.filter { isHeadingText(it.label) && it.bounds.bottom <= field.bounds.top + 8 }
            .maxByOrNull { it.bounds.bottom }

    /** Section heading text for an element, or an empty string when none is visible. */
    fun sectionHeadingFor(element: UiElement, snapshot: ScreenSnapshot): String =
        headingAbove(textElements(snapshot), element)?.label?.let { UiTreeBuilder.clean(it) }.orEmpty()

    /** Nearby text around an element (heading, label and close messages), bounded and value-free. */
    fun nearbyTextFor(element: UiElement, snapshot: ScreenSnapshot, limit: Int = 4): String {
        val texts = textElements(snapshot)
        val above = texts.filter {
            it.id != element.id && it.bounds.bottom <= element.bounds.top + 10 &&
                element.bounds.top - it.bounds.bottom <= 240
        }.sortedByDescending { it.bounds.bottom }
        val below = texts.filter {
            it.id != element.id && it.bounds.top >= element.bounds.bottom - 6 &&
                it.bounds.top - element.bounds.bottom <= 90
        }.sortedBy { it.bounds.top }
        return (above + below).map { it.label }.distinct().take(limit).joinToString(" ")
    }

    private fun horizontalOverlap(a: IntRect, b: IntRect): Int =
        minOf(a.right, b.right) - maxOf(a.left, b.left)

    private fun verticalOverlap(a: IntRect, b: IntRect): Int =
        minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)

    private fun nearbyLabel(field: UiElement, labels: List<UiElement>): UiElement? {
        val above = labels.filter {
            it.bounds.bottom <= field.bounds.top + 6 && horizontalOverlap(it.bounds, field.bounds) > 0
        }.maxByOrNull { it.bounds.bottom }
        if (above != null) return above
        return labels.filter {
            it.bounds.right <= field.bounds.left + 8 && verticalOverlap(it.bounds, field.bounds) > 0
        }.minByOrNull { field.bounds.left - it.bounds.right }
    }

    private fun kindFor(el: UiElement): FieldKind? = when (el.role) {
        "textbox" -> if (el.inputType and 0x0F == 4) FieldKind.DATE else FieldKind.TEXT
        "checkbox" -> FieldKind.CHECKBOX
        "radio" -> FieldKind.RADIO
        "switch" -> FieldKind.SWITCH
        "dropdown" -> FieldKind.DROPDOWN
        else -> null
    }

    fun build(snapshot: ScreenSnapshot): FormIndex {
        val texts = textElements(snapshot)
        // Explicit and resource-id pairs may use any text node, including heading-like labels.
        val labelPool = texts
        val fieldElements = snapshot.elements.filter { it.enabled || it.role in fieldRoles }
            .filter { it.role in fieldRoles || it.editable }
            .filter { !it.bounds.isEmpty && (it.editable || it.clickable || it.role == "dropdown") }
            .sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))

        val usedLabels = HashSet<String>()
        val labelByField = HashMap<String, Pair<String, UiElement?>>() // elementId -> label + label element

        // Pass 1: explicit label relationships and resource-id pairs.
        for (field in fieldElements) {
            val explicit = field.labeledBy.takeIf { it.isNotBlank() }?.let { wanted ->
                labelPool.firstOrNull { it.resourceId == wanted || it.resourceShort == wanted.substringAfterLast('/') }
            } ?: labelPool.firstOrNull { it.labelFor.isNotBlank() && (it.labelFor == field.resourceId || it.labelFor.substringAfterLast('/') == field.resourceShort) }
            if (explicit != null) {
                labelByField[field.id] = UiTreeBuilder.clean(explicit.label) to explicit
                usedLabels += explicit.id
                continue
            }
            val base = normalizeResource(field.resourceId)
            if (base.isNotEmpty()) {
                val byResource = labelPool.filter {
                    it.id !in usedLabels && normalizeResource(it.resourceId) == base
                }
                if (byResource.size == 1) {
                    labelByField[field.id] = UiTreeBuilder.clean(byResource[0].label) to byResource[0]
                    usedLabels += byResource[0].id
                }
            }
        }

        // Pass 2: hint, then nearby text, then geometry. Nearby labels never steal headings.
        for (field in fieldElements) {
            if (field.id in labelByField) continue
            val available = texts.filter { it.id !in usedLabels && !isHeadingText(it.label) }
            val fallback = texts.filter { it.id !in usedLabels }
            val hint = UiTreeBuilder.clean(field.hint)
            val chosen: UiElement? = nearbyLabel(field, available) ?: nearbyLabel(field, fallback)
            val label = when {
                hint.isNotEmpty() -> hint
                chosen != null -> UiTreeBuilder.clean(chosen.label)
                else -> ""
            }
            if (chosen != null && chosen.id !in usedLabels && label == UiTreeBuilder.clean(chosen.label)) {
                usedLabels += chosen.id
            }
            labelByField[field.id] = label to chosen
        }
        // Section headings exclude text nodes that were consumed as field labels.
        val headings = texts.filter { isHeadingText(it.label) && it.id !in usedLabels }

        // Error texts: attached below/right first, then by named mention for offscreen errors.
        val errorCandidates = texts.filter { errorWords.containsMatchIn(it.label) }
        val usedErrors = HashSet<String>()
        val errorByField = HashMap<String, String>()

        data class Draft(
            val element: UiElement,
            val label: String,
            val section: String,
            val nearby: String,
            val error: String,
            val invalid: Boolean,
        )

        val drafts = ArrayList<Draft>()
        for (field in fieldElements) {
            val (label, _) = labelByField[field.id] ?: ("" to null)
            val section = headings.filter { it.bounds.bottom <= field.bounds.top + 8 }
                .maxByOrNull { it.bounds.bottom }?.label?.let { UiTreeBuilder.clean(it) }.orEmpty()
            // Hybrid recognition: OCR can add a label hint when the accessibility tree has none.
            val ocrLabel = if (label.isBlank()) OcrFormAssist.labelFor(field, snapshot).orEmpty() else ""
            val effectiveLabel = label.ifBlank { ocrLabel }.ifBlank { UiTreeBuilder.clean(field.description) }
                .ifBlank { UiTreeBuilder.clean(field.hint) }
            var error = UiTreeBuilder.clean(field.errorText)
            var invalid = field.invalid || error.isNotEmpty()
            if (error.isEmpty()) {
                val below = errorCandidates.filter {
                    it.id != field.id && it.bounds.top >= field.bounds.bottom - 6 &&
                        it.bounds.top - field.bounds.bottom <= 180 && horizontalOverlap(it.bounds, field.bounds) > 0
                }.minByOrNull { it.bounds.top }
                val right = errorCandidates.filter {
                    it.id != field.id && it.bounds.left >= field.bounds.right - 6 &&
                        it.bounds.left - field.bounds.right <= 320 && verticalOverlap(it.bounds, field.bounds) > 0
                }.minByOrNull { it.bounds.left }
                val attached = below ?: right
                if (attached != null && attached.label != effectiveLabel) {
                    error = UiTreeBuilder.clean(attached.label).take(160)
                    invalid = true
                    usedErrors += attached.id
                }
            }
            // OCR can reveal a validation message drawn by the page/WebView when the tree omits it.
            if (error.isEmpty()) {
                val ocrError = OcrFormAssist.errorFor(field, snapshot, effectiveLabel)
                if (!ocrError.isNullOrBlank()) {
                    error = ocrError
                    invalid = true
                }
            }
            val nearby = nearbyTextFor(field, snapshot, limit = 4)
            drafts += Draft(field, effectiveLabel, section, nearby, error, invalid)
        }

        // Named mention mapping for errors that are not spatially adjacent (for example offscreen).
        val orphans = ArrayList<String>()
        for (candidate in errorCandidates) {
            if (candidate.id in usedErrors) continue
            val message = UiTreeBuilder.clean(candidate.label)
            if (message.isEmpty()) continue
            val normMessage = norm(message)
            val matches = drafts.filter { d ->
                val n = norm(d.label)
                n.length >= 2 && (normMessage.contains(n)) && d.error.isEmpty()
            }
            val distinctLabels = matches.map { norm(it.label) }.distinct()
            if (distinctLabels.size == 1 && matches.isNotEmpty()) {
                val targetDraft = matches.minByOrNull { kotlin.math.abs(it.element.bounds.top - candidate.bounds.top) }
                if (targetDraft != null) {
                    val index = drafts.indexOf(targetDraft)
                    drafts[index] = targetDraft.copy(error = message.take(160), invalid = true)
                    usedErrors += candidate.id
                }
            } else if (distinctLabels.size > 1) {
                orphans += message.take(160)
                usedErrors += candidate.id
            }
        }

        // Label collisions across sections become clear display labels; same-section collisions
        // are ambiguous and require a specific question.
        val labelCounts = HashMap<String, Int>()
        val labelSections = HashMap<String, MutableSet<String>>()
        for (d in drafts) {
            val key = norm(d.label)
            if (key.isEmpty()) continue
            labelCounts[key] = (labelCounts[key] ?: 0) + 1
            labelSections.getOrPut(key) { LinkedHashSet() }.add(d.section)
        }

        val ambiguousKeys = HashSet<String>()
        val fields = ArrayList<FormField>(drafts.size)
        val perLabelSeen = HashMap<String, Int>()
        drafts.forEachIndexed { index, d ->
            val el = d.element
            val kind = kindFor(el) ?: FieldKind.TEXT
            val normLabel = norm(d.label)
            val collisionCount = labelCounts[normLabel] ?: 1
            val otherSections = labelSections[normLabel]?.size ?: 1
            val ambiguous = normLabel.isNotEmpty() && collisionCount > 1 && otherSections <= 1
            if (ambiguous) ambiguousKeys += normLabel
            val labelOccurrence = (perLabelSeen[normLabel] ?: 0) + 1
            perLabelSeen[normLabel] = labelOccurrence
            val displayLabel = when {
                d.label.isEmpty() -> "Field ${index + 1}"
                collisionCount > 1 && otherSections > 1 -> listOf(d.section, d.label).filter { it.isNotBlank() }.joinToString(" — ")
                ambiguous -> "${d.label} (${labelOccurrence} of $collisionCount)"
                else -> d.label
            }
            val classification = SensitiveClassifier.classify(
                label = d.label,
                hint = el.hint,
                resourceId = el.resourceId,
                description = el.description,
                password = el.className.contains("Password", ignoreCase = true),
                inputType = el.inputType,
                sectionText = d.section,
                nearbyText = d.nearby,
            )
            val role = el.role
            val selectedOptions: List<String> = when (kind) {
                FieldKind.CHECKBOX, FieldKind.RADIO, FieldKind.SWITCH -> listOfNotNull(
                    if (el.checked) "checked" else null,
                    if (el.selected) "selected" else null,
                    el.selectedText.takeIf { it.isNotBlank() },
                    el.stateDescription.takeIf { it.isNotBlank() },
                )
                FieldKind.DROPDOWN -> listOfNotNull(
                    el.text.takeIf { it.isNotBlank() && !el.sensitive },
                    el.stateDescription.takeIf { it.isNotBlank() },
                    el.selectedText.takeIf { it.isNotBlank() },
                )
                else -> emptyList()
            }
            val known = el.editable && !el.sensitive
            val filled = when {
                el.editable -> known && el.valueLength > 0 && !el.showingHint
                else -> el.checked || el.selected || selectedOptions.any { it.isNotBlank() && it != "checked" && it != "selected" }
            }
            val consent = ConsentPolicy.isConsentControl(role, d.label)
            val key = FieldKey(
                app = snapshot.packageName,
                window = snapshot.windowTitle,
                section = norm(d.section),
                role = role,
                label = normLabel,
                resourceShort = el.resourceShort,
            )
            fields += FormField(
                ref = "F" + (index + 1),
                elementId = el.id,
                key = key,
                label = d.label,
                section = d.section,
                displayLabel = displayLabel,
                role = role,
                kind = kind,
                required = el.required || SensitiveClassifier.hasRequiredMarker("${el.hint} ${d.label}"),
                enabled = el.enabled,
                filled = filled,
                valueKnown = if (el.editable) known && !el.valueTruncated else true,
                valuePreview = if (el.editable && known) el.value else if (el.editable) "" else selectedOptions.firstOrNull().orEmpty(),
                valueLength = if (el.editable && known) el.valueLength else 0,
                valueTruncated = el.editable && el.valueTruncated,
                maxLength = el.maxLength,
                inputType = el.inputType,
                error = d.error,
                invalid = d.invalid,
                selectedOptions = selectedOptions,
                ambiguous = ambiguous,
                sensitive = classification.sensitive,
                postalPin = classification.postalPin,
                redacted = el.sensitive,
                consent = consent,
            )
        }
        return FormIndex(
            version = snapshot.version,
            packageName = snapshot.packageName,
            windowTitle = snapshot.windowTitle,
            fields = fields,
            orphanErrors = orphans,
        )
    }
}

/** Reconciles field status across captures and produces the compact progress summary. */
class FormTracker {
    private var current: FormIndex? = null
    private val states = HashMap<FieldKey, FieldState>()

    fun inspect(snapshot: ScreenSnapshot): FormIndex {
        val built = FormFieldIndex.build(snapshot)
        val reconciled = built.fields.map { f ->
            val state = when {
                f.invalid || f.error.isNotBlank() -> FieldState.INVALID
                else -> states[f.key] ?: FieldState.PENDING
            }
            f.copy(status = state)
        }
        val index = built.copy(fields = reconciled)
        current = index
        return index
    }

    fun latest(): FormIndex? = current

    /** Only an index from the exact same screen version is current; older refs are stale. */
    fun indexFor(version: Int): FormIndex? = current?.takeIf { it.version == version }

    fun setStatus(key: FieldKey, state: FieldState) {
        states[key] = state
        current = current?.let { idx ->
            idx.copy(fields = idx.fields.map { if (it.key == key) it.copy(status = state) else it })
        }
    }

    fun statusOf(key: FieldKey): FieldState = states[key] ?: FieldState.PENDING

    fun clear() {
        current = null
        states.clear()
    }

    /** Example: "4 fields verified · City needs help". Never contains field values. */
    /** Finds a tracked field by its stable key in the current index after scrolling. */
    fun fieldByKey(key: FieldKey): FormField? = current?.fields?.firstOrNull { it.key == key }

    /** Finds a field reference from an older index for relocation after scrolling. */
    fun fieldByRef(ref: String, version: Int?): FormField? {
        val idx = current ?: return null
        if (version != null && idx.version != version && idx.fields.none { it.ref.equals(ref.trim(), true) }) return null
        return idx.field(ref)
    }

    data class Progress(val total: Int, val verified: Int, val pending: Int, val needsHelp: Int, val nextLabel: String)

    /** Compact counters for the Dynamic Island: "Filling 4 of 12". No values are included. */
    fun progress(): Progress {
        val idx = current ?: return Progress(0, 0, 0, 0, "")
        val fillable = idx.fields.filter { !it.sensitive && !it.consent && it.enabled && !it.ambiguous }
        val verified = fillable.count { it.status == FieldState.VERIFIED }
        val pending = fillable.count { it.status == FieldState.PENDING || it.status == FieldState.UNVERIFIED }
        val help = fillable.count { it.needsHelp }
        val next = fillable.firstOrNull { it.status == FieldState.PENDING || it.status == FieldState.INVALID || it.status == FieldState.NEEDS_INPUT }
        return Progress(fillable.size, verified, pending, help, next?.displayLabel.orEmpty())
    }

    fun summaryLine(): String {
        val idx = current ?: return ""
        if (idx.fields.isEmpty()) return ""
        val verified = idx.fields.count { it.status == FieldState.VERIFIED }
        val helpFields = idx.fields.filter { it.needsHelp }
        val helpNames = helpFields.map { it.label.ifBlank { it.ref } }.distinct()
        val waiting = idx.fields.count { it.status == FieldState.PENDING || it.status == FieldState.UNVERIFIED }
        val parts = ArrayList<String>(3)
        parts += "$verified field" + (if (verified == 1) "" else "s") + " verified"
        if (helpNames.isNotEmpty()) {
            val shown = helpNames.take(3).joinToString(", ")
            val more = if (helpNames.size > 3) " +${helpNames.size - 3}" else ""
            parts += shown + more + (if (helpNames.size == 1) " needs help" else " need help")
        }
        if (waiting > 0) parts += "$waiting waiting"
        if (idx.orphanErrors.isNotEmpty()) parts += "${idx.orphanErrors.size} unlinked error" + (if (idx.orphanErrors.size == 1) "" else "s")
        return parts.joinToString(" · ")
    }

    fun counts(): Map<FieldState, Int> = FieldState.values().associateWith { state ->
        current?.fields?.count { it.status == state } ?: 0
    }
}

/** Resolves a current field reference against an index from the matching capture. */
object FieldResolver {
    fun resolve(index: FormIndex?, fieldRef: String, formVersion: Int?, currentVersion: Int): FieldResolution {
        if (index == null || index.version != currentVersion) {
            return FieldResolution.Rejected(
                "stale",
                "The form reference is stale. Call inspect_form again and use current field ids.",
            )
        }
        if (formVersion == null || formVersion != index.version) {
            return FieldResolution.Rejected(
                "stale",
                "form_version $formVersion does not match the current form version ${index.version}. Call inspect_form again.",
            )
        }
        val field = index.field(fieldRef)
            ?: return FieldResolution.Rejected(
                "missing_field",
                "Field $fieldRef is not present in form version ${index.version}. Call inspect_form for current field ids.",
            )
        if (!field.enabled) {
            return FieldResolution.Rejected("disabled", "Field ${field.displayLabel} is disabled. Skip it.")
        }
        if (field.ambiguous) {
            return FieldResolution.Rejected(
                "ambiguous_field",
                "More than one field matches “${field.label}” in the same section. Ask one specific question before filling it.",
            )
        }
        if (field.sensitive) {
            return FieldResolution.Rejected(
                "sensitive_field",
                "Field ${field.displayLabel} looks sensitive. Freeride never fills passwords, PINs, OTPs or payment details automatically; ask the user to type it.",
            )
        }
        if (field.consent) {
            return FieldResolution.Rejected(
                "consent_required",
                "Field ${field.displayLabel} looks like legal terms, a declaration or optional consent. The user must choose it themselves.",
            )
        }
        return FieldResolution.Found(field)
    }

    fun toJson(index: FormIndex, includeValues: Boolean = false): org.json.JSONObject {
        val o = org.json.JSONObject()
            .put("formVersion", index.version)
            .put("package", index.packageName)
        if (index.windowTitle.isNotBlank()) o.put("window", index.windowTitle.take(80))
        val arr = org.json.JSONArray()
        for (f in index.fields) {
            val fo = org.json.JSONObject()
                .put("field_id", f.ref)
                .put("element_id", f.elementId)
                .put("label", f.displayLabel.take(120))
                .put("role", f.role)
                .put("kind", f.kind.name.lowercase(Locale.ROOT))
                .put("status", f.status.wire)
            if (f.section.isNotBlank()) fo.put("section", f.section.take(80))
            if (f.required) fo.put("required", true)
            if (!f.enabled) fo.put("disabled", true)
            if (f.ambiguous) fo.put("ambiguous", true)
            if (f.invalid) fo.put("invalid", true)
            if (f.error.isNotBlank()) fo.put("error", f.error.take(120))
            if (f.maxLength > 0) fo.put("maxLength", f.maxLength)
            if (f.consent) fo.put("consent", true)
            if (f.sensitive) fo.put("sensitive", true)
            if (f.postalPin) fo.put("postal_pin", true)
            if (f.selectedOptions.isNotEmpty()) {
                fo.put("selected", org.json.JSONArray(f.selectedOptions.map { it.take(60) }))
            }
            if (f.kind == FieldKind.TEXT || f.kind == FieldKind.DATE) {
                fo.put("filled", f.filled)
                when {
                    !f.valueKnown -> fo.put("value_state", "hidden")
                    f.filled -> fo.put("value_state", "filled")
                    else -> fo.put("value_state", "empty")
                }
                fo.put("value_length", f.valueLength)
                if (f.valueTruncated) fo.put("value_truncated", true)
                if (f.valueKnown && f.filled) fo.put("value_preview", f.valuePreview.take(120))
                if (includeValues && !f.sensitive && f.valueKnown && !f.valueTruncated) {
                    fo.put("value", f.valuePreview)
                }
            }
            arr.put(fo)
        }
        o.put("fields", arr)
        if (index.orphanErrors.isNotEmpty()) {
            o.put("unlinked_errors", org.json.JSONArray(index.orphanErrors.map { it.take(120) }))
        }
        return o
    }
}
