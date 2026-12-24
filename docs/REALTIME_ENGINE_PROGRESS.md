# Joyride Free — Realtime Engine Progress

Last updated: 2026-12-20
Scope: transform the `freeride` module from a screenshot/JSON automation prototype into a
Skydive-inspired, event-driven Android computer-use engine driven by
`gemini-3.1-flash-live-preview` (native Gemini Live function calling), while preserving the
existing REST providers (Gemini, OpenRouter, Groq).

## Phase checklist

| Phase | Item | Status |
|---|---|---|
| P0 | Repository audit + baseline APK (10,111,293 bytes, 19:41) | Done |
| P1 | Native Gemini Live function calling (`toolCall` → `toolResponse` with matching ids, AUDIO modality, transcripts, cancellation, barge-in) | Implemented; **not device-verified** (no device/API key in this environment) |
| P2 | Structured accessibility tree (`UiTreeBuilder`, element ids scoped to a screen version) | Implemented + JVM-tested |
| P3 | Element-based execution (`ActionExecutor`: a11y click → gesture fallback, focus-aware typing, stale rejection) | Implemented; dispatch path not device-verified |
| P4 | Event-driven verification (`VerificationPolicy`, `awaitTick`, expectations change/keyboard/dialog/focus/no_change) | Implemented + JVM-tested |
| P5 | Continuous capture (`ScreenRuntime`, adaptive Live video streaming, frame fingerprint) | Implemented + JVM-tested (detector/normalizer) |
| P6 | Local orchestration (plans, budgets, loop detection in `TaskMemory`) | Implemented + JVM-tested |
| P7 | Hybrid OCR/visual grounding (ML Kit on-device, normalized 0–1000 lines, sparse-tree fallback) | Implemented; runtime OCR not device-verified |
| P8 | Task memory + recovery (one gesture-fallback retry, budget-gated recovery) | Implemented + JVM-tested (memory) |
| P9 | App profiles (built-in + generic keyword profiles, no hardcoded view ids/coordinates) | Implemented + JVM-tested |
| P10 | Interruption + progress UI (`SkydiveProgress` overlay, confirmation card, `StateFlow<TaskProgress>`) | Implemented; on-device visuals not verified |
| P11 | Performance + regression tests (89 new JVM tests, lint clean) | Done (see BENCHMARKS) |

## Key audit fixes applied in the final pass

- `Execution.awaitFocus` now matches the focused element by control identity
  (role/resource/label/bounds/editable) in addition to raw id, because element ids renumber
  when the keyboard opens; typing into a wrongly-focused field is refused.
- `ScreenRuntime.freshBaseline()` increments the snapshot sequence under the mutex (previously
  could emit duplicate sequence numbers).
- `GeminiLiveEngine` finish/hard-stop timestamps are `AtomicLong`/`AtomicBoolean` (written by
  tool coroutines, read by the event loop); after a budget hard-stop, remaining calls receive a
  `budget_exhausted` tool response instead of being silently dropped; pending-tool accounting is
  per-batch so cancellation cannot leak counts.
- Post-confirmation dispatch re-captures a fresh baseline and re-binds the target element;
  `wait` with `no_change` expectation now observes the full window.
- **API 30–32 typing crash risk found by lint**: `AccessibilityService.getInputMethod` is API 33+.
  On Android 11/12 the IME calls are now version-guarded so the existing node
  `ACTION_SET_TEXT`/`ACTION_SET_SELECTION` fallback is reached; `search/done/next` editor actions
  report failure below API 33 instead of crashing. Keyboard-only editors (no accessibility node)
  remain API 33+ only — documented limitation.

## Free-tier two-tier architecture (2026-12-24)

Implemented the free-tier two-tier realtime path on top of the existing Live engine:

- **Tier 2 `delegate_reasoning`**: new Live tool (28 tools total) backed by `ReasoningDelegator`
  in `agent/delegation` — free REST fallback chain Gemini REST → Groq → OpenRouter `:free`,
  text-only (redacted screen text + notes, no images), bounded 6 s total / 4.5 s per attempt,
  runs outside `toolMutex`, cancels on barge-in / local stop / `toolCallCancellation`, returns
  advice text only (the Live model still owns every phone action). Skips Live model names and
  `openrouter/free`, falls back to `key_gemini_live` for Gemini REST, and falls through on
  quota/429/timeout/empty replies.
- **Quota governor**: pure-Kotlin `FreeQuotaGovernor` (injectable clock; sliding RPM/TPM,
  UTC-day RPD, Retry-After cooldown) + `ModelClient` `Retry-After` parsing, `maxTokens` and
  per-request `timeoutMs`.
- **Slim prompt/catalog**: `liveSystemPrompt(..., slim=true)` and
  `ToolCatalog.functionDeclarations(slim=true)` are used automatically for free-tier Live models
  (`gemini-4-live`, `gemini-live-1`, `gemini-live-duplex-1`, names containing `:free`); shapes,
  required lists, enums and bounds are preserved.
