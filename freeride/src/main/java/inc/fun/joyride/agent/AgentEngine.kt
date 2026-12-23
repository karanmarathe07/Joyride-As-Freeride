package inc.`fun`.joyride.agent

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import inc.`fun`.joyride.agent.engine.ActionParser
import inc.`fun`.joyride.agent.engine.AgentPhase
import inc.`fun`.joyride.agent.engine.AgentUi
import inc.`fun`.joyride.agent.engine.ParseResult
import inc.`fun`.joyride.agent.engine.PrivacyMasker
import inc.`fun`.joyride.agent.engine.SessionEnv
import inc.`fun`.joyride.wake.LocalStopDetected
import inc.`fun`.joyride.wake.RestStopListener
import inc.`fun`.joyride.wake.StopStream
import inc.`fun`.joyride.wake.WakeTuning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

/**
 * REST/one-shot voice command loop for non-Live providers (Gemini REST, OpenRouter, Groq).
 *
 * Keeps the existing provider clients and JSON reply contract, but executes every action on the
 * same shared runtime as the Gemini Live engine: structured accessibility snapshots with element
 * ids, stale-version rejection, local safety confirmation, event-driven verification and bounded
 * task memory. No fixed per-action sleeps are used.
 */
internal class AgentEngine(private val env: SessionEnv) {
    private val context = env.context
    private val ui: AgentUi = env.ui
    private val actionLog = ArrayDeque<String>()

