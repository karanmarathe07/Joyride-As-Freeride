package inc.`fun`.joyride.agent.realtime

import android.os.SystemClock
import android.util.Log
import inc.`fun`.joyride.agent.AgentSettings
import inc.`fun`.joyride.agent.engine.ActionExecutor
import inc.`fun`.joyride.agent.engine.AgentAction
import inc.`fun`.joyride.agent.engine.AppResolution
import inc.`fun`.joyride.agent.engine.Expectation
import inc.`fun`.joyride.agent.engine.ExecutionOutcome
import inc.`fun`.joyride.agent.engine.OpenAppAction
import inc.`fun`.joyride.agent.engine.PolicyDecision
import inc.`fun`.joyride.agent.engine.PressKeyAction
import inc.`fun`.joyride.agent.engine.SafetyPolicy
import inc.`fun`.joyride.agent.engine.ScreenSnapshot
import inc.`fun`.joyride.agent.engine.ScreenState
import inc.`fun`.joyride.agent.engine.ScrollAction
import inc.`fun`.joyride.agent.engine.SessionEnv
import inc.`fun`.joyride.agent.engine.TapAction
import inc.`fun`.joyride.agent.engine.TypeTextAction
import inc.`fun`.joyride.agent.engine.UiElement
import inc.`fun`.joyride.agent.engine.VerificationPolicy
import inc.`fun`.joyride.agent.engine.actionName
import inc.`fun`.joyride.wake.WakeNames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Executes safe, deterministic commands locally from the streaming transcript while the user is
 * still speaking, and de-duplicates / cancels cloud tool calls that target the same intent.
 *
 * All device mutations are dispatched through the shared [ActionExecutor] under [toolMutex] so
 * they are serialized with Gemini Live tool calls and verified by the same event-driven policy.
 */
