package inc.`fun`.joyride.agent.engine

enum class AgentPhase {
    IDLE, CONNECTING, LISTENING, SPEAKING, OBSERVING, THINKING, ACTING, VERIFYING,
    WAITING_CONFIRMATION, RECOVERING, STOPPING, FINISHING, DONE, ERROR,
}

enum class StepStatus { PENDING, ACTIVE, DONE, FAILED, SKIPPED }

data class PlanStep(val text: String, val status: StepStatus = StepStatus.PENDING)

data class TaskProgress(
    val phase: AgentPhase = AgentPhase.IDLE,
    val title: String = "",
    val detail: String = "",
    val plan: List<PlanStep> = emptyList(),
    val activeStep: Int = -1,
    val actions: Int = 0,
    val elapsedMs: Long = 0,
    val lastLatencyMs: Long = 0,
    val lastVerified: Boolean? = null,
    val providerLabel: String = "",
    val live: Boolean = false,
    val updatedAt: Long = 0,
) {
    val activeStepText: String?
        get() = plan.getOrNull(activeStep)?.text

    /** Short phase label for compact UI. */
    fun phaseLabel(): String = when (phase) {
        AgentPhase.IDLE -> "Ready"
        AgentPhase.CONNECTING -> "Connecting"
        AgentPhase.SPEAKING -> "Speaking"
        AgentPhase.LISTENING -> "Listening"
        AgentPhase.OBSERVING -> "Reading screen"
        AgentPhase.THINKING -> "Thinking"
        AgentPhase.ACTING -> "Acting"
        AgentPhase.VERIFYING -> "Verifying"
        AgentPhase.WAITING_CONFIRMATION -> "Confirm"
        AgentPhase.RECOVERING -> "Recovering"
        AgentPhase.STOPPING -> "Stopping"
        AgentPhase.FINISHING -> "Finishing"
        AgentPhase.DONE -> "Done"
        AgentPhase.ERROR -> "Stopped"
    }

    /** Multi-line plan checklist for the settings card and overlay. Empty when no plan exists. */
    fun planText(): String {
        if (plan.isEmpty()) return ""
        return plan.mapIndexed { index, step ->
            val mark = when {
                index == activeStep && step.status != StepStatus.DONE -> "▶"
                step.status == StepStatus.DONE -> "✓"
                step.status == StepStatus.FAILED -> "✕"
                else -> "•"
            }
            "$mark ${step.text}"
        }.joinToString("\n")
    }

    /** One-line metrics summary: actions, last latency, elapsed time. */
    fun metricsLine(): String {
        if (actions <= 0 && elapsedMs <= 0) return ""
        val parts = ArrayList<String>(3)
        if (actions > 0) parts += "$actions step" + if (actions == 1) "" else "s"
        if (lastLatencyMs > 0) parts += String.format(java.util.Locale.US, "%.2fs last", lastLatencyMs / 1000.0)
        if (elapsedMs > 0) parts += String.format(java.util.Locale.US, "%.1fs", elapsedMs / 1000.0)
        val realtime = inc.`fun`.joyride.agent.realtime.RealtimeMetrics.overlayLine()
        if (realtime.isNotBlank()) parts += realtime
        return parts.joinToString(" · ")
    }

    fun oneLine(): String {
        val step = if (plan.isNotEmpty()) {
            "Step ${(activeStep.coerceAtLeast(0) + 1)}/${plan.size}: ${activeStepText.orEmpty()}"
        } else title
        val prefix = when (phase) {
            AgentPhase.CONNECTING -> "Connecting"
            AgentPhase.SPEAKING -> "Speaking"
            AgentPhase.LISTENING -> "Listening"
            AgentPhase.OBSERVING -> "Reading screen"
            AgentPhase.THINKING -> "Thinking"
            AgentPhase.ACTING -> step.ifBlank { "Acting" }
            AgentPhase.VERIFYING -> "Verifying"
            AgentPhase.WAITING_CONFIRMATION -> "Waiting for confirmation"
            AgentPhase.RECOVERING -> "Recovering"
            AgentPhase.STOPPING -> "Stopping"
            AgentPhase.FINISHING -> "Finishing"
            AgentPhase.DONE -> "Done"
            AgentPhase.ERROR -> "Stopped"
            AgentPhase.IDLE -> "Ready"
        }
        return if (phase == AgentPhase.ACTING || phase == AgentPhase.THINKING) {
            listOf(prefix, detail).filter { it.isNotBlank() }.joinToString(" · ")
        } else {
            listOf(prefix, detail).filter { it.isNotBlank() }.joinToString(" · ")
        }
    }
}
