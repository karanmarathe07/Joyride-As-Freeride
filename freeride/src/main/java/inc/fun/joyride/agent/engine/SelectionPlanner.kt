package inc.`fun`.joyride.agent.engine

import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/**
 * Pure, unit-testable rules for dropdowns, searchable pickers, option menus, radio/checkbox
 * groups and date pickers. The executor never guesses an option: exact or clearly unique
 * matches are selected, ambiguous or missing values are reported to the user.
 */
enum class SelectionKind {
    SPINNER, SEARCHABLE_DROPDOWN, HTML_SELECT, CUSTOM_MENU, RADIO_GROUP, CHECKBOX_GROUP, DATE_PICKER, UNSUPPORTED,
}

data class OptionCandidate(
    val elementId: String,
    val label: String,
    val checked: Boolean = false,
    val selected: Boolean = false,
    val enabled: Boolean = true,
    val role: String = "",
    val windowId: Int = 0,
    val scrollable: Boolean = false,
) {
    val active: Boolean get() = checked || selected
}

sealed class OptionMatch {
    data class Matched(val option: OptionCandidate) : OptionMatch()
    data class Ambiguous(val query: String, val labels: List<String>) : OptionMatch()
    data class Missing(val query: String) : OptionMatch()
}

sealed class DatePickerDecision {
    data class NextMonth(val delta: Int, val buttonElementId: String) : DatePickerDecision()
    data class SelectDay(val day: Int, val elementId: String) : DatePickerDecision()
    data class AlreadySelected(val date: LocalDate) : DatePickerDecision()
    data class Blocked(val reason: String, val message: String) : DatePickerDecision()
}

object SelectionPlanner {
    private val whitespace = Regex("[\\s\\u00A0]+")
    private val monthHeaderPatterns = listOf(
        "MMMM yyyy", "MMM yyyy", "MMMM, yyyy", "MMM, yyyy", "yyyy MMMM", "yyyy MMM",
    )
    private val datePatterns = listOf(
        "yyyy-MM-dd", "yyyy/MM/dd", "dd/MM/yyyy", "d/M/yyyy", "dd-MM-yyyy", "d-M-yyyy",
        "dd.MM.yyyy", "d.M.yyyy", "d MMMM yyyy", "d MMM yyyy", "MMMM d, yyyy", "MMM d, yyyy",
        "MMMM d yyyy", "MMM d yyyy", "dd MMMM yyyy", "dd MMM yyyy",
    )
    private val dateLabel = Regex(
        "(?i)\\b(date|dob|d\\.o\\.b|birth|birthday|joining|graduation|start\\s+date|end\\s+date|expiry|issued)\\b",
    )
    private val searchHint = Regex("(?i)\\b(search|type\\s+to|find|filter|select\\s+country|enter\\s+to\\s+search)\\b")
    private val nextMonthWords = Regex("(?i)(next\\s+month|next|forward|month\\s+after|›|>|»)")
    private val prevMonthWords = Regex("(?i)(prev(ious)?\\s+month|previous|back|‹|<|«)")
    private val integerLabel = Regex("^\\d{1,2}$")

    fun normalize(text: String): String = text.replace(whitespace, " ").trim().trimEnd('.', ',', ':', '*').lowercase(Locale.ROOT)

    /** Compact comparison key. Used after exact normalized matching, never alone for short text. */
    fun compact(text: String): String = normalize(text).filter { it.isLetterOrDigit() }

