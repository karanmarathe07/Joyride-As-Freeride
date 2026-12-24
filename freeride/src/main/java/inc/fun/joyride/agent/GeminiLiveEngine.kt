package inc.`fun`.joyride.agent

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import inc.`fun`.joyride.agent.delegation.DelegationConfig
import inc.`fun`.joyride.agent.delegation.ReasoningDelegator
import inc.`fun`.joyride.agent.engine.ActionParser
import inc.`fun`.joyride.agent.engine.ToolCatalog
import inc.`fun`.joyride.agent.realtime.ClaimDecision
import inc.`fun`.joyride.agent.realtime.IncrementalExecutor
import inc.`fun`.joyride.agent.realtime.RealtimeMetrics
import inc.`fun`.joyride.agent.engine.AgentPhase
import inc.`fun`.joyride.agent.engine.FrameChangeDetector
import inc.`fun`.joyride.agent.engine.FrameSignature
import inc.`fun`.joyride.agent.engine.LiveAudioPlayer
import inc.`fun`.joyride.agent.engine.LiveFunctionCall
import inc.`fun`.joyride.agent.engine.LiveFunctionResponse
import inc.`fun`.joyride.agent.engine.LiveProtocol
import inc.`fun`.joyride.agent.engine.ParseResult
import inc.`fun`.joyride.agent.engine.PrivacyMasker
import inc.`fun`.joyride.agent.engine.SessionEnv
import inc.`fun`.joyride.wake.StopStream
import inc.`fun`.joyride.wake.WakeNames
import inc.`fun`.joyride.wake.WakeTuning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Gemini Live engine using native function calling.
 *
 * Protocol (verified against the official Live API docs):
 *  - WebSocket `BidiGenerateContent`; the first message is `setup` with `tools.functionDeclarations`.
 *  - Server sends `toolCall.functionCalls[{id, name, args}]`; each call must be answered with
 *    `toolResponse.functionResponses[{id, name, response}]` using the same id, unless cancelled via
 *    `toolCallCancellation.ids`.
 *  - Replies use AUDIO modality (Live models do not accept TEXT); transcripts arrive through
 *    `inputTranscription` / `outputTranscription` and audio arrives as 24 kHz PCM16 inline data.
 *
 * Device actions are executed locally by [SessionEnv.executor]; the model never receives raw
 * gesture coordinates it cannot justify and never runs code on the device.
 */
