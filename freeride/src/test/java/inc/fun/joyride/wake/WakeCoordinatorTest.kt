package inc.`fun`.joyride.wake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lifecycle tests for the wake listener. Uses a fake detector; no audio hardware or device needed. */
class WakeCoordinatorTest {
    private class FakeDetector(val events: MutableList<String>) : WakeDetector {
        var wake: (() -> Unit)? = null
        var error: ((Throwable?) -> Unit)? = null
        var running = false
        var starts = 0
        var releases = 0

        override fun start(onWake: () -> Unit, onError: (Throwable?) -> Unit) {
            starts++
            running = true
            wake = onWake
            error = onError
            events += "detector.start"
        }

        override fun release() {
            releases++
            running = false
            events += "detector.release"
        }

        fun fireWake() {
            wake?.invoke()
        }

        fun fireError() {
            error?.invoke(null)
        }
    }

    private class FakePort(val events: MutableList<String>) : WakePort {
        var permissions = true
        var foreground = true
        var appVisible = true
        var serviceAccepted = true
        var returnToWake = true
        var testing = false
        var backgroundAssistant = false
        override fun invokeBackgroundAssistant() = backgroundAssistant
        override fun prepareCommandCapture() { events += "prepare.capture" }
        override fun consumeTest() = testing.also { testing = false }
        var chimes = 0
        var enters = 0
        var notifications = 0
        var cancels = 0
        var starts = 0
        var stops = 0
        var failures = 0
        var persisted: Boolean? = null

        override fun persistWanted(wanted: Boolean) {
            persisted = wanted
            events += "persist:$wanted"
        }

        override fun hasPermissions() = permissions
        override fun isForeground() = foreground
        override fun isAppVisible() = appVisible
        override fun shouldReturnToWake() = returnToWake

        override fun playWakeChime() {
            chimes++
            events += "chime"
        }

        override fun enterSessionFlow() {
            enters++
            events += "enter"
        }

        override fun showWakeNotification() {
            notifications++
            events += "notify"
        }

        override fun cancelWakeNotification() {
            cancels++
            events += "cancel"
        }

        override fun startListeningService(): Boolean {
            starts++
            events += "service.start"
            return serviceAccepted
        }

        override fun stopListeningService() {
            stops++
            events += "service.stop"
        }

        override fun listeningFailed() {
            failures++
            events += "failed"
        }

        override fun stateChanged() = Unit
    }

    private fun fresh(): Triple<FakeDetector, FakePort, WakeCoordinator> {
        val events = mutableListOf<String>()
        val detector = FakeDetector(events)
        val port = FakePort(events)
        val coordinator = WakeCoordinator(detector, port)
        return Triple(detector, port, coordinator)
    }

    private fun WakeCoordinator.startListening(detector: FakeDetector) {
        enable()
        onServiceReady()
        assertTrue(listening)
        assertTrue(detector.running)
    }

    @Test fun selectedAssistantConsumesBackgroundWakeOnce() {
        val (detector, port, coordinator) = fresh()
        port.foreground = false
        port.backgroundAssistant = true
        coordinator.startListening(detector)
        val wake = detector.wake!!
        wake()
        wake()
        assertTrue(coordinator.sessionFlow)
        assertEquals(1, detector.releases)
        assertEquals(1, port.chimes)
        assertEquals(0, port.notifications)
    }

    @Test fun captureTransferPrecedesForegroundRelease() {
        val (detector, port, coordinator) = fresh()
        coordinator.startListening(detector)
        detector.fireWake()
        val prepare = port.events.indexOf("prepare.capture")
        assertTrue(prepare >= 0 && prepare < port.events.indexOf("detector.release"))
    }

    @Test
    fun testOnlyConsumesFirstMatchAndSecondStartsSession() {
        val (detector, port, coordinator) = fresh()
        coordinator.startListening(detector)
        port.testing = true
        detector.fireWake()
        assertEquals(1, port.chimes)
        assertEquals(0, port.enters)
        assertEquals(0, port.stops)
        assertEquals(1, port.starts)
        assertTrue(coordinator.listening)
        detector.fireWake()
        assertEquals(2, port.chimes)
        assertEquals(1, port.enters)
    }

    @Test
    fun renameDropsOldCallbacksWithoutRestartingService() {
        val (detector, port, coordinator) = fresh()
        coordinator.reloadName()
        assertEquals(0, detector.starts)
        coordinator.startListening(detector)
        val old = detector.wake!!
        coordinator.reloadName()
        assertEquals(2, detector.starts)
        assertEquals(1, detector.releases)
        assertEquals(1, port.starts)
        old()
        assertEquals(0, port.enters)
        detector.wake!!()
        assertEquals(1, port.enters)
    }