    fun parseDate(text: String): LocalDate? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        for (pattern in datePatterns) {
            try {
                return LocalDate.parse(trimmed, DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH))
            } catch (_: DateTimeParseException) {
                // Try the next known layout.
            }
        }
        return null
    }

    fun formatIso(date: LocalDate): String = DateTimeFormatter.ISO_LOCAL_DATE.format(date)

    fun parseMonthHeader(text: String): YearMonth? {
        val clean = text.replace(whitespace, " ").trim()
        if (clean.isEmpty() || clean.length > 32) return null
        for (pattern in monthHeaderPatterns) {
            try {
                return YearMonth.parse(clean, DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH))
            } catch (_: DateTimeParseException) {
                // Try the next known layout.
            }
        }
        return null
    }

    fun controlKind(el: UiElement, opened: Boolean = false): SelectionKind {
        val cls = el.className.lowercase(Locale.ROOT)
        val hay = normalize("${el.label} ${el.hint} ${el.resourceShort} ${el.description}")
        val resource = el.resourceShort.lowercase(Locale.ROOT)
        if (el.role == "radio") return SelectionKind.RADIO_GROUP
        if (el.role == "checkbox") return SelectionKind.CHECKBOX_GROUP
        if (el.role == "switch") return SelectionKind.UNSUPPORTED
        if (el.inputType and 0x0F == 4 || cls.contains("datepicker") || cls.contains("datepickerwidget")) {
            return SelectionKind.DATE_PICKER
        }
        val looksDate = dateLabel.containsMatchIn(hay) &&
            (el.inputType and 0x0F == 1 || cls.contains("edittext") && hay.contains("date") || resource.contains("date") || hay.endsWith(" date") || hay.contains("date of birth"))
        if (looksDate && el.editable) return SelectionKind.DATE_PICKER
        if (cls.contains("autocompletetextview") || searchHint.containsMatchIn(hay) && el.role == "dropdown") {
            return SelectionKind.SEARCHABLE_DROPDOWN
        }
        if (cls.contains("spinner") || el.role == "dropdown") {
            return if (searchHint.containsMatchIn(hay)) SelectionKind.SEARCHABLE_DROPDOWN else SelectionKind.SPINNER
        }
        if (hay.contains("date picker") || hay.contains("birth date") || resource == "dob" || resource.endsWith("_date")) {
            return SelectionKind.DATE_PICKER
        }
        if (el.role == "textbox" && !el.editable) return SelectionKind.UNSUPPORTED
        if (cls.contains("select") || hay.startsWith("select") || resource.contains("select") ||
            resource.contains("dropdown") || resource.contains("spinner") || resource.contains("country") ||
            resource.contains("state") || resource.contains("city")
        ) {
            return if (searchHint.containsMatchIn(hay)) SelectionKind.SEARCHABLE_DROPDOWN else SelectionKind.CUSTOM_MENU
        }
        return SelectionKind.UNSUPPORTED
    }

    /** True when a clickable, non-editable control is very likely an option dropdown. */
    fun looksLikeDropdown(el: UiElement): Boolean {
        if (el.editable || !el.enabled) return false
        return controlKind(el) in setOf(
            SelectionKind.SPINNER, SelectionKind.SEARCHABLE_DROPDOWN, SelectionKind.HTML_SELECT, SelectionKind.CUSTOM_MENU,
        ) || el.role == "dropdown"
    }

    fun isMultipleControl(el: UiElement, kind: SelectionKind): Boolean =
        kind == SelectionKind.CHECKBOX_GROUP || el.role == "checkbox" ||
            normalize(el.label + " " + el.hint).contains("select all that apply") ||
            normalize(el.hint).contains("multiple")

    fun match(query: String, options: List<OptionCandidate>, allowUniqueContains: Boolean = true): OptionMatch {
        val usable = options.filter { it.enabled && it.label.isNotBlank() }.distinctBy { normalize(it.label) + "@" + it.elementId }
        val q = normalize(query)
        if (q.isEmpty()) return OptionMatch.Missing(query)
        val exact = usable.filter { normalize(it.label) == q }
        pick(exact, query)?.let { return it }
        val qCompact = compact(query)
        if (qCompact.length >= 2) {
            val byKey = usable.filter { compact(it.label) == qCompact }
            pick(byKey, query)?.let { return it }
        }
        if (allowUniqueContains && q.length >= 3) {
            // "India" matches "India (+91)", "Maharashtra" matches "Maharashtra - MH".
            val contained = usable.filter { opt ->
                val label = normalize(opt.label)
                label.startsWith("$q ") || label.startsWith("$q(") || label.startsWith("$q -") ||
                    label.startsWith("$q,") || label == q ||
                    (q.length >= 4 && label.contains(q) && label.length <= q.length + 16)
            }
            pick(contained, query)?.let { return it }
        }
        return OptionMatch.Missing(query)
    }

    private fun pick(matches: List<OptionCandidate>, query: String): OptionMatch? {
        if (matches.isEmpty()) return null
        val distinct = matches.distinctBy { normalize(it.label) }
        if (distinct.size == 1) return OptionMatch.Matched(matches.first())
        return OptionMatch.Ambiguous(query, distinct.map { it.label }.take(6))
    }

    /**
     * Finds visible option rows after a control opens. A popup/dialog window is preferred.
     * The opened control itself is never treated as an option unless [opened] is false (radio
     * groups live in the same window as their control).
     */
    fun options(snapshot: ScreenSnapshot, control: UiElement?, opened: Boolean = true): List<OptionCandidate> {
        val popupWindows = if (snapshot.dialogVisible || snapshot.elements.any { control != null && it.windowId != control.windowId }) {
            snapshot.elements.map { it.windowId }.distinct().filter { it != control?.windowId }
        } else emptyList()
        val scoped = if (opened && popupWindows.isNotEmpty()) {
            snapshot.elements.filter { it.windowId in popupWindows }
        } else snapshot.elements
        val result = ArrayList<OptionCandidate>()
        val seen = HashSet<String>()
        for (el in scoped) {
            if (control != null && el.id == control.id) continue
            if (el.bounds.isEmpty || !el.enabled) continue
            val label = UiTreeBuilder.clean(if (el.editable) "" else el.label.ifBlank { el.text }.ifBlank { el.description })
            if (label.isEmpty() || label.length > 120) continue
            val roleOk = el.role in setOf("radio", "checkbox", "chip", "button", "tab", "view", "dropdown", "text") ||
                el.className.contains("TextView", true) || el.className.contains("ListItem", true) ||
                el.className.contains("CheckedTextView", true)
            if (!roleOk) continue
            val clickableRow = el.clickable || el.longClickable || el.role in setOf("radio", "checkbox", "chip")
            if (!clickableRow && el.role != "radio" && el.role != "checkbox") continue
            // In a same-window radio/checkbox group, only matching roles are options. A dropdown
            // opened inside the same window only uses selectable rows with option roles.
            if (popupWindows.isEmpty()) {
                val groupRole = control?.role
                if (groupRole == "radio" && el.role != "radio") continue
                if (groupRole == "checkbox" && el.role != "checkbox") continue
                if (groupRole != "radio" && groupRole != "checkbox" && el.role !in setOf("radio", "checkbox", "chip")) continue
            }
            val key = normalize(label) + "@" + el.bounds.top / 8 + "," + el.bounds.left / 8
            if (!seen.add(key)) continue
            result += OptionCandidate(
                elementId = el.id, label = label, checked = el.checked, selected = el.selected,
                enabled = el.enabled, role = el.role, windowId = el.windowId, scrollable = el.scrollable,
            )
        }
        return result
    }

    /** Editable search box inside an opened popup, or the control itself for searchable dropdowns. */
    fun searchField(snapshot: ScreenSnapshot, control: UiElement?, opened: Boolean = true): UiElement? {
        val popupWindows = snapshot.elements.map { it.windowId }.distinct().filter { it != control?.windowId }
        val scoped = if (opened && (snapshot.dialogVisible || popupWindows.isNotEmpty())) {
            snapshot.elements.filter { it.windowId in popupWindows }
        } else snapshot.elements
        return scoped.filter { it.editable && it.enabled && !it.sensitive && !it.bounds.isEmpty }
            .filter { it.id != control?.id || opened }
            .firstOrNull { searchHint.containsMatchIn(normalize(it.label + " " + it.hint + " " + it.resourceShort + " " + it.description)) }
            ?: if (opened) scoped.filter { it.editable && it.enabled && !it.sensitive && !it.bounds.isEmpty && it.id != control?.id }.singleOrNull() else null
    }

    /** Element that scrolls the option list, if one is visible. */
    fun optionScroller(snapshot: ScreenSnapshot, control: UiElement?): UiElement? {
        val popupWindows = snapshot.elements.map { it.windowId }.distinct().filter { it != control?.windowId }
        val scoped = if (snapshot.dialogVisible || popupWindows.isNotEmpty()) snapshot.elements.filter { it.windowId in popupWindows } else snapshot.elements
        return scoped.filter { it.scrollable && it.enabled && !it.bounds.isEmpty }
            .filter { it.id != control?.id }
            .maxByOrNull { it.bounds.width.toLong() * it.bounds.height.toLong() }
    }

    fun isSearchable(snapshot: ScreenSnapshot, control: UiElement, kind: SelectionKind): Boolean =
        kind == SelectionKind.SEARCHABLE_DROPDOWN || searchField(snapshot, control, opened = true) != null

    fun isAlreadySelected(control: UiElement?, desired: List<String>): Boolean {
        if (control == null || desired.isEmpty()) return false
        val normalizedCurrent = listOf(control.selectedText, control.text, control.stateDescription)
            .map { normalize(it) }.filter { it.isNotEmpty() }
        if (normalizedCurrent.isEmpty()) return false
        return desired.all { d ->
            val q = normalize(d)
            normalizedCurrent.any { c ->
                c == q || (compact(q).length >= 2 && compact(c) == compact(q)) ||
                    c.split(',', ';', '|').any { normalize(it) == q }
            }
        }
    }

    fun dateControl(control: UiElement): Boolean =
        controlKind(control) == SelectionKind.DATE_PICKER

    /** Finds the visible month header in a date picker popup. */
    fun monthHeader(snapshot: ScreenSnapshot, control: UiElement?): Pair<String, YearMonth>? {
        val popupWindows = snapshot.elements.map { it.windowId }.distinct().filter { it != control?.windowId }
        val scoped = if (popupWindows.isNotEmpty()) snapshot.elements.filter { it.windowId in popupWindows } else snapshot.elements
        for (el in scoped) {
            if (control != null && el.id == control.id) continue
            for (text in listOf(el.label, el.text, el.description, el.stateDescription)) {
                val month = parseMonthHeader(text) ?: continue
                return text.trim() to month
            }
        }
        for (line in snapshot.ocrLines) {
            val month = parseMonthHeader(line.text) ?: continue
            return line.text.trim() to month
        }
        return null
    }

    fun dayOption(options: List<OptionCandidate>, day: Int): OptionMatch {
        val exact = options.filter { integerLabel.matches(it.label.trim()) && it.label.trim().toInt() == day }
        return when {
            exact.isEmpty() -> OptionMatch.Missing(day.toString())
            exact.distinctBy { it.elementId }.size == 1 -> OptionMatch.Matched(exact.first())
            else -> OptionMatch.Ambiguous(day.toString(), exact.map { it.label })
        }
    }

    fun navigationButton(snapshot: ScreenSnapshot, control: UiElement?, forward: Boolean): UiElement? {
        val popupWindows = snapshot.elements.map { it.windowId }.distinct().filter { it != control?.windowId }
        val scoped = if (popupWindows.isNotEmpty()) snapshot.elements.filter { it.windowId in popupWindows } else snapshot.elements
        val pattern = if (forward) nextMonthWords else prevMonthWords
        val candidates = scoped.filter { el ->
            if (!el.clickable && !el.longClickable) return@filter false
            if (control != null && el.id == control.id) return@filter false
            val label = normalize("${el.label} ${el.description} ${el.stateDescription} ${el.resourceShort}")
            pattern.containsMatchIn(label) && !label.contains("day")
        }
        return candidates.minByOrNull { el ->
            // Prefer small buttons on the picker header row.
            el.bounds.width.toLong() * el.bounds.height.toLong()
        }
    }

    /**
     * Plans the next date-picker action. Never guesses the month: an unreadable header or a
     * missing day stops with a clear message.
     */
    fun nextDateDecision(
        target: LocalDate,
        headerText: String?,
        options: List<OptionCandidate>,
        control: UiElement?,
        snapshot: ScreenSnapshot,
    ): DatePickerDecision {
        if (headerText == null) {
            val existing = control?.let { currentDateFromControl(it) }
            if (existing != null && existing == target) return DatePickerDecision.AlreadySelected(existing)
            return DatePickerDecision.Blocked(
                "date_header_unreadable",
                "The calendar month could not be read from this picker, so no date was selected. Ask the user to pick it.",
            )
        }
        val visible = parseMonthHeader(headerText)
            ?: return DatePickerDecision.Blocked(
                "date_header_unreadable",
                "The calendar month “${headerText.take(30)}” could not be read, so no date was selected.",
            )
        val targetMonth = YearMonth.from(target)
        val delta = targetMonth.year * 12 + targetMonth.monthValue - (visible.year * 12 + visible.monthValue)
        if (delta != 0) {
            val forward = delta > 0
            val nav = navigationButton(snapshot, control, forward)
                ?: return DatePickerDecision.Blocked(
                    "date_navigation_missing",
                    "The calendar needs ${if (forward) "next" else "previous"} month navigation, but no such button was found.",
                )
            return DatePickerDecision.NextMonth(delta, nav.id)
        }
        val match = dayOption(options, target.dayOfMonth)
        return when (match) {
            is OptionMatch.Matched -> DatePickerDecision.SelectDay(target.dayOfMonth, match.option.elementId)
            is OptionMatch.Ambiguous -> DatePickerDecision.Blocked(
                "ambiguous_day",
                "More than one day ${target.dayOfMonth} was found in the calendar, so nothing was selected.",
            )
            is OptionMatch.Missing -> DatePickerDecision.Blocked(
                "day_not_available",
                "Day ${target.dayOfMonth} is not available in the visible calendar.",
            )
        }
    }

    fun currentDateFromControl(control: UiElement): LocalDate? {
        for (text in listOf(control.selectedText, control.text, control.stateDescription, control.description)) {
            parseDate(text)?.let { return it }
        }
        return null
    }
}
