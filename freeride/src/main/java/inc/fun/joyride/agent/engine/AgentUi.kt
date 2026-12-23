package inc.`fun`.joyride.agent.engine

import inc.`fun`.joyride.draw.DrawingRequest
import inc.`fun`.joyride.draw.DrawingResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger

/** UI bridge implemented by AgentForeground. All methods are safe to call from any thread. */
interface AgentUi {
    fun phase(text: String)
    fun announce(text: String)
    fun toast(text: String)
    fun fail(text: String)
    fun endSession(reason: String?)
    fun onProgress(progress: TaskProgress)
    /** Shows an interactive confirmation card and suspends until the user taps Confirm or Cancel. */
    suspend fun confirm(title: String, detail: String): Boolean
    suspend fun continueSession(minutes: Int): Boolean =
        confirm("Session ending soon", "Continue for another $minutes minutes?")

    /** Shows non-interactive guidance marks; returns true when the overlay accepted them. */
    fun showGuidance(action: GuidanceAction): Boolean

    /** Applies a drawing/annotation request on the overlay layer. */
    suspend fun draw(request: DrawingRequest): DrawingResult =
        DrawingResult(false, "unavailable", "Drawing is not available.")

    /** Stops an in-progress staged drawing after barge-in or a stop command. */
    fun stopDrawing() {}
}

/** Monotonic counter bumped whenever the user or a barge-in interrupts the session. */
class InterruptionState {
    private val _epoch = MutableStateFlow(0L)
    val epoch: StateFlow<Long> = _epoch.asStateFlow()
    val current: Long get() = _epoch.value
    private val internalGestures = AtomicInteger(0)

    /** True while an injected gesture is in flight; such touches must not interrupt themselves. */
    fun beginInternalGesture() {
        internalGestures.incrementAndGet()
    }

    fun endInternalGesture() {
        internalGestures.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
    }

    /** Physical user touch. Ignored while Joyride itself is dispatching a gesture. */
    fun interrupt() {
        if (internalGestures.get() > 0) return
        _epoch.value = _epoch.value + 1
    }

    /** Voice barge-in or service stop: always interrupts, even during an injected gesture. */
    fun interruptForced() {
        _epoch.value = _epoch.value + 1
    }
}