    suspend fun run() {
        val provider = AgentSettings.provider(context)
        val key = AgentSettings.apiKey(context, provider.id)
        val model = AgentSettings.model(context, provider.id)
        if (key.isBlank()) {
            ui.fail("Add your ${provider.label} API key in Freeride settings, then try again.")
            return
        }
        val answerOnly = env.answerOnly

        ui.phase("Listening for your command…")
        emit(AgentPhase.LISTENING, "Listening for your command", "Listening")
        val assistantName = AgentSettings.assistantName(context)
        val stopTuning = WakeTuning.forSensitivity(AgentSettings.wakeSensitivity(context))
        val recordStop = withContext(Dispatchers.IO) {
            runCatching { StopStream(context.assets, assistantName, stopTuning) }
                .onFailure { Log.w("JoyrideFree", "voice stop model unavailable: ${it.javaClass.simpleName}") }
                .getOrNull()
        }
        val wav = try {
            VoiceRecorder.record(env.island, onSamples = { shorts, count ->
                val stream = recordStop
                if (stream == null) false
                else stream.accept(FloatArray(count) { shorts[it] / 32768f })
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: LocalStopDetected) {
            runCatching { recordStop?.close() }
            env.voiceStopped()
            return
        } catch (e: Exception) {
            runCatching { recordStop?.close() }
            ui.fail(e.message ?: "I didn't hear a command. Tap Start and speak.")
            return
        } finally {
            runCatching { recordStop?.close() }
        }
        // The recorder released the microphone; now watch the same free mic locally while working.
        val stopMonitor = RestStopListener(context, assistantName, stopTuning) {
            env.voiceStopped()
        }
        if (runCatching { stopMonitor.start() }.getOrDefault(false)) env.register(stopMonitor)
        ui.phase("Understanding your command…")
        emit(AgentPhase.OBSERVING, "Understanding your command", "Understanding")
        val task = try {
            withContext(Dispatchers.IO) { ModelClient.transcribe(provider, key, model, wav) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ui.fail((e as? ModelException)?.message ?: "Couldn't transcribe your voice command.")
            return
        }
        if (task.isBlank()) {
            ui.fail("I didn't catch that. Tap Start and speak again.")
            return
        }
        env.memory.setObjective(task)
        ui.announce("“${task.take(120)}”")

        val startedAt = SystemClock.elapsedRealtime()
        var turns = 0
        var lastSay: String? = null
        var notifyExit = false

        while (currentCoroutineContext().isActive && turns < 24) {
            val now = SystemClock.elapsedRealtime()
            val budget = env.memory.checkBudget(now, mutating = false)
            if (!budget.allowed) {
                finishWithMessage(budget.message)
                return
            }
            if (now - startedAt > 150_000L) {
                finishWithMessage(lastSay ?: "Stopped after the session time limit.")
                return
            }
            turns++

            // Trigger one observation so the local privacy gate knows the screen before any
            // frame is released by ScreenCapture.
            runCatching { env.runtime.capture(includeOcr = null, reason = "rest_ready") }
            // Wait briefly for a safe frame, but keep going text-only when a frame is withheld
            // because sensitive regions cannot be masked safely.
            var waited = 0
            while (env.capture.latest() == null && waited < 10) {
                delay(100)
                waited++
            }
            ui.phase(if (turns == 1) "Looking at the screen…" else "Thinking… step $turns")
            emit(
                if (turns == 1) AgentPhase.OBSERVING else AgentPhase.THINKING,
                if (turns == 1) "Looking at the screen" else "Step $turns",
                if (turns == 1) "Observing" else "Thinking",
            )
            val state = env.runtime.capture(includeOcr = null, reason = "rest_prompt")
            val snapshot = PrivacyMasker.redactLocalValues(state.snapshot, env.memoryCache.localOnlyValues())
            env.memory.noteApp(snapshot.packageName, snapshot.appLabel)
            val rawFrame = env.capture.latest() ?: state.frame
            // Defense in depth: never attach a frame whose sensitive regions could not be masked
            // safely or whose orientation/scaling does not match the snapshot.
            val frame = rawFrame?.takeUnless {
                PrivacyMasker.mustWithhold(PrivacyMasker.plan(snapshot), snapshot, it.width, it.height)
            }
            val useImage = frame != null && provider.id != "groq"
            val messages = buildMessages(task, answerOnly, provider, snapshot.promptText(32, state.profileHints), frame.takeIf { useImage })

            val reply = try {
                withContext(Dispatchers.IO) { ModelClient.chat(provider, key, model, messages) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelException) {
                // Some free models are text-only or reject images. Retry once with screen text.
                if (useImage && e.status in listOf(400, 415, 422)) {
                    try {
                        val textOnly = buildMessages(task, answerOnly, provider, snapshot.promptText(32, state.profileHints), null)
                        withContext(Dispatchers.IO) { ModelClient.chat(provider, key, model, textOnly) }
                    } catch (e2: CancellationException) {
                        throw e2
                    } catch (e2: Exception) {
                        ui.fail((e2 as? ModelException)?.message ?: e2.message ?: "Model request failed.")
                        return
                    }
                } else {
                    ui.fail(e.message ?: "Model request failed.")
                    return
                }
            } catch (e: Exception) {
                ui.fail(e.message ?: "Model request failed. Check your connection and try again.")
                return
            }

            val (say, actions) = parseAgentReply(reply)
            if (say.isNotBlank()) {
                lastSay = say
                ui.announce(say)
            }
            if (actions.length() == 0) {
                val answer = say.ifBlank { lastSay ?: "Done." }
                actionLog.clear()
                env.executor.clearTaskMemory("rest_complete")
                env.memory.startNextTask(answer)
                ui.phase("Done. Waiting for the next command")
                continue
            }

            var blocked = false
            var finishedByAction = false
            var interrupted = false
            var hardFailure: String? = null
            for (i in 0 until minOf(actions.length(), 12)) {
                val action = actions.optJSONObject(i) ?: continue
                val parsed = ActionParser.parseJsonAction(action)
                val outcome = when (parsed) {
                    is ParseResult.Error -> {
                        env.memory.recordRejected("invalid", "Invalid action", "invalid_arguments", parsed.message)
                        actionLog.addLast("${describeAgentAction(action)} -> invalid (${parsed.message.take(80)})")
                        trimLog()
                        continue
                    }
                    is ParseResult.Ok -> env.executor.execute(parsed.action)
                }
                val result = outcome.result
                env.memory.noteApp(outcome.state.snapshot.packageName, outcome.state.snapshot.appLabel)
                val safeMsg = inc.`fun`.joyride.agent.memory.MemoryPrivacy.redact(
                    result.message.take(90),
                    env.memoryCache.activeValuesForRedaction(),
                )
                actionLog.addLast(
                    "${describeAgentAction(action)} -> ${result.status} ($safeMsg)",
                )
                trimLog()
                if (result.status == "answer_only") {
                    blocked = true
                    break
                }
                if (result.finish) {
                    finishedByAction = true
                    break
                }
                if (result.interrupted) {
                    interrupted = true
                    break
                }
                if (result.failure) {
                    hardFailure = result.message
                    break
                }
            }
            if (blocked) {
                ui.fail("Answer-only mode is on. Turn it off to let Freeride touch the phone.")
                return
            }
            if (interrupted) {
                actionLog.clear()
                env.executor.clearTaskMemory("rest_interrupted")
                ui.toast("Stopped.")
                finishWithMessage(null)
                return
            }
            if (hardFailure != null) {
                actionLog.clear()
                env.executor.clearTaskMemory("rest_failure")
                finishWithMessage(hardFailure)
                return
            }
            if (finishedByAction || env.memory.finished) {
                val summary = env.memory.finishSummary.ifBlank { say.ifBlank { lastSay ?: "Done." } }
                if (say.isBlank()) ui.announce(summary.take(240))
                emit(AgentPhase.DONE, summary, "Done")
                ui.phase("Done. Waiting for the next command")
                actionLog.clear()
                env.executor.clearTaskMemory("rest_finish")
                env.memory.startNextTask(summary)
                continue
            }
            // Send the next turn promptly: tool results are already reflected in the fresh screen
            // snapshot and task memory on the next model call (no artificial delay).
        }
        finishWithMessage(lastSay ?: "Stopped after too many steps.")
    }

    private fun trimLog() {
        while (actionLog.size > 16) actionLog.removeFirst()
    }

    private fun emit(phase: AgentPhase, detail: String, title: String = "") {
        runCatching {
            ui.onProgress(
                env.memory.toProgress(
                    phase = phase,
                    title = title.ifBlank { env.memory.objective.take(80) },
                    detail = detail.take(140),
                    providerLabel = env.providerLabel,
                    live = false,
                ),
            )
        }
    }

    private suspend fun finishWithMessage(message: String?, toast: String? = null) {
        actionLog.clear()
        env.executor.clearTaskMemory("rest_end")
        if (!env.memory.finished && !message.isNullOrBlank()) env.memory.startNextTask(message)
        emit(AgentPhase.DONE, message.orEmpty(), "Done")
        if (!toast.isNullOrBlank()) ui.toast(toast)
        else if (!message.isNullOrBlank()) ui.toast(message)
        ui.phase("Answer shown. Ending…")
        val islandSettings = inc.`fun`.joyride.island.IslandSettings(context)
        delay(islandSettings.value(inc.`fun`.joyride.island.Dial.HOLD)*1000L)
        ui.endSession(null)
    }

    private fun buildMessages(
        task: String,
        answerOnly: Boolean,
        provider: Provider,
        screenText: String,
        frame: Frame?,
    ): JSONArray {
        val messages = JSONArray()
        messages.put(
            JSONObject().put("role", "system").put(
                "content",
                agentSystemPrompt(
                    answerOnly, env.installedApps, AgentSettings.assistantName(context),
                    AgentSettings.autoAnnotate(context),
                ),
            ),
        )
        val text = buildString {
            append("User command: ").append(task).append("\n")
            append("Current screen state (fresh accessibility snapshot):\n")
            append(screenText).append("\n")
            val context = env.memory.contextSummary(1200)
            if (context.isNotBlank()) append("\nTask memory:\n").append(context).append("\n")
            val memContext = env.memoryCache.peekRestContext()
            if (memContext.isNotBlank()) append("\nRetrieved personal memory (active task only):\n").append(memContext).append("\n")
            if (actionLog.isNotEmpty()) {
                append("\nActions already tried:\n")
                for (entry in actionLog) append("- ").append(entry).append("\n")
            }
            if (frame != null) {
                append("\nThe attached image is the current phone screen. Prefer element ids and screen_version from the snapshot above; use the 0-1000 coordinate grid only as a fallback.\n")
            } else {
                append("\nUse the snapshot above as the source of truth; no image is attached for this provider.\n")
            }
            append("Return only the JSON object.")
        }
        val parts = JSONArray().put(JSONObject().put("type", "text").put("text", text))
        if (frame != null) {
            val b64 = Base64.encodeToString(frame.jpeg, Base64.NO_WRAP)
            parts.put(
                JSONObject().put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64")),
            )
        }
        messages.put(JSONObject().put("role", "user").put("content", parts))
        return messages
    }
}
