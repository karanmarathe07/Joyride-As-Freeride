package inc.`fun`.joyride.agent.realtime

import inc.`fun`.joyride.agent.engine.IntRect
import inc.`fun`.joyride.agent.engine.OpenAppAction
import inc.`fun`.joyride.agent.engine.PressKeyAction
import inc.`fun`.joyride.agent.engine.ReadScreenAction
import inc.`fun`.joyride.agent.engine.ScreenSnapshot
import inc.`fun`.joyride.agent.engine.ScrollAction
import inc.`fun`.joyride.agent.engine.TapAction
import inc.`fun`.joyride.agent.engine.TypeTextAction
import inc.`fun`.joyride.agent.engine.UiElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ActionFingerprintsTest {
    private val snapshot = ScreenSnapshot(
        version = 3,
        elements = listOf(
            UiElement(
                id = "E1",
                role = "button",
                text = "Settings",
                clickable = true,
                bounds = IntRect(0, 0, 200, 100),
            ),
        ),
    )

    @Test fun mapsNativeActionsToLocalFingerprints() {
        assertEquals("open_app|com.whatsapp", ActionFingerprints.of(OpenAppAction("WhatsApp"), snapshot) { "com.whatsapp" })
        assertEquals("back|", ActionFingerprints.of(PressKeyAction("back"), snapshot))
        assertEquals("home|", ActionFingerprints.of(PressKeyAction("home"), snapshot))
        assertEquals("open_search|", ActionFingerprints.of(PressKeyAction("search"), snapshot))
        assertEquals("press_key|enter", ActionFingerprints.of(PressKeyAction("return"), snapshot))
        assertEquals("scroll_down|", ActionFingerprints.of(ScrollAction("down"), snapshot))
        assertEquals("scroll_up|", ActionFingerprints.of(ScrollAction("up"), snapshot))
        assertEquals("search_for|rahul", ActionFingerprints.of(TypeTextAction("Rahul"), snapshot))
        assertEquals("tap_label|settings", ActionFingerprints.of(TapAction(elementId = "E1", screenVersion = 3), snapshot))
    }

    @Test fun nonLocalActionsReturnNull() {
        assertNull(ActionFingerprints.of(ReadScreenAction(), snapshot))
        assertNull(ActionFingerprints.of(TapAction(x = 100.0, y = 200.0), snapshot))
        assertNull(ActionFingerprints.of(TapAction(elementId = "E99", screenVersion = 3), snapshot))
        assertNull(ActionFingerprints.of(ScrollAction("left"), snapshot))
        // Form actions are executed only by the shared executor under the tool mutex.
        assertNull(ActionFingerprints.of(inc.`fun`.joyride.agent.engine.InspectFormAction(), snapshot))
        assertNull(
            ActionFingerprints.of(
                inc.`fun`.joyride.agent.engine.FillFieldAction("F1", 3, value = "Pune"),
                snapshot,
            ),
        )
    }
}
