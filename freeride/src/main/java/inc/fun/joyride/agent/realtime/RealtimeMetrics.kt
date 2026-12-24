package inc.`fun`.joyride.agent.realtime

import java.util.Locale

/**
 * Lightweight, dependency-free latency and outcome counters for the incremental execution path.
 * Samples are bounded ring buffers; p50/p95 use the nearest-rank method on the retained window.
 * All methods are thread-safe and cheap enough to call from the audio/tool coroutines.
 */
object RealtimeMetrics {
    private const val CAPACITY = 256

    private class Ring(private val capacity: Int = CAPACITY) {
        private val values = ArrayDeque<Long>(capacity)
        fun add(value: Long) {
            if (values.size >= capacity) values.removeFirst()
            values.addLast(value.coerceAtLeast(0))
        }
        fun percentile(p: Double): Long {
            if (values.isEmpty()) return 0L
            val sorted = values.sorted()
            val rank = kotlin.math.ceil(p * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }
        fun clear() = values.clear()
    }

    data class Snapshot(
        val localCommits: Long = 0,
        val localExecuted: Long = 0,
        val localVerified: Long = 0,
        val localSkipped: Long = 0,
        val cloudToolCalls: Long = 0,
        val cloudExecuted: Long = 0,
        val duplicatesBlocked: Long = 0,
        val supersededBlocked: Long = 0,
        val stops: Long = 0,
        val partialToStableP50: Long = 0,
        val partialToStableP95: Long = 0,
        val localDispatchP50: Long = 0,
        val localDispatchP95: Long = 0,
        val localTotalP50: Long = 0,
        val localTotalP95: Long = 0,
        val cloudDispatchP50: Long = 0,
        val cloudDispatchP95: Long = 0,
        val cloudTotalP50: Long = 0,
        val cloudTotalP95: Long = 0,
        val delegationCalls: Long = 0,
        val delegationOk: Long = 0,
        val delegationCancelled: Long = 0,
        val delegationTotalP50: Long = 0,
        val delegationTotalP95: Long = 0,
    ) {
        fun summary(): String = String.format(
            Locale.US,
            "local=%d/%d verified, cloud=%d, dupBlocked=%d, cancelledBlocked=%d, stops=%d | " +
                "partial→stable p50=%dms p95=%dms | local commit→dispatch p50=%dms p95=%dms | " +
                "local total p50=%dms p95=%dms | cloud dispatch p50=%dms p95=%dms | cloud total p50=%dms p95=%dms | " +
                "delegate ok=%d/%d cancelled=%d p50=%dms p95=%dms",
            localExecuted, localCommits, cloudExecuted, duplicatesBlocked, supersededBlocked, stops,
            partialToStableP50, partialToStableP95,
            localDispatchP50, localDispatchP95,
            localTotalP50, localTotalP95,
            cloudDispatchP50, cloudDispatchP95,
            cloudTotalP50, cloudTotalP95,
            delegationOk, delegationCalls, delegationCancelled,
            delegationTotalP50, delegationTotalP95,
        )
    }

    private val lock = Any()
    private val partialToStable = Ring()
    private val localDispatch = Ring()
    private val localTotal = Ring()
    private val cloudDispatch = Ring()
    private val cloudTotal = Ring()
    private val delegationTotal = Ring()

    private var localCommits = 0L
    private var localExecuted = 0L
    private var localVerified = 0L
    private var localSkipped = 0L
    private var cloudToolCalls = 0L
    private var cloudExecuted = 0L
    private var duplicatesBlocked = 0L
    private var supersededBlocked = 0L
    private var stops = 0L
    private var delegationCalls = 0L
    private var delegationOk = 0L
    private var delegationCancelled = 0L

    fun reset() = synchronized(lock) {
        partialToStable.clear(); localDispatch.clear(); localTotal.clear(); cloudDispatch.clear(); cloudTotal.clear()
        delegationTotal.clear()
        localCommits = 0; localExecuted = 0; localVerified = 0; localSkipped = 0
        cloudToolCalls = 0; cloudExecuted = 0; duplicatesBlocked = 0; supersededBlocked = 0; stops = 0
        delegationCalls = 0; delegationOk = 0; delegationCancelled = 0
    }

