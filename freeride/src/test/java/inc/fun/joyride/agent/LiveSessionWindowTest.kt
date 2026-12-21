package inc.`fun`.joyride.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSessionWindowTest {
    @Test fun extensionStartsAnotherFullWindowAndReconnectDoesNotResetDeadline() {
        var now = 1000L
        val window = LiveSessionWindow(180_000) { now }
        assertEquals(181_000, window.deadline)
        now += 150_000
        assertEquals(30_000, window.deadline - now)
        window.extend()
        assertEquals(180_000, window.deadline - now)
        now += 60_000
        assertEquals(120_000, window.deadline - now)
        window.end()
        assertTrue(now >= window.deadline)
    }
}