    @Test
    fun duplicateDetectionCallbacksPlayOneChimeAndEnterTheFlowOnce() {
        val (detector, port, coordinator) = fresh()
        coordinator.startListening(detector)
        val first = detector.wake!!
        first()
        first()
        detector.fireWake()
        assertEquals(1, port.chimes)
        assertEquals(1, port.enters)
        assertEquals(0, port.notifications)
        assertFalse(coordinator.listening)
        assertFalse(detector.running)
        assertEquals(1, detector.releases)
        assertTrue(coordinator.sessionFlow)
    }

    @Test
    fun foregroundWakeUsesTheSessionFlowAndNoNotification() {
        val (detector, port, coordinator) = fresh()
        port.foreground = true
        coordinator.startListening(detector)
        detector.fireWake()
        assertEquals(1, port.enters)
        assertEquals(0, port.notifications)
        assertTrue(coordinator.sessionFlow)
        assertFalse(coordinator.pendingWake)
    }

    @Test
    fun backgroundAndLockedWakePostOnlyTheStartNotification() {
        val (detector, port, coordinator) = fresh()
        // The port reports false both when Joyride is in the background and when the phone is locked.
        port.foreground = false
        port.appVisible = true
        coordinator.startListening(detector)
        detector.fireWake()
        assertEquals(0, port.enters)
        assertEquals(1, port.notifications)
        assertEquals(1, port.chimes)
        assertTrue(coordinator.pendingWake)
        assertFalse(coordinator.sessionFlow)
        assertTrue(coordinator.listening)
        detector.fireWake()
        assertEquals(2, port.notifications)
        assertTrue(coordinator.onWakeNotificationOpened())
        assertFalse(coordinator.listening)
        assertFalse(coordinator.onWakeNotificationOpened())
    }

    @Test
    fun manualStartReleasesDetectorBeforeSessionFlow() {
        val (detector, port, coordinator) = fresh()
        coordinator.startListening(detector)
        port.events.clear()
        coordinator.onSessionStartRequested()
        assertFalse(coordinator.listening)
        assertFalse(detector.running)
        assertEquals(1, detector.releases)
        val release = port.events.indexOf("detector.release")
        val stop = port.events.indexOf("service.stop")
        assertTrue(release >= 0 && stop > release)
        assertTrue(coordinator.sessionFlow)
        assertTrue(coordinator.wanted)
    }

    @Test
    fun wakeReleasesDetectorBeforeChimeAndSessionFlow() {
        val (detector, port, coordinator) = fresh()
        coordinator.startListening(detector)
        port.events.clear()
        detector.fireWake()
        val release = port.events.indexOf("detector.release")
        val chime = port.events.indexOf("chime")
        val enter = port.events.indexOf("enter")
        assertTrue("release=$release chime=$chime enter=$enter", release in 0 until chime && chime < enter)
    }

    @Test
    fun cancelledConsentRestoresListeningWhenVisibleAndPermitted() {
        val (detector, port, coordinator) = fresh()
        coordinator.startListening(detector)
        coordinator.onSessionStartRequested()
        assertFalse(coordinator.listening)
        val startsBefore = port.starts
        coordinator.onSessionCancelled()
        assertTrue(port.starts > startsBefore)
        assertTrue(coordinator.serviceStarting)
        coordinator.onServiceReady()
        assertTrue(coordinator.listening)
        assertTrue(detector.running)
        assertFalse(coordinator.sessionFlow)
    }

    @Test
    fun sessionEndAttemptsWakeReturnAndHandlesPermissionBlock() {
        val (detector, port, coordinator) = fresh()
        port.foreground = false
        coordinator.startListening(detector)
        detector.fireWake()
        assertTrue(coordinator.pendingWake)
        assertTrue(coordinator.onWakeNotificationOpened())
        coordinator.onSessionStartRequested()
        port.appVisible = false
        val startsBefore = port.starts
        coordinator.onSessionEnded()
        assertEquals(startsBefore + 1, port.starts)
        assertTrue(coordinator.serviceStarting)
        coordinator.onServiceReady()
        assertTrue(coordinator.listening)
        assertFalse(coordinator.needsReopen)
        // Permission loss while listening stops the detector but keeps the user's preference.
        port.permissions = false
        coordinator.onPermissionsLost()
        assertTrue(coordinator.wanted)
        assertFalse(coordinator.listening)
        assertFalse(detector.running)
        assertTrue(coordinator.blockedByPermission)
        assertTrue(coordinator.paused)
        port.permissions = true
        coordinator.onAppVisible()
        assertTrue(port.starts > startsBefore + 1)
        coordinator.onServiceReady()
        assertTrue(coordinator.listening)
        assertFalse(coordinator.blockedByPermission)
    }

