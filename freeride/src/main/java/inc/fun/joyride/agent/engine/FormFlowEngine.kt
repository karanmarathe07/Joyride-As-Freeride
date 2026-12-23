package inc.`fun`.joyride.agent.engine

import java.time.LocalDate

/**
 * Device primitives used by the form flow engines. [inc.`fun`.joyride.agent.engine.ActionExecutor]
 * implements this over [inc.`fun`.joyride.agent.engine.DeviceController] and [ScreenRuntime];
 * unit tests use a fake device model so the real flow logic runs end to end.
 */
interface FormDeviceOps {
    suspend fun snapshot(): ScreenState
    suspend fun capture(reason: String): ScreenState
    suspend fun click(elementId: String): Boolean
    suspend fun typeIntoSearch(elementId: String, text: String): Boolean
    suspend fun pressKey(key: String): Boolean
    suspend fun scroll(direction: String, elementId: String? = null): Boolean
    suspend fun awaitTick(ms: Long): Boolean
    fun interrupted(): Boolean
    fun now(): Long
}

// ------------------------------------------------------------------ scroll recovery flow

data class FormScrollOutcome(
    val state: ScreenState,
    val index: FormIndex,
    val field: FormField?,
    val stopReason: String,
    val steps: Int,
) {
    val found: Boolean get() = this.field != null
}

/**
 * Drives [ScrollRecovery] against the live screen: scrolls, waits for the UI to change, re-runs
 * the form index after every scroll and stops on the shared cycle / no-new-information / step
 * rules. It never scrolls past the same viewport twice without progress and never invents a
 * match for a different field.
 */
class ScrollRecoveryEngine(
    private val ops: FormDeviceOps,
    private val tracker: FormTracker,
    private val maxSteps: Int = 10,
    private val captureTimeoutMs: Long = 850L,
) {
    suspend fun findField(
        initialDirection: ScrollDirection = ScrollDirection.DOWN,
        allowReverse: Boolean = true,
        onStep: (suspend (Int, FormIndex) -> Unit)? = null,
        match: (FormField) -> Boolean,
    ): FormScrollOutcome {
        var state = ops.capture("scroll_find_start")
        var index = tracker.inspect(state.snapshot)
        index.fields.firstOrNull(match)?.let {
            return FormScrollOutcome(state, index, it, "found", 0)
        }
        var direction = initialDirection
        var reversed = false
        var guard = newGuard(state.snapshot)
        val seen = HashSet<FieldKey>()
        ScrollRecovery.newFields(seen, index)
        var steps = 0
        while (!ops.interrupted()) {
            if (steps >= maxSteps) return FormScrollOutcome(state, index, null, "step_budget", steps)
            if (!ops.scroll(direction.direction, null)) {
                if (allowReverse && !reversed) {
                    reversed = true
                    direction = opposite(direction)
                    guard = newGuard(state.snapshot)
                    seen.clear()
                    ScrollRecovery.newFields(seen, index)
                    continue
                }
                return FormScrollOutcome(state, index, null, "scroll_unavailable", steps)
            }
            val next = waitForChange(state, captureTimeoutMs)
            steps++
            state = next
            index = tracker.inspect(next.snapshot)
            onStep?.invoke(steps, index)
            index.fields.firstOrNull(match)?.let {
                return FormScrollOutcome(state, index, it, "found", steps)
            }
            val fresh = ScrollRecovery.newFields(seen, index)
            val pending = maxOf(1, index.fields.count { it.invalid || it.error.isNotBlank() })
            val decision = guard.afterScroll(
                direction = direction,
                visibleAnchors = ScrollRecovery.viewportAnchors(next.snapshot),
                newFields = fresh,
                resolvedErrors = 0,
                pendingErrors = pending,
            )
            if (decision is ScrollDecision.Stop) {
                val stale = next.snapshot.signature == state.snapshot.signature
                if (allowReverse && !reversed && (decision.reason == "no_new_information" || decision.reason == "cycle_without_progress" || stale)) {
                    // Try the opposite direction once from the current viewport.
                    reversed = true
                    direction = opposite(direction)
                    guard = newGuard(next.snapshot)
                    seen.clear()
                    ScrollRecovery.newFields(seen, index)
                    continue
                }
                return FormScrollOutcome(state, index, null, decision.reason, steps)
            }
        }
        val stop = if (ops.interrupted()) "interrupted" else "stopped"
        return FormScrollOutcome(state, index, null, stop, steps)
    }

    /** Returns the state once its signature changes or the bounded timeout elapses. */
    suspend fun waitForChange(before: ScreenState, timeoutMs: Long = captureTimeoutMs): ScreenState {
        val startAt = ops.now()
        val deadline = startAt + timeoutMs
        var last = before
        // A short bounded settle wait for the first UI update, then poll only while time remains.
        while (!ops.interrupted() && ops.now() < deadline) {
            val left = (deadline - ops.now()).coerceAtLeast(1L)
            ops.awaitTick(minOf(90L, left))
            val next = ops.capture("flow_wait")
            last = next
            if (next.snapshot.signature != before.snapshot.signature ||
                next.snapshot.windowTitle != before.snapshot.windowTitle ||
                next.snapshot.dialogVisible != before.snapshot.dialogVisible
            ) return next
        }
        return last
    }

    private fun newGuard(snapshot: ScreenSnapshot): ScrollRecovery =
        ScrollRecovery(maxSteps = maxSteps).also { it.start(ScrollRecovery.viewportAnchors(snapshot)) }

    private fun opposite(direction: ScrollDirection): ScrollDirection =
        if (direction == ScrollDirection.DOWN) ScrollDirection.UP else ScrollDirection.DOWN
}

