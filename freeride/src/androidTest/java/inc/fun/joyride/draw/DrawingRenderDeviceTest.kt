package inc.`fun`.joyride.draw

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Real-device rendering check for the drawing layer, run on the connected phone. */
class DrawingRenderDeviceTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val context = instrument.targetContext

    private fun layout(view: View, w: Int, h: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, w, h)
    }

    @Test fun rendersPlanOnOverlayBitmapAndUpdatesAfterTransform() {
        val metrics = context.resources.displayMetrics
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        val planJson = JSONObject(
            """
            {
              "color": "blue",
              "elements": [
                {"shape": "circle", "points": [[300,120],[700,220]]},
                {"shape": "highlight", "points": [[120,380],[520,440]], "color": "yellow"},
                {"shape": "arrow", "points": [[200,620],[620,500]], "color": "red"},
                {"shape": "curve", "points": [[150,720],[380,660],[620,720],[860,660]], "color": "green"},
                {"shape": "callout", "points": [[500,300],[500,420]], "text": "Tap here"},
                {"shape": "step", "points": [[220,800]], "text": "Step one"},
                {"shape": "path", "svg_path": "M 620 120 L 860 120 L 740 200 Z", "color": "cyan"}
              ]
            }
            """.trimIndent(),
        )
        val parsed = DrawingValidator.parsePlan(planJson)
        assertTrue("parse error: ${parsed.error}", parsed.ok)
        val plan = parsed.value!!
        val store = DrawingStore()
        // Start in the past so every staged part is fully revealed when the view draws.
        val started = SystemClock.uptimeMillis() - 10_000L
        store.add(elements = plan.elements, now = started, persistent = true)
        val view = DrawingView(context, store)
        layout(view, w, h)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        view.draw(canvas)

        var colored = 0
        for (y in 0 until h step 4) {
            for (x in 0 until w step 4) {
                val pixel = bitmap.getPixel(x, y)
                if (Color.alpha(pixel) > 20) colored++
            }
        }
        assertTrue("Expected drawn pixels, got $colored", colored > 200)
        val rects = view.visibleScreenRects()
        assertTrue("Expected mask rects", rects.isNotEmpty())
        assertTrue(rects.all { it.width() > 0 && it.height() > 0 })
        assertTrue(rects.all { it.left >= 0 && it.top >= 0 && it.right <= w && it.bottom <= h })

        // Preview for visual inspection (pulled from the device after the test).
        val preview = File(context.filesDir, "drawing-preview.png")
        preview.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }

        // Transform and clear: the view must drop drawn pixels after removal.
        val before = rects.first()
        assertEquals(1, store.transform(DrawingSelector.LAST, widthScale = 1f))
        assertFalse(store.groups().isEmpty())
        assertEquals(1, store.clear())
        view.onStoreChanged()
        bitmap.eraseColor(Color.TRANSPARENT)
        view.draw(Canvas(bitmap))
        var remaining = 0
        for (y in 0 until h step 8) for (x in 0 until w step 8) {
            if (Color.alpha(bitmap.getPixel(x, y)) > 20) remaining++
        }
        assertEquals(0, remaining)
        assertTrue(view.visibleScreenRects().isEmpty())
        assertTrue(before.width() > 0)
        bitmap.recycle()
    }

    @Test fun appliesAnnotateDrawAndControlRequestsOnDevice() {
        val layer = DrawingLayer(context)
        try {
            val annotated = layer.apply(
                DrawingRequest.Annotate(
                    packageName = "com.example",
                    role = "button",
                    label = "Search",
                    resourceShort = "search",
                    rect = NormalizedRect(100f, 200f, 400f, 500f),
                    shape = AnnotationShape.CIRCLE,
                    text = "Tap here",
                    color = "blue",
                ),
            )
            assertTrue(annotated.message, annotated.ok)
            assertEquals("annotated", annotated.status)
            val id = annotated.drawingId!!
            assertEquals(1, layer.annotationTargets().size)

            val drawn = layer.apply(
                DrawingRequest.Draw(
                    DrawingPlan(
                        elements = listOf(
                            DrawElement(
                                DrawKind.ARROW,
                                listOf(DrawPoint(100f, 100f), DrawPoint(500f, 500f)),
                                color = "yellow",
                            ),
                        ),
                        keep = false,
                        durationMs = 3000L,
                    ),
                    persistent = false,
                ),
            )
            assertTrue(drawn.message, drawn.ok)
            assertEquals("drawn", drawn.status)

            val styled = layer.apply(
                DrawingRequest.Style(DrawingSelector(id = id), color = "green", strokeWidth = 6f),
            )
            assertTrue(styled.message, styled.ok)
            assertEquals("styled", styled.status)

            val moved = layer.apply(DrawingRequest.Transform(DrawingSelector(id = id), dx = 40f, dy = 30f))
            assertTrue(moved.message, moved.ok)
            assertEquals("moved", moved.status)

            val kept = layer.apply(DrawingRequest.Keep(DrawingSelector(id = id)))
            assertTrue(kept.message, kept.ok)
            assertEquals("kept", kept.status)

            val removed = layer.apply(DrawingRequest.Remove(DrawingSelector(id = id)))
            assertTrue(removed.message, removed.ok)
            assertEquals("removed", removed.status)

            val undone = layer.apply(DrawingRequest.Undo)
            assertTrue(undone.message, undone.ok)
            val redone = layer.apply(DrawingRequest.Redo)
            assertTrue(redone.message, redone.ok)

            val stopped = layer.apply(DrawingRequest.Stop)
            assertTrue(stopped.message, stopped.ok)
            assertEquals("stopped", stopped.status)

            val cleared = layer.apply(DrawingRequest.Clear())
            assertTrue(cleared.message, cleared.ok)
            assertEquals("cleared", cleared.status)
        } finally {
            layer.close()
        }
    }
}
