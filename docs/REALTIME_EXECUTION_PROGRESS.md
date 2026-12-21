# Realtime Incremental Execution — Progress and Test Record

Date: 2026-12-21
Branch: `test/realtime-incremental-execution`

## Status

The incremental execution pipeline is implemented and builds. Deterministic, low-risk commands can be parsed from Gemini Live partial transcripts and dispatched locally, while the existing native Gemini Live function-calling path remains available for ambiguous or unsupported requests. Local and cloud UI mutations share the action mutex, safety policy, and verification path. Sensitive clauses are excluded from local auto-commit.

This is not a full acceptance sign-off: several required scenarios and a controlled before/after comparison have not been completed. Do not interpret the opportunistic device observations below as a complete test run.

## Previous latency causes

- Device actions were largely planned and dispatched through the Live model's function-call round trip after speech had accumulated, rather than as soon as a safe clause became clear.
- Screen capture, target selection, action execution, and verification can each add work to a multi-step command; stale accessibility targets can require another observation and attempt.
- Serializing UI mutations is necessary to avoid conflicting accessibility actions, but means local and model actions contend for the same execution lock.
- Repeated app-list truncation also hid some installed apps from the model. The full launchable list is now retained for resolution; only the prompt display list is capped.

## Architecture changes

- Added a pure-Kotlin local command parser and incremental intent tracker with clause splitting, stability thresholds, correction/negation tracking, sensitive-action gating, and per-turn deduplication.
- Added local dispatch for deterministic app launch, navigation, scrolling, search, keyboard dismissal, and unique visible-label taps. Dispatch goes through the shared executor and safety checks.
- Added cloud/local action fingerprints and claims to suppress duplicate or superseded operations; STOP/WAIT/RESUME update local state and interrupt playback/execution.
- Added bounded retry for search UI and screen state, stale-screen detection, event-count-based cache invalidation, and a background session-start snapshot warmup. Search retry is limited by a six-second deadline.
- Added feature flags (`incremental_speech`, `local_fast_path`, `speculative_preparation`), overlay counters, and session latency/outcome metrics.
- Kept Gemini Live native function calling; no spoken JSON execution was added.

## Main changed files

- `freeride/src/main/java/inc/fun/joyride/agent/realtime/` — `LocalIntent.kt`, `IncrementalIntentTracker.kt`, `IncrementalExecutor.kt`, `ActionFingerprints.kt`, `RealtimeFlags.kt`, `RealtimeMetrics.kt`.
- `freeride/src/main/java/inc/fun/joyride/agent/GeminiLiveEngine.kt` — Live transcript/tool integration, action claims, metrics, and async screen warmup.
- `freeride/src/main/java/inc/fun/joyride/agent/AgentPrompt.kt` — complete installed-app resolution list and prompt notes.
- `freeride/src/main/java/inc/fun/joyride/agent/engine/ScreenRuntime.kt` and `ProgressModels.kt` — screen event/version freshness and diagnostics.
- `freeride/src/main/java/inc/fun/joyride/agent/AgentForeground.kt`, `skydive/SkydiveOverlays.kt` — session controls and visible stop/metrics behavior.
- `freeride/src/test/java/inc/fun/joyride/agent/realtime/`, `AgentPromptTest.kt` — parser, tracker, fingerprint, and prompt tests.
- The branch also includes the related session continuity, wake-name, accessibility, and UI changes shown by `git status`.

## Build and tests

Command:

```powershell
.\gradlew.bat :freeride:testDebugUnitTest :freeride:assembleDebug :freeride:lintDebug :app:testDebugUnitTest --console=plain
```

Result: **BUILD SUCCESSFUL**.

- Freeride JVM unit tests: **140 passed, 0 failures**.
- App JVM unit tests: **55 passed, 0 failures**.
- Android lint: **0 errors, 44 warnings**.
- Debug APK: `freeride/build/outputs/apk/debug/freeride-debug.apk` (67,982,711 bytes at build time).

## Device latency observations

These are session aggregates from opportunistic use on an OPPO CPH2357 / Android 14, not a controlled benchmark. They mix human-spoken commands and varying screens/network conditions. Sample sizes are small and not equivalent to a repeated, fixed command set.

