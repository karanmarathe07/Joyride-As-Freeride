# Voice activation progress

The debug build, instrumentation APK assembly, and 179 JVM tests passed. Device validation is pending. ADB listed no attached devices.

On Android 12 or later, open the wake settings, tap **Set FreeRide as default assistant**, and confirm Android's role picker. Invoke the assistant with a supported system gesture. For voice-only wake activation, enable wake listening and Answer only. The system assistant action opens voice questions directly. Manual screen-aware startup retains the existing accessibility and projection flow.

Implemented changes include a permission-protected assistant service and session, a voice-only question activity, foreground recorder transfer, conditional background assistant invocation, five-example enrollment with legacy template loading, additional named stop phrases, detector readiness and background restriction reporting, and three frame sizes in the device test harness.

Remaining work includes a continuous streaming handoff for screen-aware Gemini Live, precise end-of-keyword segmentation, locked voice-only interaction, hardware and echo-effect evaluation, comprehensive Dynamic Island integration, bare Stop disambiguation, role-removal recovery testing, reusing native models across listening periods, and physical cancellation and latency measurements. The current answer-only activity uses REST transcription and chat. With a Live model selected it uses the existing Gemini REST provider default and Google key.

## Files touched

MainActivity.kt, FreerideUi.kt, AndroidManifest.xml, res/xml/assistant.xml, res/values/assistant.xml, res/values-v31/assistant.xml, AssistantService.kt, VoiceQuestionActivity.kt, VoiceRecorder.kt, WakeCoordinator.kt, WakeEngine.kt, SherpaWakeDetector.kt, WakeNames.kt, PersonalWake.kt, WakeCoordinatorTest.kt, WakeNamesTest.kt, VoiceDetectorDeviceTest.kt and the three VOICE_ACTIVATION documents. Other working tree edits predate this implementation.
