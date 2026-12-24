package inc.`fun`.joyride.agent.delegation

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import inc.`fun`.joyride.agent.AgentSettings
import inc.`fun`.joyride.agent.ModelClient
import inc.`fun`.joyride.agent.ModelException
import inc.`fun`.joyride.agent.Provider
import inc.`fun`.joyride.agent.Providers
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * Real-device latency measurement for the Tier-2 free reasoning chain. Opt-in only because it
 * uses the on-device provider key and consumes free-tier quota:
 *
 * `adb shell am instrument -w -e runLatencyTest true \
 *   -e class inc.fun.joyride.agent.delegation.DelegationDeviceLatencyTest \
 *   inc.fun.joyride.free.debug.test/androidx.test.runner.AndroidJUnitRunner`
 *
 * Results are written to logcat tag `JoyrideDelegationLatency`; keys and prompts are never logged.
 */
@RunWith(AndroidJUnit4::class)
class DelegationDeviceLatencyTest {
    private val tag = "JoyrideDelegationLatency"

    private data class TaskCase(
        val name: String,
        val mode: String,
        val task: String,
        val screenText: String,
    )

    @Test fun measureRealDelegationChainLatency() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(
            "Pass -e runLatencyTest true to run against real providers",
            args.getString("runLatencyTest") == "true",
        )
        val context = ApplicationProvider.getApplicationContext<Context>()
        val chain = DelegationConfig.chain(context)
        assumeTrue("No free-tier provider key saved on device", chain.isNotEmpty())
        Log.i(
            tag,
            "config enabled=${DelegationConfig.enabled(context)} " +
                "chain=${chain.joinToString { "${it.providerId}:${it.model}" }}",
        )

        val governor = FreeQuotaGovernor(FreeQuotaGovernor.defaults())
        val screen = (1..18).joinToString("\n") { i ->
            "- [E$i] Option $i  \$${i * 120} · 1 stop · 2h ${i * 5}m · 1 checked bag"
        }
        val notes = "Goal: pick the best value flight option\nPlan:\n-> 1. Compare options [active]\n2. Pick cheaper [pending]"
        val tasks = listOf(
            TaskCase(
                name = "math_answer",
                mode = "answer",
                task = "A train leaves at 14:40 and takes 2 hours 55 minutes. What time does it arrive? Reply in one short sentence.",
                screenText = "",
            ),
            TaskCase(
                name = "plan_compare",
                mode = "plan",
                task = "Pick the better-value flight option on the screen and explain the choice briefly.",
                screenText = screen,
            ),
            TaskCase(
                name = "check_missing",
                mode = "check",
                task = "Check whether anything important is missing before booking the cheapest flight shown.",
                screenText = screen,
            ),
        )

