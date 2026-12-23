package inc.`fun`.joyride.agent.engine

import android.graphics.BitmapFactory
import android.graphics.Point
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import inc.`fun`.joyride.draw.DrawPoint
import inc.`fun`.joyride.draw.NormalizedRect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** One OCR word in frame pixels; optional corners and recognizer confidence are preserved. */
data class RawOcrWord(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val confidence: Float = 0f,
    val cornerPoints: List<Pair<Int, Int>> = emptyList(),
)

/** One OCR line in frame pixels with optional word boxes, corners and block grouping. */
data class RawOcrLine(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val confidence: Float = 0f,
    val words: List<RawOcrWord> = emptyList(),
    val cornerPoints: List<Pair<Int, Int>> = emptyList(),
    val blockIndex: Int = 0,
    val lineIndex: Int = 0,
)

/** One OCR block in frame pixels with its lines. */
data class RawOcrBlock(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val blockIndex: Int = 0,
    val lines: List<RawOcrLine> = emptyList(),
)

data class OcrNormalization(
    val lines: List<OcrLine> = emptyList(),
    val blocks: List<OcrBlock> = emptyList(),
)

/** Pure conversion of frame-pixel OCR boxes into normalized 0..1000 rects and center points. */
object OcrNormalizer {
    const val MAX_LINES = 30
    const val MAX_BLOCKS = 12
    const val MAX_WORDS_PER_LINE = 24

    private fun normRect(left: Int, top: Int, right: Int, bottom: Int, fw: Int, fh: Int): NormalizedRect =
        NormalizedRect(
            left.toFloat() / fw * 1000f,
            top.toFloat() / fh * 1000f,
            right.toFloat() / fw * 1000f,
            bottom.toFloat() / fh * 1000f,
        ).normalized().clamped()

    private fun normCorners(points: List<Pair<Int, Int>>, fw: Int, fh: Int): List<DrawPoint> {
        if (points.isEmpty() || points.size > 16) return emptyList()
        return points.map {
            DrawPoint((it.first.toFloat() / fw * 1000f).coerceIn(0f, 1000f), (it.second.toFloat() / fh * 1000f).coerceIn(0f, 1000f))
        }
    }

    private fun validBox(left: Int, top: Int, right: Int, bottom: Int): Boolean = right > left && bottom > top

    private fun normalizeWords(raw: List<RawOcrWord>, fw: Int, fh: Int): List<OcrWord> {
        val out = ArrayList<OcrWord>(minOf(raw.size, MAX_WORDS_PER_LINE))
        for (w in raw) {
            if (out.size >= MAX_WORDS_PER_LINE) break
            if (!validBox(w.left, w.top, w.right, w.bottom)) continue
            val text = UiTreeBuilder.clean(w.text).take(60)
            if (text.isBlank()) continue
            out += OcrWord(
                text = text,
                rect = normRect(w.left, w.top, w.right, w.bottom, fw, fh),
                confidence = w.confidence.coerceIn(0f, 1f),
                frameRect = IntRect(w.left, w.top, w.right, w.bottom),
                cornerPoints = normCorners(w.cornerPoints, fw, fh),
            )
        }
        return out
    }

    /** Groups flat raw lines into synthetic blocks (used by engines that only report lines). */
    fun group(lines: List<RawOcrLine>): List<RawOcrBlock> {
        val grouped = LinkedHashMap<Int, MutableList<RawOcrLine>>()
        for (line in lines) grouped.getOrPut(line.blockIndex) { ArrayList() }.add(line)
        val out = ArrayList<RawOcrBlock>(minOf(grouped.size, MAX_BLOCKS))
        for ((index, groupLines) in grouped) {
            if (out.size >= MAX_BLOCKS) break
            val l = groupLines.minOfOrNull { it.left } ?: continue
            val t = groupLines.minOfOrNull { it.top } ?: continue
            val r = groupLines.maxOfOrNull { it.right } ?: continue
            val b = groupLines.maxOfOrNull { it.bottom } ?: continue
            out += RawOcrBlock(
                text = groupLines.joinToString(" ") { it.text }.take(300),
                left = l, top = t, right = r, bottom = b,
                blockIndex = index,
                lines = groupLines.mapIndexed { i, line -> line.copy(blockIndex = index, lineIndex = i) },
            )
        }
        return out
    }

