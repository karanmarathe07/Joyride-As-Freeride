package inc.`fun`.joyride.agent.engine

import android.content.Context
import inc.`fun`.joyride.agent.ScreenCapture
import kotlinx.coroutines.CoroutineScope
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
) : AutoCloseable {
    /** Voice barge-in or manual interruption while an action is being verified. */
    fun interruptForBargeIn() {
        interruption.interruptForced()
        scope.launch { runCatching { controller.cancelGesture() } }
    }

    override fun close() {
        runCatching { runtime.close() }
    }
}
