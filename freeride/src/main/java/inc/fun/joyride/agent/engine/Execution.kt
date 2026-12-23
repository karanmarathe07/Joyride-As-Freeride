package inc.`fun`.joyride.agent.engine

import android.os.SystemClock
import inc.`fun`.joyride.draw.AutoAnnotationGate
import inc.`fun`.joyride.draw.DrawingPlan
import inc.`fun`.joyride.draw.DrawingRequest
import inc.`fun`.joyride.draw.DrawingResult
import inc.`fun`.joyride.draw.NormalizedRect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Result of one tool/action together with the freshest observed screen state. */
data class ExecutionOutcome(
    val result: ActionResult,
    val state: ScreenState,
) {
    /** JSON returned as the Gemini Live function response (also useful for diagnostics/tests). */
    fun toolPayload(maxElements: Int = 24): JSONObject {
        val o = JSONObject()
            .put("ok", result.success)
            .put("status", result.status)
            .put("action", result.action)
        if (result.message.isNotBlank()) o.put("message", result.message.take(400))
        if (result.hint.isNotBlank()) o.put("hint", result.hint.take(280))
        o.put("verified", result.verified)
        if (result.screenChanged) o.put("screenChanged", true)
        if (result.stale) o.put("stale", true)
        if (result.interrupted) o.put("interrupted", true)
        if (result.finish) o.put("finished", true)
        if (result.failure) o.put("stop", true)
        o.put("elapsedMs", result.durationMs)
        if (result.verifyMs > 0) o.put("verifyMs", result.verifyMs)
        if (result.recoveryAttempts > 0) o.put("recoveryAttempts", result.recoveryAttempts)
        val snap = state.snapshot
        o.put("screen", snap.briefJson(
            includeElements = true,
            maxElements = maxElements,
            appHints = state.profileHints,
        ))
        return o
    }
}

internal fun actionName(action: AgentAction): String = when (action) {
    is TapAction -> if (action.elementId != null) {
        if (action.longPress) "long_press_element" else "tap_element"
    } else if (action.longPress) "long_press_at" else "tap_at"
    is TypeTextAction -> "type_text"
    is PressKeyAction -> "press_key"
    is ScrollAction -> "scroll"
    is SwipeAction -> "swipe"
    is OpenAppAction -> "open_app"
    is WaitAction -> "wait"
    is ReadScreenAction -> "read_screen"
    is GuidanceAction -> "show_guidance"
    is AnnotateElementAction -> action.toolName
    is DrawShapeAction -> action.toolName
    is DrawDiagramAction -> action.toolName
    is StyleDrawingAction -> "style_drawing"
    is TransformDrawingAction -> "transform_drawing"
    is RemoveDrawingAction -> "remove_drawing"
    ClearDrawingsAction -> "clear_drawings"
    ClearAnnotationsAction -> "clear_annotations"
    UndoAnnotationAction -> "undo_annotation"
    RedoAnnotationAction -> "redo_annotation"
    StopDrawingAction -> "stop_drawing"
    is KeepDrawingAction -> "keep_drawing"
    is PlanAction -> "set_plan"
    is FinishAction -> "finish_task"
}

internal fun requestedVersion(action: AgentAction): Int? = when (action) {
    is TapAction -> action.screenVersion
    is TypeTextAction -> action.screenVersion
    is PressKeyAction -> action.screenVersion
    is ScrollAction -> action.screenVersion
    is SwipeAction -> action.screenVersion
    is OpenAppAction -> action.screenVersion
    else -> null
}

internal fun hasElementId(action: AgentAction): Boolean = when (action) {
    is TapAction -> action.elementId != null
    is TypeTextAction -> action.elementId != null
    is ScrollAction -> action.elementId != null
    else -> false
}

/**
 * Shared, event-driven execution engine for both the Gemini Live function-calling loop and the
 * REST JSON-action loop. It validates versions, applies safety/confirmation policy, dispatches
 * through AccessibilityService primitives, verifies the resulting UI change locally and records
 * bounded task memory.
 */
