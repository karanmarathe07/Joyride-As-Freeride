package inc.`fun`.joyride.agent.engine

import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import inc.`fun`.joyride.agent.Frame
import inc.`fun`.joyride.agent.ScreenCapture
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

data class ScreenState(
    val captured: CapturedScreen,
    val frame: Frame?,
    val profileHints: String,
    val capturedAtUptime: Long,
    val ocrAttempted: Boolean = false,
    /** Accessibility event counter at capture time; lets callers detect a dirty/stale snapshot. */
    val eventCount: Long = 0L,
) {
    val snapshot: ScreenSnapshot get() = captured.snapshot
    fun node(elementId: String): AccessibilityNodeInfo? = captured.nodes[elementId]
}

data class SignalSnapshot(
    val eventSeq: Long,
    val frameSeq: Long,
    val frameAt: Long,
    val frameSignature: FrameSignature?,
)

/**
 * Owns screen observation: fresh accessibility snapshots, low-rate frame signals, optional OCR
 * for sparse screens and a conflated wake-up channel used by event-driven verification.
 */
class ScreenRuntime(
    private val context: Context,
    private val ax: SkydiveWindows,
    private val capture: ScreenCapture,
    scope: CoroutineScope,
    private val screenBounds: () -> IntRect,
    private val ocr: OcrEngine = MlKitOcrEngine(),
) : AutoCloseable {
    private val tree = AccessibilityTreeEngine()
    private val detector = FrameChangeDetector()
    private val mutex = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val events = AtomicLong(0)
    private val frameTicks = AtomicLong(0)
    private val _state = MutableStateFlow<ScreenState?>(null)
    val state: StateFlow<ScreenState?> = _state.asStateFlow()

    private var version = 100
    private var sequence = 0L
    private var ocrCacheFrame: Long = -1
    private var ocrCacheLines: List<OcrLine> = emptyList()
    private var ocrCacheBlocks: List<OcrBlock> = emptyList()
    private var closed = false
    private val frameJob: Job = scope.launch {
        capture.frames.filterNotNull().collect {
            frameTicks.incrementAndGet()
            wake.trySend(Unit)
        }
    }

    fun onAccessibilityEvent(packageName: String?) {
        if (closed || packageName == context.packageName) return
        events.incrementAndGet()
        wake.trySend(Unit)
    }

    fun mark(): SignalSnapshot {
        val f = capture.latest()
        return SignalSnapshot(events.get(), frameTicks.get(), f?.at ?: 0L, f?.signature)
    }

    fun eventCount(): Long = events.get()

    fun current(): ScreenState? = _state.value

    /**
     * Publishes a fresh baseline captured under the current public screen version so subsequent
     * tool calls compare against the true latest UI state while ids stay on the same version.
     */
    fun adopt(state: ScreenState) {
        _state.value = state
    }

    /**
     * Captures a fresh accessibility baseline for verification without changing the public
     * screen version, so model-facing element ids stay valid while post-action comparisons are
     * done against the true pre-dispatch UI state.
     */
    suspend fun freshBaseline(): ScreenState = mutex.withLock {
        val bounds = withContext(Dispatchers.Main.immediate) { screenBounds() }
        val nextSeq = sequence + 1
        val base = withContext(Dispatchers.Main.immediate) {
            tree.capture(ax, bounds.width, bounds.height, version, nextSeq)
        }
        sequence = nextSeq
        val frame = capture.latest()
        val hints = AppKnowledge.promptHints(context, base.snapshot.packageName, base.snapshot.permissionDialog)
        ScreenState(
            captured = base,
            frame = frame,
            profileHints = hints,
            capturedAtUptime = SystemClock.elapsedRealtime(),
            ocrAttempted = false,
            eventCount = events.get(),
        )
    }

    /** Captures a fresh tree snapshot. OCR runs only when requested or when the tree is sparse. */
    suspend fun capture(includeOcr: Boolean? = null, reason: String = "observe"): ScreenState = mutex.withLock {
        val bounds = withContext(Dispatchers.Main.immediate) { screenBounds() }
        val nextVersion = version + 1
        val nextSeq = sequence + 1
        val base = withContext(Dispatchers.Main.immediate) {
            tree.capture(ax, bounds.width, bounds.height, nextVersion, nextSeq)
        }
        version = nextVersion
        sequence = nextSeq
        val frame = capture.latest()
        val wantOcr = includeOcr == true || (includeOcr == null && OcrFormAssist.needsOcrForForm(base.snapshot))
        var ocrAttempted = false
        var lines = base.snapshot.ocrLines
        var blocks = base.snapshot.ocrBlocks
        if (wantOcr && frame != null) {
            ocrAttempted = true
            if (ocrCacheFrame == frame.sequence) {
                lines = ocrCacheLines
                blocks = ocrCacheBlocks
            } else {
                val raw = withTimeoutOrNull(1500) { ocr.recognizeBlocks(frame.jpeg) } ?: emptyList()
                val normalized = OcrNormalizer.normalizeBlocks(raw, frame.width, frame.height)
                ocrCacheFrame = frame.sequence
                ocrCacheLines = normalized.lines
                ocrCacheBlocks = normalized.blocks
                lines = normalized.lines
                blocks = normalized.blocks
            }
            // Never let OCR text from a sensitive region enter the snapshot or the model prompt.
            if (base.snapshot.screenWidth > 0 && base.snapshot.screenHeight > 0) {
                val sanitized = PrivacyMasker.sanitizeOcr(base.snapshot, lines, blocks)
                lines = sanitized.first
                blocks = sanitized.second
            }
        }
        val snapshot = base.snapshot.copy(
            ocrLines = if (lines.isNotEmpty()) lines else base.snapshot.ocrLines,
            ocrBlocks = if (blocks.isNotEmpty()) blocks else base.snapshot.ocrBlocks,
            frameId = frame?.let { "${it.sequence}:${it.width}x${it.height}" }.orEmpty(),
        )
        val hints = AppKnowledge.promptHints(context, snapshot.packageName, snapshot.permissionDialog)
        val result = ScreenState(
            captured = CapturedScreen(snapshot, base.nodes),
            frame = frame,
            profileHints = hints,
            capturedAtUptime = SystemClock.elapsedRealtime(),
            ocrAttempted = ocrAttempted,
            eventCount = events.get(),
        )
        _state.value = result
        result
    }

    /** Waits until a wake-up signal arrives or the timeout elapses. */
    suspend fun awaitTick(timeoutMs: Long): Boolean {
        if (timeoutMs <= 0) return false
        return withTimeoutOrNull(timeoutMs) {
            wake.receive()
            true
        } ?: false
    }

    fun frameChangedSince(start: FrameSignature?): Boolean {
        if (start == null) return false
        val now = capture.latest()?.signature ?: return false
        if (now.cells.size != start.cells.size) return true
        return detector.isMeaningful(start.cells, now.cells)
    }

    fun frameDiffSince(start: FrameSignature?): FrameChangeDetector.Diff? {
        if (start == null) return null
        val now = capture.latest()?.signature ?: return null
        return detector.diff(start.cells, now.cells)
    }

    override fun close() {
        if (closed) return
        closed = true
        frameJob.cancel()
        runCatching { ocr.close() }
    }
}
