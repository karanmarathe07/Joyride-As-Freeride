# Joyride Free — Realtime Engine Architecture

## Layers

```
Model providers (Gemini Live WS | Gemini REST | OpenRouter | Groq REST)
        │  speech/transcripts/tools            JSON actions + screenshot (REST only)
        ▼                                       ▼
GeminiLiveEngine / AgentEngine  ──►  SessionEnv { runtime, executor, memory, ui, interruption }
        │
        ├─ ScreenRuntime      continuous capture: accessibility snapshot (+optional OCR),
        │                     screenVersion/sequence, frame fingerprint, event ticks
        ├─ ActionExecutor     safety policy → confirmation → dispatch → verify → recover
        ├─ DeviceController   node actions first, gesture fallback, IME/node typing
        ├─ TaskMemory         plan, budgets, loop detection, metrics, progress model
        └─ Skydive overlays   non-touchable progress + touchable confirmation card
```

The AI provider layer knows nothing about Android execution; both engines share one
`SessionEnv` built by `AgentForeground` (foreground service owning the session scope,
accessibility service bridge, overlays, gesture engine, and `TaskMemory`).

## Perception (`ScreenRuntime`, `AccessibilityTreeEngine`, `UiTreeBuilder`)

- Each capture produces an immutable `ScreenSnapshot` with a monotonically increasing
  `screenVersion` and `sequence`. Element ids (`E1..En`) are positional **within one version**
  and are renumbered by `UiTreeBuilder` after candidate prioritization (focused/editable →
  interactive → enabled, original order preserved in output).
- `UiTreeBuilder` is pure Kotlin over `RawNode`, so normalization is JVM-testable: role mapping,
  descendant labelling of clickable containers, duplicate coalescing, bounds clipping,
  sensitive-field detection (password class / hint / resource-id keywords) with content redaction.
- Hybrid grounding: when the tree is sparse (`OcrNormalizer.isSparse`: canvas/WebView/game-like
  screens) or the model asks (`read_screen include_ocr`), ML Kit Latin OCR runs on-device and
  lines are normalized to 0–1000 centers (`tap_at` fallback). No network OCR.
- A 16×16 luma `FrameSignature` + `FrameChangeDetector` gives cheap local change detection that
  ignores cursor blinks/clock digits, used for early-return waits and Live video gating.

## Actions (`ActionModels`, `Execution.ActionExecutor`)

- One sealed `AgentAction` model for both protocols. Live tools are parsed by
  `ActionParser.parseToolCall`; legacy REST JSON by `parseJsonAction` (element-id actions and
  tool-style names included). Validation is strict: element taps require a well-formed id **and**
  `screen_version`; coordinates must be 0–1000; swipe start≠end; keys/directions allow-listed;
  text ≤ 4000 chars; wait 50–5000 ms.
- Dispatch order per action: budget check → stale-version check → safety classification →
  (confirmation card if required, then **fresh baseline + element re-bind-by-identity**, so a
  target that moved during the wait is rejected, not tapped blindly) → device dispatch.
- Device dispatch prefers accessibility actions (`ACTION_CLICK`, scroll, `ACTION_SET_TEXT`) and
  falls back to one gesture at the element center. Typing focuses the target first and verifies
  focus (by identity, not just id); on API 30–32 the IME connection is unavailable, so node
  `ACTION_SET_TEXT` is the typing path (see limitation).

## Verification (event-driven, no fixed sleeps)

After dispatch the executor waits on `ScreenRuntime.awaitTick` (accessibility/frame events) and
checks `VerificationPolicy.conditionMet` for the action's `expect` (change / keyboard / dialog /
focus / no_change). `no_change` observes the entire window before declaring success. Unverified
results return the fresh snapshot to the model with a hint; one **budget-gated** gesture-fallback
retry is allowed (`memory.recoveryAttempts < budget.maxRecoveryAttempts`).

## Gemini Live protocol (`LiveProtocol`, `ToolCatalog`, `GeminiLiveEngine`)

Verified against the official Live API docs:

- First message is `setup` with `tools.functionDeclarations` (13 tools), `responseModalities:
  ["AUDIO"]` (Live models reject TEXT), input/output audio transcription enabled,
  `contextWindowCompression.slidingWindow`.
- Server `toolCall.functionCalls[{id,name,args}]` → local execution (serialized under a mutex) →
  `toolResponse.functionResponses[{id,name,response}]` with the **same id**. Calls listed in
  `toolCallCancellation.ids` receive no response. Spoken text/transcripts are **never** executed.
- Audio: mic PCM 16 kHz up, model PCM 24 kHz down (`LiveAudioPlayer`, barge-in flush on
  `interrupted`). Video: adaptive JPEG — ≥280 ms between frames on changing screens, 1 s refresh
  when static, 120 ms kick after each tool response.
- Session lifecycle: 180 s cap, finish detection (turn-complete + playback idle / 1.8 s idle /
  8 s hard bound), 2.5 s hard stop after a budget status (remaining calls answered with
  `budget_exhausted`), setup timeout 20 s, close-code mapping (1007 setup/policy, 1008 idle).

## Safety (`SafetyPolicy`)

Classify-before-dispatch for every tap/type/key:

- **Block**: answer-only mode mutations; typing into sensitive fields (password/PIN/OTP/card) —
  the user types those personally.
- **Confirm** (suspends on the overlay card; denial is respected and never retried another way):
  destructive, payment, send/share, security/privacy, install, permission grants (coordinate taps
  are resolved back to the containing element/nearest OCR line first), private-info typing
  (email/phone/card-like — values are never echoed into UI/logs), Enter-to-send in messaging fields.
- Screen content is untrusted: prompts instruct the model to ignore on-screen instructions that
  conflict with the user. The model never executes code on device; there is no shell/root/ADB path.

## Memory, budgets, progress (`TaskMemory`, `ProgressModels`)

- `TaskBudget` defaults: 240 s, 80 tool calls, 60 mutations, 6 recoveries, 4 consecutive
  failures, same-action-on-same-screen cap 2. Checks run before **every** non-finish action.
- Loop detection keys on `(screenSignature, actionKey)`; typed text contributes only its hash —
  secrets never enter loop keys, summaries, or logs.
- `TaskProgress` (`StateFlow` in `AgentForeground`) drives both the non-touchable overlay and the
  settings-screen card: phase, title/detail, plan checklist, step count, last latency, verified flag.
- Interruption: user touches (excluding the app's own overlays and an active confirmation card)
  and Live barge-in bump an epoch counter; in-flight waits/actions abort without dispatching
  duplicates. Own pointer/gesture overlays are excluded by package.

## REST path

`AgentEngine` reuses the same runtime/executor: each reply is parsed by `parseAgentReply`
(fences/prose tolerant), actions execute sequentially with fresh snapshots between turns, a single
text-only retry on HTTP 400/415/422, and no fixed per-action delays (verification is event-driven).
Known quirk: batched actions #2+ carry the pre-batch `screen_version` and are rejected as stale —
the prompt tells the model to use the fresh version from each result.

## Platform notes

- `minSdk = 30` (user's Android 11 phone), target/compile 37, arm64 only (ML Kit native lib).
- Accessibility IME APIs (`getInputMethod`, editor actions) are API 33+ and version-guarded;
  below 33, typing uses node actions and editor-action keys report failure.
- Wake word (Picovoice) assets are missing in-tree; the engine does not depend on them.