internal class ActionExecutor(
    private val island: inc.`fun`.joyride.island.IslandSession,
    private val runtime: ScreenRuntime,
    private val controller: DeviceController,
    private val memory: TaskMemory,
    private val ui: AgentUi,
    private val interruption: InterruptionState,
    private val providerLabel: String,
    private val live: Boolean,
    private val answerOnly: Boolean,
    private val installedApps: () -> List<Pair<String, String>>,
    private val selfPackages: Set<String>,
    private val autoAnnotate: () -> Boolean = { true },
    private val annotationDurationMs: () -> Long = { 10_000L },
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private data class DispatchResult(
        val ok: Boolean,
        val dispatched: Boolean = false,
        val status: String = "ok",
        val message: String = "",
        val hint: String = "",
        val expect: Expectation = Expectation.CHANGE,
        val verifyTimeoutMs: Long = 1600L,
        val targetPackage: String? = null,
        val successMessage: String = "",
        val recovery: (suspend () -> Boolean)? = null,
    )

    private data class VerifyOutcome(
        val verified: Boolean,
        val changed: Boolean,
        val state: ScreenState,
        val interrupted: Boolean,
        val elapsedMs: Long,
    )

    private val autoGate = AutoAnnotationGate(clock)

    private fun now(): Long = clock()

    private fun emit(phase: AgentPhase, detail: String) {
        runCatching {
            ui.onProgress(memory.toProgress(
                phase = phase,
                title = memory.objective.take(80),
                detail = detail.take(140),
                providerLabel = providerLabel,
                live = live,
            ))
        }
    }

    private suspend fun currentState(): ScreenState =
        runtime.current() ?: runtime.capture(includeOcr = null, reason = "auto")

    suspend fun execute(action: AgentAction, countToolCall: Boolean = true): ExecutionOutcome {
        island.awaitRunning()
        island.action.value = action
        return try {
            executeRunning(action, countToolCall)
        } finally {
            if (island.action.compareAndSet(action, null)) island.application.value = null
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main.immediate) { controller.restoreIsland() }
        }
    }

    private suspend fun executeRunning(action: AgentAction, countToolCall: Boolean): ExecutionOutcome {
        if (action !is FinishAction) {
            val checkAt = now()
            val check = memory.checkBudget(checkAt, mutating = SafetyPolicy.isMutation(action))
            if (!check.allowed) {
                return rejected(
                    action = action, state = currentState(), status = check.code, message = check.message,
                    hint = "Stop and report what was completed.", failure = true,
                    countToolCall = countToolCall, startedAt = checkAt,
                )
            }
        }
        return when (action) {
            is ReadScreenAction -> executeRead(action, countToolCall)
            is WaitAction -> executeWait(action, countToolCall)
            is GuidanceAction -> executeGuidance(action, countToolCall)
            is AnnotateElementAction, is DrawShapeAction, is DrawDiagramAction,
            is StyleDrawingAction, is TransformDrawingAction, is RemoveDrawingAction,
            is ClearDrawingsAction, is ClearAnnotationsAction, is UndoAnnotationAction,
            is RedoAnnotationAction, is StopDrawingAction, is KeepDrawingAction ->
                executeDrawing(action, countToolCall)
            is PlanAction -> executePlan(action, countToolCall)
            is FinishAction -> executeFinish(action, countToolCall)
            else -> executeMutation(action, countToolCall)
        }
    }

    // ---------------------------------------------------------------- read_screen

    private suspend fun executeRead(action: ReadScreenAction, countToolCall: Boolean): ExecutionOutcome {
        val started = now()
        emit(AgentPhase.OBSERVING, if (action.includeOcr) "Reading screen with OCR" else "Reading screen")
        val state = runtime.capture(
            includeOcr = if (action.includeOcr) true else null,
            reason = "read_screen",
        )
        val elapsed = (now() - started).coerceAtLeast(0)
        memory.recordRead(action.summary(), elapsed, state.snapshot.version, countToolCall)
        val reads = memory.noteRead(state.snapshot.signature)
        val snap = state.snapshot
        val message = buildString {
            append("Observed screen v").append(snap.version)
            append(": ").append(snap.elements.size).append(" elements")
            if (snap.ocrLines.isNotEmpty()) append(", ").append(snap.ocrLines.size).append(" OCR lines")
            if (snap.keyboardVisible) append(", keyboard open")
            if (snap.permissionDialog) append(", permission dialog")
            else if (snap.dialogVisible) append(", dialog")
            append('.')
        }
        val hint = when {
            snap.permissionDialog ->
                "A permission dialog is visible. Granting/accepting always asks the user first; denying is safe."
            reads >= 3 ->
                "This screen was read $reads times without changing. Act on a visible element or finish if nothing else is needed."
            snap.elements.isEmpty() && snap.ocrLines.isNotEmpty() ->
                "The accessibility tree is sparse; use the OCR lines with tap_at (centers are 0-1000 coordinates)."
            snap.elements.isEmpty() ->
                "Accessibility returned no elements. Use tap_at/swipe coordinates or call wait briefly."
            else -> ""
        }
        val result = ActionResult(
            success = true,
            action = "read_screen",
            status = "observed",
            message = message,
            dispatched = false,
            screenChanged = false,
            verified = true,
            previousVersion = snap.version,
            newVersion = snap.version,
            durationMs = elapsed,
            hint = hint,
            ocrUsed = state.ocrAttempted,
        )
        return ExecutionOutcome(result, state)
    }

    // ---------------------------------------------------------------- wait

    private suspend fun executeWait(action: WaitAction, countToolCall: Boolean): ExecutionOutcome {
        val started = now()
        val startEpoch = interruption.current
        val base = currentState()
        val budget = memory.checkBudget(started, mutating = false)
        if (!budget.allowed) return rejected(
            action = action, state = base, status = budget.code, message = budget.message,
            hint = "Stop and report what was completed.", failure = true,
            countToolCall = countToolCall, startedAt = started,
        )
        val signal0 = runtime.mark()
        val expect = action.expect ?: Expectation.CHANGE
        emit(AgentPhase.OBSERVING, if (expect == Expectation.CHANGE) "Waiting up to ${action.ms} ms for a screen change" else "Waiting up to ${action.ms} ms")
        val deadline = started + action.ms
        var after = base
        var captured = false
        var changed = false
        var verified = false
        var interrupted = false
        while (true) {
            if (interruption.current != startEpoch) { interrupted = true; break }
            val remaining = deadline - now()
            if (remaining <= 0) break
            runtime.awaitTick(minOf(120L, remaining))
            if (interruption.current != startEpoch) { interrupted = true; break }
            val sig = runtime.mark()
            val frameMoved = runtime.frameChangedSince(signal0.frameSignature)
            val eventMoved = sig.eventSeq != signal0.eventSeq
            if (!captured) {
                if (!frameMoved && !eventMoved) continue
            } else if (!frameMoved && !eventMoved) {
                continue
            }
            val candidate = runtime.capture(includeOcr = null, reason = "wait")
            after = candidate
            captured = true
            val ctx = VerificationPolicy.Context(base.snapshot, candidate.snapshot, runtime.frameChangedSince(signal0.frameSignature), null)
            changed = ctx.changed
            if (expect == Expectation.NO_CHANGE) {
                // Waiting for "no change" must observe the entire requested window.
                if (changed) break
                continue
            }
            if (VerificationPolicy.conditionMet(expect, ctx)) {
                verified = true
                break
            }
        }
        val elapsed = (now() - started).coerceAtLeast(0)
        if (!captured) {
            val frameNow = runtime.frameChangedSince(signal0.frameSignature)
            changed = frameNow
        }
        if (!interrupted && expect == Expectation.NO_CHANGE) verified = !changed
        val status: String
        val message: String
        when {
            interrupted -> { status = "interrupted"; message = "Wait interrupted by the user." }
            expect == Expectation.CHANGE && verified -> { status = "changed"; message = "Screen changed after $elapsed ms." }
            expect == Expectation.CHANGE -> { status = "unchanged"; message = "Waited ${elapsed} ms; the screen did not change." }
            expect == Expectation.NO_CHANGE && verified -> { status = "unchanged"; message = "Screen stayed unchanged for $elapsed ms." }
            expect == Expectation.NO_CHANGE -> { status = "changed"; message = "Screen changed during the wait." }
            verified -> { status = "ok"; message = "Expected screen state observed after $elapsed ms." }
            else -> { status = "unchanged"; message = "Waited ${elapsed} ms; the expected screen state was not observed." }
        }
        val result = ActionResult(
            success = !interrupted,
            action = "wait",
            status = status,
            message = message,
            screenChanged = changed,
            verified = verified,
            previousVersion = base.snapshot.version,
            newVersion = after.snapshot.version,
            durationMs = elapsed,
            interrupted = interrupted,
            hint = if (!verified && !interrupted && expect != Expectation.CHANGE) "Inspect the fresh screen state." else "",
        )
        memory.recordResult(
            actionKey = action.loopKey(), summary = action.summary(), result = result,
            baselineSignature = base.snapshot.signature, screenSignature = after.snapshot.signature,
            isMutation = false, countMutation = false, countToolCall = countToolCall,
        )
        return ExecutionOutcome(result, after)
    }

    // ---------------------------------------------------------------- guidance

    private suspend fun executeGuidance(action: GuidanceAction, countToolCall: Boolean): ExecutionOutcome {
        val started = now()
        emit(AgentPhase.ACTING, action.summary())
        val ok = try {
            withContext(Dispatchers.Main.immediate) { ui.showGuidance(action) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        val state = currentState()
        val snap = state.snapshot
        val message = when {
            !ok -> "The guidance overlay could not be shown."
            action.clear -> "Guidance cleared."
            action.points.isNotEmpty() && action.text.isNotBlank() -> "Guidance drawn and labeled."
            action.points.isNotEmpty() -> "Guidance ink drawn."
            else -> "Guidance note shown."
        }
        val result = ActionResult(
            success = ok,
            action = "show_guidance",
            status = if (ok) "shown" else "failed",
            message = message,
            dispatched = ok,
            verified = ok,
            previousVersion = snap.version,
            newVersion = snap.version,
            durationMs = (now() - started).coerceAtLeast(0),
            hint = if (ok) "Guidance is visible to the user. Continue or finish the task." else "Continue with device actions or answer normally.",
        )
        memory.recordResult(
            actionKey = action.loopKey(), summary = action.summary(), result = result,
            baselineSignature = snap.signature, screenSignature = snap.signature,
            isMutation = false, countMutation = false, countToolCall = countToolCall,
        )
        return ExecutionOutcome(result, state)
    }

    // ---------------------------------------------------------------- plan

    private suspend fun executePlan(action: PlanAction, countToolCall: Boolean): ExecutionOutcome {
        val started = now()
        val ok = memory.setPlan(action.steps, action.activeStep)
        val state = currentState()
        val snap = state.snapshot
        val active = memory.activePlanIndex()
        val result = ActionResult(
            success = ok,
            action = "set_plan",
            status = if (ok) "planned" else "invalid",
            message = if (ok) "Plan updated (${action.steps.size} steps; active step ${active + 1})." else "Plan was empty.",
            verified = ok,
            previousVersion = snap.version,
            newVersion = snap.version,
            durationMs = (now() - started).coerceAtLeast(0),
            hint = if (ok) "Proceed with the active step." else "Provide 1-8 concise steps.",
        )
        memory.recordResult(
            actionKey = action.loopKey(), summary = action.summary(), result = result,
            baselineSignature = snap.signature, screenSignature = snap.signature,
            isMutation = false, countMutation = false, countToolCall = countToolCall,
        )
        if (ok) emit(AgentPhase.ACTING, "Plan updated · step ${active + 1}/${action.steps.size}")
        return ExecutionOutcome(result, state)
    }

    // ---------------------------------------------------------------- finish

    private suspend fun executeFinish(action: FinishAction, countToolCall: Boolean): ExecutionOutcome {
        val started = now()
        val summary = action.summary.ifBlank { "Task finished." }
        memory.startNextTask(summary)
        val state = currentState()
        val snap = state.snapshot
        emit(AgentPhase.FINISHING, "Wrapping up")
        val result = ActionResult(
            success = true,
            action = "finish_task",
            status = "finished",
            message = memory.finishSummary,
            verified = true,
            previousVersion = snap.version,
            newVersion = snap.version,
            durationMs = (now() - started).coerceAtLeast(0),
            finish = true,
        )
        memory.recordResult(
            actionKey = action.loopKey(), summary = "Finish task", result = result,
            baselineSignature = snap.signature, screenSignature = snap.signature,
            isMutation = false, countMutation = false, countToolCall = countToolCall,
        )
        return ExecutionOutcome(result, state)
    }

    // ---------------------------------------------------------------- drawing actions

    private suspend fun executeDrawing(action: AgentAction, countToolCall: Boolean): ExecutionOutcome {
        val started = now()
        val name = actionName(action)
        val state = currentState()
        val plan = DrawingActionPlanner.plan(
            action = action,
            snapshot = state.snapshot,
            autoAnnotationsAllowed = autoAnnotate(),
            autoAnnotationReady = autoGate.allowed(),
            annotationDurationMs = annotationDurationMs(),
        )
        val request: DrawingRequest = when (plan) {
            is DrawingActionPlan.Failed -> return drawingOutcome(
                action = action, name = name, state = state, success = false,
                status = plan.status, message = plan.message, data = plan.data,
                stale = plan.status == "stale", countToolCall = countToolCall, startedAt = started,
            )
            is DrawingActionPlan.Skipped -> return drawingOutcome(
                action = action, name = name, state = state, success = true,
                dispatched = false, verified = false,
                status = plan.status, message = plan.message, data = null,
                hint = "Continue with the task.",
                countToolCall = countToolCall, startedAt = started,
            )
            is DrawingActionPlan.Ready -> plan.request
        }

        emit(AgentPhase.ACTING, action.summary())
        val result = try {
            withContext(Dispatchers.Main.immediate) { ui.draw(request) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            DrawingResult(false, "failed", "The drawing overlay could not apply the request.")
        }
        if (action is AnnotateElementAction && action.auto && result.ok) autoGate.mark()
        val data = result.data ?: if (result.ids.isNotEmpty()) {
            JSONObject().put("drawing_ids", JSONArray().also { arr -> result.ids.forEach { arr.put(it) } })
        } else null
        return drawingOutcome(
            action = action, name = name, state = state, success = result.ok,
            status = result.status.ifBlank { if (result.ok) "ok" else "failed" },
            message = result.message.ifBlank {
                if (result.ok) action.summary() else "The drawing request could not be applied."
            },
            data = data, countToolCall = countToolCall, startedAt = started,
        )
    }

    private suspend fun drawingOutcome(
        action: AgentAction, name: String, state: ScreenState, success: Boolean,
        status: String, message: String, data: JSONObject?, countToolCall: Boolean, startedAt: Long,
        dispatched: Boolean = success, verified: Boolean = success, stale: Boolean = false,
        hint: String = if (success) {
            "The overlay has been updated. Continue or finish the task."
        } else if (stale) {
            "Use the fresh screen state and element ids, or continue with another action."
        } else {
            "Use the fresh screen state and try again, or continue with another action."
        },
    ): ExecutionOutcome {
        val snap = state.snapshot
        val result = ActionResult(
            success = success,
            action = name,
            status = status,
            message = message,
            dispatched = dispatched,
            screenChanged = false,
            verified = verified,
            previousVersion = snap.version,
            newVersion = snap.version,
            durationMs = (now() - startedAt).coerceAtLeast(0),
            stale = stale,
            hint = hint,
            data = data,
        )
        memory.recordResult(
            actionKey = action.loopKey(), summary = action.summary(), result = result,
            baselineSignature = snap.signature, screenSignature = snap.signature,
            isMutation = false, countMutation = false, countToolCall = countToolCall,
        )
        return ExecutionOutcome(result, state)
    }

    // ---------------------------------------------------------------- rejected helpers

    private suspend fun rejected(
        action: AgentAction, state: ScreenState, status: String, message: String,
        hint: String = "", stale: Boolean = false, interrupted: Boolean = false,
        failure: Boolean = false, countToolCall: Boolean = true, startedAt: Long? = null,
    ): ExecutionOutcome {
        val snap = state.snapshot
        val name = actionName(action)
        val result = ActionResult(
            success = false,
            action = name,
            status = status,
            message = message,
            dispatched = false,
            screenChanged = false,
            verified = false,
            previousVersion = snap.version,
            newVersion = snap.version,
            durationMs = if (startedAt != null) (now() - startedAt).coerceAtLeast(0) else 0,
            stale = stale,
            interrupted = interrupted,
            hint = hint,
            failure = failure,
        )
        val failed = !interrupted
        memory.recordResult(
            actionKey = action.loopKey(), summary = action.summary(), result = result,
            baselineSignature = snap.signature, screenSignature = snap.signature,
            isMutation = failed, countMutation = false, countToolCall = countToolCall,
        )
        return ExecutionOutcome(result, state)
    }

    private suspend fun interruptedBeforeDispatch(
        action: AgentAction, state: ScreenState, countToolCall: Boolean, startedAt: Long,
    ): ExecutionOutcome = rejected(
        action = action, state = state, status = "interrupted",
        message = "Interrupted before dispatch; no action was performed.",
        interrupted = true, countToolCall = countToolCall, startedAt = startedAt,
    )

    // ---------------------------------------------------------------- mutating actions

    private suspend fun executeMutation(action: AgentAction, countToolCall: Boolean): ExecutionOutcome {
        val started = now()
        val startEpoch = interruption.current
        val name = actionName(action)
        val summary = action.summary()

        val budget = memory.checkBudget(started, mutating = true)
        if (!budget.allowed) {
            return rejected(
                action = action, state = currentState(), status = budget.code, message = budget.message,
                hint = "Stop and report what was completed.", failure = true,
                countToolCall = countToolCall, startedAt = started,
            )
        }

        val state0 = currentState()
        val before = state0.snapshot
        val version = requestedVersion(action)

        if (hasElementId(action) && version == null) {
            return rejected(
                action = action, state = state0, status = "invalid",
                message = "screen_version is required whenever element_id is used. No action was performed.",
                hint = "Pass the screenVersion from the latest screen state together with the element id.",
                countToolCall = countToolCall, startedAt = started,
            )
        }
        if (version != null && version != before.version) {
            return rejected(
                action = action, state = state0, status = "stale", stale = true,
                message = "screenVersion $version is stale; the latest observed version is ${before.version}. No action was performed.",
                hint = "Use element ids from screenVersion ${before.version} (the screen state in this response).",
                countToolCall = countToolCall, startedAt = started,
            )
        }

        val referencedId = when (action) {
            is TapAction -> action.elementId
            is TypeTextAction -> action.elementId
            is ScrollAction -> action.elementId
            else -> null
        }
        val modelElement = referencedId?.let { before.element(it) }
        if (referencedId != null && modelElement == null) {
            return rejected(
                action = action, state = state0, status = "missing_element",
                message = "Element $referencedId is not present in screenVersion ${before.version}. No action was performed.",
                hint = "Choose an element id visible in the latest screen state, or call read_screen.",
                countToolCall = countToolCall, startedAt = started,
            )
        }

        // Fresh pre-dispatch observation under the same public screenVersion. It keeps node
        // lookups accurate when dynamic content changed without a new observation, and lets us
        // safely re-bind the model's element id instead of trusting a stale accessibility node.
        val observeBase = runtime.freshBaseline().also { runtime.adopt(it) }
        val baseSnap = observeBase.snapshot

        fun sameElement(a: UiElement, b: UiElement): Boolean =
            a.role == b.role && a.resourceShort == b.resourceShort && a.label == b.label &&
                a.bounds == b.bounds && a.editable == b.editable && a.interactive == b.interactive

        fun rebind(previousId: String, previous: UiElement, base: ScreenState): UiElement? {
            val direct = base.snapshot.element(previousId)
            if (direct != null && sameElement(previous, direct)) return direct
            return base.snapshot.elements.firstOrNull { sameElement(previous, it) }
        }

        fun withElementId(current: AgentAction, id: String): AgentAction = when (current) {
            is TapAction -> current.copy(elementId = id)
            is TypeTextAction -> current.copy(elementId = id)
            is ScrollAction -> current.copy(elementId = id)
            else -> current
        }

        var operationalAction = action
        var targetElement: UiElement? = null
        if (referencedId != null && modelElement != null) {
            val matched = rebind(referencedId, modelElement, observeBase)
            if (matched == null) {
                val fresh = runtime.capture(includeOcr = null, reason = "element_gone")
                return rejected(
                    action = action, state = fresh, status = "stale", stale = true,
                    message = "Element $referencedId is no longer at the same place on screen. No action was performed.",
                    hint = "Use the fresh element ids from screenVersion ${fresh.snapshot.version} (included in this response).",
                    countToolCall = countToolCall, startedAt = started,
                )
            }
            targetElement = matched
            if (matched.id != referencedId) operationalAction = withElementId(operationalAction, matched.id)
        }

        if (targetElement != null && !targetElement.enabled) {
            return rejected(
                action = action, state = observeBase, status = "disabled",
                message = "Element ${targetElement.id} (${targetElement.label.take(40)}) is disabled.",
                hint = "Wait for the screen to finish loading or choose another control.",
                countToolCall = countToolCall, startedAt = started,
            )
        }
        if (operationalAction is TypeTextAction && targetElement != null && !targetElement.editable) {
            return rejected(
                action = action, state = observeBase, status = "invalid_target",
                message = "Element ${targetElement.id} is not an editable text field.",
                hint = "Use the editable element id from the latest screen state, or omit element_id to type into the focused field.",
                countToolCall = countToolCall, startedAt = started,
            )
        }
        if (operationalAction is TapAction && targetElement != null && targetElement.bounds.isEmpty) {
            return rejected(
                action = action, state = observeBase, status = "not_visible",
                message = "Element ${targetElement.id} has no tappable area on screen.",
                hint = "Scroll it into view or choose another element.",
                countToolCall = countToolCall, startedAt = started,
            )
        }

        var resolvedPackage: String? = null
        var resolvedLabel: String = ""
        if (action is OpenAppAction) {
            when (val res = VerificationPolicy.resolveOpenApp(action.app, installedApps(), selfPackages)) {
                is AppResolution.Error -> return rejected(
                    action = action, state = state0, status = "app_not_found", message = res.message,
                    hint = "Use an installed app label or package shown in open_app hints.",
                    countToolCall = countToolCall, startedAt = started,
                )
                is AppResolution.Found -> {
                    resolvedPackage = res.packageName
                    resolvedLabel = res.label
                }
            }
        }

        // Loop guard: the same action repeated on an unchanged screen cannot help.
        if (memory.wouldRepeat(action.loopKey(), before.signature)) {
            return rejected(
                action = action, state = state0, status = "loop_detected",
                message = "The same action was already tried ${memory.budget.maxSameActionOnSameScreen} times on this screen without a lasting change. It was not repeated.",
                hint = "Choose a different visible control, scroll, or re-read the screen. If nothing works, finish and explain the blocker.",
                countToolCall = countToolCall, startedAt = started,
            )
        }

        if (interruption.current != startEpoch) {
            return interruptedBeforeDispatch(action, currentState(), countToolCall, started)
        }

        // Safety policy: block, confirm, or allow.
        val decision = SafetyPolicy.classify(
            action = action, snapshot = before,
            packageName = before.packageName, appLabel = before.appLabel,
            answerOnly = answerOnly,
        )
        island.application.value = resolvedPackage ?: before.packageName
        when (decision) {
            is PolicyDecision.Block -> return rejected(
                action = action, state = state0, status = decision.status, message = decision.reason,
                hint = if (decision.status == "answer_only") {
                    "Answer without touching the phone."
                } else {
                    "Ask the user to type or handle this sensitive step themselves. Never try to work around this block."
                },
                countToolCall = countToolCall, startedAt = started,
            )
            is PolicyDecision.Confirm -> {
                memory.noteConfirmationRequested()
                emit(AgentPhase.WAITING_CONFIRMATION, decision.title)
                val approved = try {
                    withContext(Dispatchers.Main.immediate) { ui.confirm(decision.title, decision.detail) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (!approved) {
                    memory.noteConfirmationDenied()
                    emit(AgentPhase.THINKING, "Cancelled by user")
                    return rejected(
                        action = action, state = currentState(), status = "confirmation_denied",
                        message = "The user declined this action. Do not repeat it; ask how they would like to proceed or finish.",
                        hint = "Respect the refusal and do not attempt the same action another way.",
                        countToolCall = countToolCall, startedAt = started,
                    )
                }
                if (interruption.current != startEpoch) {
                    return interruptedBeforeDispatch(action, currentState(), countToolCall, started)
                }
                emit(AgentPhase.ACTING, summary)
            }
            PolicyDecision.Allow -> emit(AgentPhase.ACTING, summary)
        }

        // After a confirmation the user may have waited a while, so capture a fresh baseline
        // again. Otherwise observeBase is already milliseconds old and is reused as the baseline.
        val verifyBase = if (decision is PolicyDecision.Confirm) {
            runtime.freshBaseline().also { runtime.adopt(it) }
        } else {
            observeBase
        }
        if (verifyBase !== observeBase && referencedId != null && targetElement != null) {
            val matchedNow = rebind(targetElement.id, targetElement, verifyBase)
            if (matchedNow == null) {
                val fresh = runtime.capture(includeOcr = null, reason = "element_gone")
                return rejected(
                    action = action, state = fresh, status = "stale", stale = true,
                    message = "Element $referencedId is no longer at the same place on screen. No action was performed.",
                    hint = "Use the fresh element ids from screenVersion ${fresh.snapshot.version} (included in this response).",
                    countToolCall = countToolCall, startedAt = started,
                )
            }
            targetElement = matchedNow
            operationalAction = withElementId(operationalAction, matchedNow.id)
        }
        val signal0 = runtime.mark()

        if (island.paused.value || interruption.current != startEpoch)
            return interruptedBeforeDispatch(action, currentState(), countToolCall, started)
        val dispatch = dispatchAction(operationalAction, verifyBase, targetElement, resolvedPackage, resolvedLabel)
        if (!dispatch.ok) {
            val afterState = currentState()
            val snap = afterState.snapshot
            val result = ActionResult(
                success = false, action = name, status = dispatch.status, message = dispatch.message,
                dispatched = dispatch.dispatched, screenChanged = false, verified = false,
                previousVersion = before.version, newVersion = snap.version,
                durationMs = (now() - started).coerceAtLeast(0), hint = dispatch.hint,
            )
            memory.recordResult(
                actionKey = action.loopKey(), summary = summary, result = result,
                baselineSignature = verifyBase.snapshot.signature, screenSignature = snap.signature,
                isMutation = true, countMutation = dispatch.dispatched, countToolCall = countToolCall,
            )
            return ExecutionOutcome(result, afterState)
        }

        emit(AgentPhase.VERIFYING, "Checking screen response")
        var verify = awaitVerification(verifyBase.snapshot, signal0, dispatch.expect, dispatch.targetPackage, dispatch.verifyTimeoutMs, startEpoch)
        var afterState = verify.state
        var verified = verify.verified
        var changed = verify.changed
        var interrupted = verify.interrupted
        var verifyMs = verify.elapsedMs
        var recoveryAttempts = 0

        if (!verified && !interrupted && dispatch.recovery != null && dispatch.expect == Expectation.CHANGE &&
            !changed && memory.recoveryAttempts < memory.budget.maxRecoveryAttempts
        ) {
            // Accessibility action reported success but nothing changed: retry once as a raw gesture.
            recoveryAttempts = 1
            memory.countRecovery()
            emit(AgentPhase.RECOVERING, "Trying gesture fallback")
            val ok = try {
                dispatch.recovery.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (ok) {
                val signal1 = runtime.mark()
                val second = awaitVerification(verifyBase.snapshot, signal1, dispatch.expect, dispatch.targetPackage, 1400L, startEpoch)
                verify = second
                afterState = second.state
                verified = second.verified
                changed = second.changed
                interrupted = second.interrupted
                verifyMs += second.elapsedMs
            }
        }

        val totalMs = (now() - started).coerceAtLeast(0)
        if (interrupted) {
            val result = ActionResult(
                success = false, action = name, status = "interrupted",
                message = "Interrupted by the user before the screen could be verified.",
                dispatched = true, screenChanged = changed, verified = false,
                previousVersion = before.version, newVersion = afterState.snapshot.version,
                durationMs = totalMs, verifyMs = verifyMs, recoveryAttempts = recoveryAttempts,
                interrupted = true,
            )
            memory.recordResult(
                actionKey = action.loopKey(), summary = summary, result = result,
                baselineSignature = verifyBase.snapshot.signature, screenSignature = afterState.snapshot.signature,
                isMutation = true, countMutation = true, countToolCall = countToolCall,
            )
            return ExecutionOutcome(result, afterState)
        }

        val message: String
        val hint: String
        if (dispatch.targetPackage != null) {
            if (verified) {
                message = "Opened $resolvedLabel (${dispatch.targetPackage})."
                hint = ""
            } else {
                message = "Launch was requested, but $resolvedLabel (${dispatch.targetPackage}) did not come to the foreground."
                hint = "Read the screen: the app may still be loading, or a chooser/dialog may be covering it."
            }
        } else when (dispatch.expect) {
            Expectation.CHANGE -> if (verified) {
                message = "Verified: the screen changed."
                hint = ""
            } else {
                message = "The action was performed, but the screen did not change within ${dispatch.verifyTimeoutMs} ms."
                hint = "Inspect the fresh screen state; the control may be inert or the change delayed. Try another element or wait."
            }
            Expectation.NO_CHANGE -> if (verified) {
                message = "Verified: the screen stayed unchanged."
                hint = "If that is unexpected, choose a different control."
            } else {
                message = "The screen changed even though no_change was expected."
                hint = "Inspect the fresh screen state before continuing."
            }
            Expectation.KEYBOARD -> if (verified) {
                message = "Verified: keyboard state changed."
                hint = ""
            } else {
                message = "The keyboard did not open or close as expected."
                hint = "Inspect the focused element and keyboard state in the fresh screen."
            }
            Expectation.DIALOG -> if (verified) {
                message = "Verified: a dialog opened."
                hint = ""
            } else {
                message = "No dialog appeared as expected."
                hint = "Inspect the fresh screen state."
            }
            Expectation.FOCUS -> if (verified) {
                message = "Verified: focus moved."
                hint = ""
            } else {
                message = "Focus did not move as expected."
                hint = "Inspect the focused element in the fresh screen."
            }
        }

        val result = ActionResult(
            success = verified,
            action = name,
            status = if (verified) "ok" else "unverified",
            message = message,
            dispatched = true,
            screenChanged = changed,
            verified = verified,
            previousVersion = before.version,
            newVersion = afterState.snapshot.version,
            durationMs = totalMs,
            verifyMs = verifyMs,
            recoveryAttempts = recoveryAttempts,
            hint = hint,
        )
        memory.recordResult(
            actionKey = action.loopKey(), summary = summary, result = result,
            baselineSignature = verifyBase.snapshot.signature, screenSignature = afterState.snapshot.signature,
            isMutation = true, countMutation = true, countToolCall = countToolCall,
        )
        return ExecutionOutcome(result, afterState)
    }

    // ---------------------------------------------------------------- dispatch

    private fun toPx(normalized: Double, size: Int, origin: Int = 0): Int =
        (origin + normalized / 1000.0 * size).toInt().coerceIn(origin, origin + size - 1)

    private suspend fun dispatchAction(
        action: AgentAction,
        state: ScreenState,
        targetElement: UiElement?,
        resolvedPackage: String?,
        resolvedLabel: String,
    ): DispatchResult = when (action) {
        is TapAction -> dispatchTap(action, state, targetElement)
        is TypeTextAction -> dispatchType(action, state, targetElement)
        is PressKeyAction -> dispatchKey(action)
        is ScrollAction -> dispatchScroll(action, state, targetElement)
        is SwipeAction -> dispatchSwipe(action)
        is OpenAppAction -> dispatchOpenApp(resolvedPackage, resolvedLabel)
        else -> DispatchResult(false, status = "unsupported", message = "Unsupported action.")
    }

    private suspend fun dispatchTap(action: TapAction, state: ScreenState, element: UiElement?): DispatchResult {
        if (action.elementId != null && element != null) {
            val node = state.node(action.elementId)
                ?: return DispatchResult(
                    false, status = "missing_element",
                    message = "Element ${action.elementId} is no longer available. No action was performed.",
                    hint = "Re-read the screen and use current element ids.",
                )
            return when (val click = controller.clickNode(node, action.longPress)) {
                is NodeClickResult.Handled -> DispatchResult(
                    ok = true, dispatched = true, expect = action.expect, verifyTimeoutMs = 1600L,
                    recovery = { controller.tapPhysical(click.centerX, click.centerY, action.longPress) },
                )
                is NodeClickResult.Fallback -> {
                    val ok = controller.tapPhysical(click.centerX, click.centerY, action.longPress)
                    if (ok) DispatchResult(true, dispatched = true, expect = action.expect, verifyTimeoutMs = 1600L)
                    else DispatchResult(false, status = "dispatch_failed", message = "Android could not dispatch a tap for ${action.elementId}.", hint = "Try tap_at or pick another element.")
                }
                NodeClickResult.Stale -> DispatchResult(
                    false, status = "missing_element",
                    message = "Element ${action.elementId} changed or disappeared before it could be tapped. No action was performed.",
                    hint = "Read the screen again and choose a current element id.",
                )
                is NodeClickResult.Rejected -> DispatchResult(
                    false, status = click.reason,
                    message = "Element ${action.elementId} cannot be tapped (${click.reason.replace('_', ' ')}).",
                    hint = "Inspect the fresh screen state and choose an enabled visible element.",
                )
            }
        }
        val x = action.x
        val y = action.y
        if (x == null || y == null) {
            return DispatchResult(false, status = "invalid", message = "Tap needs an element_id or x,y coordinates.")
        }
        val b = controller.screenBounds()
        val px = toPx(x, b.width, b.left)
        val py = toPx(y, b.height, b.top)
        val ok = controller.tapPhysical(px, py, action.longPress)
        return if (ok) DispatchResult(true, dispatched = true, expect = action.expect, verifyTimeoutMs = 1600L)
        else DispatchResult(false, status = "dispatch_failed", message = "Android could not dispatch the tap gesture.", hint = "Check that the screen is interactive and try again.")
    }

    private suspend fun dispatchType(action: TypeTextAction, state: ScreenState, element: UiElement?): DispatchResult {
        if (action.elementId != null && element != null) {
            val alreadyFocused = state.snapshot.focusedEditableId == element.id || state.snapshot.focusedElementId == element.id
            if (!alreadyFocused) {
                val node = state.node(element.id)
                    ?: return DispatchResult(
                        false, status = "missing_element",
                        message = "Element ${element.id} is no longer available. No action was performed.",
                        hint = "Re-read the screen and choose a current element id.",
                    )
                val tap = when (val click = controller.clickNode(node, false)) {
                    is NodeClickResult.Handled -> true
                    is NodeClickResult.Fallback -> controller.tapPhysical(click.centerX, click.centerY, false)
                    NodeClickResult.Stale, is NodeClickResult.Rejected -> false
                }
                if (!tap) {
                    return DispatchResult(
                        false, status = "focus_failed",
                        message = "Could not focus ${element.id} before typing. No text was entered.",
                        hint = "Tap the field with tap_element first, then call type_text without element_id.",
                    )
                }
                if (!awaitFocus(element, state)) {
                    return DispatchResult(
                        false, status = "focus_failed",
                        message = "The field ${element.id} did not receive focus, so no text was typed.",
                        hint = "Tap the field with tap_element first, then call type_text without element_id.",
                    )
                }
            }
        }
        val outcome = controller.typeText(action.text, action.replace)
        if (!outcome.ok) {
            val why = when (outcome.reason) {
                "no_editable_focus" -> "No editable text field is focused; no text was entered."
                "select_all_failed" -> "Existing text in the field could not be selected, so it was not replaced."
                else -> "The text could not be committed to the focused field."
            }
            return DispatchResult(
                false, status = outcome.reason.ifBlank { "type_failed" }, message = why,
                hint = "Tap a visible editable field first, or use press_key/delete to edit the current field.",
            )
        }
        return DispatchResult(true, dispatched = true, expect = Expectation.CHANGE, verifyTimeoutMs = 1500L)
    }

    private fun sameControl(a: UiElement, b: UiElement): Boolean {
        if (a.role != b.role || a.editable != b.editable) return false
        if (a.resourceShort.isNotBlank() && b.resourceShort.isNotBlank()) {
            return a.resourceShort == b.resourceShort
        }
        return a.label == b.label && a.bounds == b.bounds && a.clickable == b.clickable
    }

    private suspend fun awaitFocus(target: UiElement, fallbackState: ScreenState): Boolean {
        val deadline = now() + 900L
        var last: ScreenState? = null
        while (now() < deadline) {
            runtime.awaitTick(minOf(90L, (deadline - now()).coerceAtLeast(1L)))
            val candidate = runtime.capture(includeOcr = null, reason = "focus")
            last = candidate
            val snap = candidate.snapshot
            if (snap.focusedEditableId == target.id || snap.focusedElementId == target.id) return true
            val focused = snap.focusedElementId ?: snap.focusedEditableId
            if (focused != null) {
                // Element ids can renumber when the keyboard appears; match by control identity too.
                snap.element(focused)?.let { if (sameControl(it, target)) return true }
            }
        }
        val snap = last?.snapshot ?: runtime.capture(includeOcr = null, reason = "focus_fallback").snapshot
        if (snap.focusedEditableId != null || snap.focusedElementId != null) {
            // Focus landed elsewhere: refuse to type into the wrong field.
            return false
        }
        // A keyboard-only editor may not expose focus in the tree; let the device layer verify.
        return fallbackState.snapshot.focusedEditableId == null && fallbackState.snapshot.focusedElementId == null
    }

    private suspend fun dispatchKey(action: PressKeyAction): DispatchResult {
        val ok = controller.pressKey(action.key)
        return if (ok) DispatchResult(true, dispatched = true, expect = Expectation.CHANGE, verifyTimeoutMs = 1400L)
        else DispatchResult(
            false, status = "key_failed",
            message = "Key \"${action.key}\" could not be sent.",
            hint = "For editor keys, focus an editable field first; back/home/recents work on any screen.",
        )
    }

    private suspend fun dispatchScroll(action: ScrollAction, state: ScreenState, element: UiElement?): DispatchResult {
        val forward = action.direction == "down" || action.direction == "right"
        if (element != null) {
            val node = state.node(element.id)
            if (node != null && controller.scrollNode(node, forward)) {
                val rect = element.bounds
                return DispatchResult(
                    ok = true, dispatched = true, expect = Expectation.CHANGE, verifyTimeoutMs = 1700L,
                    recovery = { swipeInRect(rect, action.direction).ok },
                )
            }
            return swipeInRect(element.bounds, action.direction)
        }
        val snapshot = state.snapshot
        val cx = snapshot.screenWidth / 2
        val cy = snapshot.screenHeight / 2
        val scrollable = snapshot.elements.filter { it.scrollable && it.enabled && !it.bounds.isEmpty }
            .let { list -> list.firstOrNull { it.bounds.contains(cx, cy) } ?: list.maxByOrNull { it.bounds.width.toLong() * it.bounds.height.toLong() } }
        if (scrollable != null) {
            val node = state.node(scrollable.id)
            if (node != null && controller.scrollNode(node, forward)) {
                return DispatchResult(
                    ok = true, dispatched = true, expect = Expectation.CHANGE, verifyTimeoutMs = 1700L,
                    recovery = { swipeInRect(scrollable.bounds, action.direction).ok },
                )
            }
            return swipeInRect(scrollable.bounds, action.direction)
        }
        val b = controller.screenBounds()
        return swipeInRect(IntRect(b.left, b.top, b.right, b.bottom), action.direction)
    }

    private suspend fun swipeInRect(rect: IntRect, direction: String): DispatchResult {
        val b = controller.screenBounds()
        val area = if (rect.isEmpty) IntRect(b.left, b.top, b.right, b.bottom) else rect.intersect(b)
        if (area.width < 8 || area.height < 8) {
            return DispatchResult(false, status = "not_scrollable", message = "The element has no scrollable area.")
        }
        val horizontal = direction == "left" || direction == "right"
        val cx = (area.left + area.width / 2).coerceIn(b.left + 2, b.right - 3)
        val cy = (area.top + area.height / 2).coerceIn(b.top + 2, b.bottom - 3)
        val fx: Int
        val fy: Int
        val tx: Int
        val ty: Int
        if (!horizontal) {
            val span = (area.height * 0.55).toInt().coerceIn(b.height / 8, area.height * 8 / 10)
            fx = cx
            tx = cx
            if (direction == "down") {
                fy = (cy + span / 2).coerceIn(b.top + 2, b.bottom - 2)
                ty = (cy - span / 2).coerceIn(b.top + 2, b.bottom - 2)
            } else {
                fy = (cy - span / 2).coerceIn(b.top + 2, b.bottom - 2)
                ty = (cy + span / 2).coerceIn(b.top + 2, b.bottom - 2)
            }
        } else {
            val span = (area.width * 0.55).toInt().coerceIn(b.width / 8, area.width * 8 / 10)
            fy = cy
            ty = cy
            if (direction == "right") {
                fx = (cx + span / 2).coerceIn(b.left + 2, b.right - 2)
                tx = (cx - span / 2).coerceIn(b.left + 2, b.right - 2)
            } else {
                fx = (cx - span / 2).coerceIn(b.left + 2, b.right - 2)
                tx = (cx + span / 2).coerceIn(b.left + 2, b.right - 2)
            }
        }
        if (fx == tx && fy == ty) {
            return DispatchResult(false, status = "not_scrollable", message = "The scrollable area is too small for a gesture.")
        }
        val ok = controller.swipePhysical(fx, fy, tx, ty, durationMs = 240)
        return if (ok) DispatchResult(true, dispatched = true, expect = Expectation.CHANGE, verifyTimeoutMs = 1700L)
        else DispatchResult(false, status = "dispatch_failed", message = "Android could not dispatch the scroll gesture.")
    }

    private suspend fun dispatchSwipe(action: SwipeAction): DispatchResult {
        val b = controller.screenBounds()
        val fx = toPx(action.fromX, b.width, b.left)
        val fy = toPx(action.fromY, b.height, b.top)
        val tx = toPx(action.toX, b.width, b.left)
        val ty = toPx(action.toY, b.height, b.top)
        val ok = controller.swipePhysical(fx, fy, tx, ty, action.durationMs)
        return if (ok) DispatchResult(true, dispatched = true, expect = Expectation.CHANGE, verifyTimeoutMs = 1600L)
        else DispatchResult(false, status = "dispatch_failed", message = "Android could not dispatch the swipe gesture.", hint = "Check the coordinates are inside the screen.")
    }

    private suspend fun dispatchOpenApp(pkg: String?, label: String): DispatchResult {
        if (pkg.isNullOrBlank()) return DispatchResult(false, status = "app_not_found", message = "No app matched.")
        val ok = controller.openApp(pkg)
        if (!ok) {
            return DispatchResult(false, status = "launch_failed", message = "Android could not launch $label ($pkg).", hint = "Choose another installed app.")
        }
        return DispatchResult(
            ok = true, dispatched = true, expect = Expectation.CHANGE, verifyTimeoutMs = 3200L,
            targetPackage = pkg, successMessage = label.ifBlank { pkg },
        )
    }

    // ---------------------------------------------------------------- verification

    private suspend fun awaitVerification(
        before: ScreenSnapshot,
        signal0: SignalSnapshot,
        expect: Expectation,
        targetPackage: String?,
        timeoutMs: Long,
        startEpoch: Long,
    ): VerifyOutcome {
        val started = now()
        var after = runtime.current() ?: runtime.capture(includeOcr = null, reason = "verify")
        var changed = false
        var verified = false
        var interrupted = false
        var captured = false
        var lastCaptureAt = 0L

        fun frameChanged(): Boolean = runtime.frameChangedSince(signal0.frameSignature)

        if (expect == Expectation.NO_CHANGE && targetPackage == null) {
            val settleDeadline = started + timeoutMs
            while (true) {
                if (interruption.current != startEpoch) { interrupted = true; break }
                val remain = settleDeadline - now()
                if (remain <= 0) break
                runtime.awaitTick(minOf(70L, remain))
            }
            if (interrupted) {
                runCatching { controller.cancelGesture() }
                return VerifyOutcome(false, false, after, true, (now() - started).coerceAtLeast(0))
            }
            after = runtime.capture(includeOcr = null, reason = "verify_no_change")
            val ctx = VerificationPolicy.Context(before, after.snapshot, frameChanged(), null)
            changed = ctx.changed
            verified = VerificationPolicy.conditionMet(Expectation.NO_CHANGE, ctx)
            return VerifyOutcome(verified, changed, after, false, (now() - started).coerceAtLeast(0))
        }

        val deadline = started + timeoutMs
        while (true) {
            if (interruption.current != startEpoch) { interrupted = true; break }
            val remaining = deadline - now()
            if (remaining <= 0) break
            runtime.awaitTick(minOf(120L, remaining))
            if (interruption.current != startEpoch) { interrupted = true; break }
            val sig = runtime.mark()
            val frameMoved = frameChanged()
            val eventMoved = sig.eventSeq != signal0.eventSeq
            if (captured) {
                if (!frameMoved && !eventMoved) continue
                val nowMs = now()
                if (nowMs - lastCaptureAt < 90) continue
            }
            val candidate = runtime.capture(includeOcr = null, reason = "verify")
            captured = true
            lastCaptureAt = now()
            after = candidate
            val ctx = VerificationPolicy.Context(before, candidate.snapshot, frameChanged(), targetPackage)
            changed = ctx.changed
            val met = if (targetPackage != null) {
                VerificationPolicy.launchVerified(targetPackage, candidate.snapshot)
            } else {
                VerificationPolicy.conditionMet(expect, ctx)
            }
            if (met) { verified = true; break }
        }

        if (interrupted) {
            runCatching { controller.cancelGesture() }
        } else if (!verified) {
            if (!captured) {
                after = runtime.capture(includeOcr = null, reason = "verify")
            }
            val ctx = VerificationPolicy.Context(before, after.snapshot, frameChanged(), targetPackage)
            changed = ctx.changed
            verified = if (targetPackage != null) {
                VerificationPolicy.launchVerified(targetPackage, after.snapshot)
            } else {
                VerificationPolicy.conditionMet(expect, ctx)
            }
        }
        return VerifyOutcome(verified, changed, after, interrupted, (now() - started).coerceAtLeast(0))
    }
}

/** Pure planning result for one drawing or annotation action. */
internal sealed interface DrawingActionPlan {
    data class Ready(val request: DrawingRequest) : DrawingActionPlan
    data class Failed(val status: String, val message: String, val data: JSONObject? = null) : DrawingActionPlan
    data class Skipped(val status: String, val message: String) : DrawingActionPlan
}

/** Builds overlay requests from validated drawing actions without touching the overlay. */
internal object DrawingActionPlanner {
    fun plan(
        action: AgentAction,
        snapshot: ScreenSnapshot,
        autoAnnotationsAllowed: Boolean,
        autoAnnotationReady: Boolean,
        annotationDurationMs: Long,
    ): DrawingActionPlan = when (action) {
        is AnnotateElementAction -> prepareAnnotation(
            action, snapshot, autoAnnotationsAllowed, autoAnnotationReady, annotationDurationMs,
        )
        is DrawShapeAction -> {
            val element = action.element
            val plan = DrawingPlan(
                elements = listOf(element),
                keep = action.keep,
                durationMs = action.durationMs,
                color = element.color,
                strokeWidth = element.strokeWidth,
            )
            DrawingActionPlan.Ready(
                DrawingRequest.Draw(plan, persistent = action.keep, visibleMs = action.durationMs),
            )
        }
        is DrawDiagramAction -> {
            val plan = action.plan
            val keep = plan.keep ?: action.keep
            val duration = plan.durationMs ?: action.durationMs
            DrawingActionPlan.Ready(
                DrawingRequest.Draw(
                    plan = plan.copy(keep = keep, durationMs = duration),
                    persistent = keep,
                    visibleMs = duration,
                ),
            )
        }
        is StyleDrawingAction -> DrawingActionPlan.Ready(
            DrawingRequest.Style(
                selector = action.selector,
                color = action.color,
                strokeWidth = action.strokeWidth,
                animationSpeed = action.animationSpeed,
                visibleMs = action.durationMs,
            ),
        )
        is TransformDrawingAction -> DrawingActionPlan.Ready(
            DrawingRequest.Transform(
                selector = action.selector,
                dx = action.dx,
                dy = action.dy,
                widthScale = action.widthScale,
                heightScale = action.heightScale,
            ),
        )
        is RemoveDrawingAction -> DrawingActionPlan.Ready(DrawingRequest.Remove(action.selector))
        ClearDrawingsAction -> DrawingActionPlan.Ready(DrawingRequest.Clear(elementOnly = false))
        ClearAnnotationsAction -> DrawingActionPlan.Ready(DrawingRequest.Clear(elementOnly = true))
        UndoAnnotationAction -> DrawingActionPlan.Ready(DrawingRequest.Undo)
        RedoAnnotationAction -> DrawingActionPlan.Ready(DrawingRequest.Redo)
        StopDrawingAction -> DrawingActionPlan.Ready(DrawingRequest.Stop)
        is KeepDrawingAction -> DrawingActionPlan.Ready(DrawingRequest.Keep(action.selector))
        else -> DrawingActionPlan.Failed("unsupported", "Unsupported drawing action.")
    }

    private fun prepareAnnotation(
        action: AnnotateElementAction,
        snapshot: ScreenSnapshot,
        autoAnnotationsAllowed: Boolean,
        autoAnnotationReady: Boolean,
        annotationDurationMs: Long,
    ): DrawingActionPlan {
        if (action.auto && !autoAnnotationsAllowed) {
            return DrawingActionPlan.Skipped(
                "auto_disabled",
                "Automatic annotations are disabled in settings. Continue or finish the task.",
            )
        }
        if (action.auto && !autoAnnotationReady) {
            return DrawingActionPlan.Skipped(
                "auto_limited",
                "Automatic annotation skipped to keep annotations occasional. Continue or finish the task.",
            )
        }
        val version = action.screenVersion
        if (version != null && version != snapshot.version) {
            return DrawingActionPlan.Failed(
                "stale",
                "screenVersion $version is stale; the latest observed version is ${snapshot.version}. No annotation was drawn.",
            )
        }
        val sw = snapshot.screenWidth
        val sh = snapshot.screenHeight
        var rect: NormalizedRect? = null
        var role = ""
        var label = ""
        var resourceShort = ""
        val id = action.elementId
        if (id != null) {
            if (version == null) {
                return DrawingActionPlan.Failed("invalid", "screen_version is required with element_id.")
            }
            val element = snapshot.element(id)
                ?: return DrawingActionPlan.Failed(
                    "missing_element",
                    "Element $id is not present in screenVersion ${snapshot.version}. No annotation was drawn.",
                )
            if (element.bounds.isEmpty || sw <= 0 || sh <= 0) {
                return DrawingActionPlan.Failed("not_visible", "Element $id has no visible bounds to annotate.")
            }
            rect = NormalizedRect(
                element.bounds.left.toFloat() / sw * 1000f,
                element.bounds.top.toFloat() / sh * 1000f,
                element.bounds.right.toFloat() / sw * 1000f,
                element.bounds.bottom.toFloat() / sh * 1000f,
            ).normalized().clamped()
            role = element.role
            label = element.label
            resourceShort = element.resourceShort
        } else {
            val query = action.targetLabel ?: action.targetText
            if (query != null) {
                if (version == null) {
                    return DrawingActionPlan.Failed(
                        "invalid", "screen_version is required with target_label or target_text.",
                    )
                }
                val resolution = TextTargetResolver.resolve(snapshot, query, action.occurrence)
                if (!resolution.ok) {
                    if (action.auto) return DrawingActionPlan.Skipped(resolution.status, resolution.message)
                    return DrawingActionPlan.Failed(resolution.status, resolution.message, resolution.toJson())
                }
                val match = resolution.match
                    ?: return DrawingActionPlan.Failed("not_found", "The text target could not be located.")
                rect = match.rect
                val element = match.elementId?.let { snapshot.element(it) }
                role = element?.role ?: match.role
                label = element?.label ?: match.label
                resourceShort = element?.resourceShort ?: match.resourceShort
            } else {
                rect = action.rect
            }
        }
        val targetRect = rect
            ?: return DrawingActionPlan.Failed("invalid", "element_id, target_label, target_text or rect is required.")
        if (targetRect.width <= 0f || targetRect.height <= 0f) {
            return DrawingActionPlan.Failed("invalid", "The annotation target has no visible area.")
        }
        val persistent = if (action.auto) false else action.keep
        val visibleMs = when {
            action.auto -> (action.durationMs ?: annotationDurationMs).coerceIn(1500L, 4000L)
            action.keep -> null
            else -> action.durationMs ?: annotationDurationMs
        }
        return DrawingActionPlan.Ready(
            DrawingRequest.Annotate(
                packageName = snapshot.packageName,
                role = role,
                label = label,
                resourceShort = resourceShort,
                rect = targetRect,
                shape = action.shape,
                text = action.text,
                color = action.color,
                strokeWidth = action.strokeWidth,
                auto = action.auto,
                persistent = persistent,
                visibleMs = visibleMs,
                animationSpeed = action.animationSpeed,
            ),
        )
    }
}
