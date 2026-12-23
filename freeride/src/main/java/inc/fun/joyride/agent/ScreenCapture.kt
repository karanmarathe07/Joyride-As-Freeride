package inc.`fun`.joyride.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.WindowManager
import inc.`fun`.joyride.agent.engine.FrameSignature
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class Frame(
    val jpeg: ByteArray,
    val width: Int,
    val height: Int,
    val at: Long,
    val sequence: Long = 0,
    val signature: FrameSignature? = null,
)

/**
 * Continuously captures the screen as small JPEG frames plus a cheap 16x16 luma fingerprint.
 * Only the newest frame stays in memory. Encoding and fingerprinting run on a dedicated thread.
 */
class ScreenCapture(
    private val context: Context,
    private val projection: MediaProjection,
    private val overlayMask: (Bitmap) -> Rect? = { null },
    private val extraOverlayMasks: () -> List<Rect> = { emptyList() },
    /** Local privacy gate. When true, the frame is not encoded, stored or sent to any provider. */
    private val privacyWithhold: (Int, Int) -> Boolean = { _, _ -> false },
    private val onEnded: () -> Unit,
) : AutoCloseable {
    private val maskPaint = Paint().apply { color = Color.BLACK }
    companion object {
        private const val LONG_EDGE = 720
        // ~6 fps cap: responsive enough for event verification without burning CPU on animations.
        private const val MIN_INTERVAL_MS = 160L
        private const val QUALITY = 55

        fun captureSize(width: Int, height: Int): Pair<Int, Int> {
            if (width <= 0 || height <= 0) return 720 to 1280
            val scale = LONG_EDGE.toFloat() / maxOf(width, height)
            var w = (width * scale).toInt().coerceAtLeast(2) and 1.inv()
            var h = (height * scale).toInt().coerceAtLeast(2) and 1.inv()
            if (w < 2) w = 2
            if (h < 2) h = 2
            return w to h
        }
    }

    private val thread = HandlerThread("JoyrideFree-capture").also { it.start() }
    private val handler = Handler(thread.looper)
    private val latest = AtomicReference<Frame?>(null)
    private val frameFlow = MutableStateFlow<Frame?>(null)
    private val sequence = AtomicLong(0)
    private val drain = Runnable { reader?.let { drainAvailable(it) } }
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var width = 0
    private var height = 0
    private var lastAt = 0L
    @Volatile private var closed = false
    private val callback = object : MediaProjection.Callback() {
        override fun onStop() { if (!closed) onEnded() }
        override fun onCapturedContentResize(w: Int, h: Int) { resize(w, h) }
    }

    val frames: StateFlow<Frame?> = frameFlow.asStateFlow()

    fun latest(): Frame? = latest.get()

    fun start() {
        val bounds = context.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val (w, h) = captureSize(bounds.width(), bounds.height())
        val density = context.resources.displayMetrics.densityDpi
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        r.setOnImageAvailableListener({ onImageAvailable(it) }, handler)
        reader = r
        width = w
        height = h
        projection.registerCallback(callback, handler)
        display = projection.createVirtualDisplay(
            "Freeride", w, h, density, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler,
        )
    }

    private fun onImageAvailable(r: ImageReader) {
        if (closed || r !== reader) return
        val now = SystemClock.uptimeMillis()
        val wait = MIN_INTERVAL_MS - (now - lastAt)
        if (wait > 0) {
            // Leave the queued image in ImageReader and drain the latest one once the cooldown ends.
            handler.removeCallbacks(drain)
            handler.postDelayed(drain, wait)
            return
        }
        drainAvailable(r)
    }

    private fun drainAvailable(r: ImageReader) {
        if (closed || r !== reader) return
        val image = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return
        lastAt = SystemClock.uptimeMillis()
        try {
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            if (pixelStride <= 0) return
            val paddedWidth = plane.rowStride / pixelStride
            if (paddedWidth < image.width || image.height <= 0) return
            val buffer = plane.buffer
            buffer.rewind()
            val bitmap = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            try {
                bitmap.copyPixelsFromBuffer(buffer)
                val cropped = if (paddedWidth != image.width)
                    Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height) else bitmap
                try {
                    // Withhold the frame entirely when a sensitive region cannot be masked safely.
                    if (runCatching { privacyWithhold(cropped.width, cropped.height) }.getOrDefault(true)) return
                    val masks = ArrayList<Rect>(4)
                    overlayMask(cropped)?.let { masks += it }
                    masks += scaleExtraMasks(cropped)
                    if (masks.isNotEmpty()) {
                        val canvas = Canvas(cropped)
                        for (m in masks) canvas.drawRect(m, maskPaint)
                    }
                    val signature = fingerprint(cropped, masks)
                    val stream = ByteArrayOutputStream(65_536)
                    if (!cropped.compress(Bitmap.CompressFormat.JPEG, QUALITY, stream)) return
                    val frame = Frame(
                        jpeg = stream.toByteArray(),
                        width = image.width,
                        height = image.height,
                        at = System.currentTimeMillis(),
                        sequence = sequence.incrementAndGet(),
                        signature = signature,
                    )
                    latest.set(frame)
                    frameFlow.value = frame
                } finally {
                    if (cropped !== bitmap) cropped.recycle()
                }
            } finally {
                bitmap.recycle()
            }
        } catch (_: Exception) {
            // Skip a bad frame. The next one will arrive shortly.
        } finally {
            runCatching { image.close() }
        }
    }

    private fun scaleExtraMasks(bitmap: Bitmap): List<Rect> {
        val screenRects = runCatching { extraOverlayMasks() }.getOrDefault(emptyList())
        if (screenRects.isEmpty()) return emptyList()
        val display = runCatching {
            context.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds
        }.getOrNull() ?: return emptyList()
        if (display.width() <= 0 || display.height() <= 0) return emptyList()
        val sx = bitmap.width.toFloat() / display.width()
        val sy = bitmap.height.toFloat() / display.height()
        val out = ArrayList<Rect>(minOf(screenRects.size, 32))
        for (r in screenRects.take(32)) {
            if (r.isEmpty) continue
            val scaled = Rect(
                kotlin.math.floor((r.left - display.left) * sx).toInt() - 1,
                kotlin.math.floor((r.top - display.top) * sy).toInt() - 1,
                kotlin.math.ceil((r.right - display.left) * sx).toInt() + 1,
                kotlin.math.ceil((r.bottom - display.top) * sy).toInt() + 1,
            )
            if (scaled.left < scaled.right && scaled.top < scaled.bottom) out += scaled
        }
        return out
    }

    private fun fingerprint(bitmap: Bitmap, masks: List<Rect>): FrameSignature? = runCatching {
        val grid = FrameSignature.GRID
        val scaled = Bitmap.createScaledBitmap(bitmap, grid, grid, true)
        try {
            val pixels = IntArray(FrameSignature.CELLS)
            scaled.getPixels(pixels, 0, grid, 0, 0, grid, grid)
            FrameSignature.fromPixels(pixels).also { sig ->
                if (masks.isNotEmpty()) for (y in 0 until grid) for (x in 0 until grid) {
                    for (m in masks) {
                        if (x * bitmap.width / grid < m.right && (x + 1) * bitmap.width / grid > m.left &&
                            y * bitmap.height / grid < m.bottom && (y + 1) * bitmap.height / grid > m.top
                        ) {
                            sig.cells[y * grid + x] = -1
                            break
                        }
                    }
                }
            }
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }.getOrNull()

    fun resize(w: Int, h: Int) {
        if (closed || w <= 0 || h <= 0) return
        handler.post {
            if (closed) return@post
            val bounds = context.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            val (cw, ch) = captureSize(bounds.width(), bounds.height())
            if (cw == width && ch == height) return@post
            val old = reader ?: return@post
            val r = ImageReader.newInstance(cw, ch, PixelFormat.RGBA_8888, 3)
            r.setOnImageAvailableListener({ onImageAvailable(it) }, handler)
            reader = r
            width = cw
            height = ch
            runCatching {
                display?.resize(cw, ch, context.resources.displayMetrics.densityDpi)
                display?.surface = r.surface
            }
            runCatching { old.close() }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacksAndMessages(null)
        runCatching { projection.unregisterCallback(callback) }
        runCatching { display?.release() }
        display = null
        runCatching { reader?.close() }
        reader = null
        runCatching { projection.stop() }
        thread.quitSafely()
    }
}