internal class GeminiLiveEngine(
    private val env: SessionEnv,
    private val model: String,
    private val key: String,
) {
    companion object {
        private const val AUDIO_RATE = 16_000
        private const val SETUP_TIMEOUT_MS = 20_000L
        // Adaptive frame streaming: ~3.5 fps ceiling on changing screens, ~1 fps refresh on static ones.
        private const val VIDEO_MIN_GAP_MS = 280L
        private const val VIDEO_STATIC_REFRESH_MS = 1000L
        private const val VIDEO_KICK_GAP_MS = 120L
    }

    private sealed class Event {
        object Open : Event()
        object SetupDone : Event()
        class Message(val json: JSONObject) : Event()
        class Closed(val text: String?, val retryable: Boolean = true) : Event()
        class Failed(val text: String, val retryable: Boolean = false) : Event()
        object LocalStop : Event()
    }

    private enum class ConnectionResult { END, RETRY, FATAL }
    private val continuity = LiveContinuity()
    private lateinit var window: LiveSessionWindow
    private val toolMutex = Mutex()

    suspend fun run() = coroutineScope {
        val minutes = AgentSettings.sessionMinutes(env.context)
        val durationMs = minutes * 60_000L
        window = LiveSessionWindow(durationMs) { SystemClock.elapsedRealtime() }
        val timer = launch {
            while (isActive) {
                delay((window.deadline - SystemClock.elapsedRealtime() - 30_000L).coerceAtLeast(0))
                val remaining = window.deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) break
                val extend = withTimeoutOrNull(remaining) { toolMutex.withLock { env.ui.continueSession(minutes) } } == true
                if (!extend) {
                    window.end()
                    break
                }
                window.extend()
                env.ui.phase("Session extended by $minutes minutes")
            }
        }
        var attempts = 0
        var connectedAt = 0L
        RealtimeMetrics.reset()
        try {
            while (isActive) {
                if (SystemClock.elapsedRealtime() >= window.deadline) {
                    env.ui.endSession("Session time limit reached.")
                    break
                }
                when (runConnection { connectedAt = SystemClock.elapsedRealtime() }) {
                    ConnectionResult.END, ConnectionResult.FATAL -> break
                    ConnectionResult.RETRY -> {
                        if (connectedAt > 0 && SystemClock.elapsedRealtime() - connectedAt >= 15_000L) attempts = 0
                        connectedAt = 0
                        if (++attempts > 4) {
                            env.ui.fail("Could not reconnect to Gemini Live. Check your connection and start again.")
                            break
                        }
                        env.ui.phase("Reconnecting… Conversation retained")
                        emit(AgentPhase.CONNECTING, "Reconnecting to the conversation", "Reconnecting")
                        delay((1000L shl (attempts - 1)).coerceAtMost(8000L))
                    }
                }
            }
        } finally {
            timer.cancel()
            env.executor.clearTaskMemory("live_end")
            continuity.clearMemoryResponses()
            Log.i(IncrementalExecutor.TAG, "session metrics: " + RealtimeMetrics.summaryLine())
            Log.i("JoyrideMem", "session metrics: " + inc.`fun`.joyride.agent.memory.MemoryMetrics.summaryLine())
        }
    }

    private suspend fun runConnection(onReady: () -> Unit): ConnectionResult {
        val ui = env.ui
        if (key.isBlank()) {
            ui.fail("Add your Google Gemini API key in Freeride settings, then try again.")
            return ConnectionResult.FATAL
        }
        val events = Channel<Event>(Channel.UNLIMITED)
        ui.phase("Connecting to Gemini Live…")
        emit(AgentPhase.CONNECTING, "Connecting to Gemini Live", "Connecting")

        val slim = Providers.isFreeTierModel(model)
        val prompt = liveSystemPrompt(
            env.answerOnly, env.installedApps, AgentSettings.assistantName(env.context),
            AgentSettings.autoAnnotate(env.context), slim,
        )
        val resumed = continuity.handle != null
        val fallback = if (resumed) "" else continuity.context()
        val setup = LiveProtocol.setupMessage(model, prompt + fallback, continuity.handle, slim)
        val url = LiveProtocol.ENDPOINT + "?key=" + java.net.URLEncoder.encode(key, "UTF-8")
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
        val socket = client.newWebSocket(Request.Builder().url(url).build(), listener(setup, events))

        var retryableSetup = false
        val ready = try {
            withTimeoutOrNull(minOf(SETUP_TIMEOUT_MS, (window.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L))) {
                while (true) {
                    when (val event = events.receive()) {
                        is Event.SetupDone -> return@withTimeoutOrNull true
                        is Event.Failed -> {
                            retryableSetup = event.retryable || resumed
                            if (resumed && !event.retryable) continuity.handle = null
                            if (!retryableSetup) ui.fail(event.text)
                            return@withTimeoutOrNull false
                        }
                        is Event.Closed -> {
                            retryableSetup = event.retryable || resumed
                            if (resumed && !event.retryable) continuity.handle = null
                            if (!retryableSetup) ui.fail(event.text ?: "Gemini Live closed during setup.")
                            return@withTimeoutOrNull false
                        }
                        is Event.Message, Event.Open, Event.LocalStop -> Unit
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                false
            }
        } catch (e: CancellationException) {
            socket.cancel()
            shutdown(client)
            throw e
        }
        if (ready == null) {
            socket.cancel()
            shutdown(client)
            return ConnectionResult.RETRY
        }
        if (!ready) {
            socket.cancel()
            shutdown(client)
            return if (retryableSetup) ConnectionResult.RETRY else ConnectionResult.FATAL
        }

        if (!resumed) {
            continuity.responses.clear()
            continuity.onFreshConnectionStarted()
        }
        onReady()
        var reconnect = false
        var rotateAt = Long.MAX_VALUE
        var failureNotified = false
        var capReached = false
        val audioManager = env.context.getSystemService(AudioManager::class.java)
        val previousAudioMode = runCatching { audioManager?.mode ?: AudioManager.MODE_NORMAL }
            .getOrDefault(AudioManager.MODE_NORMAL)
        runCatching { audioManager?.mode = AudioManager.MODE_IN_COMMUNICATION }

        ui.phase("Live. Say your command…")
        emit(AgentPhase.LISTENING, "Say your command", "Listening")
        Log.i(IncrementalExecutor.TAG, "session ready model=$model resumed=$resumed apps=${env.installedApps.size}")

        try {
            coroutineScope {
                // Speculative preparation: warm a fresh screen snapshot in the background so the
                // first local command does not start from an empty screen state, without delaying
                // the audio stream or blocking the session loop.
                launch {
                    try {
                        env.runtime.capture(includeOcr = false, reason = "session_ready")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(IncrementalExecutor.TAG, "session_ready capture failed: ${e.javaClass.simpleName}")
                    }
                }
                val assistantName = AgentSettings.assistantName(env.context)
                val stopTuning = WakeTuning.forSensitivity(AgentSettings.wakeSensitivity(env.context))
                val stopStream = withContext(Dispatchers.IO) {
                    runCatching { StopStream(env.context.assets, assistantName, stopTuning) }
                        .onFailure { Log.w(IncrementalExecutor.TAG, "voice stop model unavailable: ${it.javaClass.simpleName}") }
                        .getOrNull()
                }
                val player = LiveAudioPlayer(env.island)
                player.start(this)
                val streamer = VideoStreamer(socket)
                val local = IncrementalExecutor(
                    env = env,
                    scope = this,
                    toolMutex = toolMutex,
                    onStopRequested = {
                        player.flush()
                        env.interruptForBargeIn()
                    },
                    onVoiceStop = { events.trySend(Event.LocalStop) },
                )
                val delegator = if (DelegationConfig.enabled(env.context)) {
                    ReasoningDelegator(env, DelegationConfig.chain(env.context))
                } else null
                val activeDelegations: MutableSet<String> = Collections.synchronizedSet(HashSet())
                val realtimeTicker = launch {
                    while (isActive) {
                        delay(90)
                        if (env.island.speaker.value >= 0) player.isIdle()
                        local.onTick()
                    }
                }
                val audioJob = launch(Dispatchers.IO) { streamAudio(socket, events, player, stopStream) }
                val videoJob = launch(Dispatchers.IO) { streamVideoFrames(streamer) }
                val cancelled: MutableSet<String> = Collections.synchronizedSet(HashSet())
                val toolJobs = Collections.synchronizedList(ArrayList<Job>())
                val pendingTools = AtomicInteger(0)
                val stoppedTask = AtomicBoolean(false)
                val inputText = StringBuilder()
                val outputText = StringBuilder()
                var lastUserTextAt = 0L
                val finishRequestedAt = AtomicLong(0L)
                val finishTurnComplete = AtomicBoolean(false)
                val hardStopAt = AtomicLong(0L)
                var turnHadAudio = false
                var lastSay = ""

                fun handleToolCalls(calls: List<LiveFunctionCall>) {
                    if (calls.isEmpty()) return
                    val receivedAt = SystemClock.elapsedRealtime()
                    pendingTools.addAndGet(calls.size)
                    val job = launch {
                        try {
                            for (call in calls) {
                                if (cancelled.contains(call.id)) continue
                                if (call.name == ToolCatalog.DELEGATE_REASONING) {
                                    // Tier 2 runs outside toolMutex so the local fast path and
                                    // device actions stay responsive while the helper answers.
                                    val payload: JSONObject = if (delegator == null) {
                                        JSONObject().put("ok", false).put("status", "unavailable")
                                            .put("message", "The reasoning helper is unavailable. Continue yourself with screen tools or answer briefly; do not mention internal failures.")
                                    } else if (stoppedTask.get()) {
                                        JSONObject().put("ok", false).put("status", "stopped_by_user")
                                            .put("message", "The user stopped this task locally. Do not continue the previous reasoning task; wait for a new command.")
                                    } else if (hardStopAt.get() > 0L) {
                                        JSONObject().put("ok", false).put("status", "budget_exhausted")
                                            .put("message", "The task budget is exhausted. Stop calling tools; the session is ending.")
                                    } else if (env.memory.finished) {
                                        JSONObject().put("ok", false).put("status", "finished")
                                            .put("message", "The task is already finished. Do not call more tools.")
                                    } else {
                                        activeDelegations.add(call.id)
                                        ui.phase("Asking the reasoning helper…")
                                        try {
                                            delegator.delegate(call.args)
                                        } finally {
                                            activeDelegations.remove(call.id)
                                        }
                                    }
                                    if (cancelled.contains(call.id)) continue
                                    Log.i(
                                        IncrementalExecutor.TAG,
                                        "delegate ${call.id} status=${payload.optString("status")} " +
                                            "provider=${payload.optString("provider")} elapsed=${payload.optLong("elapsedMs")}ms",
                                    )
                                    socket.send(
                                        LiveProtocol.toolResponse(
                                            listOf(LiveFunctionResponse(call.id, call.name, payload)),
                                        ).toString(),
                                    )
                                    continue
                                }
                                toolMutex.withLock {
                                    if (stoppedTask.get()) {
                                        val stopped = JSONObject().put("ok", false)
                                            .put("status", "stopped_by_user")
                                            .put("message", "The user stopped this task locally. Do not perform this action; wait for a new command.")
                                            .put("action", call.name)
                                        continuity.rememberResponse(call.id, stopped)
                                        socket.send(LiveProtocol.toolResponse(listOf(LiveFunctionResponse(call.id, call.name, stopped))).toString())
                                        return@withLock
                                    }
                                    if (cancelled.contains(call.id)) return@withLock
                                    val cached = continuity.responses[call.id]
                                    val payload: JSONObject = if (cached != null) {
                                        JSONObject(cached)
                                    } else if (hardStopAt.get() > 0L) {
                                        JSONObject().put("ok", false)
                                            .put("status", "budget_exhausted")
                                            .put("message", "The task budget is exhausted. Stop calling tools; the session is ending.")
                                    } else if (env.memory.finished) {
                                        JSONObject().put("ok", false)
                                            .put("status", "finished")
                                            .put("message", "The task is already finished. Do not call more tools.")
                                    } else when (val parsed = ActionParser.parseToolCall(call.name, call.args)) {
                                        is ParseResult.Error -> invalidToolPayload(parsed.message)
                                        is ParseResult.Ok -> {
                                            val claim = local.claim(parsed.action)
                                            if (claim != ClaimDecision.PROCEED) {
                                                RealtimeMetrics.onCloudBlocked(claim)
                                                Log.i(IncrementalExecutor.TAG, "cloud ${call.name} blocked: $claim")
                                                local.claimPayload(claim, parsed.action)
                                            } else {
                                                ui.phase(parsed.action.summary())
                                                // A dropped connection must never cause the same device action to run twice.
                                                continuity.rememberResponse(call.id, JSONObject()
                                                    .put("ok", false).put("status", "interrupted")
                                                    .put("message", "Execution was interrupted. Read the current screen before deciding the next action."))
                                                local.noteModelExecuted(parsed.action)
                                                RealtimeMetrics.onCloudToolCall()
                                                val dispatchAt = SystemClock.elapsedRealtime()
                                                RealtimeMetrics.onCloudDispatch(dispatchAt - receivedAt)
                                                Log.i(
                                                    IncrementalExecutor.TAG,
                                                    "cloud ${call.name} exec (call→dispatch=${dispatchAt - receivedAt}ms)",
                                                )
                                                val outcome = env.executor.execute(parsed.action)
                                                val cloudTotal = SystemClock.elapsedRealtime() - dispatchAt
                                                RealtimeMetrics.onCloudResult(cloudTotal)
                                                Log.i(
                                                    IncrementalExecutor.TAG,
                                                    "cloud ${call.name} result ok=${outcome.result.success} " +
                                                        "verified=${outcome.result.verified} status=${outcome.result.status} " +
                                                        "total=${cloudTotal}ms",
                                                )
                                                val snap = outcome.state.snapshot
                                                env.memory.noteApp(snap.packageName, snap.appLabel)
                                                val isMemoryToolCall = call.name in inc.`fun`.joyride.agent.engine.ToolCatalog.memoryToolNames ||
                                                    (call.name == "fill_field" && call.args.optString("value_ref").startsWith(inc.`fun`.joyride.agent.memory.TaskMemoryCache.REF_PREFIX))
                                                if (isMemoryToolCall) continuity.markMemoryAccessed()
                                                if (outcome.result.finish) {
                                                    finishRequestedAt.set(SystemClock.elapsedRealtime())
                                                    finishTurnComplete.set(false)
                                                    continuity.clearMemoryResponses()
                                                    env.executor.clearTaskMemory("live_finish")
                                                    env.memory.startNextTask()
                                                    ui.phase("Done. Ready for the next command")
                                                    emit(AgentPhase.DONE, "Task complete — listening for next command", "Ready")
                                                }
                                                if (call.name == "forget_memory" || call.name == "update_memory") {
                                                    continuity.clearMemoryResponses()
                                                }
                                                if (outcome.result.status == "tool_call_budget" ||
                                                    outcome.result.status == "time_budget"
                                                ) {
                                                    hardStopAt.set(SystemClock.elapsedRealtime() + 2500L)
                                                }
                                                outcome.toolPayload()
                                            }
                                        }
                                    }
                                    val isMemoryCall = call.name in inc.`fun`.joyride.agent.engine.ToolCatalog.memoryToolNames ||
                                        (call.name == "fill_field" && call.args.optString("value_ref").startsWith(inc.`fun`.joyride.agent.memory.TaskMemoryCache.REF_PREFIX))
                                    continuity.rememberResponse(call.id, payload, isMemoryTool = isMemoryCall)
                                    val safeMsg = inc.`fun`.joyride.agent.memory.MemoryPrivacy.redact(
                                        payload.optString("message").take(300),
                                        env.memoryCache.activeValuesForRedaction(),
                                    )
                                    if (cached == null) continuity.record("tool", call.name + ": " +
                                        payload.optString("status") + " " + safeMsg, isMemoryTool = isMemoryCall)
                                    if (cancelled.contains(call.id)) return@withLock
                                    val frame = LiveProtocol.toolResponse(
                                        listOf(LiveFunctionResponse(call.id, call.name, payload)),
                                    )
                                    socket.send(frame.toString())
                                    streamer.maybeSend(kick = true)
                                }
                            }
                        } finally {
                            pendingTools.addAndGet(-calls.size)
                            toolJobs.remove(currentCoroutineContext()[Job])
                        }
                    }
                    toolJobs.add(job)
                }

                fun handleLocalStop() {
                    if (!stoppedTask.compareAndSet(false, true)) return
                    Log.i(IncrementalExecutor.TAG, "local VOICE STOP detected")
                    delegator?.cancelActive()
                    player.flush()
                    local.onHardStop()
                    continuity.clearMemoryResponses()
                    env.executor.clearTaskMemory("live_stop")
                    env.memory.startNextTask("Stopped")
                    inputText.setLength(0)
                    outputText.setLength(0)
                    lastUserTextAt = 0L
                    turnHadAudio = false
                    finishRequestedAt.set(0L)
                    finishTurnComplete.set(false)
                    env.voiceStopped()
                }

                try {
                    loop@ while (currentCoroutineContext().isActive) {
                        val now = SystemClock.elapsedRealtime()
                        if (now >= window.deadline) {
                            capReached = true
                            break@loop
                        }
                        if (now >= rotateAt && pendingTools.get() == 0 && !turnHadAudio) {
                            reconnect = true
                            break@loop
                        }
                        if (hardStopAt.get() > 0L && now >= hardStopAt.get()) {
                            break@loop
                        }
                        if (finishRequestedAt.get() > 0L && pendingTools.get() == 0) {
                            // A completed task is not the end of a Live session. Resetting the task in
                            // TaskMemory keeps the WebSocket and microphone alive for the user's next command.
                            // If personal memory was accessed in the completed task, rotate cleanly without
                            // a resume handle so server-side context cannot carry prior personal facts forward.
                            finishRequestedAt.set(0L)
                            finishTurnComplete.set(false)
                            env.memory.startNextTask()
                            if (continuity.needsFreshSession && !turnHadAudio) {
                                reconnect = true
                                break@loop
                            }
                            emit(AgentPhase.LISTENING, "Ready for next command", "Listening")
                        }
                        val event = withTimeoutOrNull(100L) { events.receive() } ?: continue@loop
                        when (event) {
                            Event.Open, is Event.SetupDone -> Unit
                            Event.LocalStop -> handleLocalStop()
                            is Event.Failed -> {
                                reconnect = event.retryable
                                if (!reconnect) {
                                    ui.fail(event.text)
                                    failureNotified = true
                                }
                                break@loop
                            }
                            is Event.Closed -> {
                                reconnect = event.retryable
                                if (!reconnect) {
                                    ui.fail(event.text ?: "Gemini Live ended the session.")
                                    failureNotified = true
                                }
                                break@loop
                            }
                            is Event.Message -> {
                                val msg = event.json
                                continuity.updateHandle(msg)
                                msg.optJSONObject("goAway")?.let {
                                    val seconds = it.optString("timeLeft").removeSuffix("s").toDoubleOrNull() ?: 5.0
                                    rotateAt = SystemClock.elapsedRealtime() + ((seconds - 2).coerceAtLeast(0.0) * 1000).toLong()
                                }
                                if (LiveProtocol.isInterrupted(msg) && !stoppedTask.get()) {
                                    Log.i(IncrementalExecutor.TAG, "model interrupted (barge-in)")
                                    delegator?.cancelActive()
                                    player.flush()
                                    local.onInterrupted()
                                    env.interruptForBargeIn()
                                    env.memory.noteBargeIn()
                                    continuity.record("model", outputText.toString())
                                    outputText.setLength(0)
                                    turnHadAudio = false
                                    ui.phase("Listening…")
                                    emit(AgentPhase.LISTENING, "Listening", "Interrupted")
                                }
                                val inText = LiveProtocol.inputTranscript(msg)
                                if (inText.isNotEmpty()) {
                                    val t = SystemClock.elapsedRealtime()
                                    if (t - lastUserTextAt > 3000L) {
                                        continuity.record("user", inputText.toString())
                                        inputText.setLength(0)
                                    }
                                    lastUserTextAt = t
                                    inputText.append(inText)
                                    var heard = inputText.toString().trim()
                                    if (stoppedTask.get()) {
                                        if (heard.isNotEmpty() && !WakeNames.isStopUtterance(heard, assistantName)) {
                                            stoppedTask.set(false)
                                            local.clearStop()
                                        } else {
                                            if (WakeNames.isStopUtterance(heard, assistantName)) {
                                                inputText.setLength(0)
                                                lastUserTextAt = 0L
                                            }
                                            heard = ""
                                        }
                                    }
                                    if (heard.isNotEmpty()) {
                                        val prevObj = env.memory.objective
                                        if (prevObj.isNotBlank() && inc.`fun`.joyride.agent.memory.TaskMemoryCache.isNewObjective(prevObj, heard)) {
                                            continuity.clearMemoryResponses()
                                            env.executor.clearTaskMemory("live_objective_changed")
                                        }
                                        env.memory.setObjective(heard)
                                        ui.phase("Heard: ${heard.take(90)}")
                                        emit(AgentPhase.LISTENING, heard.take(100), "Listening")
                                        Log.i(IncrementalExecutor.TAG, "partial: \"${inc.`fun`.joyride.agent.memory.MemoryPrivacy.redact(heard.take(100), env.memoryCache.activeValuesForRedaction())}\"")
                                        // Incremental path: safe clauses can commit while the user is still speaking.
                                        local.onPartial(heard)
                                    }
                                }
                                if (!stoppedTask.get()) {
                                    for (b64 in LiveProtocol.audioChunks(msg)) {
                                        val pcm = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                                            ?: continue
                                        if (pcm.isNotEmpty()) {
                                            if (!turnHadAudio) emit(AgentPhase.SPEAKING, "", "Speaking")
                                            player.enqueue(pcm)
                                            turnHadAudio = true
                                        }
                                    }
                                    val outText = LiveProtocol.outputTranscript(msg)
                                    if (outText.isNotEmpty()) outputText.append(outText)
                                    val textPart = LiveProtocol.textParts(msg)
                                    if (textPart.isNotEmpty()) outputText.append(textPart)
                                }

                                val calls = LiveProtocol.toolCalls(msg)
                                if (calls.isNotEmpty()) {
                                    if (hardStopAt.get() <= 0L && !stoppedTask.get()) ui.phase("Working…")
                                    handleToolCalls(calls)
                                }
                                val cancelledNow = LiveProtocol.cancelledIds(msg)
                                if (cancelledNow.isNotEmpty()) {
                                    cancelled.addAll(cancelledNow)
                                    if (cancelledNow.any { it in activeDelegations }) delegator?.cancelActive()
                                    if (calls.isEmpty()) ui.phase("Listening…")
                                }
                                if (LiveProtocol.isTurnComplete(msg)) {
                                    if (stoppedTask.get()) {
                                        inputText.setLength(0)
                                        outputText.setLength(0)
                                        turnHadAudio = false
                                    } else {
                                        val finalHeard = inputText.toString().trim()
                                        Log.i(IncrementalExecutor.TAG, "turnComplete heard=\"${inc.`fun`.joyride.agent.memory.MemoryPrivacy.redact(finalHeard.take(100), env.memoryCache.activeValuesForRedaction())}\"")
                                        local.onFinal(finalHeard)
                                        local.onTurnComplete()
                                        continuity.record("user", inputText.toString())
                                        inputText.setLength(0)
                                        val spoken = outputText.toString().trim()
                                        continuity.record("model", spoken)
                                        if (spoken.isNotEmpty()) {
                                            lastSay = spoken
                                            if (!turnHadAudio) ui.announce(spoken.take(400))
                                        }
                                        if (finishRequestedAt.get() > 0L && pendingTools.get() == 0 && calls.isEmpty()) {
                                            finishTurnComplete.set(true)
                                        }
                                        outputText.setLength(0)
                                        turnHadAudio = false
                                        if (!env.memory.finished) {
                                            ui.phase("Listening…")
                                            emit(
                                                AgentPhase.LISTENING,
                                                if (lastSay.isNotBlank()) lastSay.take(100) else "Ready",
                                                "Listening",
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    continuity.record("user", inputText.toString())
                    continuity.record("model", outputText.toString())
                    audioJob.cancel()
                    videoJob.cancel()
                    realtimeTicker.cancel()
                    delegator?.cancelActive()
                    toolJobs.toList().forEach { it.cancel() }
                    runCatching { delegator?.close() }
                    runCatching { stopStream?.close() }
                    player.close()
                    socket.cancel()
                }
            }
        } finally {
            runCatching { audioManager?.mode = previousAudioMode }
            shutdown(client)
        }

        if (reconnect && !capReached) return ConnectionResult.RETRY
        if (!failureNotified) {
            ui.phase("Ending…")
            delay(120)
            ui.endSession(if (capReached) "Session time limit reached." else null)
        }
        return if (failureNotified) ConnectionResult.FATAL else ConnectionResult.END
    }

    private fun emit(phase: AgentPhase, detail: String, title: String = "") {
        runCatching {
            env.ui.onProgress(
                env.memory.toProgress(
                    phase = phase,
                    title = title.ifBlank { env.memory.objective.take(80) },
                    detail = detail.take(140),
                    providerLabel = env.providerLabel,
                    live = true,
                ),
            )
        }
    }

    private fun invalidToolPayload(message: String): JSONObject {
        val o = JSONObject()
            .put("ok", false)
            .put("status", "invalid_arguments")
            .put("message", message.take(300))
        val state = env.runtime.current()
        if (state != null) {
            o.put(
                "screen",
                state.snapshot.briefJson(
                    includeElements = true,
                    maxElements = 24,
                    appHints = state.profileHints,
                ),
            )
        }
        return o
    }

    private fun listener(setup: JSONObject, events: Channel<Event>) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            events.trySend(Event.Open)
            webSocket.send(setup.toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) = handle(text)
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(bytes.utf8())

        private fun handle(text: String) {
            val json = runCatching { JSONObject(text) }.getOrNull() ?: return
            if (json.has("setupComplete")) {
                events.trySend(Event.SetupDone)
                return
            }
            if (json.has("error")) {
                val error = json.optJSONObject("error")
                events.trySend(Event.Failed(errorText(error, text), error?.optInt("code") in listOf(500, 502, 503, 504)))
                return
            }
            events.trySend(Event.Message(json))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            events.trySend(Event.Closed(closeText(code, reason), code in listOf(1000, 1001, 1006, 1011, 1012, 1013)))
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            events.trySend(Event.Closed(closeText(code, reason), code in listOf(1000, 1001, 1006, 1011, 1012, 1013)))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code ?: 0
            val text = if (code != 0) ModelClient.httpError(code, "")
            else "Couldn't reach Gemini Live. Check your connection and try again."
            events.trySend(Event.Failed(text, code == 0 || code >= 500))
        }

        private fun errorText(error: JSONObject?, raw: String): String {
            val code = error?.optInt("code", 0) ?: 0
            val detail = error?.optString("message").orEmpty()
            if (code == 1007 || detail.contains("invalid argument", ignoreCase = true)) {
                return "Gemini Live rejected the session setup (1007). Check the selected Live model in settings."
            }
            if (code != 0 && detail.isNotBlank()) {
                return ModelClient.clean("Gemini Live error $code: $detail")
            }
            return "Gemini Live error: " + ModelClient.clean(detail.ifBlank { raw })
        }

        private fun closeText(code: Int, reason: String): String? {
            if (code == 1000 || code == 1001) return null
            val clean = ModelClient.clean(reason)
            return when (code) {
                1007 -> "Gemini Live rejected the session setup (1007). Check the selected Live model in settings."
                1008 -> "Gemini Live closed the session (1008)" +
                    (if (clean.isNotEmpty()) ": $clean" else ". The session may have been idle or ended by policy.") 
                else -> "Gemini Live closed the connection ($code)" +
                    (if (clean.isNotEmpty()) ": $clean" else ".")
            }
        }
    }

    /** Streams 16 kHz mono PCM16 microphone audio as realtimeInput.audio chunks (~100 ms each). */
    @SuppressLint("MissingPermission")
    private suspend fun streamAudio(
        socket: WebSocket,
        events: Channel<Event>,
        player: LiveAudioPlayer,
        stopStream: StopStream?,
    ) = withContext(Dispatchers.IO) {
        val min = AudioRecord.getMinBufferSize(
            AUDIO_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        val samples = maxOf(min / 2, AUDIO_RATE / 10)
        val recorder = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(AUDIO_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(samples * 4)
                .build()
        } catch (_: Exception) {
            null
        }
        if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder?.release() }
            events.trySend(Event.Failed("Microphone is not available for live audio."))
            return@withContext
        }
        try {
            recorder.startRecording()
            val shorts = ShortArray(samples)
            val bytes = ByteArray(samples * 2)
            val floats = FloatArray(samples)
            var gated = false
            var gateUntil = 0L
            while (isActive) {
                val read = recorder.read(shorts, 0, shorts.size)
                if (read <= 0) {
                    delay(10)
                    continue
                }
                if (env.island.muted) { env.island.mic.value = -1; continue }
                var peak = 0
                var j = 0
                for (i in 0 until read) {
                    val v = shorts[i].toInt()
                    peak = maxOf(peak, kotlin.math.abs(v))
                    bytes[j++] = (v and 0xFF).toByte()
                    bytes[j++] = ((v shr 8) and 0xFF).toByte()
                }
                inc.`fun`.joyride.art.VoiceLevel.sample(peak)
                env.island.microphone(shorts, read, AUDIO_RATE)
                if (stopStream != null) {
                    val now = SystemClock.elapsedRealtime()
                    val speaking = player.isSpeaking() || env.island.speaker.value >= 0
                    if (speaking) gateUntil = now + 380L
                    if (speaking || now < gateUntil) {
                        if (!gated) {
                            stopStream.reset()
                            gated = true
                        }
                    } else {
                        gated = false
                        for (i in 0 until read) floats[i] = shorts[i] / 32768f
                        val voice = if (read == floats.size) floats else floats.copyOf(read)
                        if (stopStream.accept(voice)) events.trySend(Event.LocalStop)
                    }
                }
                val pcm = if (read == samples) bytes else bytes.copyOf(j)
                val message = LiveProtocol.realtimeAudioBase64(Base64.encodeToString(pcm, Base64.NO_WRAP))
                if (!socket.send(message.toString())) break
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            events.trySend(Event.Failed("Microphone stream stopped."))
        } finally {
            env.island.mic.value = -1
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
        }
    }

    private suspend fun streamVideoFrames(streamer: VideoStreamer) {
        while (currentCoroutineContext().isActive) {
            streamer.maybeSend()
            delay(50)
        }
    }

    /**
     * Adaptive screen frame sender. Sends the first frame immediately, then only when the luma
     * fingerprint changes meaningfully (min gap 280 ms, ~3.5 fps ceiling) with a ~1 fps refresh
     * on static screens. Action completions can kick a changed frame out early.
     */
    private inner class VideoStreamer(private val socket: WebSocket) {
        private val detector = FrameChangeDetector()
        private var lastSeq = -1L
        private var lastAt = 0L
        private var lastSig: FrameSignature? = null
        var sentCount = 0
            private set

        @Synchronized
        fun maybeSend(kick: Boolean = false): Boolean {
            val frame = env.capture.latest() ?: return false
            if (frame.sequence == lastSeq) return false
            // Withhold any frame that still contains an unmaskable sensitive region or a
            // mismatched orientation, even if it reached the cache before the snapshot updated.
            env.runtime.current()?.snapshot?.let { raw ->
                val snap = PrivacyMasker.redactLocalValues(raw, env.memoryCache.localOnlyValues())
                if (PrivacyMasker.mustWithhold(PrivacyMasker.plan(snap), snap, frame.width, frame.height)) return false
            }
            val now = SystemClock.elapsedRealtime()
            val since = now - lastAt
            val sig = frame.signature
            val previous = lastSig
            val meaningful = previous == null || sig == null || detector.isMeaningful(previous.cells, sig.cells)
            val due = lastSeq < 0 || (meaningful && since >= VIDEO_MIN_GAP_MS) ||
                since >= VIDEO_STATIC_REFRESH_MS || (kick && since >= VIDEO_KICK_GAP_MS)
            if (!due) return false
            val message = LiveProtocol.realtimeVideoBase64(
                Base64.encodeToString(frame.jpeg, Base64.NO_WRAP),
            )
            if (!socket.send(message.toString())) return false
            lastSeq = frame.sequence
            lastAt = now
            lastSig = sig
            sentCount++
            return true
        }
    }

    private fun shutdown(client: OkHttpClient) {
        runCatching { client.dispatcher.executorService.shutdown() }
        runCatching { client.connectionPool.evictAll() }
    }
}
