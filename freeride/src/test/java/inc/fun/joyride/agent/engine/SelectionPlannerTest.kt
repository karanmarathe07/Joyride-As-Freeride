package inc.`fun`.joyride.agent.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth

class SelectionPlannerTest {
    private fun option(id: String, label: String) =
        OptionCandidate(elementId = id, label = label, role = "button", windowId = 2)

    @Test fun exactAndUniqueContainsMatchingButNeverAmbiguous() {
        val options = listOf(option("O1", "Maharashtra"), option("O2", "Maharashtra - MH"), option("O3", "Goa"))
        val exact = SelectionPlanner.match("Maharashtra", options)
        assertTrue(exact is OptionMatch.Matched)
        assertEquals("O1", (exact as OptionMatch.Matched).option.elementId)

        val contains = SelectionPlanner.match("India", listOf(option("O1", "India (+91)"), option("O2", "Indonesia")))
        assertTrue(contains is OptionMatch.Matched)
        assertEquals("O1", (contains as OptionMatch.Matched).option.elementId)

        val ambiguous = SelectionPlanner.match("Pune", listOf(option("O1", "Pune City"), option("O2", "Pune Rural")))
        assertTrue(ambiguous is OptionMatch.Ambiguous)
        assertEquals(2, (ambiguous as OptionMatch.Ambiguous).labels.size)

        val missing = SelectionPlanner.match("Chennai", listOf(option("O1", "Mumbai"), option("O2", "Pune")))
        assertTrue(missing is OptionMatch.Missing)
    }

    @Test fun disabledOptionsAreIgnored() {
        val options = listOf(
            OptionCandidate(elementId = "O1", label = "Pune", enabled = false),
            OptionCandidate(elementId = "O2", label = "Mumbai", enabled = true),
        )
        assertTrue(SelectionPlanner.match("Pune", options) is OptionMatch.Missing)
        assertTrue(SelectionPlanner.match("Mumbai", options) is OptionMatch.Matched)
    }

    @Test fun parsesCommonDateLayoutsAndRejectsVagueText() {
        assertEquals(LocalDate.of(2025, 3, 12), SelectionPlanner.parseDate("2025-03-12"))
        assertEquals(LocalDate.of(2025, 3, 12), SelectionPlanner.parseDate("12/03/2025"))
        assertEquals(LocalDate.of(2025, 3, 12), SelectionPlanner.parseDate("12 March 2025"))
        assertEquals(LocalDate.of(2025, 3, 12), SelectionPlanner.parseDate("March 12, 2025"))
        assertNull(SelectionPlanner.parseDate("next month"))
        assertNull(SelectionPlanner.parseDate(""))
        assertEquals("2025-03-12", SelectionPlanner.formatIso(LocalDate.of(2025, 3, 12)))
    }

    @Test fun parsesMonthHeadersAndPlansNavigation() {
        assertEquals(YearMonth.of(2025, 3), SelectionPlanner.parseMonthHeader("March 2025"))
        assertEquals(YearMonth.of(2025, 3), SelectionPlanner.parseMonthHeader("Mar 2025"))
        assertNull(SelectionPlanner.parseMonthHeader("Select a date"))

        val header = TestScreens.label("H", "March 2025", 100)
        val navPrev = OptionCandidate("", "").let {
            UiElement(
                id = "NAV_PREV", role = "button", description = "Previous month", clickable = true,
                bounds = IntRect(40, 100, 100, 160), windowId = 2,
            )
        }
        val navNext = UiElement(
            id = "NAV_NEXT", role = "button", description = "Next month", clickable = true,
            bounds = IntRect(900, 100, 960, 160), windowId = 2,
        )
        val day15 = TestScreens.option("D15", "15", 500)
        val snapshot = TestScreens.snap(listOf(header, navPrev, navNext, day15), dialog = true)
        val control = UiElement(id = "C", role = "button", description = "Date of birth", bounds = IntRect(60, 300, 900, 400), windowId = 1)
        val options = listOf(
            OptionCandidate("D15", "15"),
            OptionCandidate("D1", "1"),
        )

        val forward = SelectionPlanner.nextDateDecision(LocalDate.of(2025, 5, 15), "March 2025", options, control, snapshot)
        assertTrue(forward is DatePickerDecision.NextMonth)
        assertEquals(2, (forward as DatePickerDecision.NextMonth).delta)
        assertEquals("NAV_NEXT", forward.buttonElementId)

        val backward = SelectionPlanner.nextDateDecision(LocalDate.of(2025, 1, 15), "March 2025", options, control, snapshot)
        assertEquals("NAV_PREV", (backward as DatePickerDecision.NextMonth).buttonElementId)

        val same = SelectionPlanner.nextDateDecision(LocalDate.of(2025, 3, 15), "March 2025", options, control, snapshot)
        assertTrue(same is DatePickerDecision.SelectDay)
        assertEquals("D15", (same as DatePickerDecision.SelectDay).elementId)

        val missingDay = SelectionPlanner.nextDateDecision(LocalDate.of(2025, 3, 22), "March 2025", options, control, snapshot)
        assertTrue(missingDay is DatePickerDecision.Blocked)
        assertEquals("day_not_available", (missingDay as DatePickerDecision.Blocked).reason)

        val unreadable = SelectionPlanner.nextDateDecision(LocalDate.of(2025, 3, 15), "Choose", options, control, snapshot)
        assertEquals("date_header_unreadable", (unreadable as DatePickerDecision.Blocked).reason)
    }

    @Test fun classifiesControlsAndNeverChangesACorrectSelection() {
        val spinner = UiElement(
            id = "E1", role = "dropdown", description = "State", hint = "State",
            resourceId = "com.example:id/sp_state", className = "android.widget.Spinner",
            bounds = IntRect(0, 0, 500, 100), clickable = true,
        )
        assertEquals(SelectionKind.SPINNER, SelectionPlanner.controlKind(spinner))
        assertTrue(SelectionPlanner.looksLikeDropdown(spinner))

        val searchable = spinner.copy(description = "Search city", hint = "Search city", resourceId = "com.example:id/et_city")
        assertEquals(SelectionKind.SEARCHABLE_DROPDOWN, SelectionPlanner.controlKind(searchable))

        val dateInput = TestScreens.textbox("E2", "Date of birth", 100, inputType = 4)
        assertEquals(SelectionKind.DATE_PICKER, SelectionPlanner.controlKind(dateInput))

        val radio = UiElement(id = "E3", role = "radio", text = "Male", bounds = IntRect(0, 0, 100, 100))
        assertEquals(SelectionKind.RADIO_GROUP, SelectionPlanner.controlKind(radio))

        val selected = spinner.copy(stateDescription = "Maharashtra")
        assertTrue(SelectionPlanner.isAlreadySelected(selected, listOf("Maharashtra")))
        assertFalse(SelectionPlanner.isAlreadySelected(selected, listOf("Goa")))
        assertNull(SelectionPlanner.parseMonthHeader(""))
    }

    @Test fun optionsComeFromPopupWindowAndSkipTheControl() {
        val control = TestScreens.dropdown("E1", "State", 300)
        val popupControl = control.copy(windowId = 1)
        val o1 = TestScreens.option("O1", "Maharashtra", 200)
        val o2 = TestScreens.option("O2", "Goa", 300)
        val snap = TestScreens.snap(listOf(popupControl, o1, o2), dialog = true)
        val options = SelectionPlanner.options(snap, control, opened = true)
        assertEquals(listOf("Maharashtra", "Goa"), options.map { it.label })
        assertNotNull(SelectionPlanner.match("Goa", options))
    }
}
