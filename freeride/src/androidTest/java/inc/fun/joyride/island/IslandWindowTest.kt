package inc.`fun`.joyride.island

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import inc.`fun`.joyride.agent.engine.*
import inc.`fun`.joyride.skydive.*
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Exercises the real system overlay on devices where the user enabled FreeRide Controls. */
class IslandWindowTest {
    @Test fun ownerEnabledServiceWindow() = exercise(true)
    @Test fun activityCalibrationWindow() = exercise(false)
    private fun exercise(useService: Boolean) {
        val ins = InstrumentationRegistry.getInstrumentation()
        val ui = ins.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        ui.serviceInfo = ui.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val deadline = SystemClock.uptimeMillis()+5000
        while (useService && SkydiveWindows.instance == null && SystemClock.uptimeMillis()<deadline) SystemClock.sleep(100)
        val service = SkydiveWindows.instance
        assumeTrue("Accessibility service must be bound in the instrumented process",!useService || service != null)
        val scenario = if (useService) null else androidx.test.core.app.ActivityScenario.launch(inc.`fun`.joyride.MainActivity::class.java)
        var activity: inc.`fun`.joyride.MainActivity? = null
        scenario?.onActivity { activity = it }
        val context: android.content.Context = service?.takeIf { useService } ?: activity!!
        val state = IslandSession()
        lateinit var island: LiveIsland
        lateinit var close: () -> Unit
        val stops = AtomicInteger()
        fun windows() = ui.windows.filter { it.title?.toString() == "FreeRide Live Island" }
        fun waitFor(condition: () -> Boolean) {
            val until = SystemClock.uptimeMillis()+3000
            while (!condition() && SystemClock.uptimeMillis()<until) SystemClock.sleep(40)
            assertTrue(condition())
        }
        fun action(label: String) {
            val root = windows().single().root
            val nodes = root.findAccessibilityNodeInfosByText(label)
            assertTrue(nodes.any { it.text?.toString() == label && it.performAction(AccessibilityNodeInfo.ACTION_CLICK) })
        }
        ins.runOnMainSync {
            val pause = { state.paused.value = !state.paused.value }
            if (useService) {
                val overlays = SkydiveOverlays(service!!,200L,state,pause) { stops.incrementAndGet() }
                island = overlays.island
                close = { overlays.close() }
            } else {
                val root = activity!!.findViewById<android.widget.FrameLayout>(android.R.id.content)
                val layer = android.widget.FrameLayout(context)
                root.addView(layer,-1,-1)
                island = LiveIsland(context,layer,state,pause) { stops.incrementAndGet() }
                close = { island.close(); root.removeView(layer) }
            }
            island.update(TaskProgress(phase=AgentPhase.LISTENING))
        }
        try {
            waitFor { windows().size == 1 }
            val compact = Rect().also { windows().single().getBoundsInScreen(it) }
            assertTrue(compact.height() < context.resources.displayMetrics.heightPixels / 5)
            val root = windows().single().root
            fun clickCapsule(n: AccessibilityNodeInfo): Boolean {
                if (n.contentDescription?.contains("Expand FreeRide") == true) return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                for (i in 0 until n.childCount) if (n.getChild(i)?.let { clickCapsule(it) } == true) return true
                return false
            }
            assertTrue(clickCapsule(root))
            waitFor { windows().singleOrNull()?.root?.findAccessibilityNodeInfosByText("Pause")?.isNotEmpty() == true }
            action("Pause"); waitFor { state.paused.value }; action("Resume"); waitFor { !state.paused.value }
            action("Mute"); waitFor { state.muted }; action("Unmute"); waitFor { !state.muted }; action("Stop")
            waitFor { stops.get() == 1 }
            ins.runOnMainSync {
                repeat(40) {
                    island.update(TaskProgress(phase=if (it%2 == 0) AgentPhase.LISTENING else AgentPhase.ACTING))
                    state.microphone(3000.0)
                }
                assertTrue(island.uncover(compact))
            }
            waitFor { windows().isEmpty() }
            ins.runOnMainSync { island.restore() }
            waitFor { windows().size == 1 }
            android.util.Log.i("IslandProfile","compactBounds=$compact")
        } finally { ins.runOnMainSync { close() }; scenario?.close() }
        waitFor { windows().isEmpty() }
    }
}
