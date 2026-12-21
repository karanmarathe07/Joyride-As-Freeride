package inc.`fun`.joyride.agent

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Base64
import inc.`fun`.joyride.agent.engine.ActionParser
import inc.`fun`.joyride.agent.engine.AgentPhase
import inc.`fun`.joyride.agent.engine.FrameChangeDetector
import inc.`fun`.joyride.agent.engine.FrameSignature
import inc.`fun`.joyride.agent.engine.LiveAudioPlayer
import inc.`fun`.joyride.agent.engine.LiveFunctionCall
import inc.`fun`.joyride.agent.engine.LiveFunctionResponse
import inc.`fun`.joyride.agent.engine.LiveProtocol
import inc.`fun`.joyride.agent.engine.ParseResult
import inc.`fun`.joyride.agent.engine.SessionEnv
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
        private const val SESSION_CAP_MS = 180_000L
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
        class Closed(val text: String?) : Event()
        class Failed(val text: String) : Event()
    }

    private val events = Channel<Event>(Channel.UNLIMITED)

    suspend fun run() {
        val ui = env.ui
        if (key.isBlank()) {
            ui.fail("Add your Google Gemini API key in Freeride settings, then try again.")
            return
        }
        ui.phase("Connecting to Gemini Live…")
        emit(AgentPhase.CONNECTING, "Connecting to Gemini Live", "Connecting")

        val prompt = liveSystemPrompt(env.answerOnly, env.installedApps, AgentSettings.assistantName(env.context))
        val setup = LiveProtocol.setupMessage(model, prompt)
        val url = LiveProtocol.ENDPOINT + "?key=" + java.net.URLEncoder.encode(key, "UTF-8")
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
        val socket = client.newWebSocket(Request.Builder().url(url).build(), listener(setup))

        val ready = withTimeoutOrNull(SETUP_TIMEOUT_MS) {
            while (true) {
                when (val event = events.receive()) {
                    is Event.SetupDone -> return@withTimeoutOrNull true
                    is Event.Failed -> {
                        ui.fail(event.text)
                        return@withTimeoutOrNull false
                    }
                    is Event.Closed -> {
                        ui.fail(event.text ?: "Gemini Live closed the connection during setup. Try again.")
                        return@withTimeoutOrNull false
                    }
                    is Event.Message, Event.Open -> Unit
                }
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }
        if (ready == null) {
            runCatching { socket.close(1000, "setup timeout") }
            shutdown(client)
            ui.fail("Gemini Live did not answer in time. Check your connection and try again.")
            return
        }
        if (!ready) {
            runCatching { socket.close(1000, "setup failed") }
            shutdown(client)
            return
        }

        val startedAt = SystemClock.elapsedRealtime()
        var normalFinish = false
        var failureNotified = false
        var capReached = false
        val audioManager = env.context.getSystemService(AudioManager::class.java)
        val previousAudioMode = runCatching { audioManager?.mode ?: AudioManager.MODE_NORMAL }
            .getOrDefault(AudioManager.MODE_NORMAL)
        runCatching { audioManager?.mode = AudioManager.MODE_IN_COMMUNICATION }

        ui.phase("Live. Say your command…")
        emit(AgentPhase.LISTENING, "Say your command", "Listening")

        try {
            coroutineScope {
                val player = LiveAudioPlayer(env.island)
                player.start(this)
                val streamer = VideoStreamer(socket)
                launch {
                    while (isActive) {
                        delay(90)
                        if (env.island.speaker.value >= 0) player.isIdle()
                    }
                }
                val audioJob = launch(Dispatchers.IO) { streamAudio(socket) }
                val videoJob = launch(Dispatchers.IO) { streamVideoFrames(streamer) }
                val toolMutex = Mutex()
                val cancelled: MutableSet<String> = Collections.synchronizedSet(HashSet())
                val toolJobs = Collections.synchronizedList(ArrayList<Job>())
                val pendingTools = AtomicInteger(0)
                val inputText = StringBuilder()
                val outputText = StringBuilder()
                var lastUserTextAt = 0L
                val finishRequestedAt = AtomicLong(0L)
                val finishTurnComplete = AtomicBoolean(false)
                val hardStopAt = AtomicLong(0L)
                var turnHadAudio = false
                var lastSay = ""
                var closing = false

                fun handleToolCalls(calls: List<LiveFunctionCall>) {
                    if (calls.isEmpty()) return
                    pendingTools.addAndGet(calls.size)
                    val job = launch {
                        try {
                            for (call in calls) {
                                if (cancelled.contains(call.id)) continue
                                toolMutex.withLock {
                                    if (cancelled.contains(call.id)) return@withLock
                                    val payload: JSONObject = if (hardStopAt.get() > 0L) {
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
                                            ui.phase(parsed.action.summary())
                                            val outcome = env.executor.execute(parsed.action)
                                            val snap = outcome.state.snapshot
                                            env.memory.noteApp(snap.packageName, snap.appLabel)
                                            if (outcome.result.finish) {
                                                finishRequestedAt.set(SystemClock.elapsedRealtime())
                                                finishTurnComplete.set(false)
                                                env.memory.startNextTask()
                                                ui.phase("Done. Ready for the next command")
                                                emit(AgentPhase.DONE, "Task complete — listening for next command", "Ready")
                                            }
                                            if (outcome.result.status == "tool_call_budget" ||
                                                outcome.result.status == "time_budget"
                                            ) {
                                                hardStopAt.set(SystemClock.elapsedRealtime() + 2500L)
                                            }
                                            outcome.toolPayload()
                                        }
                                    }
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

                try {
                    loop@ while (currentCoroutineContext().isActive) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - startedAt >= SESSION_CAP_MS) {
                            capReached = true
                            break@loop
                        }
                        if (hardStopAt.get() > 0L && now >= hardStopAt.get()) {
                            normalFinish = true
                            break@loop
                        }
                        if (finishRequestedAt.get() > 0L && pendingTools.get() == 0) {
                            // A completed task is not the end of a Live session. Resetting the task in
                            // TaskMemory keeps the WebSocket and microphone alive for the user's next command.
                            finishRequestedAt.set(0L)
                            finishTurnComplete.set(false)
                            env.memory.startNextTask()
                            emit(AgentPhase.LISTENING, "Ready for next command", "Listening")
                        }
                        val event = withTimeoutOrNull(100L) { events.receive() } ?: continue@loop
                        when (event) {
                            Event.Open, is Event.SetupDone -> Unit
                            is Event.Failed -> {
                                ui.fail(event.text)
                                failureNotified = true
                                break@loop
                            }
                            is Event.Closed -> {
                                if (!closing) {
                                    if (event.text != null) {
                                        ui.fail(event.text)
                                        failureNotified = true
                                    } else {
                                        normalFinish = true
                                    }
                                }
                                break@loop
                            }
                            is Event.Message -> {
                                val msg = event.json
                                if (LiveProtocol.isInterrupted(msg)) {
                                    player.flush()
                                    env.interruptForBargeIn()
                                    env.memory.noteBargeIn()
                                    outputText.setLength(0)
                                    turnHadAudio = false
                                    ui.phase("Listening…")
                                    emit(AgentPhase.LISTENING, "Listening", "Interrupted")
                                }
                                val inText = LiveProtocol.inputTranscript(msg)
                                if (inText.isNotEmpty()) {
                                    val t = SystemClock.elapsedRealtime()
                                    if (t - lastUserTextAt > 3000L) inputText.setLength(0)
                                    lastUserTextAt = t
                                    inputText.append(inText)
                                    val heard = inputText.toString().trim()
                                    if (heard.isNotEmpty()) {
                                        env.memory.setObjective(heard)
                                        ui.phase("Heard: ${heard.take(90)}")
                                        emit(AgentPhase.LISTENING, heard.take(100), "Listening")
                                    }
                                }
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

                                val calls = LiveProtocol.toolCalls(msg)
                                if (calls.isNotEmpty()) {
                                    if (hardStopAt.get() <= 0L) ui.phase("Working…")
                                    handleToolCalls(calls)
                                }
                                val cancelledNow = LiveProtocol.cancelledIds(msg)
                                if (cancelledNow.isNotEmpty()) {
                                    cancelled.addAll(cancelledNow)
                                    if (calls.isEmpty()) ui.phase("Listening…")
                                }
                                if (LiveProtocol.isTurnComplete(msg)) {
                                    val spoken = outputText.toString().trim()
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
                } finally {
                    closing = true
                    audioJob.cancel()
                    videoJob.cancel()
                    toolJobs.toList().forEach { it.cancel() }
                    player.close()
                    runCatching { socket.close(1000, "session ended") }
                }
            }
        } finally {
            runCatching { audioManager?.mode = previousAudioMode }
            shutdown(client)
        }

        if (!failureNotified) {
            ui.phase("Ending…")
            delay(120)
            ui.endSession(if (capReached) "Session time limit reached." else null)
        }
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

    private fun listener(setup: JSONObject) = object : WebSocketListener() {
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
            if (json.has("goAway")) {
                // Server is about to rotate the connection; remaining work arrives before close.
                return
            }
            if (json.has("error")) {
                events.trySend(Event.Failed(errorText(json.optJSONObject("error"), text)))
                return
            }
            events.trySend(Event.Message(json))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            events.trySend(Event.Closed(closeText(code, reason)))
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            events.trySend(Event.Closed(closeText(code, reason)))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code ?: 0
            val text = if (code != 0) ModelClient.httpError(code, "")
            else "Couldn't reach Gemini Live. Check your connection and try again."
            events.trySend(Event.Failed(text))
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
    private suspend fun streamAudio(socket: WebSocket) = withContext(Dispatchers.IO) {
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
