package inc.`fun`.joyride.agent.delegation

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

data class QuotaLimits(
    val rpm: Int,
    val rpd: Int,
    val tpm: Int = 0,
)

data class QuotaDecision(
    val allowed: Boolean,
    val reason: String = "",
    val retryAfterMs: Long = 0L,
)

/**
 * Client-side best-effort guard for free-tier quotas. Sliding 60 s windows handle RPM/TPM,
 * fixed UTC-day buckets handle RPD, and 429 Retry-After values become per-provider cooldowns.
 */
class FreeQuotaGovernor(
    limits: Map<String, QuotaLimits>,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        const val MINUTE_MS = 60_000L
        const val DAY_MS = 86_400_000L

        fun defaults(): Map<String, QuotaLimits> = mapOf(
            "gemini" to QuotaLimits(rpm = 8, rpd = 200, tpm = 100_000),
            "groq" to QuotaLimits(rpm = 10, rpd = 100, tpm = 8_000),
            "openrouter" to QuotaLimits(rpm = 20, rpd = 50, tpm = 0),
        )

        /** Parses Retry-After as delta-seconds or an HTTP-date into milliseconds from [nowMs]. */
        fun parseRetryAfter(header: String?, nowMs: Long): Long? {
            val raw = header?.trim().orEmpty()
            if (raw.isEmpty()) return null
            raw.toLongOrNull()?.let { seconds ->
                return seconds.coerceIn(0L, 86_400L) * 1000L
            }
            return runCatching {
                val at = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant().toEpochMilli()
                (at - nowMs).coerceAtLeast(0L)
            }.getOrNull()
        }
    }

    private data class TokenEvent(val at: Long, val tokens: Int)

    private class ProviderState {
        val requests = ArrayDeque<Long>()
        val tokenEvents = ArrayDeque<TokenEvent>()
        var dayKey = Long.MIN_VALUE
        var dayCount = 0
        var cooldownUntil = 0L
    }

    private val rules = limits.toMap()
    private val states = HashMap<String, ProviderState>()

    private fun state(providerId: String): ProviderState = states.getOrPut(providerId) { ProviderState() }

    private fun syncDay(st: ProviderState, now: Long) {
        val day = Math.floorDiv(now, DAY_MS)
        if (st.dayKey != day) {
            st.dayKey = day
            st.dayCount = 0
        }
    }

    private fun prune(st: ProviderState, now: Long) {
        while (st.requests.isNotEmpty() && now - st.requests.first() >= MINUTE_MS) st.requests.removeFirst()
        while (st.tokenEvents.isNotEmpty() && now - st.tokenEvents.first().at >= MINUTE_MS) {
            st.tokenEvents.removeFirst()
        }
    }

    /** Reserves one request (and estimated tokens) if all limits allow it. */
    fun acquire(providerId: String, estimatedTokens: Int = 0): QuotaDecision {
        val rule = rules[providerId]
        val st = state(providerId)
        val now = clock()
        val tokens = estimatedTokens.coerceAtLeast(0)
        if (now < st.cooldownUntil) {
            return QuotaDecision(false, "cooldown", st.cooldownUntil - now)
        }
        prune(st, now)
        syncDay(st, now)
        if (rule != null) {
            if (rule.rpd > 0 && st.dayCount >= rule.rpd) {
                val resetIn = (Math.floorDiv(now, DAY_MS) + 1) * DAY_MS - now
                return QuotaDecision(false, "daily_limit", resetIn.coerceAtLeast(1L))
            }
            if (rule.rpm > 0 && st.requests.size >= rule.rpm) {
                val retry = (st.requests.first() + MINUTE_MS - now).coerceAtLeast(1L)
                return QuotaDecision(false, "minute_limit", retry)
            }
            if (rule.tpm > 0 && tokens > 0) {
                val used = st.tokenEvents.sumOf { it.tokens.toLong() }
                if (used + tokens > rule.tpm) {
                    val retry = if (st.tokenEvents.isEmpty()) MINUTE_MS
                    else (st.tokenEvents.first().at + MINUTE_MS - now).coerceAtLeast(1L)
                    return QuotaDecision(false, "token_limit", retry)
                }
            }
        }
        st.requests.addLast(now)
        if (tokens > 0) st.tokenEvents.addLast(TokenEvent(now, tokens))
        st.dayCount++
        return QuotaDecision(true)
    }

    /** Applies a provider-signalled backoff (for example HTTP 429 Retry-After). */
    fun penalize(providerId: String, retryAfterMs: Long) {
        val st = state(providerId)
        val until = clock() + retryAfterMs.coerceAtLeast(0L)
        if (until > st.cooldownUntil) st.cooldownUntil = until
    }

    fun remainingToday(providerId: String): Int {
        val rule = rules[providerId] ?: return Int.MAX_VALUE
        if (rule.rpd <= 0) return Int.MAX_VALUE
        val st = state(providerId)
        syncDay(st, clock())
        return (rule.rpd - st.dayCount).coerceAtLeast(0)
    }

    fun reset() = states.clear()
}
