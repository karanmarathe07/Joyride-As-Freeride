package inc.`fun`.joyride.agent.delegation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FreeQuotaGovernorTest {
    private var now = 86_400_000L * 10 + 1_000L
    private fun governor(limits: Map<String, QuotaLimits>) = FreeQuotaGovernor(limits) { now }

    @Test fun enforcesRpmSlidingWindow() {
        val g = governor(mapOf("p" to QuotaLimits(rpm = 2, rpd = 10)))
        assertTrue(g.acquire("p").allowed)
        assertTrue(g.acquire("p").allowed)
        val blocked = g.acquire("p")
        assertFalse(blocked.allowed)
        assertEquals("minute_limit", blocked.reason)
        assertEquals(60_000L, blocked.retryAfterMs)
        now += 59_999L
        assertFalse(g.acquire("p").allowed)
        now += 1L
        assertTrue(g.acquire("p").allowed)
    }

    @Test fun enforcesDailyLimitAndResetsOnNextUtcDay() {
        val g = governor(mapOf("p" to QuotaLimits(rpm = 100, rpd = 2)))
        assertTrue(g.acquire("p").allowed)
        assertTrue(g.acquire("p").allowed)
        val denied = g.acquire("p")
        assertFalse(denied.allowed)
        assertEquals("daily_limit", denied.reason)
        assertEquals(0, g.remainingToday("p"))
        // Still the same UTC day a few minutes later: still denied.
        now += 5 * 60_000L
        assertFalse(g.acquire("p").allowed)
        // Next UTC day.
        now = 86_400_000L * 11 + 500L
        assertTrue(g.acquire("p").allowed)
        assertEquals(1, g.remainingToday("p"))
    }

    @Test fun enforcesTpmTokenReserve() {
        val g = governor(mapOf("p" to QuotaLimits(rpm = 10, rpd = 100, tpm = 1_000)))
        assertTrue(g.acquire("p", 800).allowed)
        val denied = g.acquire("p", 300)
        assertFalse(denied.allowed)
        assertEquals("token_limit", denied.reason)
        assertTrue(denied.retryAfterMs > 0L)
        // A smaller request still fits in the remaining 200 tokens.
        assertTrue(g.acquire("p", 200).allowed)
        assertFalse(g.acquire("p", 1).allowed)
        now += 60_000L
        assertTrue(g.acquire("p", 1_000).allowed)
    }

    @Test fun cooldownBlocksUntilExpiry() {
        val g = governor(mapOf("p" to QuotaLimits(rpm = 10, rpd = 100)))
        g.penalize("p", 5_000L)
        val denied = g.acquire("p")
        assertFalse(denied.allowed)
        assertEquals("cooldown", denied.reason)
        assertEquals(5_000L, denied.retryAfterMs)
        now += 4_999L
        assertFalse(g.acquire("p").allowed)
        now += 1L
        assertTrue(g.acquire("p").allowed)
    }

    @Test fun shorterPenaltyNeverShortensExistingCooldown() {
        val g = governor(mapOf("p" to QuotaLimits(rpm = 10, rpd = 100)))
        g.penalize("p", 10_000L)
        now += 2_000L
        g.penalize("p", 1_000L)
        now += 3_500L
        val stillDenied = g.acquire("p")
        assertFalse(stillDenied.allowed)
        assertEquals("cooldown", stillDenied.reason)
        now += 4_501L
        assertTrue(g.acquire("p").allowed)
        // A longer penalty extends the cooldown.
        g.penalize("p", 6_000L)
        assertFalse(g.acquire("p").allowed)
        now += 6_000L
        assertTrue(g.acquire("p").allowed)
    }

    @Test fun unknownProviderIsAllowedAndRemainingIsUnbounded() {
        val g = governor(mapOf("p" to QuotaLimits(rpm = 1, rpd = 1)))
        assertEquals(Int.MAX_VALUE, g.remainingToday("unknown"))
        assertTrue(g.acquire("unknown", 50_000).allowed)
        // Known provider still obeys its one-request daily limit.
        assertTrue(g.acquire("p").allowed)
        assertFalse(g.acquire("p").allowed)
    }

    @Test fun resetClearsAllState() {
        val g = governor(mapOf("p" to QuotaLimits(rpm = 10, rpd = 1)))
        assertTrue(g.acquire("p").allowed)
        assertFalse(g.acquire("p").allowed)
        g.penalize("p", 60_000L)
        g.reset()
        assertTrue(g.acquire("p").allowed)
        assertEquals(0, g.remainingToday("p"))
    }

    @Test fun parseRetryAfterHandlesSecondsDatesAndGarbage() {
        assertEquals(7_000L, FreeQuotaGovernor.parseRetryAfter("7", 1_000L))
        assertEquals(0L, FreeQuotaGovernor.parseRetryAfter("-3", 1_000L))
        assertEquals(0L, FreeQuotaGovernor.parseRetryAfter("0", 1_000L))
        assertNull(FreeQuotaGovernor.parseRetryAfter(null, 1_000L))
        assertNull(FreeQuotaGovernor.parseRetryAfter("   ", 1_000L))
        assertNull(FreeQuotaGovernor.parseRetryAfter("soon", 1_000L))
        // Thu, 01 Jan 1970 00:00:10 GMT is 10_000 ms after the epoch.
        assertEquals(8_000L, FreeQuotaGovernor.parseRetryAfter("Thu, 01 Jan 1970 00:00:10 GMT", 2_000L))
        assertEquals(0L, FreeQuotaGovernor.parseRetryAfter("Thu, 01 Jan 1970 00:00:01 GMT", 5_000L))
        assertEquals(86_400_000L, FreeQuotaGovernor.parseRetryAfter("999999999", 0L))
    }

    @Test fun defaultsCoverTheThreeFreeProviders() {
        val defaults = FreeQuotaGovernor.defaults()
        assertEquals(setOf("gemini", "groq", "openrouter"), defaults.keys)
        val groq = defaults.getValue("groq")
        assertEquals(10, groq.rpm)
        assertEquals(100, groq.rpd)
        assertEquals(8_000, groq.tpm)
        assertEquals(20, defaults.getValue("openrouter").rpm)
        assertTrue(defaults.getValue("gemini").rpd > defaults.getValue("openrouter").rpd)
    }
}