    fun normalize(raw: List<RawOcrLine>, frameWidth: Int, frameHeight: Int): List<OcrLine> =
        normalizeBlocks(group(raw), frameWidth, frameHeight).lines

    fun normalizeBlocks(blocks: List<RawOcrBlock>, frameWidth: Int, frameHeight: Int): OcrNormalization {
        if (frameWidth <= 0 || frameHeight <= 0) return OcrNormalization()
        val seen = HashSet<String>()
        val outLines = ArrayList<OcrLine>(minOf(MAX_LINES, 64))
        val outBlocks = ArrayList<OcrBlock>(minOf(blocks.size, MAX_BLOCKS))

        // Stable reading order: top, then left, blocks then lines.
        val orderedBlocks = blocks.take(MAX_BLOCKS * 2).sortedWith(
            compareBy<RawOcrBlock> { it.top }.thenBy { it.left }.thenBy { it.blockIndex },
        )
        for ((blockOrder, rawBlock) in orderedBlocks.withIndex()) {
            if (outLines.size >= MAX_LINES || outBlocks.size >= MAX_BLOCKS) break
            val rawLines = rawBlock.lines.take(MAX_LINES * 2).sortedWith(
                compareBy<RawOcrLine> { it.top }.thenBy { it.left }.thenBy { it.lineIndex },
            )
            val blockLines = ArrayList<OcrLine>()
            for (rawLine in rawLines) {
                if (outLines.size >= MAX_LINES) break
                if (!validBox(rawLine.left, rawLine.top, rawLine.right, rawLine.bottom)) continue
                val words = normalizeWords(rawLine.words, frameWidth, frameHeight)
                val text = UiTreeBuilder.clean(rawLine.text).take(160).ifBlank {
                    words.joinToString(" ") { it.text }.take(160)
                }
                if (text.isBlank()) continue
                val cx = ((rawLine.left + rawLine.right) / 2f) / frameWidth * 1000f
                val cy = ((rawLine.top + rawLine.bottom) / 2f) / frameHeight * 1000f
                val x = cx.toInt().coerceIn(0, 1000)
                val y = cy.toInt().coerceIn(0, 1000)
                val key = text.lowercase() + "@" + (x / 25) + "," + (y / 25)
                if (!seen.add(key)) continue
                val line = OcrLine(
                    text = text,
                    x = x,
                    y = y,
                    confidence = rawLine.confidence.coerceIn(0f, 1f),
                    rect = normRect(rawLine.left, rawLine.top, rawLine.right, rawLine.bottom, frameWidth, frameHeight),
                    words = words,
                    frameRect = IntRect(rawLine.left, rawLine.top, rawLine.right, rawLine.bottom),
                    cornerPoints = normCorners(rawLine.cornerPoints, frameWidth, frameHeight),
                    blockIndex = outBlocks.size,
                    lineIndex = blockLines.size,
                )
                blockLines += line
                outLines += line
            }
            if (blockLines.isEmpty()) continue
            val blockBoxValid = validBox(rawBlock.left, rawBlock.top, rawBlock.right, rawBlock.bottom)
            val wordUnion = blockLines.flatMap { it.words }.mapNotNull { it.frameRect }
            val bLeft = if (blockBoxValid) rawBlock.left else (wordUnion.minOfOrNull { it.left } ?: blockLines.minOf { it.frameRect?.left ?: 0 })
            val bTop = if (blockBoxValid) rawBlock.top else blockLines.minOf { it.frameRect?.top ?: 0 }
            val bRight = if (blockBoxValid) rawBlock.right else blockLines.maxOf { it.frameRect?.right ?: 0 }
            val bBottom = if (blockBoxValid) rawBlock.bottom else blockLines.maxOf { it.frameRect?.bottom ?: 0 }
            val rect = normRect(bLeft, bTop, bRight, bBottom, frameWidth, frameHeight)
            val blockText = UiTreeBuilder.clean(rawBlock.text).take(300).ifBlank {
                blockLines.joinToString(" ") { it.text }.take(300)
            }
            outBlocks += OcrBlock(
                index = outBlocks.size,
                text = blockText,
                rect = rect,
                frameRect = IntRect(bLeft, bTop, bRight, bBottom),
                lines = blockLines.toList(),
            )
        }
        return OcrNormalization(outLines, outBlocks)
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

    /** Blocks/lines/words with pixel bounds and corners. Defaults to grouping [recognize]. */
    suspend fun recognizeBlocks(jpeg: ByteArray): List<RawOcrBlock> = OcrNormalizer.group(recognize(jpeg))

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

    private fun corners(points: Array<Point>?): List<Pair<Int, Int>> {
        if (points == null || points.isEmpty() || points.size > 16) return emptyList()
        return points.map { it.x to it.y }
    }

    override suspend fun recognize(jpeg: ByteArray): List<RawOcrLine> = recognizeBlocks(jpeg).flatMap { it.lines }

    override suspend fun recognizeBlocks(jpeg: ByteArray): List<RawOcrBlock> = withContext(Dispatchers.IO) {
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
                    val blocks = ArrayList<RawOcrBlock>()
                    var lineCount = 0
                    for (block in text.textBlocks) {
                        if (blocks.size >= OcrNormalizer.MAX_BLOCKS * 2 || lineCount >= 80) break
                        val blockBox = block.boundingBox
                        val lines = ArrayList<RawOcrLine>()
                        for (line in block.lines) {
                            if (lineCount >= 80) break
                            val lineBox = line.boundingBox ?: continue
                            val value = line.text.trim()
                            if (value.isEmpty()) continue
                            val words = ArrayList<RawOcrWord>()
                            for (el in line.elements) {
                                if (words.size >= OcrNormalizer.MAX_WORDS_PER_LINE) break
                                val w = el.text.trim()
                                if (w.isEmpty()) continue
                                val wb = el.boundingBox ?: continue
                                val wc = runCatching { el.confidence ?: 0f }.getOrDefault(0f)
                                words += RawOcrWord(
                                    text = w, left = wb.left, top = wb.top, right = wb.right, bottom = wb.bottom,
                                    confidence = wc, cornerPoints = corners(runCatching { el.cornerPoints }.getOrNull()),
                                )
                            }
                            val lc = runCatching { line.confidence ?: 0f }.getOrDefault(0f)
                            lines += RawOcrLine(
                                text = value, left = lineBox.left, top = lineBox.top,
                                right = lineBox.right, bottom = lineBox.bottom,
                                confidence = lc, words = words,
                                cornerPoints = corners(runCatching { line.cornerPoints }.getOrNull()),
                                blockIndex = blocks.size, lineIndex = lines.size,
                            )
                            lineCount++
                        }
                        if (lines.isEmpty()) continue
                        val left = blockBox?.left ?: lines.minOf { it.left }
                        val top = blockBox?.top ?: lines.minOf { it.top }
                        val right = blockBox?.right ?: lines.maxOf { it.right }
                        val bottom = blockBox?.bottom ?: lines.maxOf { it.bottom }
                        blocks += RawOcrBlock(
                            text = block.text.take(300), left = left, top = top, right = right, bottom = bottom,
                            blockIndex = blocks.size,
                            lines = lines.map { it.copy(blockIndex = blocks.size) },
                        )
                    }
                    continuation.resume(blocks)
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
