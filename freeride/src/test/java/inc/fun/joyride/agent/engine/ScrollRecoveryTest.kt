package inc.`fun`.joyride.agent.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollRecoveryTest {
    private fun vp(vararg anchors: String) = anchors.toSet()

    @Test fun repeatedViewportCycleAStopWithNoProgress() {
        val recovery = ScrollRecovery()
        recovery.start(vp("A"))
        val first = recovery.afterScroll(ScrollDirection.DOWN, vp("B"), newFields = 2, resolvedErrors = 0, pendingErrors = 1)
        assertTrue(first is ScrollDecision.Continue)
        // A -> B -> A with nothing new is a repeated cycle and must stop.
        val second = recovery.afterScroll(ScrollDirection.DOWN, vp("A"), newFields = 0, resolvedErrors = 0, pendingErrors = 1)
        assertTrue(second is ScrollDecision.Stop)
        assertEquals("cycle_without_progress", (second as ScrollDecision.Stop).reason)
        assertEquals(2, recovery.stepsTaken())
        assertEquals(2, recovery.visitedCount())
    }

    @Test fun twoConsecutiveScrollsWithoutNewInformationStop() {
        val recovery = ScrollRecovery()
        recovery.start(vp("A"))
        val first = recovery.afterScroll(ScrollDirection.DOWN, vp("B"), newFields = 0, resolvedErrors = 0, pendingErrors = 1)
        assertEquals(ScrollDecision.Continue(ScrollDirection.DOWN), first)
        val second = recovery.afterScroll(ScrollDirection.DOWN, vp("C"), newFields = 0, resolvedErrors = 0, pendingErrors = 1)
        assertTrue(second is ScrollDecision.Stop)
        assertEquals("no_new_information", (second as ScrollDecision.Stop).reason)
    }

    @Test fun progressResetsTheNoInformationCounter() {
        val recovery = ScrollRecovery()
        recovery.start(vp("A"))
        assertTrue(recovery.afterScroll(ScrollDirection.DOWN, vp("B"), 0, 0, 2) is ScrollDecision.Continue)
        // New field resets the counter.
        assertTrue(recovery.afterScroll(ScrollDirection.DOWN, vp("C"), 1, 0, 2) is ScrollDecision.Continue)
        // A resolved error also counts as progress.
        assertTrue(recovery.afterScroll(ScrollDirection.DOWN, vp("D"), 0, 1, 1) is ScrollDecision.Continue)
        // One more empty scroll is only the first without new information.
        assertTrue(recovery.afterScroll(ScrollDirection.DOWN, vp("E"), 0, 0, 1) is ScrollDecision.Continue)
    }

    @Test fun stopsWhenAllErrorsAreResolvedOrTheStepBudgetIsReached() {
        val done = ScrollRecovery()
        done.start(vp("A"))
        val resolved = done.afterScroll(ScrollDirection.DOWN, vp("B"), 0, 0, pendingErrors = 0)
        assertEquals("no_pending_errors", (resolved as ScrollDecision.Stop).reason)

        val budget = ScrollRecovery(maxSteps = 3)
        budget.start(vp("A"))
        assertTrue(budget.afterScroll(ScrollDirection.UP, vp("B"), 1, 0, 1) is ScrollDecision.Continue)
        assertTrue(budget.afterScroll(ScrollDirection.UP, vp("C"), 1, 0, 1) is ScrollDecision.Continue)
        assertTrue(budget.afterScroll(ScrollDirection.UP, vp("D"), 1, 0, 1) is ScrollDecision.Continue)
        val capped = budget.afterScroll(ScrollDirection.UP, vp("E"), 1, 0, 1)
        assertEquals("step_budget", (capped as ScrollDecision.Stop).reason)
    }

    @Test fun viewportAnchorsAndNewFieldCountingAreStable() {
        fun label(id: String, text: String, top: Int) = UiElement(
            id = id, role = "text", text = text, bounds = IntRect(0, top, 200, top + 20),
        )
        fun input(id: String, top: Int) = UiElement(
            id = id, role = "textbox", hint = "Field $id", editable = true,
            bounds = IntRect(0, top, 200, top + 40), resourceId = "et_$id",
        )
        val snap = ScreenSnapshot(
            version = 1, packageName = "com.example", screenWidth = 1000, screenHeight = 2000,
            elements = listOf(
                label("E1", "Header", 10), label("E2", "Top", 40), label("E3", "Middle", 100),
                input("E4", 140), label("E5", "Footer", 900),
            ),
        )
        val anchors = ScrollRecovery.viewportAnchors(snap)
        assertTrue(anchors.contains("Header"))
        assertTrue(anchors.contains("Footer"))

        val seen = HashSet<FieldKey>()
        val index = FormFieldIndex.build(snap)
        assertEquals(1, ScrollRecovery.newFields(seen, index))
        assertEquals(0, ScrollRecovery.newFields(seen, index))
    }
}
