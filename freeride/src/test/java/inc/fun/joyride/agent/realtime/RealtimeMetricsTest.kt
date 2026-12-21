package inc.`fun`.joyride.agent.realtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RealtimeMetricsTest {
    @Before fun reset() = RealtimeMetrics.reset()

    private fun commit(stableMs: Long): CommitEvent = CommitEvent(
        intent = LocalIntent(LocalIntentKind.OPEN_APP, "WhatsApp"),
        fingerprint = "open_app|whatsapp",
        clause = "open WhatsApp",
        firstSeenAt = 1_000,
        committedAt = 1_000 + stableMs,
    )

    @Test fun percentilesUseNearestRank() {
        for (i in 1..10) RealtimeMetrics.onLocalCommit(commit(i * 10L))
        val snap = RealtimeMetrics.snapshot()
        assertEquals(10, snap.localCommits)
        assertEquals(50, snap.partialToStableP50)
        assertEquals(100, snap.partialToStableP95)
    }

    @Test fun tracksDispatchTotalAndBlockedCounts() {
        RealtimeMetrics.onLocalDispatch(5)
        RealtimeMetrics.onLocalDispatch(15)
        RealtimeMetrics.onLocalResult(120, verified = true)
        RealtimeMetrics.onLocalResult(220, verified = false)
        RealtimeMetrics.onCloudBlocked(ClaimDecision.DUPLICATE)
        RealtimeMetrics.onCloudBlocked(ClaimDecision.SUPERSEDED)
        RealtimeMetrics.onCloudBlocked(ClaimDecision.PAUSED)
        RealtimeMetrics.onStop()
        val snap = RealtimeMetrics.snapshot()
        assertEquals(5, snap.localDispatchP50)
        assertEquals(15, snap.localDispatchP95)
        assertEquals(2, snap.localExecuted)
        assertEquals(1, snap.localVerified)
        assertEquals(120, snap.localTotalP50)
        assertEquals(220, snap.localTotalP95)
        assertEquals(1, snap.duplicatesBlocked)
        assertEquals(2, snap.supersededBlocked)
        assertEquals(1, snap.stops)
        assertTrue(snap.summary().contains("dupBlocked=1"))
        assertTrue(snap.summary().contains("local total p50=120ms"))
    }

    @Test fun ringBufferIsBounded() {
        for (i in 1..400) RealtimeMetrics.onLocalDispatch(i.toLong())
        val snap = RealtimeMetrics.snapshot()
        // The last 256 samples (145..400) are retained, so p50 is the 128th = 272 and p95 the 244th = 388.
        assertEquals(272, snap.localDispatchP50)
        assertEquals(388, snap.localDispatchP95)
    }
}
