# Joyride Free — Realtime Engine Architecture

## Layers

```
Tier 0 local fast path (IncrementalExecutor + FreeQuotaGovernor)   Tier 1 Gemini Live WS (voice/tools)
        │ safe clauses executed while speaking, toolMutex                    │ speech/transcripts/tools
        ▼                                                                    ▼
GeminiLiveEngine / AgentEngine  ──►  SessionEnv { runtime, executor, memory, ui, interruption }
        │                                                                    
        ├─ Tier 2 ReasoningDelegator ──► free REST chain: Gemini REST → Groq → OpenRouter (:free)
        │    delegate_reasoning tool, text-only (redacted promptText + notes), outside toolMutex,
        │    bounded ~5.5 s, cancellable on barge-in / stop / toolCallCancellation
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

- First message is `setup` with `tools.functionDeclarations` (28 tools, including
  `delegate_reasoning`), `responseModalities: ["AUDIO"]` (Live models reject TEXT),
  input/output audio transcription enabled, `contextWindowCompression.slidingWindow`.
- Server `toolCall.functionCalls[{id,name,args}]` → local execution (serialized under a mutex) →
  `toolResponse.functionResponses[{id,name,response}]` with the **same id**. Calls listed in
  `toolCallCancellation.ids` receive no response. Spoken text/transcripts are **never** executed.
  `delegate_reasoning` is the exception to the mutex: it runs outside `toolMutex` so the local
  fast path and other tool calls stay responsive while the Tier-2 helper answers.
- Free-tier Live models (`gemini-4-live`, `gemini-live-1`, `gemini-live-duplex-1`, or any name
  containing `:free`) automatically use a slim system prompt (`liveSystemPrompt(..., slim=true)`)
  and a compact tool catalog (`ToolCatalog.functionDeclarations(slim=true)`): the same names,
  types, `required` lists, enums and bounds, but top-level descriptions reduced to one sentence
  and nested property descriptions dropped to conserve TPM.
- Audio: mic PCM 16 kHz up, model PCM 24 kHz down (`LiveAudioPlayer`, barge-in flush on
  `interrupted`). Video: adaptive JPEG — ≥280 ms between frames on changing screens, 1 s refresh
  when static, 120 ms kick after each tool response.
- Session lifecycle: 180 s cap, finish detection (turn-complete + playback idle / 1.8 s idle /
  8 s hard bound), 2.5 s hard stop after a budget status (remaining calls answered with
  `budget_exhausted`), setup timeout 20 s, close-code mapping (1007 setup/policy, 1008 idle).

## Tier 2 — async delegated free reasoner (`agent/delegation`)

Goal: keep the voice loop on the free Gemini Live tier while offloading hard reasoning,
planning, arithmetic, checking and summarising to a text-only free REST model; never block the
local fast path and never let the helper touch the phone.

- **Planner (`DelegationPlanner`)**: builds the fallback chain `Gemini REST → Groq → OpenRouter`
  from saved keys only; a preferred provider (settings: auto/gemini/groq/openrouter) moves first
  while the rest remain fallbacks. Tier-2 resolves explicitly saved models only, so unsaved
  providers use the low-latency defaults (`gemini-3.5-flash-lite`, `qwen/qwen3.8-27b`,
  `google/gemma-4-31b-it:free`); live-only Gemini model names are replaced with the REST default;
  OpenRouter auto-router and non-`:free` models are replaced with the pinned `:free` default; a
  blank Gemini REST key falls back to the shared Gemini Live key. `gemini-3.5-flash-lite` was
  chosen for Tier 2 after on-device probes showed it answering in ~0.6–1.7 s while
  `gemini-3.8-flash` repeatedly hit HTTP 503/timeouts under free-tier load.
- **Quota governor (`FreeQuotaGovernor`)**: pure Kotlin with injectable clock. Sliding 60 s
  windows for RPM and TPM (Groq 10 RPM / 100 RPD / 8K TPM), fixed UTC-day buckets for RPD,
  per-provider cooldown after a 429 `Retry-After` (parsed by `ModelClient`) or auth/misconfig/
  server error. Process-wide via `DelegationRuntime.governor`.
- **Prompt (`DelegationPrompt`)**: slim system prompt + capped user prompt (`task` ≤ 1200 chars,
  `context`/notes ≤ 900, redacted screen text ≤ 4200, objective ≤ 300) and `max_tokens` 600, so a
  request stays around 2.5K tokens including output — inside Groq's 8K TPM window.
- **Delegator (`ReasoningDelegator`)**: runs each attempt on `Dispatchers.IO` with a per-attempt
  cap (4.5 s) and total deadline (6.0 s); skips/penalises providers on quota, 429, auth,
  misconfig, timeout or empty reply and falls through the chain. Returns advice text only in a
  JSON tool payload (`ok, status, answer, mode, provider, model, elapsedMs, note`). Total failure
  returns `ok=false` with `timeout` / `quota_exhausted` / `unavailable`, and the Live model
  continues itself. Barge-in, local voice stop or `toolCallCancellation` for the active
  delegation cancels the HTTP call and returns `cancelled_by_user`; cancellation always wins over
  a late reply.
- **Privacy**: no images are sent to Tier 2. Screen context is `ScreenSnapshot.promptText` after
  `PrivacyMasker.redactLocalValues` and honouring `PrivacyMasker.plan` (withheld frames yield no
  screen text). Memory context is `TaskMemory.contextSummary` (already secret-free). Free-tier
  content-use is disclosed on the Model and Privacy settings pages.
- **Settings**: `AgentSettings.delegationEnabled` (default on) + `delegationProvider` (default
  auto), also gated by the `RealtimeFlags.two_tier_delegation` debug flag.
- **Metrics**: `RealtimeMetrics` tracks delegation calls/ok/cancelled and p50/p95 latency, shown
  in `summaryLine()` and the overlay line (`helper ok/calls`).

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
