package inc.`fun`.joyride.wake

/** Small seam so the wake-word lifecycle can be tested without audio hardware. */
interface WakeDetector {
    fun start(onWake: () -> Unit, onError: (Throwable?) -> Unit)

    /** Synchronously stops capture and releases the microphone. Must be idempotent. */
    fun release()
}

/** Platform effects the coordinator needs. All calls happen on the main thread. */
interface WakePort {
    fun persistWanted(wanted: Boolean)
    fun hasPermissions(): Boolean

    /** Freeride's activity is visible, unlocked and ready to enter the existing session-start flow. */
    fun isForeground(): Boolean

    /** Freeride's activity is resumed, so Android allows starting the microphone service now. */
    fun isAppVisible(): Boolean
    fun consumeTest(): Boolean = false
    fun prepareCommandCapture() {}
    fun invokeBackgroundAssistant(): Boolean = false
    fun playWakeChime()
    fun enterSessionFlow()
    fun showWakeNotification()
    fun cancelWakeNotification()

    /** Returns false when Android refuses to start the microphone foreground service. */
    fun startListeningService(): Boolean
    fun stopListeningService()
    fun listeningFailed()
    fun stateChanged()

    /** When off, wake listening stays off after a session ends instead of returning to waiting. */
    fun shouldReturnToWake(): Boolean = true
}

/**
 * One owner of the microphone handoff between the wake detector and a live session.
 *
 * The detector is released before the chime, the session-start flow, or any
 * foreground/background prompt. A live voice session never shares the mic with it.
 */
