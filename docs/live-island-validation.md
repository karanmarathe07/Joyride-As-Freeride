# FreeRide Live Island validation

The preview APK targets `inc.fun.joyride.free.preview`. Open **Options → Live Island** for customization. **Next preview state** cycles the sample task, tapping the sample expands it, and **Try placement** displays a temporary calibration window over FreeRide.

## Build and tests

| Check | Result |
| --- | --- |
| Debug preview APK and instrumentation APK | Built successfully with the Gradle wrapper and installed on the OPPO |
| FreeRide JVM suite | 145 passed in 17 suites, zero failures or skips |
| Hardware rendering | Passed. Rendered the production capsule in ten configurations, including expanded controls. [State sheet](live-island-states.png) |
| Screenshot masking | Passed. Verified scaling, opaque fill, adjacent pixels and removal on detach |
| Android calibration window | Passed. Verified a single bounded window, expand, pause/resume, mute/unmute, stop callback, rapid state changes, covered-target hide/restore and teardown |
| Accessibility-service-owned window | Skipped. Android reported the preview service as enabled but unbound in the instrumented process. The user ended testing before a normal cross-app session was observed |
| Gradle connected test launcher | The offline cache lacked the unified-test-platform work action. The built instrumentation APK ran directly with AndroidJUnitRunner over ADB |

## Device measurements

The connected CPH2357 ran Android API 34. In portrait the system reported 1080 × 2412 pixels at 480 dpi. It reserved the top cutout rectangle from (502, 0) to (578, 107), with the visible status bar ending at y = 107. Android reported the in-app listening window from (327, 124) to (753, 238), centered at x = 540. This measures the calibration fallback. The service-owned bridge over the physical cutout still needs an on-device visual check.

After 100 warmup draws, 1,000 listening-capsule draws to a software bitmap measured **0.100 ms median** and **0.124 ms p95** on the final run. The measured process PSS was **54,088 KiB** and includes the instrumentation process and render fixtures. Display frame times, GPU composition, incremental island memory, long-session battery drain and sustained refresh rate remain unmeasured.

## Coverage limits

Geometry unit cases exercise center, left, right and default anchors, constrained height, landscape-shaped bounds, density and font-size pressure, and extreme offsets. Hardware coverage is limited to the OPPO portrait configuration. Other cutouts, rotation, split-screen, keyboard, wallpapers, fullscreen video, notification shade, TalkBack, display scaling and lock/unlock still need interactive verification.

The interaction test uses real window and accessibility APIs with test control callbacks. Status and microphone/playback inputs are wired to the production engines. Actual speech, Gemini reconnection, voice interruption, repeated execution pause/resume, capture/OCR timing while animating, verified target execution across apps, session restart, service revocation and battery endurance remain open end-to-end checks. The screenshot sheet uses fixture states. The physical camera shape cannot be deduced reliably from every vendor's rectangular safe bounds.

## Changed files

Paths below are relative to `freeride/src/main/java/inc/fun/joyride/` unless noted.

| Area | Files |
| --- | --- |
| Island geometry, presentation, audio state, settings and lifecycle | `island/IslandModel.kt`, `island/IslandCapsule.kt`, `island/IslandSession.kt`, `island/IslandSettings.kt`, `island/LiveIsland.kt` |
| Settings entry and startup | `FreerideUi.kt`, `MainActivity.kt` |
| Overlay ownership and session lifecycle | `skydive/SkydiveOverlays.kt`, `agent/AgentForeground.kt`, `agent/engine/SessionEnv.kt` |
| Real-time and one-shot audio paths | `agent/GeminiLiveEngine.kt`, `agent/VoiceRecorder.kt`, `agent/engine/LiveAudioPlayer.kt`, `agent/AgentEngine.kt` |
| Action gating, visibility and capture | `agent/engine/Execution.kt`, `agent/engine/DeviceController.kt`, `agent/ScreenCapture.kt`, `agent/engine/ScreenChangeDetector.kt`, `agent/engine/AccessibilityTreeEngine.kt` |
| Build and tests, relative to repository root | `freeride/build.gradle.kts`, `freeride/src/test/java/inc/fun/joyride/island/IslandModelTest.kt`, `freeride/src/androidTest/java/inc/fun/joyride/island/IslandRenderTest.kt`, `freeride/src/androidTest/java/inc/fun/joyride/island/IslandWindowTest.kt` |
| Deliverables, relative to repository root | `docs/live-island-states.png`, `docs/live-island-validation.md` |

