# Voice activation benchmarks

The pre-change build and JVM suite passed in 65 seconds. The final incremental build, JVM suite and instrumentation APK assembly passed in 14 seconds. Gradle cache state differed between runs. Final JVM totals were 179 passed, zero failures, zero errors, zero skipped.

The baseline source used 16 kHz audio, 1280 samples per frame, a fixed 30 ms sleep for an incomplete frame, score 1.85 and threshold 0.10. The new read loop estimates the time remaining to fill the frame and caps each sleep at 40 ms. Production frame size and normal thresholds remain at baseline values pending physical trials.

The device instrumentation suite replays six bundled positive and negative synthetic wake and stop fixtures at 320, 640 and 1280 samples. Its log distinguishes audio position at detection from elapsed fixture processing time. Run :freeride:connectedDebugAndroidTest with an authorized arm64 device. No device appeared in adb devices -l during this build. There are no observed wake or stop latencies, false activations per hour, battery measurements or before-and-after command-loss rates. The fixtures also do not constitute 100 independent human wake trials.
