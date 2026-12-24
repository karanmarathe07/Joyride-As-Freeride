package inc.`fun`.joyride.agent.delegation

import android.os.SystemClock
import android.util.Log
import inc.`fun`.joyride.agent.AgentSettings
import inc.`fun`.joyride.agent.ModelClient
import inc.`fun`.joyride.agent.ModelException
import inc.`fun`.joyride.agent.Provider
import inc.`fun`.joyride.agent.engine.PrivacyMasker
import inc.`fun`.joyride.agent.engine.SessionEnv
import inc.`fun`.joyride.agent.realtime.RealtimeMetrics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Process-wide quota state for free Tier-2 providers (best effort; provider 429s back off). */
internal object DelegationRuntime {
    const val TAG = "JoyrideRT"
    val governor: FreeQuotaGovernor = FreeQuotaGovernor(FreeQuotaGovernor.defaults())
}

/**
 * Tier 2: async, cancellable REST delegation for planning/research/reasoning.
 *
 * Runs outside the device-action mutex so the local fast path and Live audio keep flowing while
 * a free provider answers. Returns advice text only; the Live model still owns all device actions.
 */
internal class ReasoningDelegator(
    private val env: SessionEnv,
    private val chain: List<DelegationTarget>,
    private val governor: FreeQuotaGovernor = DelegationRuntime.governor,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val attemptTimeoutMs: Long = DEFAULT_ATTEMPT_TIMEOUT_MS,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val chat: (DelegationTarget, JSONArray, Int, Int) -> String = { target, messages, maxTokens, readTimeoutMs ->
        ModelClient.chat(
            provider = Provider(target.providerId, target.label, target.model, listOf(target.model), "", ""),
            key = target.apiKey,
            model = target.model,
            messages = messages,
            maxTokens = maxTokens,
            timeoutMs = readTimeoutMs,
        )
    },
) {
    companion object {
        // Bounded ~6 s total; a cold first call can take ~5 s, warm calls are sub-second.
        const val DEFAULT_TIMEOUT_MS = 6_000L
        const val DEFAULT_ATTEMPT_TIMEOUT_MS = 4_500L
        private const val DEFAULT_429_COOLDOWN_MS = 20_000L
        private const val AUTH_COOLDOWN_MS = 120_000L
        private const val MISCONFIG_COOLDOWN_MS = 30_000L
        private const val SERVER_COOLDOWN_MS = 10_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var activeCall: Job? = null
    private var cancelRequested = false

    fun cancelActive() {
        synchronized(lock) {
            cancelRequested = true
            val job = activeCall
            if (job != null && job.isActive) job.cancel()
        }
    }

    fun close() {
        synchronized(lock) {
            activeCall?.cancel()
            activeCall = null
        }
        runCatching { scope.cancel() }
    }

    suspend fun delegate(args: JSONObject): JSONObject {
        val task = args.optString("task").trim().take(DelegationPrompt.MAX_TASK_CHARS)
        if (task.isEmpty()) {
            return JSONObject().put("ok", false).put("status", "invalid_arguments")
                .put("message", "task is required and must be self-contained.")
        }
        if (chain.isEmpty()) return failure("unavailable", 0L)

        val startedAt = clock()
        RealtimeMetrics.onDelegationStart()
        synchronized(lock) { cancelRequested = false }
        val mode = DelegationPrompt.normalizeMode(args.optString("mode"))
        val includeScreen = if (args.has("include_screen")) args.optBoolean("include_screen", true) else true
        val extra = args.optString("context").trim().take(DelegationPrompt.MAX_NOTES_CHARS)
        val progress = runCatching { env.memory.contextSummary(DelegationPrompt.MAX_NOTES_CHARS) }.getOrDefault("")
        val notes = listOf(extra, progress).filter { it.isNotBlank() }.joinToString("\n")
            .take(DelegationPrompt.MAX_NOTES_CHARS)
        val screenText = if (includeScreen) currentScreenText() else ""
        val name = runCatching { AgentSettings.assistantName(env.context) }.getOrDefault("Freeride")
        val messages = DelegationPrompt.build(
            DelegationInput(
                assistantName = name,
                task = task,
                mode = mode,
                includeScreen = includeScreen,
                screenText = screenText,
                objective = runCatching { env.memory.objective }.getOrDefault(""),
                notes = notes,
            ),
        )
        val deadline = startedAt + timeoutMs
        var anyQuota = false
        var anyTimeout = false

        for (target in chain) {
            if (isCancelRequested()) return cancelledPayload(startedAt)
            val remaining = deadline - clock()
            if (remaining <= 0L) {
                anyTimeout = true
                break
            }
            val estimated = DelegationPrompt.estimateMessagesTokens(messages) + target.maxOutputTokens
            val quota = governor.acquire(target.providerId, estimated)
            if (!quota.allowed) {
                anyQuota = true
                Log.i(
                    DelegationRuntime.TAG,
                    "delegate skip provider=${target.providerId} reason=${quota.reason} retryIn=${quota.retryAfterMs}ms",
                )
                continue
            }
            val attemptBudget = minOf(remaining, attemptTimeoutMs).coerceAtLeast(500L)
            val job = scope.async {
                chat(
                    target,
                    messages,
                    target.maxOutputTokens,
                    attemptBudget.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                )
            }
            synchronized(lock) {
                activeCall = job
                if (cancelRequested) job.cancel()
            }
            var raw: String? = null
            var timedOut = false
            try {
                val result = withTimeoutOrNull(attemptBudget) {
                    try {
                        job.await()
                    } catch (e: CancellationException) {
                        if (!currentCoroutineContext().isActive) throw e
                        null
                    }
                }
                if (result == null && !isCancelRequested()) timedOut = true
                raw = result
            } catch (e: CancellationException) {
                synchronized(lock) { if (activeCall === job) activeCall = null }
                job.cancel()
                if (!currentCoroutineContext().isActive) throw e
                return cancelledPayload(startedAt)
            } catch (e: ModelException) {
                synchronized(lock) { if (activeCall === job) activeCall = null }
                when {
                    e.status == 429 -> {
                        anyQuota = true
                        governor.penalize(target.providerId, e.retryAfterMs ?: DEFAULT_429_COOLDOWN_MS)
                    }
                    e.status == 401 || e.status == 403 -> governor.penalize(target.providerId, AUTH_COOLDOWN_MS)
                    e.status == 400 || e.status == 404 || e.status == 413 ->
                        governor.penalize(target.providerId, MISCONFIG_COOLDOWN_MS)
                    e.status >= 500 -> governor.penalize(target.providerId, SERVER_COOLDOWN_MS)
                    e.status == 0 -> if (e.message?.contains("timed out", ignoreCase = true) == true) anyTimeout = true
                }
                Log.i(DelegationRuntime.TAG, "delegate provider=${target.providerId} error status=${e.status}")
                continue
            } catch (e: Exception) {
                synchronized(lock) { if (activeCall === job) activeCall = null }
                Log.i(DelegationRuntime.TAG, "delegate provider=${target.providerId} failed ${e.javaClass.simpleName}")
                continue
            }
            synchronized(lock) { if (activeCall === job) activeCall = null }
            if (isCancelRequested()) {
                job.cancel()
                return cancelledPayload(startedAt)
            }
            if (timedOut) {
                job.cancel()
                anyTimeout = true
                Log.i(DelegationRuntime.TAG, "delegate provider=${target.providerId} timeout")
                continue
            }
            val text = raw
            if (text != null) {
                val answer = DelegationPrompt.parseAnswer(text)
                if (answer.isNotBlank()) {
                    val elapsed = (clock() - startedAt).coerceAtLeast(0L)
                    RealtimeMetrics.onDelegationResult(elapsed, ok = true)
                    Log.i(
                        DelegationRuntime.TAG,
                        "delegate ok provider=${target.providerId} model=${target.model} elapsed=${elapsed}ms",
                    )
                    return JSONObject()
                        .put("ok", true)
                        .put("status", "answered")
                        .put("answer", answer)
                        .put("mode", mode)
                        .put("provider", target.label)
                        .put("model", target.model)
                        .put("elapsedMs", elapsed)
                        .put(
                            "note",
                            "Advice only. You still speak the result and perform any phone actions yourself " +
                                "with your own tools; read fresh screen state before acting.",
                        )
                }
            }
            Log.i(DelegationRuntime.TAG, "delegate provider=${target.providerId} empty")
        }

        val elapsed = (clock() - startedAt).coerceAtLeast(0L)
        RealtimeMetrics.onDelegationResult(elapsed, ok = false)
        val status = when {
            anyTimeout && !anyQuota -> "timeout"
            anyQuota && !anyTimeout -> "quota_exhausted"
            else -> "unavailable"
        }
        Log.i(DelegationRuntime.TAG, "delegate failed status=$status elapsed=${elapsed}ms")
        return failure(status, elapsed)
    }

    private fun isCancelRequested(): Boolean = synchronized(lock) { cancelRequested }

    private fun currentScreenText(): String {
        val state = runCatching { env.runtime.current() }.getOrNull() ?: return ""
        val redacted = runCatching {
            PrivacyMasker.redactLocalValues(state.snapshot, env.memoryCache.localOnlyValues())
        }.getOrDefault(state.snapshot)
        val plan = runCatching { PrivacyMasker.plan(redacted) }.getOrNull()
        if (plan?.withholdFrame == true) return ""
        return runCatching { redacted.promptText(18, state.profileHints) }.getOrDefault("")
    }

    private fun cancelledPayload(startedAt: Long): JSONObject {
        val elapsed = (clock() - startedAt).coerceAtLeast(0L)
        RealtimeMetrics.onDelegationCancelled()
        Log.i(DelegationRuntime.TAG, "delegate cancelled after ${elapsed}ms")
        return JSONObject()
            .put("ok", false)
            .put("status", "cancelled_by_user")
            .put("message", "The user interrupted. Do not continue the previous reasoning task; follow the user's latest words.")
            .put("elapsedMs", elapsed)
    }

    private fun failure(status: String, elapsedMs: Long): JSONObject {
        val message = when (status) {
            "timeout" -> "The reasoning helper took too long. Continue yourself or answer briefly; do not wait or retry immediately."
            "quota_exhausted" -> "The reasoning helper is rate-limited right now. Continue yourself with screen tools or answer briefly; do not mention internal limits."
            else -> "The reasoning helper is unavailable. Continue yourself with screen tools or answer briefly; do not mention internal failures."
        }
        return JSONObject().put("ok", false).put("status", status).put("message", message).put("elapsedMs", elapsedMs)
    }
}