        for (case in tasks) {
            val messages = DelegationPrompt.build(
                DelegationInput(
                    assistantName = "Freeride",
                    task = case.task,
                    mode = case.mode,
                    includeScreen = case.screenText.isNotEmpty(),
                    screenText = case.screenText,
                    objective = "pick the best value flight",
                    notes = notes,
                ),
            )
            val inputChars = messages.toString().length
            val estTokens = DelegationPrompt.estimateMessagesTokens(messages) + DelegationPrompt.MAX_OUTPUT_TOKENS
            val started = System.nanoTime()
            var status = "failed"
            var provider = ""
            var answerChars = 0
            var detail = ""
            val totalDeadlineMs = ReasoningDelegator.DEFAULT_TIMEOUT_MS
            for (target in chain) {
                val elapsedBefore = (System.nanoTime() - started) / 1_000_000L
                val remaining = totalDeadlineMs - elapsedBefore
                if (remaining <= 0L) {
                    status = "timeout"
                    break
                }
                val quota = governor.acquire(target.providerId, estTokens)
                if (!quota.allowed) {
                    status = "quota_${quota.reason}"
                    continue
                }
                val attemptTimeout = minOf(remaining, ReasoningDelegator.DEFAULT_ATTEMPT_TIMEOUT_MS)
                    .coerceAtLeast(500L).toInt()
                val attemptStart = System.nanoTime()
                try {
                    val raw = ModelClient.chat(
                        provider = Provider(
                            target.providerId, target.label, target.model,
                            listOf(target.model), "", "",
                        ),
                        key = target.apiKey,
                        model = target.model,
                        messages = messages,
                        maxTokens = target.maxOutputTokens,
                        timeoutMs = attemptTimeout,
                    )
                    val attemptMs = (System.nanoTime() - attemptStart) / 1_000_000L
                    val answer = DelegationPrompt.parseAnswer(raw)
                    status = "ok"
                    provider = target.providerId
                    answerChars = answer.length
                    detail = "attemptMs=$attemptMs"
                    Log.i(
                        tag,
                        "attempt task=${case.name} provider=${target.providerId} model=${target.model} " +
                            "attemptMs=$attemptMs answerChars=${answer.length}",
                    )
                    Log.i(tag, "answer[${case.name}]: ${answer.replace('\n', ' ').take(180)}")
                    break
                } catch (e: ModelException) {
                    val attemptMs = (System.nanoTime() - attemptStart) / 1_000_000L
                    status = "error_${e.status}"
                    detail = "attemptMs=$attemptMs message=${e.message} retryAfterMs=${e.retryAfterMs}"
                    Log.i(
                        tag,
                        "attempt task=${case.name} provider=${target.providerId} error status=${e.status} " +
                            "attemptMs=$attemptMs retryAfterMs=${e.retryAfterMs} message=${e.message}",
                    )
                    when {
                        e.status == 429 -> governor.penalize(target.providerId, e.retryAfterMs ?: 20_000L)
                        e.status == 401 || e.status == 403 || e.status == 404 ->
                            governor.penalize(target.providerId, 60_000L)
                    }
                }
            }
            val totalMs = (System.nanoTime() - started) / 1_000_000L
            Log.i(
                tag,
                String.format(
                    Locale.US,
                    "RESULT task=%s mode=%s status=%s provider=%s totalMs=%d inputChars=%d estTokens=%d answerChars=%d %s",
                    case.name, case.mode, status, provider, totalMs, inputChars, estTokens, answerChars, detail,
                ),
            )
        }
    }

    /**
     * Probes individual Gemini REST models with a longer timeout than the production attempt cap
     * so real generation latency can be separated from overload/timeouts. Opt-in:
     * `-e probeModels true [-e models a,b,c] [-e timeoutMs 12000]`.
     */
    @Test fun probeGeminiModelLatency() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e probeModels true to run", args.getString("probeModels") == "true")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val key = AgentSettings.apiKey(context, Providers.GEMINI.id).ifBlank {
            AgentSettings.apiKey(context, Providers.GEMINI_LIVE_ID)
        }
        assumeTrue("No Gemini key saved on device", key.isNotBlank())
        val timeoutMs = args.getString("timeoutMs")?.toIntOrNull()?.coerceIn(1_000, 30_000) ?: 12_000
        val models = args.getString("models")?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?: listOf("gemini-3.8-flash", "gemini-3.5-flash-lite")
        val messages = DelegationPrompt.build(
            DelegationInput(
                assistantName = "Freeride",
                task = "What is 17 times 23? Reply with only the number.",
                mode = "answer",
                includeScreen = false,
            ),
        )
        val estTokens = DelegationPrompt.estimateMessagesTokens(messages) + DelegationPrompt.MAX_OUTPUT_TOKENS
        for (model in models) {
            val start = System.nanoTime()
            try {
                val raw = ModelClient.chat(
                    provider = Provider("gemini", "Google Gemini", model, listOf(model), "", ""),
                    key = key,
                    model = model,
                    messages = messages,
                    maxTokens = DelegationPrompt.MAX_OUTPUT_TOKENS,
                    timeoutMs = timeoutMs,
                )
                val elapsedMs = (System.nanoTime() - start) / 1_000_000L
                val answer = DelegationPrompt.parseAnswer(raw)
                Log.i(
                    tag,
                    "PROBE model=$model status=ok elapsedMs=$elapsedMs answerChars=${answer.length} " +
                        "estTokens=$estTokens answer=${answer.replace('\n', ' ').take(80)}",
                )
            } catch (e: ModelException) {
                val elapsedMs = (System.nanoTime() - start) / 1_000_000L
                Log.i(
                    tag,
                    "PROBE model=$model status=error_${e.status} elapsedMs=$elapsedMs " +
                        "message=${e.message?.take(140)}",
                )
            }
        }
    }
}
