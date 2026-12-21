package inc.`fun`.joyride.agent

/** Uses monotonic time so reconnects and wall-clock changes cannot reset the user's limit. */
internal class LiveSessionWindow(private val durationMs: Long, private val clock: () -> Long) {
    @Volatile var deadline = clock() + durationMs
        private set

    fun extend() { deadline = clock() + durationMs }
    fun end() { deadline = clock() }
}