| Session metrics | Partial → stable p50 / p95 | Local commit → dispatch p50 / p95 | Local commit → result p50 / p95 | Cloud dispatch p50 / p95 | Cloud action p50 / p95 |
|---|---:|---:|---:|---:|---:|
| Session ending 23:00 | 250 / 4,314 ms | 1 / 5 ms | 332 / 603 ms | 1 / 11 ms | 134 / 688 ms |
| Session ending 23:10 | 0 / 374 ms | 4 / 8 ms | 633 / 1,542 ms | 1 / 4 ms | 208 / 1,590 ms |
| Session ending 23:17 | 0 / 428 ms | 2 / 5 ms | 434 / 670 ms | 1 / 5 ms | 424 / 1,520 ms |

A device trace for “Open WhatsApp” showed the cloud tool dispatch 42 ms after the transcript partial and verified completion in 581 ms. The local candidate committed later (660 ms stability) and skipped because the model had already claimed the same action. That prevented a duplicate, but did not demonstrate local-fast-path latency for that command.

**Before/after:** no captured pre-change baseline exists. A flags-off/flags-on A/B run using the same recording was not completed; no improvement claim is made from the numbers above.

## Required device scenarios

Statuses reflect the evidence available in logs, not the intended behavior. “Partial” means some part was observed but the full acceptance condition was not established.

| # | Scenario | Status | Evidence / gap |
|---:|---|---|---|
| 1 | Start opening WhatsApp before “Open WhatsApp and search for Rahul” finishes | Partial | Human transcript produced “Open WhatsApp”; cloud completed in 581 ms and local correctly skipped after model claim. Did not capture the full Rahul utterance as one controlled run. |
| 2 | Open YouTube while the user continues describing the search | Partial | A transcript included “Open YouTube and search for cat”; at that time no screen snapshot was ready, so local intents were skipped and the cloud path handled opening. The later queued-refresh fix was unit/build tested but not revalidated on device. |
| 3 | Change intended contact during speech | Not tested | No reliable Rahul→Rohit transcript captured. |
| 4 | Interrupt execution during scrolling | Not tested | Scrolling occurred, but no controlled voice-stop-during-scroll test was captured. |
| 5 | Recover from a missing search button | Partial | Search intent waited and timed out; after the user corrected the app, Gemini opened WhatsApp and completed search UI actions. Local recovery on a missing control was not verified. |
| 6 | Recover from an unexpected popup | Not tested | No controlled popup-recovery scenario. |
| 7 | Recover from incorrect text entry | Not tested | Text entry and stale-target retries were observed, but no controlled incorrect-entry/correction assertion. |
| 8 | Handle a slow-loading application | Partial | An uncontrolled cloud app-open action took 8.1 s; no fixed slow-app scenario or recovery assertion. |
| 9 | Prevent duplicate clicks/actions from repeated transcripts | Passed (observed) | Device metrics recorded duplicate blocks, including `DUPLICATE`; matching local work was skipped when the model had already handled it. |
| 10 | Stop execution during Gemini network failure | Not tested | Offline overlay/notification stop was not exercised during a network failure. |
| 11 | “Open WhatsApp… actually open Telegram” | Not tested | No reliable controlled utterance with this correction was captured. |
| 12 | “Don’t open WhatsApp” | Not tested on device | Negation/sensitive parser behavior is covered in JVM tests; no device run was captured. |
| 13 | Prevent cancelled commands from executing later | Not tested | No controlled delayed-tool-after-cancellation device test; session metrics had zero cancellation blocks. |
| 14 | Ensure sensitive actions never execute prematurely | Partial | Sensitive clauses are gated in parser/tracker code and tests; no controlled incomplete-speech test established the device acceptance condition. A later WhatsApp send followed explicit user confirmation. |
| 15 | Compare complete-command and incremental execution with the same recording | Not tested | No controlled flags-off/flags-on A/B comparison. |

## Error recovery and limitations

- Duplicate suppression was observed on device. Search retries timed out in at least one wrong-screen case; recovery was then handled by Gemini after a spoken correction, so local search recovery remains incomplete/unverified.
- The local parser is intentionally grammar-based and conservative. Variants like “I search for Karan” may not match the local `SEARCH_FOR` grammar and therefore take the slower model path.
- Voice STOP/WAIT/RESUME depends on partial transcripts from Gemini Live. If Gemini connectivity is completely unavailable, local speech recognition is not available; the floating Stop control and notification Stop action remain the offline controls.
- Speculative preparation is limited to warming screen state and preparing/tapping a unique visible search control; it is not a broad app-knowledge preloader.
- Human speech tests are opportunistic and not reproducible benchmark recordings. Synthetic TTS and controlled flags A/B are still needed.
- Wake-word Picovoice assets remain unavailable; this is unrelated to incremental command execution.
