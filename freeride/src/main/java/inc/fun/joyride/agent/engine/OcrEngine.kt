package inc.`fun`.joyride.agent.engine

import android.graphics.BitmapFactory
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

data class RawOcrLine(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val confidence: Float = 0f,
)

/** Pure conversion of frame-pixel OCR boxes into normalized 0..1000 center points. */
object OcrNormalizer {
    const val MAX_LINES = 30

    fun normalize(raw: List<RawOcrLine>, frameWidth: Int, frameHeight: Int): List<OcrLine> {
        if (frameWidth <= 0 || frameHeight <= 0) return emptyList()
        val cleaned = raw.asSequence()
            .filter { it.text.isNotBlank() && it.right > it.left && it.bottom > it.top }
            .sortedWith(compareBy<RawOcrLine> { it.top }.thenBy { it.left })
            .map { line ->
                val text = UiTreeBuilder.clean(line.text).take(160)
                val cx = ((line.left + line.right) / 2f) / frameWidth * 1000f
                val cy = ((line.top + line.bottom) / 2f) / frameHeight * 1000f
                OcrLine(
                    text = text,
                    x = cx.toInt().coerceIn(0, 1000),
                    y = cy.toInt().coerceIn(0, 1000),
                    confidence = line.confidence,
                )
            }
            .filter { it.text.isNotBlank() }
            .toList()
        val seen = HashSet<String>()
        val out = ArrayList<OcrLine>(minOf(cleaned.size, MAX_LINES))
        for (line in cleaned) {
            val key = line.text.lowercase() + "@" + (line.x / 25) + "," + (line.y / 25)
            if (seen.add(key)) {
                out += line
                if (out.size >= MAX_LINES) break
            }
        }
        return out
    }

    /** True when the accessibility tree exposes too little text for a visual/canvas screen. */
    fun isSparse(snapshot: ScreenSnapshot): Boolean {
        val labeledInteractive = snapshot.elements.count { it.interactive && it.label.isNotBlank() }
        val labeledReadable = snapshot.elements.count { it.label.length >= 2 }
        return labeledInteractive < 2 && labeledReadable < 4
    }
}

interface OcrEngine : AutoCloseable {
    /** Recognizes text from a JPEG frame. Returns lines in JPEG pixel coordinates. */
    suspend fun recognize(jpeg: ByteArray): List<RawOcrLine>
    override fun close() {}
}

/**
 * On-device, offline ML Kit Latin text recognizer. It is used only on sparse accessibility
 * screens (canvas/WebView/games) or when the model explicitly requests OCR.
 */
class MlKitOcrEngine : OcrEngine {
    private var recognizer: TextRecognizer? = null

    private fun client(): TextRecognizer = synchronized(this) {
        recognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also { recognizer = it }
    }

    override suspend fun recognize(jpeg: ByteArray): List<RawOcrLine> = withContext(Dispatchers.IO) {
        val bitmap = runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull()
            ?: return@withContext emptyList()
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            suspendCancellableCoroutine { continuation ->
                val task = try {
                    client().process(image)
                } catch (e: Exception) {
                    if (continuation.isActive) continuation.resume(emptyList())
                    return@suspendCancellableCoroutine
                }
                task.addOnSuccessListener { text ->
                    if (!continuation.isActive) return@addOnSuccessListener
                    val lines = ArrayList<RawOcrLine>()
                    for (block in text.textBlocks) {
                        for (line in block.lines) {
                            val box = line.boundingBox ?: continue
                            val value = line.text.trim()
                            if (value.isNotEmpty()) {
                                lines += RawOcrLine(value, box.left, box.top, box.right, box.bottom)
                                if (lines.size >= 80) break
                            }
                        }
                        if (lines.size >= 80) break
                    }
                    continuation.resume(lines)
                }.addOnFailureListener {
                    if (continuation.isActive) continuation.resume(emptyList())
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        } finally {
            runCatching { bitmap.recycle() }
        }
    }

    override fun close() {
        synchronized(this) {
            runCatching { recognizer?.close() }
            recognizer = null
        }
    }
}
