package inc.`fun`.joyride.draw

import org.json.JSONObject

/** Bridge requests sent from the shared executor to the overlay drawing layer. */
sealed interface DrawingRequest {
    data class Annotate(
        val packageName: String,
        val role: String,
        val label: String,
        val resourceShort: String,
        val rect: NormalizedRect,
        val shape: AnnotationShape,
        val text: String,
        val color: String? = null,
        val strokeWidth: Float? = null,
        val auto: Boolean = false,
        val persistent: Boolean = false,
        val visibleMs: Long? = null,
        val animationSpeed: Float? = null,
    ) : DrawingRequest

    data class Draw(
        val plan: DrawingPlan,
        val persistent: Boolean = true,
        val visibleMs: Long? = null,
    ) : DrawingRequest

    data class Style(
        val selector: DrawingSelector,
        val color: String? = null,
        val strokeWidth: Float? = null,
        val animationSpeed: Float? = null,
        val visibleMs: Long? = null,
    ) : DrawingRequest

    data class Transform(
        val selector: DrawingSelector,
        val dx: Float = 0f,
        val dy: Float = 0f,
        val widthScale: Float = 1f,
        val heightScale: Float = 1f,
    ) : DrawingRequest

    data class Remove(val selector: DrawingSelector) : DrawingRequest
    data class Clear(val elementOnly: Boolean = false) : DrawingRequest
    data class Keep(val selector: DrawingSelector = DrawingSelector.ALL) : DrawingRequest
    data class Reconcile(val updates: List<ReconcileUpdate>) : DrawingRequest
    data object Undo : DrawingRequest
    data object Redo : DrawingRequest
    data object Stop : DrawingRequest
}

data class DrawingResult(
    val ok: Boolean,
    val status: String,
    val message: String = "",
    val drawingId: String? = null,
    val ids: List<String> = emptyList(),
    val count: Int = 0,
    val data: JSONObject? = null,
)

/** Rate limiter for automatic annotations so they stay occasional. */
class AutoAnnotationGate(
    private val clock: () -> Long,
    private val minGapMs: Long = 2500L,
) {
    private var lastAt: Long? = null

    fun allowed(): Boolean {
        val now = clock()
        val prev = lastAt ?: return true
        return now < prev || now - prev >= minGapMs
    }

    fun mark() {
        lastAt = clock()
    }

    fun reset() {
        lastAt = null
    }
}