- **Settings/UI**: Model page toggle "Delegate hard reasoning to a free helper" (on by default)
  and helper provider choice (Auto/Gemini/Groq/OpenRouter); free-tier content-use disclosure on
  the Model and Privacy pages; `RealtimeFlags.two_tier_delegation`.
- **Metrics**: `RealtimeMetrics` delegation calls/ok/cancelled + p50/p95, overlay `helper` line.
- **Tests**: new `FreeQuotaGovernorTest`, `DelegationPlannerTest`, `DelegationPromptTest`, plus
  updated `LiveProtocolTest` (28 tools, slim catalog/prompt) and `RealtimeMetricsTest`.
  `:freeride:testDebugUnitTest` — **337 tests, 0 failures**; `:freeride:assembleDebug` and
  `:freeride:compileDebugAndroidTestKotlin` succeed.
- **On-device Tier-2 latency (2026-12-24, CPH2357, Gemini free key via `key_gemini_live`)**:
  opt-in instrumentation `DelegationDeviceLatencyTest` (`-e runLatencyTest true`) ran the real
  chain with `gemini-3.5-flash-lite`: math answer 1707 ms (correct), plan compare 1153 ms,
  check missing 1237 ms — all `ok`, including ~1.2–1.7 s cold first call. A warm probe answered
  in 633 ms. Initial probes on `gemini-3.8-flash` hit 503/timeouts and `gemini-4-hydrogen` /
  `gemini-3.6-flash` timed out at 12 s, so Tier-2's unsaved Gemini default is now
  `gemini-3.5-flash-lite` and the per-attempt/total caps were raised to 4.5 s / 6.0 s; explicit
  saved Gemini REST models are still respected.
- **Still not verified on device**: full Live voice session latency, UI disclosure layout,
  cancellation during a real barge-in. Safe-revert harness (Tier 0) is still only planned in
  `freeride-safe-revert-plan.md`.

## Verification performed in this environment

- `:freeride:testDebugUnitTest` — **89 tests, 0 failures** (new test suite, see BENCHMARKS).
- `:app:testDebugUnitTest` — **55 tests pass** (original module, no regressions).
- `:freeride:assembleDebug` — APK built (32,793,684 bytes; growth vs baseline is the ML Kit OCR
  native library — a deliberate tradeoff, see BENCHMARKS).
- `:freeride:lintDebug` — **0 errors, 29 warnings** (warnings are pre-existing style items:
  deprecated versions available, `Switch` widget, i18n literals in settings UI).
- `adb devices` — **no device attached**, so no on-device result is claimed anywhere below.

## Explicitly not verified (Blocked)

- Real Gemini Live session (needs device + API key): setup handshake, audio, native function
  calling round-trip, tool-call cancellation, disconnect/reconnect.
- On-device dispatch (clicks/gestures/typing/scroll/open-app), OCR accuracy, latency numbers.
- All 18 real-world scenarios (see BENCHMARKS matrix): 2 are Passed at JVM-unit level
  (invalid tool-call rejection, spoken-JSON isolation); the rest are Blocked/Not tested on device.

## Blockers / missing assets

- No Picovoice wake-word model (`hey_joyride_android.ppn`) or key in `app/src/main/assets/wake/` —
  wake word remains unavailable; push-to-talk/session start is unaffected.
- REST multi-action batches: actions after the first carry the pre-batch `screen_version` and are
  rejected as stale by design (the prompt instructs one fresh version per reply). Acceptable but
  worth watching on device.

## Main modified/added files

New engine (`freeride/.../agent/engine/`): `Models`, `UiTreeBuilder`, `AccessibilityTreeEngine`,
`ScreenChangeDetector`, `OcrEngine`, `AppProfiles`, `ActionModels`, `SafetyPolicy`, `ToolCatalog`,
`LiveProtocol`, `ProgressModels`, `TaskMemory`, `VerificationPolicy`, `AgentUi`, `ScreenRuntime`,
`Execution`, `LiveAudioPlayer`, `SessionEnv`, `DeviceController` (rewritten).
Rewritten integration: `GeminiLiveEngine`, `AgentEngine`, `AgentForeground`, `ScreenCapture`,
`AgentPrompt`, `Settings`, `MainActivity`, `skydive/SkydiveOverlays`, `SkydiveGesture`,
`SkydiveWindows`, `SkydiveEditor` (API guards), `res/xml/accessibility.xml`, `freeride/build.gradle.kts`
(ML Kit + JUnit/org.json test deps).
Tests (`freeride/src/test/...`): `UiTreeBuilderTest`, `ActionParserTest`, `SafetyPolicyTest`,
`LiveProtocolTest`, `TaskMemoryTest`, `VerificationAndDetectionTest`, `ModelsTest`, `AgentPromptTest`.