    fun onLocalCommit(commit: CommitEvent) = synchronized(lock) {
        localCommits++
        partialToStable.add(commit.committedAt - commit.firstSeenAt)
    }

    fun onLocalDispatch(commitToDispatchMs: Long) = synchronized(lock) {
        localDispatch.add(commitToDispatchMs)
    }

    fun onLocalResult(totalMs: Long, verified: Boolean) = synchronized(lock) {
        localExecuted++
        if (verified) localVerified++
        localTotal.add(totalMs)
    }

    fun onLocalSkipped() = synchronized(lock) { localSkipped++ }

    fun onCloudToolCall() = synchronized(lock) { cloudToolCalls++ }

    fun onCloudDispatch(callToDispatchMs: Long) = synchronized(lock) {
        cloudDispatch.add(callToDispatchMs)
    }

    fun onCloudResult(totalMs: Long) = synchronized(lock) {
        cloudExecuted++
        cloudTotal.add(totalMs)
    }

    fun onCloudBlocked(decision: ClaimDecision) = synchronized(lock) {
        when (decision) {
            ClaimDecision.DUPLICATE -> duplicatesBlocked++
            ClaimDecision.SUPERSEDED, ClaimDecision.BLOCKED, ClaimDecision.PAUSED -> supersededBlocked++
            ClaimDecision.PROCEED -> Unit
        }
    }

    fun onStop() = synchronized(lock) { stops++ }

    fun onDelegationStart() = synchronized(lock) { delegationCalls++ }

    fun onDelegationResult(totalMs: Long, ok: Boolean) = synchronized(lock) {
        if (ok) delegationOk++
        delegationTotal.add(totalMs)
    }

    fun onDelegationCancelled() = synchronized(lock) { delegationCancelled++ }

    fun snapshot(): Snapshot = synchronized(lock) {
        Snapshot(
            localCommits = localCommits,
            localExecuted = localExecuted,
            localVerified = localVerified,
            localSkipped = localSkipped,
            cloudToolCalls = cloudToolCalls,
            cloudExecuted = cloudExecuted,
            duplicatesBlocked = duplicatesBlocked,
            supersededBlocked = supersededBlocked,
            stops = stops,
            partialToStableP50 = partialToStable.percentile(0.50),
            partialToStableP95 = partialToStable.percentile(0.95),
            localDispatchP50 = localDispatch.percentile(0.50),
            localDispatchP95 = localDispatch.percentile(0.95),
            localTotalP50 = localTotal.percentile(0.50),
            localTotalP95 = localTotal.percentile(0.95),
            cloudDispatchP50 = cloudDispatch.percentile(0.50),
            cloudDispatchP95 = cloudDispatch.percentile(0.95),
            cloudTotalP50 = cloudTotal.percentile(0.50),
            cloudTotalP95 = cloudTotal.percentile(0.95),
            delegationCalls = delegationCalls,
            delegationOk = delegationOk,
            delegationCancelled = delegationCancelled,
            delegationTotalP50 = delegationTotal.percentile(0.50),
            delegationTotalP95 = delegationTotal.percentile(0.95),
        )
    }

    fun summaryLine(): String = snapshot().summary()

    /** Compact one-line diagnostics for the progress overlay; empty when nothing has happened yet. */
    fun overlayLine(): String {
        val s = snapshot()
        if (s.localCommits == 0L && s.cloudToolCalls == 0L && s.duplicatesBlocked == 0L &&
            s.supersededBlocked == 0L && s.delegationCalls == 0L
        ) return ""
        val parts = ArrayList<String>(6)
        if (s.localCommits > 0) parts += "local ${s.localVerified}/${s.localCommits}"
        if (s.cloudToolCalls > 0) parts += "cloud ${s.cloudExecuted}"
        if (s.delegationCalls > 0) parts += "helper ${s.delegationOk}/${s.delegationCalls}"
        if (s.duplicatesBlocked > 0) parts += "dup ${s.duplicatesBlocked}"
        if (s.supersededBlocked > 0) parts += "cancelled ${s.supersededBlocked}"
        if (s.localDispatchP50 > 0) parts += "dispatch p50 ${s.localDispatchP50}ms"
        return parts.joinToString(" · ")
    }
}