internal class IncrementalExecutor(
    private val env: SessionEnv,
    private val scope: CoroutineScope,
    private val toolMutex: Mutex,
    private val onStopRequested: () -> Unit,
    private val onVoiceStop: () -> Unit = {},
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
) {
    companion object {
        const val TAG = "JoyrideRT"
        private const val SEARCH_RETRY_MS = 6000L
        private const val LOCAL_STATE_WAIT_MS = 2500L
        private const val PENDING_REFRESH_GAP_MS = 250L
        private const val SCREEN_FRESH_MS = 1000L
        private const val RETRY_CHECK_GAP_MS = 90L
        private const val ALREADY_FOCUSED = "search field is already focused"
    }

    private sealed interface Resolution {
        data class Ready(
            val action: AgentAction,
            val keepPending: Boolean = false,
            val markOpened: Boolean = false,
        ) : Resolution
        data class Await(val markOpened: Boolean = false) : Resolution
        data class Skip(val reason: String) : Resolution
    }

    private class PendingRetry(
        val intent: LocalIntent,
        val fingerprint: String,
        val clause: String,
        val commitAt: Long,
        val deadline: Long,
        var openedSearch: Boolean,
        var lastCheckAt: Long = 0L,
        /** True while a fresh screen capture requested for this intent is still in flight. */
        var awaitFresh: Boolean = false,
    )

    private val selfPackages = setOf(env.context.packageName.lowercase())
    private val canonicalApp: (String) -> String = { raw ->
        when (val res = VerificationPolicy.resolveOpenApp(raw, env.installedApps, selfPackages)) {
            is AppResolution.Found -> res.packageName.lowercase()
            is AppResolution.Error -> LocalCommandParser.normalizeArg(raw)
        }
    }
    private val tracker = IncrementalIntentTracker(
        clock, canonicalApp,
        assistantName = { AgentSettings.assistantName(env.context) },
    )
    private val lock = Any()
    private val pendingRetries = ArrayList<PendingRetry>()
    private val refreshInFlight = AtomicBoolean(false)
    private var lastRefreshAt = 0L

    private fun enabled(): Boolean =
        !env.answerOnly &&
            RealtimeFlags.incrementalSpeech(env.context) &&
            RealtimeFlags.localFastPath(env.context)

    // ------------------------------------------------------------------ transcript hooks

    fun onPartial(fullText: String) {
        if (!enabled()) return
        handle(tracker.onPartial(fullText, clock()))
    }

    fun onFinal(fullText: String) {
        if (!enabled()) return
        handle(tracker.onFinal(fullText, clock()))
    }

    fun onTick() {
        if (!enabled()) return
        val now = clock()
        handle(tracker.tick(now))
        retryPending(now)
    }

    fun onTurnComplete() {
        if (!enabled()) return
        tracker.onTurnComplete(clock())
    }

    fun onInterrupted() {
        tracker.onInterrupted()
    }

    /** Local on-device stop: cancel queued local work and block late cloud calls. */
    fun onHardStop() {
        synchronized(lock) { pendingRetries.clear() }
        tracker.forceStop(clock())
        RealtimeMetrics.onStop()
        Log.i(TAG, "local VOICE STOP: cancelled queued work and blocked late cloud calls")
    }

    /** A new user command after a local stop allows fresh tool calls again. */
    fun clearStop() {
        tracker.clearStop()
    }

    // ------------------------------------------------------------------ cloud tool-call hooks

    /** Must be called inside the action lock before executing a Gemini tool call. */
    fun claim(action: AgentAction): ClaimDecision {
        if (!enabled()) return ClaimDecision.PROCEED
        val snapshot = env.runtime.current()?.snapshot
        val fp = ActionFingerprints.of(action, snapshot, canonicalApp) ?: return ClaimDecision.PROCEED
        return tracker.claim(fp, clock())
    }

    /** Marks that the cloud model is handling this action (cancels a matching local retry). */
    fun noteModelExecuted(action: AgentAction) {
        if (!enabled()) return
        val snapshot = env.runtime.current()?.snapshot
        val fp = ActionFingerprints.of(action, snapshot, canonicalApp) ?: return
        tracker.noteModelExecuted(fp, clock())
    }

    fun claimPayload(decision: ClaimDecision, action: AgentAction): JSONObject {
        val ok: Boolean
        val status: String
        val message: String
        when (decision) {
            ClaimDecision.DUPLICATE -> {
                ok = true; status = "already_done"
                message = "This action was already handled locally. Do not repeat it; check the current screen for the result."
            }
            ClaimDecision.SUPERSEDED -> {
                ok = false; status = "cancelled_by_user"
                message = "The user corrected or cancelled this instruction. Do not perform it; use the current screen and the user's latest words."
            }
            ClaimDecision.PAUSED -> {
                ok = false; status = "paused_by_user"
                message = "The user asked to wait. Do not perform device actions until they resume or give a new command."
            }
            ClaimDecision.BLOCKED -> {
                ok = false; status = "stopped_by_user"
                message = "The user said stop. Do not perform more device actions for this request."
            }
            ClaimDecision.PROCEED -> {
                ok = true; status = "ok"; message = ""
            }
        }
        val o = JSONObject().put("ok", ok).put("status", status).put("message", message).put("action", actionName(action))
        val state = env.runtime.current()
        if (state != null) {
            o.put(
                "screen",
                state.snapshot.briefJson(includeElements = true, maxElements = 24, appHints = state.profileHints),
            )
        }
        return o
    }

    // ------------------------------------------------------------------ tracker handling

    private fun handle(update: TrackerUpdate) {
        if (update.stop) {
            synchronized(lock) { pendingRetries.clear() }
            RealtimeMetrics.onStop()
            onStopRequested()
            val assistant = AgentSettings.assistantName(env.context)
            if (update.commits.any { it.intent.kind == LocalIntentKind.STOP && WakeNames.isStopUtterance(it.clause, assistant) }) {
                Log.i(TAG, "local STOP phrase: ending the task")
                onVoiceStop()
            }
            Log.i(TAG, "local STOP: cancelled pending work and interrupted current actions")
        } else if (update.paused) {
            synchronized(lock) { pendingRetries.clear() }
            onStopRequested()
            Log.i(TAG, "local WAIT: paused actions until resume or a new command")
        }
        if (update.resumed) Log.i(TAG, "local RESUME: actions allowed again")
        if (update.correction) Log.i(TAG, "correction detected; superseded=${update.superseded}")
        if (update.negated.isNotEmpty()) Log.i(TAG, "negated=${update.negated}")
        for (commit in update.commits) {
            val intent = commit.intent
            val stableMs = commit.committedAt - commit.firstSeenAt
            if (intent.kind.isControl) {
                Log.i(TAG, "commit ${intent.kind.wire} stable=${stableMs}ms")
                continue
            }
            if (!intent.isSafeToAutoExecute) {
                RealtimeMetrics.onLocalSkipped()
                Log.i(TAG, "skip sensitive/unavailable intent ${intent.kind.wire}")
                continue
            }
            RealtimeMetrics.onLocalCommit(commit)
            Log.i(TAG, "commit ${commit.fingerprint} stable=${stableMs}ms clause=\"${commit.clause.take(60)}\"")
            startLocal(commit)
        }
    }

    private fun startLocal(commit: CommitEvent) {
        val now = clock()
        val state = env.runtime.current()
        val snapshot = state?.snapshot
        val needsScreen = needsScreenState(commit.intent)
        if (snapshot == null || (needsScreen && stateIsStale(state, now))) {
            // Never drop a committed command just because the first screen snapshot has not been
            // captured yet (fresh session) or the cached tree predates recent UI changes: queue it
            // briefly and refresh the accessibility tree locally, without waiting for Gemini.
            val deadline = now + if (needsScreen) SEARCH_RETRY_MS else LOCAL_STATE_WAIT_MS
            val why = if (snapshot == null) "no screen snapshot yet" else "screen changed since last snapshot"
            queuePending(commit, deadline, opened = false, awaitFresh = true, reason = why)
            requestRefresh("local")
            return
        }
        val deadline = now + SEARCH_RETRY_MS
        when (val r = resolve(commit.intent, snapshot, now, deadline, openedSearch = false)) {
            is Resolution.Ready -> {
                if (!safetyAllows(r.action, snapshot)) {
                    skip(commit.fingerprint, "safety policy requires model/confirmation")
                    return
                }
                if (r.keepPending) queuePending(commit, deadline, r.markOpened)
                dispatchStep(
                    intent = commit.intent,
                    fingerprint = commit.fingerprint,
                    clause = commit.clause,
                    commitAt = commit.committedAt,
                    action = r.action,
                    recordAs = if (r.keepPending) null else commit.fingerprint,
                )
            }
            is Resolution.Await -> queuePending(commit, deadline, r.markOpened)
            is Resolution.Skip -> {
                if (r.reason == ALREADY_FOCUSED) {
                    tracker.noteLocalExecuted(commit.fingerprint, now)
                    Log.i(TAG, "local ${commit.fingerprint}: already satisfied (${r.reason})")
                } else {
                    skip(commit.fingerprint, r.reason)
                }
            }
        }
    }

    private fun skip(fingerprint: String, reason: String) {
        RealtimeMetrics.onLocalSkipped()
        Log.i(TAG, "skip $fingerprint: $reason")
    }

    private fun queuePending(
        commit: CommitEvent,
        deadline: Long,
        opened: Boolean,
        awaitFresh: Boolean = false,
        reason: String = "",
    ) {
        synchronized(lock) {
            pendingRetries.removeAll { p ->
                p.fingerprint == commit.fingerprint ||
                    (p.intent.kind == LocalIntentKind.SEARCH_FOR && commit.intent.kind == LocalIntentKind.SEARCH_FOR)
            }
            pendingRetries += PendingRetry(
                intent = commit.intent,
                fingerprint = commit.fingerprint,
                clause = commit.clause,
                commitAt = commit.committedAt,
                deadline = deadline,
                openedSearch = opened,
                awaitFresh = awaitFresh,
            )
        }
        Log.i(
            TAG,
            "pending ${commit.fingerprint}: waiting up to ${deadline - clock()}ms" +
                (if (reason.isNotEmpty()) " ($reason)" else ""),
        )
    }

    private fun removePending(p: PendingRetry) {
        synchronized(lock) { pendingRetries.remove(p) }
    }

    private fun retryPending(now: Long) {
        val snapshot = env.runtime.current()?.snapshot
        if (snapshot == null) {
            maybeRefreshPending(now)
            return
        }
        val list = synchronized(lock) { pendingRetries.toList() }
        for (p in list) {
            if (tracker.isStopBlocked || tracker.isPaused || tracker.isSuperseded(p.fingerprint, now) ||
                tracker.alreadyHandled(p.fingerprint, now)
            ) {
                removePending(p)
                continue
            }
            if (now > p.deadline) {
                removePending(p)
                val reason = if (p.intent.kind == LocalIntentKind.SEARCH_FOR || p.intent.kind == LocalIntentKind.OPEN_SEARCH) {
                    "timed out waiting for search UI"
                } else {
                    "timed out waiting for screen state"
                }
                skip(p.fingerprint, reason)
                continue
            }
            if (p.awaitFresh) {
                if (refreshInFlight.get()) continue
                p.awaitFresh = false
            }
            if (now - p.lastCheckAt < RETRY_CHECK_GAP_MS) continue
            p.lastCheckAt = now
            when (val r = resolve(p.intent, snapshot, now, p.deadline, p.openedSearch)) {
                is Resolution.Ready -> {
                    if (!safetyAllows(r.action, snapshot)) {
                        removePending(p)
                        skip(p.fingerprint, "safety policy requires model/confirmation")
                        continue
                    }
                    if (r.keepPending) p.openedSearch = true else removePending(p)
                    dispatchStep(
                        intent = p.intent,
                        fingerprint = p.fingerprint,
                        clause = p.clause,
                        commitAt = p.commitAt,
                        action = r.action,
                        recordAs = if (r.keepPending) null else p.fingerprint,
                    )
                }
                is Resolution.Await -> {
                    if (r.markOpened) p.openedSearch = true
                }
                is Resolution.Skip -> {
                    removePending(p)
                    skip(p.fingerprint, r.reason)
                }
            }
        }
        maybeRefreshPending(now)
    }

    private fun needsScreenState(intent: LocalIntent): Boolean = when (intent.kind) {
        LocalIntentKind.OPEN_SEARCH, LocalIntentKind.SEARCH_FOR,
        LocalIntentKind.TAP_LABEL, LocalIntentKind.CLOSE_KEYBOARD -> true
        else -> false
    }

    private fun stateIsStale(state: ScreenState?, now: Long): Boolean {
        if (state == null) return true
        if (now - state.capturedAtUptime > SCREEN_FRESH_MS) return true
        return state.eventCount != env.runtime.eventCount()
    }

    /**
     * Refreshes the accessibility snapshot locally (no OCR, no cloud) while a local command waits
     * for the right screen state, at most every [PENDING_REFRESH_GAP_MS] and only when UI events
     * happened since the last capture. This keeps cache invalidation event-driven.
     */
    private fun maybeRefreshPending(now: Long) {
        val hasPending = synchronized(lock) { pendingRetries.isNotEmpty() }
        if (!hasPending || refreshInFlight.get()) return
        if (now - lastRefreshAt < PENDING_REFRESH_GAP_MS) return
        val state = env.runtime.current()
        if (state != null && state.eventCount == env.runtime.eventCount()) return
        requestRefresh("pending")
    }

    private fun requestRefresh(reason: String) {
        if (!refreshInFlight.compareAndSet(false, true)) return
        lastRefreshAt = clock()
        scope.launch {
            try {
                env.runtime.capture(includeOcr = false, reason = reason)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "local screen refresh failed: ${e.javaClass.simpleName}")
            } finally {
                refreshInFlight.set(false)
            }
        }
    }

    // ------------------------------------------------------------------ resolution

    private fun resolve(
        intent: LocalIntent,
        snapshot: ScreenSnapshot,
        now: Long,
        deadline: Long,
        openedSearch: Boolean,
    ): Resolution = when (intent.kind) {
        LocalIntentKind.OPEN_APP -> when (val res = VerificationPolicy.resolveOpenApp(intent.argument, env.installedApps, selfPackages)) {
            is AppResolution.Error -> Resolution.Skip(res.message)
            is AppResolution.Found -> Resolution.Ready(OpenAppAction(res.label))
        }
        LocalIntentKind.BACK -> Resolution.Ready(PressKeyAction("back"))
        LocalIntentKind.HOME -> Resolution.Ready(PressKeyAction("home"))
        LocalIntentKind.SCROLL_UP -> Resolution.Ready(ScrollAction("up"))
        LocalIntentKind.SCROLL_DOWN -> Resolution.Ready(ScrollAction("down"))
        LocalIntentKind.PRESS_KEY -> Resolution.Ready(PressKeyAction(intent.argument))
        LocalIntentKind.CLOSE_KEYBOARD ->
            if (snapshot.keyboardVisible) Resolution.Ready(PressKeyAction("back"))
            else Resolution.Skip("keyboard is not open")
        LocalIntentKind.TAP_LABEL -> {
            val target = resolveTapLabel(snapshot, intent.argument)
            if (target != null) {
                Resolution.Ready(
                    TapAction(elementId = target.id, screenVersion = snapshot.version, expect = Expectation.CHANGE),
                )
            } else {
                Resolution.Skip("no unique clickable \"${intent.argument.take(24)}\" on screen")
            }
        }
        LocalIntentKind.OPEN_SEARCH -> {
            if (searchField(snapshot) != null) {
                Resolution.Skip(ALREADY_FOCUSED)
            } else {
                val control = searchControl(snapshot)
                val speculative = RealtimeFlags.speculativePreparation(env.context)
                when {
                    control != null && speculative -> Resolution.Ready(
                        TapAction(elementId = control.id, screenVersion = snapshot.version, expect = Expectation.FOCUS),
                        markOpened = true,
                    )
                    control != null -> Resolution.Skip("speculative preparation is disabled")
                    now < deadline -> Resolution.Await()
                    else -> Resolution.Skip("no search control on screen")
                }
            }
        }
        LocalIntentKind.SEARCH_FOR -> {
            val field = searchField(snapshot)
            if (field != null) {
                Resolution.Ready(
                    TypeTextAction(
                        text = intent.argument,
                        elementId = field.id,
                        replace = true,
                        screenVersion = snapshot.version,
                    ),
                )
            } else {
                val control = searchControl(snapshot)
                val speculative = RealtimeFlags.speculativePreparation(env.context)
                when {
                    control != null && !openedSearch && speculative -> Resolution.Ready(
                        TapAction(elementId = control.id, screenVersion = snapshot.version, expect = Expectation.FOCUS),
                        keepPending = true,
                        markOpened = true,
                    )
                    now < deadline -> Resolution.Await()
                    else -> Resolution.Skip("no focused search field")
                }
            }
        }
        else -> Resolution.Skip("not a local action")
    }

    private fun searchField(snapshot: ScreenSnapshot): UiElement? {
        val focused = snapshot.element(snapshot.focusedEditableId)
            ?: snapshot.element(snapshot.focusedElementId)?.takeIf { it.editable }
        return focused?.takeIf { isSearchField(it) }
    }

    private fun isSearchField(el: UiElement): Boolean {
        if (!el.editable || el.sensitive) return false
        val hay = (el.label + " " + el.hint + " " + el.resourceShort + " " + el.description).lowercase()
        return hay.contains("search") || hay.contains("query") || hay.contains("find")
    }

    private fun searchControl(snapshot: ScreenSnapshot): UiElement? {
        val candidates = snapshot.elements.filter { e ->
            if (!e.clickable || !e.enabled || e.bounds.isEmpty) return@filter false
            val label = e.label.trim().lowercase()
            if (label.isEmpty() || label.length > 40) return@filter false
            label == "search" || label == "search…" || label == "search..." || label.startsWith("search ")
        }.distinctBy { it.id }
        return if (candidates.size == 1) candidates.first() else null
    }

    private fun resolveTapLabel(snapshot: ScreenSnapshot, label: String): UiElement? {
        val wanted = LocalCommandParser.normalizeArg(label)
        if (wanted.isEmpty()) return null
        val matches = snapshot.elements.filter { e ->
            if (!e.enabled || e.bounds.isEmpty || !(e.clickable || e.longClickable)) return@filter false
            val values = listOf(e.label, e.text, e.description, e.hint)
                .map { LocalCommandParser.normalizeArg(it) }
                .filter { it.isNotEmpty() }
            values.any { it == wanted || it == "$wanted button" || it == "$wanted tab" || it == "$wanted icon" }
        }.distinctBy { it.id }
        return if (matches.size == 1) matches.first() else null
    }

    private fun safetyAllows(action: AgentAction, snapshot: ScreenSnapshot): Boolean {
        val decision = SafetyPolicy.classify(
            action = action,
            snapshot = snapshot,
            packageName = snapshot.packageName,
            appLabel = snapshot.appLabel,
            answerOnly = env.answerOnly,
        )
        return decision is PolicyDecision.Allow
    }

    // ------------------------------------------------------------------ dispatch

    private fun dispatchStep(
        intent: LocalIntent,
        fingerprint: String,
        clause: String,
        commitAt: Long,
        action: AgentAction,
        recordAs: String?,
    ) {
        if (recordAs != null) tracker.noteLocalStarted(recordAs, clock())
        scope.launch {
            val result: ExecutionOutcome? = try {
                toolMutex.withLock {
                    val now = clock()
                    val cancelled = recordAs != null && (
                        tracker.isSuperseded(recordAs, now) || tracker.isStopBlocked || tracker.isPaused ||
                            tracker.modelHandled(recordAs, now)
                        )
                    if (cancelled) {
                        tracker.noteLocalFailed(recordAs)
                        RealtimeMetrics.onLocalSkipped()
                        Log.i(TAG, "local $recordAs skipped before dispatch (cancelled or handled by model)")
                        null
                    } else {
                        val dispatchAt = clock()
                        RealtimeMetrics.onLocalDispatch(dispatchAt - commitAt)
                        Log.i(
                            TAG,
                            "dispatch local ${intent.kind.wire}" +
                                (if (intent.argument.isNotBlank()) ":" + intent.argument.take(24) else "") +
                                " clause=\"${clause.take(48)}\" commit→dispatch=${dispatchAt - commitAt}ms",
                        )
                        env.executor.execute(action, countToolCall = false)
                    }
                }
            } catch (e: CancellationException) {
                if (recordAs != null) tracker.noteLocalFailed(recordAs)
                throw e
            } catch (e: Exception) {
                if (recordAs != null) tracker.noteLocalFailed(recordAs)
                Log.w(TAG, "local dispatch error: ${e.javaClass.simpleName}")
                null
            }
            if (result == null) return@launch
            val doneAt = clock()
            val ok = result.result.success
            if (recordAs != null) {
                if (ok) tracker.noteLocalExecuted(recordAs, doneAt) else tracker.noteLocalFailed(recordAs)
            }
            RealtimeMetrics.onLocalResult(doneAt - commitAt, result.result.verified)
            Log.i(
                TAG,
                "local result ${intent.kind.wire} ok=$ok verified=${result.result.verified} " +
                    "status=${result.result.status} total=${doneAt - commitAt}ms",
            )
        }
    }
}
