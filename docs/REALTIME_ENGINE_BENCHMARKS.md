# Joyride Free — Realtime Engine Benchmarks & Verification

Measured in this environment (Windows, Gradle 9.6.1 / AGP 9.4.1 / Kotlin 2.3.10) on 2026-12-20.
**No Android device was attached** (`adb devices` empty), so every on-device figure below is
explicitly marked Not tested/Blocked. Nothing simulated is reported as a real-device result.

## Measured results (this run)

| Check | Command | Result |
|---|---|---|
| New JVM unit tests | `:freeride:testDebugUnitTest` | **89 tests, 0 failures, 0 errors** (suites: UiTreeBuilder 11, ActionParser 12, LiveProtocol 10, Models 9, SafetyPolicy 14, TaskMemory 14, VerificationAndDetection 14, AgentPrompt 5); pure test-execution time ≈0.39 s total |
| Original app regression | `:app:testDebugUnitTest` | **55 tests pass** |
| Debug APK | `:freeride:assembleDebug` | Built: `freeride/build/outputs/apk/debug/freeride-debug.apk`, **32,793,684 bytes**, 2026-12-20 21:55 |
| Lint | `:freeride:lintDebug` | **0 errors, 29 warnings** (pre-existing style: newer deps available, framework `Switch`, hardcoded settings strings, KTX suggestions) |
| Combined gate | test + assemble + lint + app tests | BUILD SUCCESSFUL in 41 s (wall, mostly incremental) |
| Baseline APK (before this work) | — | 10,111,293 bytes → +22.7 MB from ML Kit OCR native library (`.so` cannot be stripped; see tradeoff below) |

## Previous vs new vs measured

| Area | Previous | New | Measured improvement | Verification |
|---|---|---|---|---|
| Screen understanding | Screenshot + ad-hoc JSON text | Structured accessibility snapshot (ids scoped to `screenVersion`), focused element, keyboard/dialog state, app profile hints, optional OCR lines | Deterministic element addressing; redaction of sensitive values | JVM: UiTreeBuilder/Models tests pass. Device accuracy: Not tested |
| Action addressing | Raw coordinates in JSON | Element id + version (stale rejected), coordinate fallback only for OCR/visual targets | Wrong-widget taps after UI changes are rejected instead of misfiring | JVM: parser tests pass; executor stale path code-reviewed, device Not tested |
| Action verification | Fixed per-action delays | Event-driven `awaitTick` + `VerificationPolicy` expectations + frame fingerprint | Waits return on actual change; no fixed sleep per action | JVM: policy/detector tests pass. Latency on device: Not measured |
| Gemini Live | *(REST-style JSON in speech, per audit)* | Native function calling, AUDIO-only replies, transcripts, tool-call cancellation, barge-in | Actions no longer depend on parsing spoken output | JVM: LiveProtocol/ToolCatalog tests pass. Real session: Blocked (no device/key) |
| Safety | None systematic | Block sensitive typing/answer-only; confirm destructive/payment/send/security/install/permissions/private-info | — | JVM: SafetyPolicy 14 tests pass |
| Runaway protection | Fixed startup timer / step caps | TaskBudget (time/calls/mutations/recoveries/failures/same-action), loop detection | Bounded, resumable-by-model failures with fresh snapshots | JVM: TaskMemory 14 tests pass |
| Progress UI | Phase text | Plan checklist + metrics (steps, last latency, verified) via `StateFlow`, overlay + settings card | Visible plan/verdict per action | JVM: progress formatting tests pass. On-screen visuals: Not tested |
| Typing (Android 11) | API-33 IME calls (would crash) | Version-guarded; node `ACTION_SET_TEXT` fallback on API 30–32 | Lint: 24 NewApi errors → 0; crash path removed | Lint clean; on-device typing: Not tested |
| Tests | `:freeride` 0 tests | 89 JVM tests | Regression net for all pure logic | Measured (above) |
| APK size | 10.1 MB | 32.8 MB | **Regression** (+22.7 MB ML Kit native OCR) | Measured; consider Play asset delivery / on-demand module if size matters |
| Latency (ms) | Not measured | Not measured | **No claim** — no device | Blocked |

## Real-world scenario matrix (spec §18)

Status is for the **on-device** scenario. "Unit evidence" is JVM-only and is never presented as a
device pass.

