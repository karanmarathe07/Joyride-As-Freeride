package inc.`fun`.joyride.agent.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FormFlowEngineTest {
    // ------------------------------------------------------------------ selection engine

    @Test fun dropdownOpensMatchesExactOptionSelectsAndVerifies() = runBlocking {
        val control = TestScreens.dropdown("E1", "State", 300)
        val optionMh = TestScreens.option("O1", "Maharashtra", 200)
        val optionGoa = TestScreens.option("O2", "Goa", 300)
        val initial = TestScreens.snap(listOf(control))
        val popup = TestScreens.snap(listOf(control, optionMh, optionGoa), dialog = true)
        val closed = TestScreens.snap(listOf(TestScreens.dropdown("E1", "State", 300, selected = "Maharashtra")))
        val device = FakeFormDevice(initial)
        device.onClick = { id ->
            when (id) {
                "E1" -> { device.publish(popup); true }
                "O1" -> { device.publish(closed); true }
                else -> false
            }
        }
        val outcome = SelectionEngine(device).select(control, listOf("Maharashtra"))
        assertTrue(outcome is SelectionOutcome.Selected)
        assertEquals(listOf("Maharashtra"), (outcome as SelectionOutcome.Selected).values)
        assertEquals(listOf("E1", "O1"), device.clicks)
    }

    @Test fun alreadyCorrectSelectionIsNeverChanged() = runBlocking {
        val control = TestScreens.dropdown("E1", "State", 300, selected = "Maharashtra")
        val device = FakeFormDevice(TestScreens.snap(listOf(control)))
        val outcome = SelectionEngine(device).select(control, listOf("Maharashtra"))
        assertTrue(outcome is SelectionOutcome.AlreadySelected)
        assertTrue(device.clicks.isEmpty())
    }

    @Test fun ambiguousDropdownOptionIsBlockedWithoutSelecting() = runBlocking {
        val control = TestScreens.dropdown("E1", "City", 300)
        val popup = TestScreens.snap(
            listOf(control, TestScreens.option("O1", "Pune City", 200), TestScreens.option("O2", "Pune Rural", 300)),
            dialog = true,
        )
        val device = FakeFormDevice(TestScreens.snap(listOf(control)))
        device.onClick = { id -> if (id == "E1") { device.publish(popup); true } else false }
        val outcome = SelectionEngine(device).select(control, listOf("Pune"))
        assertTrue(outcome is SelectionOutcome.Blocked)
        assertEquals("ambiguous_option", (outcome as SelectionOutcome.Blocked).status)
        assertEquals(listOf("E1"), device.clicks)
    }

    @Test fun missingDropdownOptionReportsNotFoundWithoutGuessing() = runBlocking {
        val control = TestScreens.dropdown("E1", "City", 300)
        val popup = TestScreens.snap(
            listOf(control, TestScreens.option("O1", "Mumbai", 200), TestScreens.option("O2", "Nagpur", 300)),
            dialog = true,
        )
        val device = FakeFormDevice(TestScreens.snap(listOf(control)))
        device.onClick = { id -> if (id == "E1") { device.publish(popup); true } else false }
        val outcome = SelectionEngine(device).select(control, listOf("Chennai"))
        assertTrue(outcome is SelectionOutcome.Blocked)
        assertEquals("option_not_found", (outcome as SelectionOutcome.Blocked).status)
        assertEquals(listOf("E1"), device.clicks)
    }

    @Test fun searchableDropdownTypesQueryAndSelectsFilteredOption() = runBlocking {
        val control = TestScreens.dropdown(
            "E1", "City", 300, className = "android.widget.AutoCompleteTextView",
        )
        val searchBox = TestScreens.textbox("S1", "Search options", 150, resourceId = "com.example:id/et_search").copy(windowId = 2)
        val popupOne = TestScreens.snap(
            listOf(control, searchBox, TestScreens.option("O1", "Mumbai", 250), TestScreens.option("O2", "Nagpur", 350)),
            dialog = true,
        )
        val popupTwo = TestScreens.snap(
            listOf(control, searchBox, TestScreens.option("O3", "Pune", 250)),
            dialog = true,
        )
        val closed = TestScreens.snap(listOf(TestScreens.dropdown("E1", "City", 300, selected = "Pune")))
        val device = FakeFormDevice(TestScreens.snap(listOf(control)))
        device.onClick = { id ->
            when (id) {
                "E1" -> { device.publish(popupOne); true }
                "O3" -> { device.publish(closed); true }
                else -> false
            }
        }
        device.onType = { query ->
            if (query == "Pune") { device.publish(popupTwo); true } else false
        }
        val outcome = SelectionEngine(device).select(control, listOf("Pune"))
        assertTrue(outcome is SelectionOutcome.Selected)
        assertEquals(listOf("Pune"), device.typed)
        assertEquals(listOf("E1", "O3"), device.clicks)
    }

    @Test fun radioGroupSelectsDifferentOptionAndVerifiesCheckedState() = runBlocking {
        fun radio(id: String, text: String, checked: Boolean) = UiElement(
            id = id, role = "radio", text = text, description = text, className = "android.widget.RadioButton",
            resourceId = "com.example:id/rb_gender", bounds = IntRect(60, 200, 400, 280), clickable = true, checked = checked,
        )
        val male = radio("E1", "Male", true)
        val female = radio("E2", "Female", false)
        val other = radio("E3", "Other", false)
        val device = FakeFormDevice(TestScreens.snap(listOf(male, female, other)))
        device.onClick = { id ->
            if (id == "E2") {
                device.publish(TestScreens.snap(listOf(male.copy(checked = false), female.copy(checked = true), other)))
                true
            } else false
        }
        val outcome = SelectionEngine(device).select(female, listOf("Female"))
        assertTrue(outcome is SelectionOutcome.Selected)
        // Group options are visible already: only the target option is tapped.
        assertEquals(listOf("E2"), device.clicks)
    }

    @Test fun datePickerNavigatesMonthsSelectsDayAndVerifiesDate() = runBlocking {
        val control = UiElement(
            id = "E1", role = "button", text = "Date of birth", description = "Date of birth",
            className = "android.widget.DatePicker", resourceId = "com.example:id/et_dob",
            bounds = IntRect(60, 300, 900, 400), clickable = true, windowId = 1,
        )
        fun header(month: String) = TestScreens.label("H", "$month 2025", 100).copy(windowId = 2)
        fun nav() = UiElement(
            id = "NEXT", role = "button", text = "Next month", description = "Next month",
            className = "android.widget.ImageButton", bounds = IntRect(900, 100, 980, 180),
            clickable = true, windowId = 2,
        )
        fun days() = listOf(TestScreens.option("D14", "14", 500), TestScreens.option("D15", "15", 600))
        var month = 1
        fun monthName(m: Int) = listOf("January", "February", "March")[m - 1]
        fun popup(): ScreenSnapshot = TestScreens.snap(listOf(header(monthName(month)), nav()) + days(), dialog = true)
        val device = FakeFormDevice(TestScreens.snap(listOf(control)))
        device.onClick = { id ->
            when (id) {
                "E1" -> { device.publish(popup()); true }
                "NEXT" -> { if (month < 3) { month += 1; device.publish(popup()); true } else false }
                "D15" -> {
                    device.publish(TestScreens.snap(listOf(control.copy(stateDescription = "2025-03-15", selectedText = "2025-03-15"))))
                    true
                }
                else -> false
            }
        }
        val outcome = SelectionEngine(device).select(control, listOf("2025-03-15"))
        assertTrue(outcome is SelectionOutcome.Selected)
        assertEquals(listOf("2025-03-15"), (outcome as SelectionOutcome.Selected).values)
        assertEquals(listOf("E1", "NEXT", "NEXT", "D15"), device.clicks)
        assertFalse(device.clicks.contains("Submit"))
    }

    @Test fun datePickerWithUnreadableMonthBlocksInsteadOfGuessing() = runBlocking {
        val control = UiElement(
            id = "E1", role = "button", text = "Date of birth", description = "Date of birth",
            className = "android.widget.DatePicker", resourceId = "com.example:id/et_dob",
            bounds = IntRect(60, 300, 900, 400), clickable = true, windowId = 1,
        )
        val popup = TestScreens.snap(listOf(TestScreens.label("H", "Choose", 100).copy(windowId = 2), TestScreens.option("D15", "15", 600)), dialog = true)
        val device = FakeFormDevice(TestScreens.snap(listOf(control)))
        device.onClick = { id -> if (id == "E1") { device.publish(popup); true } else false }
        val outcome = SelectionEngine(device).select(control, listOf("2025-03-15"))
        assertTrue(outcome is SelectionOutcome.Blocked)
        assertEquals("date_header_unreadable", (outcome as SelectionOutcome.Blocked).status)
        assertEquals(listOf("E1"), device.clicks)
    }

    @Test fun editableDateControlUsesVerifiedTextEntryWithIsoValue() = runBlocking {
        val control = TestScreens.textbox("E1", "Date of birth", 300, inputType = 4)
        val device = FakeFormDevice(TestScreens.snap(listOf(control)))
        val outcome = SelectionEngine(device).select(control, listOf("12/03/2025"))
        assertTrue(outcome is SelectionOutcome.TextEntry)
        assertEquals("2025-03-12", (outcome as SelectionOutcome.TextEntry).text)
        assertTrue(device.clicks.isEmpty())
    }

    // ------------------------------------------------------------------ scroll recovery engine

    private fun pageSnapshots(): List<ScreenSnapshot> {
        val page0 = TestScreens.snap(
            listOf(
                TestScreens.label("P0H", "Personal information", 120),
                TestScreens.label("P0L", "Full name", 220),
                TestScreens.textbox("P0F", "Full name", 280),
                TestScreens.label("P0D", "Education", 500),
                TestScreens.label("P0E", "Degree", 580),
                TestScreens.textbox("P0G", "Degree", 640),
            ),
            title = "Apply — page 1",
        )
        val page1 = TestScreens.snap(
            listOf(
                TestScreens.label("P1H", "Work experience", 120),
                TestScreens.label("P1L", "Work experience", 220),
                TestScreens.textbox("P1F", "Work experience", 280),
            ),
            title = "Apply — page 2",
        )
        val page2 = TestScreens.snap(
            listOf(
                TestScreens.label("P2H", "Documents", 120),
                TestScreens.label("P2L", "PIN code", 220),
                TestScreens.textbox("P2F", "PIN code", 280),
            ),
            title = "Apply — page 3",
        )
        return listOf(page0, page1, page2)
    }

    @Test fun scrollRecoveryFindsFieldOnLowerPageAndReinspectsEveryScroll() = runBlocking {
        val pages = pageSnapshots()
        var page = 0
        val device = FakeFormDevice(pages[0])
        device.onScroll = { dir ->
            val next = if (dir == "down") page + 1 else page - 1
            if (next in pages.indices) { page = next; device.publish(pages[page]); true } else false
        }
        val tracker = FormTracker()
        val inspectedPerStep = ArrayList<Int>()
        val outcome = ScrollRecoveryEngine(device, tracker).findField(
            onStep = { _, index -> inspectedPerStep += index.fields.size },
        ) { it.label == "Work experience" }
        assertTrue(outcome.found)
        assertEquals("Work experience", outcome.field?.label)
        assertEquals(1, outcome.steps)
        assertEquals(listOf("down"), device.scrolls)
        assertEquals(1, inspectedPerStep.size)
        assertTrue(outcome.index.version == outcome.state.snapshot.version)
    }

    @Test fun scrollRecoveryStopsBoundedWhenFieldIsMissing() = runBlocking {
        val pages = pageSnapshots()
        var page = 0
        val device = FakeFormDevice(pages[0])
        device.onScroll = { dir ->
            val next = if (dir == "down") page + 1 else page - 1
            if (next in pages.indices) { page = next; device.publish(pages[page]); true } else false
        }
        val outcome = ScrollRecoveryEngine(device, FormTracker(), maxSteps = 10).findField { it.label == "Passport number" }
        assertFalse(outcome.found)
        assertTrue(outcome.stopReason in setOf("scroll_unavailable", "no_new_information", "cycle_without_progress", "step_budget"))
        assertTrue("steps=${outcome.steps}", outcome.steps <= 6)
        assertTrue("scrolls=${device.scrolls.size}", device.scrolls.size <= 6)
    }

    @Test fun scrollRecoveryDetectsABACycleWithoutInfiniteScrolling() = runBlocking {
        val pageA = TestScreens.snap(
            listOf(TestScreens.label("A1", "Personal information", 120), TestScreens.textbox("AF", "Full name", 280)),
            title = "Page A",
        )
        val pageB = TestScreens.snap(
            listOf(TestScreens.label("B1", "Work experience", 120), TestScreens.textbox("BF", "Company", 280)),
            title = "Page B",
        )
        var showB = false
        val device = FakeFormDevice(pageA)
        device.onScroll = { _ ->
            showB = !showB
            device.publish(if (showB) pageB else pageA)
            true
        }
        val outcome = ScrollRecoveryEngine(device, FormTracker(), maxSteps = 6).findField { it.label == "Passport number" }
        assertFalse(outcome.found)
        assertEquals("cycle_without_progress", outcome.stopReason)
        assertTrue("steps=${outcome.steps}", outcome.steps <= 4)
        assertTrue("scrolls=${device.scrolls.size}", device.scrolls.size <= 4)
    }

    @Test fun scrollRecoveryStopsImmediatelyOnInterruption() = runBlocking {
        val pages = pageSnapshots()
        var page = 0
        val device = FakeFormDevice(pages[0])
        device.onScroll = { dir ->
            val next = if (dir == "down") page + 1 else page - 1
            if (next in pages.indices) {
                page = next
                device.publish(pages[page])
                device.interruptedFlag = true
                true
            } else false
        }
        val outcome = ScrollRecoveryEngine(device, FormTracker()).findField { it.label == "Passport number" }
        assertFalse(outcome.found)
        assertEquals("interrupted", outcome.stopReason)
        assertTrue(device.scrolls.size <= 2)
    }

    @Test fun trackerProgressAndStatusesStayValueFree() {
        val control = TestScreens.textbox("E1", "Full name", 200)
        val city = TestScreens.dropdown("E2", "City", 400)
        val tracker = FormTracker()
        val index = tracker.inspect(TestScreens.snap(listOf(control, city), title = "Apply"))
        assertEquals(2, index.fields.size)
        val p0 = tracker.progress()
        assertEquals(2, p0.total)
        assertEquals(0, p0.verified)
        tracker.setStatus(index.fields[0].key, FieldState.VERIFIED)
        val p1 = tracker.progress()
        assertEquals(1, p1.verified)
        assertEquals(1, p1.pending)
        assertEquals("Filling 1 of 2", "Filling ${p1.verified} of ${p1.total}")
        assertFalse(tracker.summaryLine().contains("Maharashtra"))
        // Re-inspecting after a scroll keeps status by stable field key.
        val afterScroll = tracker.inspect(TestScreens.snap(listOf(control, city), title = "Apply", version = 2))
        assertEquals(FieldState.VERIFIED, afterScroll.fields[0].status)
    }
}
