package inc.`fun`.joyride.agent.engine

/** Direction of a viewport scroll used while looking for a field or its validation error. */
enum class ScrollDirection(val direction: String) {
    DOWN("down"),
    UP("up"),
}

sealed class ScrollDecision {
    data class Continue(val direction: ScrollDirection, val reason: String = "") : ScrollDecision()
    data class Stop(val reason: String) : ScrollDecision()
}

/**
 * Pure scroll-recovery guard. It tracks visible anchors per viewport and stops when a scroll
 * reveals no new information or when the viewport cycles A -> B -> A without progress.
 */
class ScrollRecovery(
    private val maxWithoutNewInfo: Int = 2,
    private val maxSteps: Int = 12,
) {
    private val visitedViewports = ArrayList<String>()
    private var stepsWithoutNewInfo = 0
    private var stepsTaken = 0
    private var lastViewport: String? = null

    fun start(visibleAnchors: Set<String>) {
        visitedViewports.clear()
        stepsWithoutNewInfo = 0
        stepsTaken = 0
        lastViewport = signature(visibleAnchors).also { visitedViewports += it }
    }

    /**
     * Call after one scroll. [newFields] counts fields seen for the first time and
     * [resolvedErrors] counts errors that disappeared or were fixed since the previous viewport.
     */
    fun afterScroll(
        direction: ScrollDirection,
        visibleAnchors: Set<String>,
        newFields: Int,
        resolvedErrors: Int,
        pendingErrors: Int,
    ): ScrollDecision {
        stepsTaken++
        val signature = signature(visibleAnchors)
        val repeatedViewport = signature in visitedViewports
        if (pendingErrors <= 0) return ScrollDecision.Stop("no_pending_errors")
        if (stepsTaken > maxSteps) return ScrollDecision.Stop("step_budget")
        if (repeatedViewport && newFields <= 0 && resolvedErrors <= 0) {
            return ScrollDecision.Stop("cycle_without_progress")
        }
        val progressed = newFields > 0 || resolvedErrors > 0
        if (progressed) {
            stepsWithoutNewInfo = 0
        } else {
            stepsWithoutNewInfo++
            if (stepsWithoutNewInfo >= maxWithoutNewInfo) return ScrollDecision.Stop("no_new_information")
        }
        if (signature !in visitedViewports) visitedViewports += signature
        lastViewport = signature
        return ScrollDecision.Continue(direction)
    }

    fun stepsTaken(): Int = stepsTaken

    fun visitedCount(): Int = visitedViewports.size

    private fun signature(anchors: Set<String>): String =
        anchors.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct().sorted().joinToString("|")

    companion object {
        /** Viewport anchors are stable visible landmarks, for example the first and last labels. */
        fun viewportAnchors(snapshot: ScreenSnapshot, limit: Int = 6): Set<String> {
            return snapshot.elements
                .filter { !it.editable && it.role == "text" && !it.clickable && it.label.isNotBlank() }
                .sortedBy { it.bounds.top }
                .let { list -> if (list.size <= limit) list else list.take(3) + list.takeLast(3) }
                .map { it.label.trim().take(60) }
                .toSet()
        }

        /** Visible field keys that have not been seen before. */
        fun newFields(seen: MutableSet<FieldKey>, index: FormIndex): Int {
            var fresh = 0
            for (f in index.fields) if (seen.add(f.key)) fresh++
            return fresh
        }
    }
}