| # | Scenario | Device status | Unit evidence |
|---|---|---|---|
| 1 | Settings → locate Display | Blocked (no device) | Open-app resolution + profiles tested |
| 2 | Calculator 125×48 = 6000 | Blocked | Generic profile + element taps tested (logic only) |
| 3 | Chrome search "Android development" | Blocked | Browser profile/OCR fallback logic tested |
| 4 | YouTube search "Kotlin tutorials" | Blocked | Media profile tested (logic only) |
| 5 | WhatsApp draft to "Rahul", do not send | Blocked | Send-confirmation + Enter-to-send confirm tested (14 SafetyPolicy tests) |
| 6 | Element below fold via scroll | Blocked | Scroll parsing/dispatch logic tested |
| 7 | Keyboard covering target button | Blocked | Focus-by-identity + keyboard expectation tested (logic) |
| 8 | Nonexistent element, no loop | Blocked | Loop/budget caps tested (TaskMemory) |
| 9 | Interrupt mid-plan | Blocked | Interruption counters/epochs tested (logic) |
| 10 | Live disconnect/reconnect | Blocked (no device, no API key) | Close/error mapping code-reviewed; protocol builders tested |
| 11 | Rotation during execution | Blocked | Capture-size logic exists in original app tests |
| 12 | Duplicate contact names | Blocked | Ambiguous app resolution tested; contact picking is model-side |
| 13 | Invalid tool call rejected | **Passed (JVM)** | ActionParserTest: unknown tool, malformed id/version/coords/keys all Error; LiveProtocol skips blank-name calls. Device dispatch of the same rejection: Not tested |
| 14 | Stale coordinates rejected after change | Blocked | Version-required parsing + stale counting tested; executor rejection not device-exercised |
| 15 | Spoken JSON / conversation triggers no actions | **Passed (JVM/protocol)** | Only `toolCall.functionCalls` are dispatched; transcripts are display/objective only (LiveProtocolTest + GeminiLiveEngine code path). Live device session: Not tested |
| 16 | Uncertain outcome not auto-duplicated | Blocked | Loop detection + unverified-result handling tested (logic) |
| 17 | Unfamiliar app, no profile | Blocked | Generic-profile categorization tested |
| 18 | Multi-step plan, locally verified actions | Blocked | Plan/budget/verification logic tested (TaskMemory + VerificationPolicy) |

## Remaining limitations

1. **No real-device verification at all** — gesture coordinates, a11y quirks per OEM, IME behavior,
   OCR quality, Live audio/video latency, and overlay rendering are unproven.
2. **API 30–32 typing**: node `ACTION_SET_TEXT` only; keyboard-only editors and IME editor actions
   (search/done/next) need API 33+. Some editor apps may reject `SET_TEXT`.
3. **APK size** grew 10.1 MB → 32.8 MB (ML Kit). Acceptable for sideload; reconsider for distribution.
4. **REST batch staleness**: extra actions in one REST reply are rejected as stale (by design);
   models must act one version per reply.
5. **Wake word unavailable** — no Porcupine model/key assets in tree.
6. **Element ids renumber** when the tree changes (by design); the model must use the freshest
   snapshot in every tool response. Focus matching mitigates typing specifically.
7. Lint warnings (29) remain — mostly cosmetic/i18n in the settings screen.

## Physical-device test instructions

1. Build/install: `.\gradlew.bat :freeride:installDebug` (device attached) or copy
   `freeride\build\outputs\apk\debug\freeride-debug.apk` to the phone and sideload.
2. Enable **Joyride Free** under Settings → Accessibility → Installed apps (service:
   `inc.fun.joyride.free.debug/.skydive.SkydiveWindows`).
3. Grant microphone + notifications; allow display-over-other-apps if prompted; start a session so
   the screen-capture consent appears and accept it.
4. In Joyride Free settings paste a Google AI Studio API key, choose **Google Gemini Live**
   (`gemini-3.1-flash-live-preview`), and run scenarios 1–18 above via voice.
5. For timing: watch the progress card (last-step latency + verified ✓/✕), and cross-check with
   `adb logcat` — do not treat the overlay numbers alone as proof of correctness; verify the
   target app's end state (e.g. draft present but **not sent** in scenario 5, calculator shows 6000
   in scenario 2) before marking Passed.