class WakeCoordinator(
    private val detector: WakeDetector,
    private val port: WakePort,
    initialWanted: Boolean = false,
) {

    var wanted: Boolean = initialWanted
        private set
    var listening: Boolean = false
        private set
    var serviceStarting: Boolean = false
        private set
    var pendingWake: Boolean = false
        private set
    var sessionFlow: Boolean = false
        private set
    var needsReopen: Boolean = false
        private set
    var blockedByPermission: Boolean = false
        private set
    var paused: Boolean = false
        private set

    private var generation = 0L

    /** Called after permissions and local configuration were verified. */
    fun enable() {
        if (!port.hasPermissions()) {
            blockedByPermission = true
            port.stateChanged()
            return
        }
        wanted = true
        blockedByPermission = false
        needsReopen = false
        port.persistWanted(true)
        startListening()
        port.stateChanged()
    }

    fun disable() {
        wanted = false
        pendingWake = false
        sessionFlow = false
        needsReopen = false
        blockedByPermission = false
        paused = false
        serviceStarting = false
        generation++
        if (listening) {
            listening = false
            runCatching { detector.release() }
        }
        port.persistWanted(false)
        port.cancelWakeNotification()
        port.stopListeningService()
        port.stateChanged()
    }

    /**
     * Every entry point for a session (Start, tile, widget, wake prompt or
     * notification) passes here before asking for consent. Releasing the
     * detector first frees the microphone for voice.
     */
    fun onSessionStartRequested() {
        handoff()
        sessionFlow = true
        port.stateChanged()
    }

    /** Consent was cancelled or the session ended before a live microphone started. */
    fun onSessionCancelled() {
        sessionFlow = false
        restore(applyReturnSetting = false)
    }

    fun onSessionEnded() {
        sessionFlow = false
        restore(applyReturnSetting = true)
    }

    /** Microphone or notification permission was revoked while listening. */
    fun onPermissionsLost() {
        generation++
        if (listening) {
            listening = false
            runCatching { detector.release() }
        }
        serviceStarting = false
        pendingWake = false
        paused = true
        blockedByPermission = true
        needsReopen = false
        port.cancelWakeNotification()
        port.stopListeningService()
        port.stateChanged()
    }

    /** Returns true only once for a pending background wake notification. */
    fun onWakeNotificationOpened(): Boolean {
        if (!wanted || !pendingWake) return false
        pendingWake = false
        port.cancelWakeNotification()
        handoff()
        sessionFlow = true
        port.stateChanged()
        return true
    }

    /** Freeride became visible: resume listening if the user still wants it. */
    fun onAppVisible() {
        if (!wanted) {
            port.stateChanged()
            return
        }
        if (sessionFlow || listening || serviceStarting) {
            port.stateChanged()
            return
        }
        if (!port.hasPermissions()) {
            blockedByPermission = true
            needsReopen = false
            paused = true
            port.stateChanged()
            return
        }
        blockedByPermission = false
        needsReopen = false
        paused = false
        startListening()
        port.stateChanged()
    }

    /** Swap the detector without stopping Android's foreground service. */
    fun reloadName() {
        if (!listening) return
        generation++
        listening = false
        detector.release()
        onServiceReady()
    }

    /** The foreground service is up and its notification is posted. */
    fun onServiceReady() {
        if (!wanted || listening || paused || sessionFlow) {
            serviceStarting = false
            port.stopListeningService()
            port.stateChanged()
            return
        }
        if (!port.hasPermissions()) {
            serviceStarting = false
            blockedByPermission = true
            port.stopListeningService()
            port.stateChanged()
            return
        }
        serviceStarting = false
        blockedByPermission = false
        val g = ++generation
        try {
            listening = true
            detector.start(
                onWake = { if (g == generation) onWake(g) },
                onError = { if (g == generation) onError(g) },
            )
            if (g != generation) return
        } catch (_: Throwable) {
            if (g == generation) onError(g)
            return
        }
        port.stateChanged()
    }

    /** The service was destroyed, for example by the system or by stopService. */
    fun onServiceDestroyed() {
        serviceStarting = false
        if (listening) {
            generation++
            listening = false
            runCatching { detector.release() }
        }
        if (wanted && !paused && !sessionFlow && !needsReopen && !blockedByPermission) {
            needsReopen = true
        }
        port.stateChanged()
    }

    /** startForeground itself was refused by Android. */
    fun onServiceStartFailed() {
        stopEverything()
    }

    private fun startListening() {
        if (!wanted || listening || serviceStarting || sessionFlow || paused) return
        if (!port.hasPermissions()) {
            blockedByPermission = true
            return
        }
        blockedByPermission = false
        serviceStarting = true
        if (!port.startListeningService()) {
            serviceStarting = false
            needsReopen = true
        }
    }

    private fun restore(applyReturnSetting: Boolean = false) {
        if (applyReturnSetting && wanted && !port.shouldReturnToWake()) {
            wanted = false
            pendingWake = false
            serviceStarting = false
            paused = false
            needsReopen = false
            blockedByPermission = false
            generation++
            if (listening) {
                listening = false
                runCatching { detector.release() }
            }
            port.persistWanted(false)
            port.cancelWakeNotification()
            port.stopListeningService()
            port.stateChanged()
            return
        }
        if (!wanted) {
            paused = false
            needsReopen = false
            blockedByPermission = false
            port.stateChanged()
            return
        }
        if (!port.hasPermissions()) {
            paused = true
            needsReopen = false
            blockedByPermission = true
            port.stateChanged()
            return
        }
        if (sessionFlow) {
            paused = true
            needsReopen = true
            blockedByPermission = false
            port.stateChanged()
            return
        }
        blockedByPermission = false
        needsReopen = false
        paused = false
        startListening()
        port.stateChanged()
    }

    private fun handoff() {
        generation++
        if (listening) {
            listening = false
            runCatching { detector.release() }
        }
        if (pendingWake) {
            pendingWake = false
            port.cancelWakeNotification()
        }
        serviceStarting = false
        paused = wanted
        // Set state before stopping so onServiceDestroyed cannot request a reopen.
        port.stopListeningService()
    }

    private fun onWake(g: Long) {
        if (g != generation || !listening || !wanted || paused || sessionFlow) return
        if (port.isForeground() && port.consumeTest()) {
            // Keep the foreground service alive. A stop/start race can drop the next listener.
            port.playWakeChime()
            reloadName()
            return
        }
        if (port.isForeground()) {
            port.prepareCommandCapture()
            handoff()
            port.playWakeChime()
            sessionFlow = true
            port.enterSessionFlow()
        } else {
            if (port.invokeBackgroundAssistant()) {
                handoff()
                sessionFlow = true
                port.playWakeChime()
                port.stateChanged()
                return
            }
            pendingWake = true
            port.playWakeChime()
            port.showWakeNotification()
            // The detector completes after one match. Re-arm in the existing microphone service.
            reloadName()
        }
        port.stateChanged()
    }

    private fun onError(g: Long) {
        if (g != generation) return
        stopEverything()
    }

    private fun stopEverything() {
        generation++
        if (listening) {
            listening = false
            runCatching { detector.release() }
        }
        wanted = false
        serviceStarting = false
        pendingWake = false
        sessionFlow = false
        needsReopen = false
        blockedByPermission = false
        paused = false
        port.persistWanted(false)
        port.stopListeningService()
        port.cancelWakeNotification()
        port.listeningFailed()
        port.stateChanged()
    }
}