    @Test
    fun sessionEndWithReturnOffStopsWakeListening() {
        val (detector, port, coordinator) = fresh()
        coordinator.startListening(detector)
        detector.fireWake()
        assertTrue(coordinator.sessionFlow)
        port.returnToWake = false
        coordinator.onSessionEnded()
        assertFalse(coordinator.wanted)
        assertFalse(coordinator.listening)
        assertFalse(coordinator.sessionFlow)
        assertEquals(false, port.persisted)
        assertTrue(port.stops >= 1)
        val startsBefore = port.starts
        coordinator.onAppVisible()
        assertEquals(startsBefore, port.starts)
        assertFalse(coordinator.listening)
        assertEquals(0, port.enters - 1)
    }

    @Test
    fun backgroundRefusalKeepsReopenAndResumesWhenVisible() {
        val (detector, port, coordinator) = fresh()
        port.foreground = false
        coordinator.startListening(detector)
        detector.fireWake()
        assertTrue(coordinator.onWakeNotificationOpened())
        coordinator.onSessionStartRequested()
        port.appVisible = false
        port.serviceAccepted = false
        val startsBefore = port.starts
        coordinator.onSessionEnded()
        assertEquals(startsBefore + 1, port.starts)
        assertTrue(coordinator.needsReopen)
        assertFalse(coordinator.listening)
        port.serviceAccepted = true
        port.appVisible = true
        coordinator.onAppVisible()
        assertTrue(port.starts > startsBefore + 1)
        coordinator.onServiceReady()
        assertTrue(coordinator.listening)
        assertFalse(coordinator.needsReopen)
    }

    @Test
    fun disablingPendingWakeReleasesMicClearsNotificationAndBlocksLateOpen() {
        val (detector, port, coordinator) = fresh()
        port.foreground = false
        coordinator.startListening(detector)
        val lateWake = detector.wake!!
        detector.fireWake()
        assertTrue(coordinator.pendingWake)
        assertEquals(1, port.notifications)
        assertEquals(1, port.chimes)
        coordinator.disable()
        assertFalse(coordinator.wanted)
        assertFalse(coordinator.pendingWake)
        assertFalse(coordinator.listening)
        assertFalse(coordinator.sessionFlow)
        assertFalse(detector.running)
        assertEquals(false, port.persisted)
        assertTrue(port.cancels >= 1)
        assertFalse(coordinator.onWakeNotificationOpened())
        lateWake()
        detector.fireError()
        assertEquals(1, port.chimes)
        assertEquals(0, port.enters)
        assertEquals(1, port.notifications)
        val startsBefore = port.starts
        coordinator.onAppVisible()
        assertEquals(startsBefore, port.starts)
        assertFalse(coordinator.listening)
    }

    @Test
    fun notificationTapIsAcceptedOnlyOnce() {
        val (detector, port, coordinator) = fresh()
        port.foreground = false
        coordinator.startListening(detector)
        detector.fireWake()
        assertTrue(coordinator.onWakeNotificationOpened())
        assertFalse(coordinator.onWakeNotificationOpened())
        assertTrue(coordinator.sessionFlow)
        assertFalse(coordinator.pendingWake)
        assertTrue(port.cancels >= 1)
    }

    @Test
    fun rapidSecondWakeAfterConsentCancelAndRestoreIsAccepted() {
        val (detector, port, coordinator) = fresh()
        coordinator.startListening(detector)
        detector.fireWake()
        assertEquals(1, port.enters)
        coordinator.onSessionCancelled()
        coordinator.onServiceReady()
        assertTrue(coordinator.listening)
        detector.fireWake()
        assertEquals(2, port.enters)
        assertEquals(2, port.chimes)
        assertTrue(coordinator.sessionFlow)
    }

    @Test
    fun refusedServiceStartDoesNotClaimListening() {
        val (detector, port, coordinator) = fresh()
        port.serviceAccepted = false
        coordinator.enable()
        assertFalse(coordinator.listening)
        assertFalse(detector.running)
        assertTrue(coordinator.needsReopen)
        assertEquals(1, port.starts)
        assertTrue(coordinator.wanted)
    }

    @Test
    fun enableWithoutPermissionsStaysOff() {
        val (detector, port, coordinator) = fresh()
        port.permissions = false
        coordinator.enable()
        assertFalse(coordinator.wanted)
        assertFalse(coordinator.listening)
        assertEquals(0, port.starts)
        assertTrue(coordinator.blockedByPermission)
    }

    @Test
    fun detectorFailureStopsListenerAndClearsWanted() {
        val (detector, port, coordinator) = fresh()
        coordinator.startListening(detector)
        detector.fireError()
        assertFalse(coordinator.wanted)
        assertFalse(coordinator.listening)
        assertFalse(detector.running)
        assertEquals(false, port.persisted)
        assertEquals(1, port.failures)
        assertTrue(port.stops >= 1)
        assertFalse(coordinator.onWakeNotificationOpened())
        assertFalse(coordinator.onWakeNotificationOpened())
    }
}