// ------------------------------------------------------------------ selection flow

sealed class SelectionOutcome {
    /** Selected and verified. [values] are the option labels confirmed on screen. */
    data class Selected(val values: List<String>, val kind: SelectionKind) : SelectionOutcome()
    data class AlreadySelected(val values: List<String>, val kind: SelectionKind) : SelectionOutcome()
    /** An editable date/text control should be written with this text by the text pipeline. */
    data class TextEntry(val text: String, val kind: SelectionKind) : SelectionOutcome()
    /** Refused safely, for example ambiguous or missing options or unreadable calendar. */
    data class Blocked(val status: String, val message: String, val hint: String = "") : SelectionOutcome()
    data class Failed(val status: String, val message: String) : SelectionOutcome()
    data class Interrupted(val kind: SelectionKind) : SelectionOutcome()
}

/**
 * Opens a dropdown, list, radio/checkbox group or date picker, inspects the visible options,
 * selects the intended value and verifies the final screen state. It never guesses ambiguous
 * values and never changes a correct selection.
 */
class SelectionEngine(
    private val ops: FormDeviceOps,
    private val waitMs: Long = 1300L,
) {
    suspend fun select(
        control: UiElement,
        desiredValues: List<String>,
        multiple: Boolean = false,
        label: String = control.label,
    ): SelectionOutcome {
        val wanted = desiredValues.map { it.trim() }.filter { it.isNotEmpty() }
        if (wanted.isEmpty()) {
            return SelectionOutcome.Blocked("invalid_value", "No value was given for ${label.take(40)}.")
        }
        val kind = SelectionPlanner.controlKind(control)
        if (kind == SelectionKind.UNSUPPORTED) {
            return SelectionOutcome.Blocked(
                "unsupported_control",
                "This ${control.role} control could not be identified as a dropdown, option group or date picker, so nothing was changed.",
                "Inspect the control and ask the user to choose the option if it stays unclear.",
            )
        }
        return when (kind) {
            SelectionKind.RADIO_GROUP, SelectionKind.CHECKBOX_GROUP -> selectGroup(control, wanted, kind)
            SelectionKind.DATE_PICKER -> selectDate(control, wanted.first())
            else -> selectDropdown(control, wanted, multiple, kind)
        }
    }

    // ---------------------------------------------------------------- radio / checkbox

    /** Group options plus the control itself: a radio/checkbox field is one option of its group. */
    private fun groupOptions(snapshot: ScreenSnapshot, control: UiElement): List<OptionCandidate> {
        val listed = SelectionPlanner.options(snapshot, control, opened = false)
        val current = findSameControl(snapshot, control) ?: control
        if (listed.any { it.elementId == current.id }) return listed
        val self = OptionCandidate(
            elementId = current.id,
            label = UiTreeBuilder.clean(current.label.ifBlank { current.text }),
            checked = current.checked,
            selected = current.selected,
            enabled = current.enabled,
            role = current.role,
            windowId = current.windowId,
        )
        return listOf(self) + listed
    }

    private suspend fun selectGroup(control: UiElement, wanted: List<String>, kind: SelectionKind): SelectionOutcome {
        val isCheck = kind == SelectionKind.CHECKBOX_GROUP
        var state = ops.snapshot()
        for (wantedValue in wanted) {
            if (ops.interrupted()) return SelectionOutcome.Interrupted(kind)
            val options = groupOptions(state.snapshot, control)
            when (val match = SelectionPlanner.match(wantedValue, options)) {
                is OptionMatch.Ambiguous -> return ambiguous(wantedValue, match)
                is OptionMatch.Missing -> return SelectionOutcome.Blocked(
                    "option_not_found",
                    "“${wantedValue.take(40)}” is not a visible option for ${control.label.take(40)}. Nothing was selected.",
                    "Ask the user to confirm the available choice. Do not guess.",
                )
                is OptionMatch.Matched -> {
                    val option = match.option
                    val wantOn = optionForChecked(wantedValue, option, isCheck)
                    if (option.checked == wantOn || (!isCheck && option.selected)) {
                        continue
                    }
                    if (!ops.click(option.elementId)) return SelectionOutcome.Failed("dispatch_failed", "The option could not be tapped.")
                    state = waitForChange(state, waitMs)
                }
            }
        }
        // Verify every wanted option is now active. A radio group can only satisfy a single value.
        if (!isCheck && wanted.size > 1) {
            return SelectionOutcome.Blocked("invalid_value", "Only one option can be selected for ${control.label.take(40)}.")
        }
        var verified: List<String>? = null
        val verifyDeadline = ops.now() + waitMs
        while (!ops.interrupted()) {
            val controlNow = findSameControl(state.snapshot, control)
            val options = groupOptions(state.snapshot, controlNow ?: control)
            if (isCheck) {
                val ok = wanted.all { value ->
                    when (val m = SelectionPlanner.match(value, options)) {
                        is OptionMatch.Matched -> m.option.checked == optionForChecked(value, m.option, true)
                        else -> false
                    }
                }
                if (ok) { verified = wanted; break }
            } else {
                val match = SelectionPlanner.match(wanted.first(), options)
                if (match is OptionMatch.Matched && (match.option.checked || match.option.selected ||
                        controlNow?.let { SelectionPlanner.isAlreadySelected(it, wanted) } == true)
                ) {
                    verified = wanted
                    break
                }
            }
            if (ops.now() >= verifyDeadline) break
            ops.awaitTick(minOf(90L, (verifyDeadline - ops.now()).coerceAtLeast(1L)))
            state = ops.capture("selection_verify")
        }
        return verified?.let { SelectionOutcome.Selected(it, kind) }
            ?: if (ops.interrupted()) SelectionOutcome.Interrupted(kind)
            else SelectionOutcome.Failed("selection_unverified", "The option state could not be verified after the tap.")
    }

    /** "true"/"false" style values can switch a checkbox off; normal option labels switch it on. */
    private fun optionForChecked(query: String, option: OptionCandidate, isCheck: Boolean): Boolean {
        val q = SelectionPlanner.normalize(query)
        if (isCheck && (q == "false" || q == "no" || q == "off" || q == "unchecked" || q == "deselect")) return false
        return true
    }

    // ---------------------------------------------------------------- dropdowns

    private suspend fun selectDropdown(
        control: UiElement,
        wanted: List<String>,
        multiple: Boolean,
        kind: SelectionKind,
    ): SelectionOutcome {
        var state = ops.snapshot()
        val current = findSameControl(state.snapshot, control) ?: control
        if (!multiple && SelectionPlanner.isAlreadySelected(current, wanted)) {
            return SelectionOutcome.AlreadySelected(wanted, kind)
        }
        if (!ops.click(current.id)) {
            return SelectionOutcome.Failed("dispatch_failed", "The dropdown could not be opened. Nothing was changed.")
        }
        state = waitForChange(state, waitMs)
        var searchTried = false
        var scrollSteps = 0
        var seenOptionFingerprint = ""
        val selectedNow = ArrayList<String>()
        repeat(10) {
            if (ops.interrupted()) return SelectionOutcome.Interrupted(kind)
            val controlNow = findSameControl(state.snapshot, current) ?: current
            // After an option tap the control already shows the chosen value (popup closed).
            confirmDropdown(state.snapshot, controlNow, wanted, multiple)?.let { confirmed ->
                return SelectionOutcome.Selected(confirmed, kind)
            }
            val options = SelectionPlanner.options(state.snapshot, controlNow, opened = true)
            val search = SelectionPlanner.searchField(state.snapshot, controlNow, opened = true)
            if (options.isEmpty()) {
                // The popup may still be animating in; wait once more while time remains.
                val more = waitForChange(state, minOf(450L, waitMs))
                if (more.snapshot.signature != state.snapshot.signature) {
                    state = more
                    return@repeat
                }
                if (search != null && !searchTried) {
                    searchTried = true
                    if (!ops.typeIntoSearch(search.id, wanted.first())) {
                        return SelectionOutcome.Failed("search_failed", "The search box in the dropdown could not be filled.")
                    }
                    state = waitForChange(state, waitMs)
                    return@repeat
                }
                return SelectionOutcome.Failed("options_not_found", "The dropdown opened but no options could be read. Nothing was selected.")
            }
            val fingerprint = options.joinToString("|") { SelectionPlanner.normalize(it.label) }
            // Try each remaining wanted value against the visible options.
            val pending = if (multiple) wanted.filter { it !in selectedNow } else wanted
            var chosenAny = false
            var missing: String? = null
            for (value in pending) {
                when (val match = SelectionPlanner.match(value, options)) {
                    is OptionMatch.Ambiguous -> return ambiguous(value, match)
                    is OptionMatch.Missing -> { missing = value; break }
                    is OptionMatch.Matched -> {
                        val opt = match.option
                        if (opt.active) {
                            selectedNow += value
                            chosenAny = true
                            continue
                        }
                        if (!ops.click(opt.elementId)) {
                            return SelectionOutcome.Failed("dispatch_failed", "The option could not be tapped. Nothing was changed.")
                        }
                        selectedNow += value
                        chosenAny = true
                        state = waitForChange(state, 650L)
                        if (!multiple) {
                            val verify = verifyDropdown(state, current, wanted, false, waitMs)
                            if (verify is SelectionOutcome.Selected) return verify
                            if (ops.interrupted()) return SelectionOutcome.Interrupted(kind)
                            return@repeat
                        }
                    }
                }
            }
            if (missing == null) {
                if (!multiple && !chosenAny) {
                    // Option reported active already; verify below.
                    val verify = verifyDropdown(state, current, wanted, multiple, waitMs)
                    return verify
                }
                if (multiple && wanted.all { it in selectedNow }) {
                    return verifyDropdown(state, current, wanted, true, waitMs)
                }
                val verify = verifyDropdown(state, current, wanted, multiple, waitMs)
                if (verify is SelectionOutcome.Selected) return verify
                // Multiple selection may keep the popup open: continue choosing.
                if (!multiple) return verify
                return@repeat
            }
            // The value is not among the visible options: search, then scroll the option list.
            if (search != null && !searchTried) {
                searchTried = true
                if (!ops.typeIntoSearch(search.id, missing)) {
                    return SelectionOutcome.Failed("search_failed", "The search box in the dropdown could not be filled.")
                }
                state = waitForChange(state, waitMs)
                return@repeat
            }
            val scroller = SelectionPlanner.optionScroller(state.snapshot, current)
            if (scroller != null && scrollSteps < 4 && fingerprint != seenOptionFingerprint) {
                seenOptionFingerprint = fingerprint
                scrollSteps++
                if (ops.scroll("down", scroller.id)) {
                    state = waitForChange(state, 650L)
                    return@repeat
                }
            }
            return SelectionOutcome.Blocked(
                "option_not_found",
                "“${missing.take(40)}” is not an available option for ${control.label.take(40)}. Nothing was selected.",
                "Ask the user to confirm the available choices. Do not guess or type a free value.",
            )
        }
        return if (ops.interrupted()) SelectionOutcome.Interrupted(kind)
        else SelectionOutcome.Failed("selection_unverified", "The selection could not be verified. Inspect the field before retrying.")
    }

    private suspend fun verifyDropdown(
        stateIn: ScreenState,
        control: UiElement,
        wanted: List<String>,
        multiple: Boolean,
        timeoutMs: Long,
    ): SelectionOutcome {
        var state = stateIn
        val deadline = ops.now() + timeoutMs
        while (!ops.interrupted()) {
            val controlNow = findSameControl(state.snapshot, control) ?: control
            val confirmed = confirmDropdown(state.snapshot, controlNow, wanted, multiple)
            if (confirmed != null) return SelectionOutcome.Selected(confirmed, SelectionPlanner.controlKind(control))
            if (ops.now() >= deadline) break
            ops.awaitTick(minOf(90L, (deadline - ops.now()).coerceAtLeast(1L)))
            state = ops.capture("selection_verify")
        }
        // A popup left open after a successful option tap/choice can be dismissed for a clean verify.
        val controlNow = findSameControl(state.snapshot, control)
        if (controlNow == null) {
            ops.pressKey("back")
            val closed = waitForChange(state, 550L)
            val confirmed = confirmDropdown(closed.snapshot, control, wanted, multiple)
            if (confirmed != null) return SelectionOutcome.Selected(confirmed, SelectionPlanner.controlKind(control))
        }
        return if (ops.interrupted()) SelectionOutcome.Interrupted(SelectionPlanner.controlKind(control))
        else SelectionOutcome.Failed("selection_unverified", "The chosen option could not be verified on the field.")
    }

    private fun confirmDropdown(snapshot: ScreenSnapshot, control: UiElement?, wanted: List<String>, multiple: Boolean): List<String>? {
        if (control == null) return null
        val shown = listOf(control.selectedText, control.text, control.stateDescription, control.description)
            .map { SelectionPlanner.normalize(it) }.filter { it.isNotEmpty() }
        fun matches(value: String, text: String): Boolean {
            val q = SelectionPlanner.normalize(value)
            return text == q || (SelectionPlanner.compact(q).length >= 2 && SelectionPlanner.compact(text) == SelectionPlanner.compact(q)) ||
                text.split(',', ';', '|').any { SelectionPlanner.normalize(it) == q }
        }
        if (!multiple) {
            val q = wanted.first()
            if (shown.any { matches(q, it) }) return listOf(q)
            // Some dropdowns expose options as selected rows in the screen tree.
            val options = SelectionPlanner.options(snapshot, control, opened = false).filter { it.active }
            if (options.any { SelectionPlanner.normalize(it.label) == SelectionPlanner.normalize(q) }) return listOf(q)
            return null
        }
        val options = SelectionPlanner.options(snapshot, control, opened = false).filter { it.active }.map { it.label }
        val allText = shown.joinToString(" ")
        val ok = wanted.all { w ->
            options.any { SelectionPlanner.normalize(it) == SelectionPlanner.normalize(w) } || matches(w, allText)
        }
        return if (ok) wanted else null
    }

    // ---------------------------------------------------------------- date picker

    private suspend fun selectDate(control: UiElement, raw: String): SelectionOutcome {
        val target: LocalDate = SelectionPlanner.parseDate(raw)
            ?: return SelectionOutcome.Blocked(
                "invalid_date",
                "“${raw.take(30)}” is not a clear calendar date. Nothing was changed.",
                "Ask the user for a date such as 1995-03-12.",
            )
        var state = ops.snapshot()
        val current = findSameControl(state.snapshot, control) ?: control
        val existing = SelectionPlanner.currentDateFromControl(current)
        if (existing == target) return SelectionOutcome.AlreadySelected(listOf(SelectionPlanner.formatIso(target)), SelectionKind.DATE_PICKER)
        if (current.editable) {
            // Text date inputs use the normal verified text pipeline with a clear ISO value.
            return SelectionOutcome.TextEntry(SelectionPlanner.formatIso(target), SelectionKind.DATE_PICKER)
        }
        if (!ops.click(current.id)) {
            return SelectionOutcome.Failed("dispatch_failed", "The date picker could not be opened. Nothing was changed.")
        }
        state = waitForChange(state, waitMs)
        var navigations = 0
        repeat(14) {
            if (ops.interrupted()) return SelectionOutcome.Interrupted(SelectionKind.DATE_PICKER)
            val controlNow = findSameControl(state.snapshot, current) ?: current
            val header = SelectionPlanner.monthHeader(state.snapshot, controlNow)
            val options = SelectionPlanner.options(state.snapshot, controlNow, opened = true)
            val decision = SelectionPlanner.nextDateDecision(target, header?.first, options, controlNow, state.snapshot)
            when (decision) {
                is DatePickerDecision.AlreadySelected -> return SelectionOutcome.AlreadySelected(
                    listOf(SelectionPlanner.formatIso(target)), SelectionKind.DATE_PICKER,
                )
                is DatePickerDecision.Blocked -> return SelectionOutcome.Blocked(decision.reason, decision.message)
                is DatePickerDecision.NextMonth -> {
                    if (navigations >= 13) return SelectionOutcome.Failed("date_navigation_limit", "The calendar did not reach the target month.")
                    navigations++
                    if (!ops.click(decision.buttonElementId)) {
                        return SelectionOutcome.Failed("dispatch_failed", "The calendar month could not be changed.")
                    }
                    state = waitForChange(state, 650L)
                }
                is DatePickerDecision.SelectDay -> {
                    if (!ops.click(decision.elementId)) {
                        return SelectionOutcome.Failed("dispatch_failed", "The calendar day could not be tapped.")
                    }
                    state = waitForChange(state, 650L)
                    // Verify the confirmed date either in the field or in the picker header/selection.
                    val verify = verifyDate(state, current, target, waitMs)
                    if (verify != null) return verify
                }
            }
        }
        return if (ops.interrupted()) SelectionOutcome.Interrupted(SelectionKind.DATE_PICKER)
        else SelectionOutcome.Failed("selection_unverified", "The chosen date could not be verified.")
    }

    private suspend fun verifyDate(stateIn: ScreenState, control: UiElement, target: LocalDate, timeoutMs: Long): SelectionOutcome? {
        var state = stateIn
        val deadline = ops.now() + timeoutMs
        while (!ops.interrupted()) {
            val controlNow = findSameControl(state.snapshot, control)
            val picked = controlNow?.let { SelectionPlanner.currentDateFromControl(it) }
            val header = SelectionPlanner.monthHeader(state.snapshot, controlNow ?: control)
            val options = SelectionPlanner.options(state.snapshot, controlNow ?: control, opened = true)
            val selectedDay = target.dayOfMonth.toString()
            val daySelected = options.any { it.label.trim() == selectedDay && it.active } ||
                state.snapshot.elements.any { it.label.trim() == selectedDay && it.selected }
            if (picked == target || (picked == null && header != null && header.second == java.time.YearMonth.from(target) && daySelected)) {
                return SelectionOutcome.Selected(listOf(SelectionPlanner.formatIso(target)), SelectionKind.DATE_PICKER)
            }
            if (ops.now() >= deadline) break
            ops.awaitTick(minOf(90L, (deadline - ops.now()).coerceAtLeast(1L)))
            state = ops.capture("selection_verify")
        }
        return null
    }

    private fun ambiguous(query: String, match: OptionMatch.Ambiguous): SelectionOutcome =
        SelectionOutcome.Blocked(
            "ambiguous_option",
            "“${query.take(30)}” matches several options (${match.labels.joinToString(", ").take(80)}). Nothing was selected.",
            "Ask the user which option they mean.",
        )

    private fun findSameControl(snapshot: ScreenSnapshot, control: UiElement): UiElement? {
        snapshot.element(control.id)?.takeIf { it.role == control.role && it.editable == control.editable }?.let { return it }
        return snapshot.elements.firstOrNull { el ->
            el.role == control.role && el.editable == control.editable &&
                (control.resourceShort.isNotBlank() && el.resourceShort == control.resourceShort ||
                    el.label == control.label && FormFieldIndex.norm(el.sectionOrEmpty()) == FormFieldIndex.norm(control.sectionOrEmpty()))
        } ?: snapshot.elements.firstOrNull { el ->
            el.role == control.role && el.editable == control.editable && el.label == control.label
        }
    }

    private fun UiElement.sectionOrEmpty(): String = ""

    private suspend fun waitForChange(before: ScreenState, timeoutMs: Long): ScreenState {
        val deadline = ops.now() + timeoutMs
        var last = before
        while (!ops.interrupted() && ops.now() < deadline) {
            ops.awaitTick(minOf(90L, (deadline - ops.now()).coerceAtLeast(1L)))
            val next = ops.capture("selection_wait")
            last = next
            if (next.snapshot.signature != before.snapshot.signature ||
                next.snapshot.dialogVisible != before.snapshot.dialogVisible ||
                next.snapshot.windowTitle != before.snapshot.windowTitle
            ) return next
            if (before.snapshot.elements.isEmpty() && next.snapshot.elements.isNotEmpty()) return next
        }
        return last
    }
}
