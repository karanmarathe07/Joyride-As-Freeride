package inc.`fun`.joyride.agent.engine

data class ActionRecord(
    val atMs: Long,
    val summary: String,
    val status: String,
    val success: Boolean,
    val verified: Boolean,
    val screenChanged: Boolean,
    val screenVersion: Int,
    val durationMs: Long,
    val verifyMs: Long,
    val message: String = "",
)

data class BudgetCheck(val allowed: Boolean, val code: String = "", val message: String = "")

data class MemoryMetrics(
    val toolCalls: Int = 0,
    val mutations: Int = 0,
    val verifiedActions: Int = 0,
    val failures: Int = 0,
    val consecutiveFailures: Int = 0,
    val staleRejections: Int = 0,
    val confirmations: Int = 0,
    val confirmationDenied: Int = 0,
    val interruptions: Int = 0,
    val recoveryAttempts: Int = 0,
    val totalActionMs: Long = 0,
    val totalVerifyMs: Long = 0,
    val maxActionMs: Long = 0,
    val latenciesMs: List<Long> = emptyList(),
    val planUpdates: Int = 0,
)

/** Task-local plan, bounded action memory, loop detection and budget accounting. */
class TaskMemory(
    val budget: TaskBudget = TaskBudget(),
    private val startedAtMs: Long,
    private val clock: () -> Long,
    private val onObjectiveChanged: ((previous: String, next: String) -> Unit)? = null,
    private val onTaskCleared: ((reason: String) -> Unit)? = null,
) {
    private val records = ArrayDeque<ActionRecord>()
    private val loopCounts = HashMap<String, Int>()
    private val readCounts = HashMap<Long, Int>()
    private val appsSeen = LinkedHashSet<String>()
    private val latencies = ArrayDeque<Long>()
    private var plan = emptyList<PlanStep>()
    private var planStepsRaw = emptyList<String>()
    private var activeStep = -1

    var objective: String = ""
        private set
    var finished: Boolean = false
        private set
    var finishSummary: String = ""
        private set
    var lastError: String = ""
        private set
    var toolCalls: Int = 0
        private set
    var mutations: Int = 0
        private set
    var verifiedActions: Int = 0
        private set
    var failures: Int = 0
        private set
    var consecutiveFailures: Int = 0
        private set
    var staleRejections: Int = 0
        private set
    var confirmations: Int = 0
        private set
    var confirmationDenied: Int = 0
        private set
    var interruptions: Int = 0
        private set
    var bargeIns: Int = 0
        private set
    var recoveryAttempts: Int = 0
        private set
    var totalActionMs: Long = 0
        private set
    var totalVerifyMs: Long = 0
        private set
    var maxActionMs: Long = 0
        private set
    var planUpdates: Int = 0
        private set
    var lastRecord: ActionRecord? = null
        private set

    fun setObjective(text: String) {
        if (text.isBlank()) return
        val next = text.trim().take(500)
        val previous = objective
        if (previous.isNotBlank() && inc.`fun`.joyride.agent.memory.TaskMemoryCache.isNewObjective(previous, next)) {
            records.clear()
            lastRecord = null
            lastError = ""
            onObjectiveChanged?.invoke(previous, next)
        }
        objective = next
    }

    fun noteApp(packageName: String, appLabel: String) {
        if (packageName.isBlank() || packageName == "lockscreen") return
        val name = appLabel.ifBlank { packageName }
        appsSeen.remove(name)
        appsSeen.add(name)
        while (appsSeen.size > 8) appsSeen.remove(appsSeen.first())
    }

    fun setPlan(steps: List<String>, activeIndex: Int?): Boolean {
        val cleaned = steps.map { it.replace(Regex("\\s+"), " ").trim().take(90) }.filter { it.isNotEmpty() }.take(8)
        if (cleaned.isEmpty()) return false
        val samePlan = cleaned == planStepsRaw
        val nextActive = when {
            activeIndex != null -> activeIndex.coerceIn(0, cleaned.size - 1)
            samePlan && activeStep in cleaned.indices -> activeStep
            samePlan -> cleaned.indices.firstOrNull { plan.getOrNull(it)?.status != StepStatus.DONE } ?: (cleaned.size - 1)
            else -> 0
        }
        planStepsRaw = cleaned
        activeStep = nextActive
        plan = cleaned.mapIndexed { index, text ->
            PlanStep(
                text,
                when {
                    index < nextActive -> StepStatus.DONE
                    index == nextActive -> StepStatus.ACTIVE
                    else -> StepStatus.PENDING
                },
            )
        }
        planUpdates++
        return true
    }

    fun startNextTask(objective: String = "") {
        onTaskCleared?.invoke("next_task")
        if (objective.isNotBlank()) {
            this.objective = objective.trim().take(500)
        }
        records.clear()
        lastRecord = null
        finished = false
        finishSummary = ""
        plan = emptyList()
        planStepsRaw = emptyList()
        activeStep = -1
        lastError = ""
        consecutiveFailures = 0
        // Keep all budget counters for the live session, preventing endless work across tasks.
    }

    fun noteBargeIn() {
        bargeIns++
    }

    fun noteConfirmationRequested() {
        confirmations++
    }

    fun noteConfirmationDenied() {
        confirmationDenied++
    }

    fun countStale() {
        staleRejections++
    }

    fun countRecovery() {
        recoveryAttempts++
    }

    fun toolCallsExhausted(): Boolean = toolCalls >= budget.maxToolCalls

    fun checkBudget(nowMs: Long, mutating: Boolean): BudgetCheck {
        val elapsed = nowMs - startedAtMs
        if (elapsed > budget.maxDurationMs) {
            return BudgetCheck(false, "time_budget", "Task time budget reached (${budget.maxDurationMs / 1000}s). Stop and report what was completed.")
        }
        if (toolCalls >= budget.maxToolCalls) {
            return BudgetCheck(false, "tool_call_budget", "Task tool-call budget reached (${budget.maxToolCalls}). Stop and report what was completed.")
        }
        if (mutating && mutations >= budget.maxMutations) {
            return BudgetCheck(false, "mutation_budget", "Task mutation budget reached (${budget.maxMutations}). Stop and report what was completed.")
        }
        if (recoveryAttempts >= budget.maxRecoveryAttempts) {
            return BudgetCheck(false, "recovery_budget", "Too many recovery attempts. Stop and report the blocker to the user.")
        }
        if (consecutiveFailures >= budget.maxConsecutiveFailures) {
            return BudgetCheck(false, "failure_budget", "Too many failed steps in a row (${budget.maxConsecutiveFailures}). Stop and report the blocker to the user.")
        }
        return BudgetCheck(true)
    }

    private fun loopKey(screenSignature: Long, actionKey: String) = "$screenSignature:$actionKey"

    fun wouldRepeat(actionKey: String, screenSignature: Long): Boolean =
        (loopCounts[loopKey(screenSignature, actionKey)] ?: 0) >= budget.maxSameActionOnSameScreen

    fun noteRead(screenSignature: Long): Int {
        val count = (readCounts[screenSignature] ?: 0) + 1
        readCounts[screenSignature] = count
        if (readCounts.size > 48) {
            val oldest = readCounts.keys.firstOrNull()
            if (oldest != null) readCounts.remove(oldest)
        }
        return count
    }

    fun recordRejected(rawName: String, summary: String, status: String, message: String) {
        toolCalls++
        failures++
        consecutiveFailures++
        lastError = message.take(200)
        pushRecord(ActionRecord(clock(), summary.take(120), status, false, false, false, 0, 0, 0, message.take(180)))
    }

    fun recordRead(summary: String, durationMs: Long, screenVersion: Int, countToolCall: Boolean = true) {
        if (countToolCall) toolCalls++
        totalActionMs += durationMs.coerceAtLeast(0)
        maxActionMs = maxOf(maxActionMs, durationMs)
        pushRecord(ActionRecord(clock(), summary.take(120), "observed", true, true, false, screenVersion, durationMs, 0))
    }

    fun recordResult(
        actionKey: String,
        summary: String,
        result: ActionResult,
        baselineSignature: Long,
        screenSignature: Long,
        isMutation: Boolean,
        countMutation: Boolean,
        countToolCall: Boolean = true,
    ) {
        if (countToolCall) toolCalls++
        if (isMutation && countMutation) mutations++
        totalActionMs += result.durationMs.coerceAtLeast(0)
        totalVerifyMs += result.verifyMs.coerceAtLeast(0)
        maxActionMs = maxOf(maxActionMs, result.durationMs)
        if (result.durationMs > 0) {
            latencies.addLast(result.durationMs)
            while (latencies.size > 100) latencies.removeFirst()
        }
        if (isMutation && result.dispatched) {
            val key = loopKey(baselineSignature, actionKey)
            loopCounts[key] = (loopCounts[key] ?: 0) + 1
            if (loopCounts.size > 96) {
                val oldest = loopCounts.keys.firstOrNull()
                if (oldest != null) loopCounts.remove(oldest)
            }
        }
        if (result.interrupted) {
            interruptions++
        } else if (result.success) {
            consecutiveFailures = 0
            if (result.verified) verifiedActions++
        } else {
            failures++
            consecutiveFailures++
            lastError = result.message.take(200)
        }
        if (result.stale) countStale()
        val record = ActionRecord(
            atMs = clock(),
            summary = summary.take(120),
            status = result.status,
            success = result.success,
            verified = result.verified,
            screenChanged = result.screenChanged,
            screenVersion = result.newVersion,
            durationMs = result.durationMs,
            verifyMs = result.verifyMs,
            message = result.message.take(180),
        )
        pushRecord(record)
        if (screenSignature != 0L) lastScreenSignature = screenSignature
    }

    var lastScreenSignature: Long = 0L
        private set

    private fun pushRecord(record: ActionRecord) {
        lastRecord = record
        records.addLast(record)
        while (records.size > 24) records.removeFirst()
    }

    fun recentRecords(): List<ActionRecord> = records.toList()

    fun metrics(): MemoryMetrics = MemoryMetrics(
        toolCalls = toolCalls,
        mutations = mutations,
        verifiedActions = verifiedActions,
        failures = failures,
        consecutiveFailures = consecutiveFailures,
        staleRejections = staleRejections,
        confirmations = confirmations,
        confirmationDenied = confirmationDenied,
        interruptions = interruptions,
        recoveryAttempts = recoveryAttempts,
        totalActionMs = totalActionMs,
        totalVerifyMs = totalVerifyMs,
        maxActionMs = maxActionMs,
        latenciesMs = latencies.sorted(),
        planUpdates = planUpdates,
    )

    fun percentileLatency(percentile: Double): Long {
        val sorted = latencies.sorted()
        if (sorted.isEmpty()) return 0
        val index = ((sorted.size - 1) * percentile.coerceIn(0.0, 1.0)).toInt()
        return sorted[index]
    }

    fun planSteps(): List<PlanStep> = plan

    fun activePlanIndex(): Int = activeStep

    /** Bounded context for REST prompts and diagnostics; never includes typed secrets. */
    fun contextSummary(maxChars: Int = 1200): String = buildString {
        if (objective.isNotBlank()) append("Goal: ").append(objective.take(200)).append('\n')
        if (plan.isNotEmpty()) {
            append("Plan:\n")
            for ((i, step) in plan.withIndex()) {
                append(if (i == activeStep) "-> " else "   ").append(i + 1).append(". ")
                    .append(step.text.take(70)).append(" [").append(step.status.name.lowercase()).append("]\n")
            }
        }
        if (appsSeen.isNotEmpty()) append("Apps seen: ").append(appsSeen.joinToString(", ")).append('\n')
        val recent = records.toList().takeLast(6)
        if (recent.isNotEmpty()) {
            append("Recent steps:\n")
            for (r in recent) {
                append("- ").append(r.summary.take(70)).append(" -> ").append(r.status)
                if (r.message.isNotBlank()) append(" (").append(r.message.take(90)).append(")")
                append('\n')
            }
        }
        if (lastError.isNotBlank()) append("Last problem: ").append(lastError.take(160)).append('\n')
        val text = toString()
        if (text.length <= maxChars) text else text.take(maxChars).trimEnd() + "…"
    }

    fun toProgress(
        phase: AgentPhase,
        title: String = "",
        detail: String = "",
        providerLabel: String = "",
        live: Boolean = false,
    ): TaskProgress {
        val now = clock()
        return TaskProgress(
            phase = phase,
            title = title,
            detail = detail.take(160),
            plan = plan,
            activeStep = activeStep,
            actions = toolCalls,
            elapsedMs = (now - startedAtMs).coerceAtLeast(0),
            lastLatencyMs = lastRecord?.let { it.durationMs + it.verifyMs } ?: 0,
            lastVerified = lastRecord?.verified,
            providerLabel = providerLabel,
            live = live,
            updatedAt = now,
        )
    }
}
