package inc.`fun`.joyride.agent.engine

import android.content.Context
import android.os.SystemClock
import inc.`fun`.joyride.agent.ScreenCapture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Per-session runtime shared by the Gemini Live engine and the REST agent engine.
 * The AI provider never touches Android views directly; it calls into [executor].
 */
internal class SessionEnv(
    val context: Context,
    val island: inc.`fun`.joyride.island.IslandSession,
    val capture: ScreenCapture,
    val runtime: ScreenRuntime,
    val controller: DeviceController,
    val interruption: InterruptionState,
    val memory: TaskMemory,
    val executor: ActionExecutor,
    val ui: AgentUi,
    val installedApps: List<Pair<String, String>>,
    val providerLabel: String,
    val live: Boolean,
    val answerOnly: Boolean,
    private val scope: CoroutineScope,
    val personalMemory: inc.`fun`.joyride.agent.memory.PersonalMemoryStore? = null,
    val memoryCache: inc.`fun`.joyride.agent.memory.TaskMemoryCache = inc.`fun`.joyride.agent.memory.TaskMemoryCache(),
) : AutoCloseable {
    private val extras = ArrayList<AutoCloseable>()

    /** Voice barge-in or manual interruption while an action is being verified. */
    fun interruptForBargeIn() {
        interruption.interruptForced()
        runCatching { ui.stopDrawing() }
        scope.launch { runCatching { controller.cancelGesture() } }
    }

    /** Local “Stop <assistant>” recognition: stop drawing, automation and late model work. */
    fun voiceStopped() {
        interruptForBargeIn()
        executor.clearTaskMemory("voice_stop")
        ui.phase("Stopping…")
        runCatching {
            ui.onProgress(TaskProgress(
                phase = AgentPhase.STOPPING,
                title = "Stopping",
                detail = "Stopped by voice",
                providerLabel = providerLabel,
                live = live,
                updatedAt = SystemClock.elapsedRealtime(),
            ))
        }
        scope.launch {
            delay(320)
            ui.endSession("Stopped.")
        }
    }

    fun register(closeable: AutoCloseable) {
        synchronized(extras) { extras += closeable }
    }

    override fun close() {
        val closeList = synchronized(extras) {
            val copy = extras.toList()
            extras.clear()
            copy
        }
        closeList.forEach { runCatching { it.close() } }
        runCatching { executor.clearTaskMemory("session_close") }
        runCatching { runtime.close() }
    }
}
