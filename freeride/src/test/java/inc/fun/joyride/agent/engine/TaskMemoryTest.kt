package inc.`fun`.joyride.agent.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskMemoryTest {
    private var now = 1000L

    private fun memory(budget: TaskBudget = TaskBudget()) =
        TaskMemory(budget = budget, startedAtMs = 1000L, clock = { now })

    private fun result(
        success: Boolean = true,
        status: String = "verified",
        durationMs: Long = 10,
        verified: Boolean = true,
        dispatched: Boolean = true,
        stale: Boolean = false,
    ) = ActionResult(
        success = success,
        action = "tap",
        status = status,
        dispatched = dispatched,
        verified = verified,
        durationMs = durationMs,
        stale = stale,
    )

    @Test fun planLifecycleAndFinish() {
        val mem = memory()
        assertTrue(mem.setPlan(listOf(" Open app ", "Tap send"), null))
        assertEquals(0, mem.activePlanIndex())
        assertEquals(StepStatus.ACTIVE, mem.planSteps()[0].status)
        assertEquals(StepStatus.PENDING, mem.planSteps()[1].status)

        assertTrue(mem.setPlan(listOf("Open app", "Tap send"), 1))
        assertEquals(1, mem.activePlanIndex())
        assertEquals(StepStatus.DONE, mem.planSteps()[0].status)
        assertEquals(StepStatus.ACTIVE, mem.planSteps()[1].status)
        assertEquals(2, mem.planUpdates)

        assertFalse(mem.setPlan(emptyList(), null))
        mem.startNextTask("done it")
        assertFalse(mem.finished)
        assertEquals("", mem.finishSummary)
        assertEquals("done it", mem.objective)
        assertTrue(mem.planSteps().isEmpty())
    }

    @Test fun timeBudgetBlocksAfterDeadline() {
        val mem = memory(TaskBudget(maxDurationMs = 5000))
        now = 1000L + 5000L
        assertTrue(mem.checkBudget(now, mutating = true).allowed)
        now += 1
        val check = mem.checkBudget(now, mutating = true)
        assertFalse(check.allowed)
        assertEquals("time_budget", check.code)
    }

    @Test fun toolCallBudgetBlocksReadsAndMutations() {
        val mem = memory(TaskBudget(maxToolCalls = 2))
        mem.recordRead("Read screen", 5, 1)
        mem.recordRead("Read screen", 5, 1)
        assertEquals("tool_call_budget", mem.checkBudget(1000L, mutating = false).code)
        assertTrue(mem.toolCallsExhausted())
    }

    @Test fun mutationBudgetOnlyBlocksMutations() {
        val mem = memory(TaskBudget(maxToolCalls = 100, maxMutations = 2))
        repeat(2) {
            mem.recordResult("tap:E1", "Tap E1", result(), 11L, 12L, isMutation = true, countMutation = true)
        }
        assertEquals("mutation_budget", mem.checkBudget(1000L, mutating = true).code)
        assertTrue(mem.checkBudget(1000L, mutating = false).allowed)
    }

    @Test fun recoveryBudgetBlocksWhenExhausted() {
        val mem = memory(TaskBudget(maxRecoveryAttempts = 2))
        mem.countRecovery()
        assertTrue(mem.checkBudget(1000L, mutating = true).allowed)
        mem.countRecovery()
        assertEquals("recovery_budget", mem.checkBudget(1000L, mutating = true).code)
    }

    @Test fun consecutiveFailureBudgetBlocks() {
        val mem = memory()
        repeat(4) { mem.recordRejected("tap_element", "Tap E1", "missing_element", "gone") }
        assertEquals(4, mem.consecutiveFailures)
        assertEquals("failure_budget", mem.checkBudget(1000L, mutating = false).code)
        // A later success resets the failure streak.
        mem.recordResult("read", "Read screen", result(), 1L, 2L, isMutation = false, countMutation = false)
        assertEquals(0, mem.consecutiveFailures)
    }

    @Test fun loopDetectionAfterSameActionOnSameScreen() {
        val mem = memory()
        mem.recordResult("tap:E1", "Tap E1", result(), 42L, 43L, isMutation = true, countMutation = true)
        assertFalse(mem.wouldRepeat("tap:E1", 42L))
        mem.recordResult("tap:E1", "Tap E1", result(), 42L, 43L, isMutation = true, countMutation = true)
        assertTrue(mem.wouldRepeat("tap:E1", 42L))
        assertFalse(mem.wouldRepeat("tap:E1", 999L))
        assertFalse(mem.wouldRepeat("tap:E2", 42L))
    }

    @Test fun staleResultsAreCountedSeparately() {
        val mem = memory()
        mem.recordResult(
            "tap:E1", "Tap E1",
            result(success = false, status = "stale", verified = false, dispatched = false, stale = true),
            1L, 2L, isMutation = true, countMutation = false,
        )
        assertEquals(1, mem.staleRejections)
        assertEquals(1, mem.failures)
        assertEquals(0, mem.mutations)
    }

    @Test fun latencyPercentilesAndMetrics() {
        val mem = memory()
        listOf(30L, 10L, 20L).forEachIndexed { i, ms ->
            mem.recordResult(
                "tap:E$i", "Tap",
                result(durationMs = ms),
                i.toLong(), i.toLong(), isMutation = false, countMutation = false,
            )
        }
        assertEquals(10L, mem.percentileLatency(0.0))
        assertEquals(20L, mem.percentileLatency(0.5))
        assertEquals(30L, mem.percentileLatency(1.0))
        val metrics = mem.metrics()
        assertEquals(3, metrics.toolCalls)
        assertEquals(3, metrics.verifiedActions)
        assertEquals(60L, metrics.totalActionMs)
        assertEquals(listOf(10L, 20L, 30L), metrics.latenciesMs)
    }

    @Test fun readCountsPerSignature() {
        val mem = memory()
        assertEquals(1, mem.noteRead(7L))
        assertEquals(2, mem.noteRead(7L))
        assertEquals(1, mem.noteRead(8L))
    }

    @Test fun objectiveAppsAndProgress() {
        val mem = memory()
        mem.setObjective("  Send hello to Ana  ")
        assertEquals("Send hello to Ana", mem.objective)
        mem.noteApp("com.whatsapp", "WhatsApp")
        mem.noteApp("lockscreen", "Lock")
        assertTrue(mem.setPlan(listOf("Open chat", "Type message"), null))
        mem.recordRead("Read screen", 12, 3)
        now = 2500L
        val progress = mem.toProgress(
            phase = AgentPhase.ACTING,
            title = "Working",
            detail = "Tap E1",
            providerLabel = "Gemini Live",
            live = true,
        )
        assertEquals(1500L, progress.elapsedMs)
        assertEquals(1, progress.actions)
        assertEquals(AgentPhase.ACTING, progress.phase)
        assertEquals("Open chat", progress.activeStepText)
        assertEquals(12L, progress.lastLatencyMs)
        assertTrue(progress.live)
    }

    @Test fun contextSummaryIncludesGoalPlanAndRecentSteps() {
        val mem = memory()
        mem.setObjective("Order lunch")
        mem.setPlan(listOf("Open app", "Checkout"), null)
        mem.recordRead("Read screen", 5, 1)
        val summary = mem.contextSummary()
        assertTrue(summary.contains("Goal: Order lunch"))
        assertTrue(summary.contains("Open app"))
        assertTrue(summary.contains("Read screen"))
    }

    @Test fun confirmationAndInterruptionCounters() {
        val mem = memory()
        mem.noteConfirmationRequested()
        mem.noteConfirmationDenied()
        mem.noteBargeIn()
        assertEquals(1, mem.confirmations)
        assertEquals(1, mem.confirmationDenied)
        assertEquals(1, mem.bargeIns)
        assertEquals(1, mem.metrics().confirmations)
    }

    @Test fun interruptedResultDoesNotCountAsFailure() {
        val mem = memory()
        mem.recordResult(
            "tap:E1", "Tap E1",
            ActionResult(
                success = false, action = "tap", status = "interrupted",
                interrupted = true, durationMs = 3,
            ),
            1L, 1L, isMutation = true, countMutation = false,
        )
        assertEquals(1, mem.interruptions)
        assertEquals(0, mem.failures)
        assertEquals(0, mem.consecutiveFailures)
    }
}
