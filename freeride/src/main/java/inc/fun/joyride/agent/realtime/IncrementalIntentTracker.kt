package inc.`fun`.joyride.agent.realtime

/** Result of checking a cloud (Gemini) tool call against locally handled / cancelled work. */
enum class ClaimDecision {
    PROCEED,
    /** The same action was already started, executed locally, or executed by an earlier tool call. */
    DUPLICATE,
    /** The user corrected, negated or stopped this instruction. */
    SUPERSEDED,
    /** The user said "wait"; hold actions until "resume" or a new command. */
    PAUSED,
    /** The user said "stop"; block actions until the turn ends or a new command is spoken. */
    BLOCKED,
}

data class CommitEvent(
    val intent: LocalIntent,
    val fingerprint: String,
    val clause: String,
    val firstSeenAt: Long,
    val committedAt: Long,
)

data class TrackerUpdate(
    val commits: List<CommitEvent> = emptyList(),
    val provisional: List<LocalIntent> = emptyList(),
    val superseded: List<String> = emptyList(),
    val negated: List<String> = emptyList(),
    val stop: Boolean = false,
    val paused: Boolean = false,
    val resumed: Boolean = false,
    val correction: Boolean = false,
)

/**
 * Pure state machine that turns a growing partial transcript into committed, safe local intents.
 *
 * Rules:
 *  - Clauses separated by "and/then/," are complete and commit immediately when safe.
 *  - The trailing clause commits once its text has been unchanged for the kind's stability window
 *    (driven by [tick]) or when the final transcript arrives.
 *  - Sensitive clauses are never auto-committed.
 *  - Corrections ("actually", "no,", "I mean") and negations ("don't ...") supersede the old
 *    intent so a delayed cloud tool call cannot execute it later.
 *  - Repeats within the same turn are de-duplicated by fingerprint.
 */
class IncrementalIntentTracker(
    private val clock: () -> Long,
    private val canonicalApp: (String) -> String = { LocalCommandParser.normalizeArg(it) },
    private val supersedeTtlMs: Long = 45_000L,
    private val assistantName: () -> String = { "Freeride" },
) {
    private data class Pending(
        val clause: String,
        val intent: LocalIntent,
        val fingerprint: String,
        val firstSeenAt: Long,
        val turnId: Long,
    )

    private var lastText = ""
    private var lastChangeAt = 0L
    private var pending: Pending? = null
    private var turnId = 0L
    private var newTurn = true
    private var paused = false
    private var stopBlocked = false

    private val firstSeen = HashMap<String, Long>()
    private val committedAt = HashMap<String, Long>()
    private val committedTurn = HashMap<String, Long>()
    private val supersededAt = HashMap<String, Long>()
    private val localStarted = HashMap<String, Long>()
    private val localExecuted = HashMap<String, Long>()
    private val modelExecuted = HashMap<String, Long>()

    private val correctionMarker = Regex(
        "(?i)\\b(actually|i\\s+mean|rather|no\\s*,|nope\\s*,?|no\\s+i\\s+mean|" +
            "no(?=\\s+(?:open|launch|search|scroll|tap|click|press|go|close|hide|type|select|choose)\\b))",
    )
    private val clauseSeparator = Regex(
        "(?i)(?:,\\s*|;\\s*|\\.\\s+|\\s+(?:and\\s+then|then)\\s+|" +
            "\\s+and\\s+(?=(?:open|launch|start|run|go|scroll|swipe|search|look|find|tap|click|press|hit|" +
            "select|choose|close|hide|dismiss|wait|stop|cancel|resume|continue|never\\s*mind)\\b))",
    )
    private val punctuation = Regex("^[\\s,.;:!?]+|[\\s,.;:!?]+$")

    val isPaused: Boolean get() = paused
    val isStopBlocked: Boolean get() = stopBlocked
    val currentTurnId: Long get() = turnId

    // ------------------------------------------------------------------ public API

    fun onPartial(fullText: String, now: Long = clock()): TrackerUpdate {
        val raw = fullText.trim()
        if (raw.isEmpty()) return TrackerUpdate()
        if (raw == lastText) return tick(now)
        lastText = raw
        lastChangeAt = now
        return evaluate(raw, now, final = false)
    }

    fun tick(now: Long = clock()): TrackerUpdate {
        val p = pending ?: return TrackerUpdate()
        if (p.intent.sensitive || !p.intent.isSafeToAutoExecute) return TrackerUpdate()
        if (now - lastChangeAt < p.intent.kind.stableMs) return TrackerUpdate()
        if (isStaleForCommit(p.fingerprint, now, p.turnId)) return TrackerUpdate()
        pending = null
        return commit(p.intent, p.fingerprint, p.clause, p.firstSeenAt, now, p.turnId)
    }

    fun onFinal(fullText: String, now: Long = clock()): TrackerUpdate {
        val raw = fullText.trim()
        if (raw.isEmpty()) return TrackerUpdate()
        if (raw != lastText) {
            lastText = raw
            lastChangeAt = now
        }
        return evaluate(raw, now, final = true)
    }

    fun onInterrupted() {
        pending = null
    }

    /** Local voice stop: block cloud calls from the stopped task until a new command arrives. */
    fun forceStop(now: Long = clock()) {
        pending = null
        paused = false
        stopBlocked = true
        supersededAt.entries.removeIf { now - it.value >= supersedeTtlMs }
    }

    fun clearStop() {
        stopBlocked = false
    }

    fun onTurnComplete(now: Long = clock()) {
        turnId++
        newTurn = true
        lastText = ""
        lastChangeAt = 0L
        pending = null
        firstSeen.clear()
        stopBlocked = false
        supersededAt.entries.removeIf { now - it.value >= supersedeTtlMs }
        committedAt.entries.removeIf { now - it.value > 120_000L }
        committedTurn.entries.removeIf { (committedAt[it.key] ?: 0L) == 0L }
        localStarted.entries.removeIf { now - it.value > 30_000L }
        localExecuted.entries.removeIf { now - it.value > 60_000L }
        modelExecuted.entries.removeIf { now - it.value > 60_000L }
    }

    /** Checks a cloud tool call fingerprint against local/cancelled state. */
    fun claim(fingerprint: String, now: Long = clock()): ClaimDecision {
        if (paused) return ClaimDecision.PAUSED
        if (stopBlocked) return ClaimDecision.BLOCKED
        val superseded = supersededAt[fingerprint]
        if (superseded != null && now - superseded < supersedeTtlMs) return ClaimDecision.SUPERSEDED
        val started = localStarted[fingerprint]
        if (started != null && now - started < 12_000L) return ClaimDecision.DUPLICATE
        val local = localExecuted[fingerprint]
        if (local != null && now - local < claimWindow(fingerprint)) return ClaimDecision.DUPLICATE
        return ClaimDecision.PROCEED
    }

    fun noteLocalStarted(fingerprint: String, now: Long = clock()) {
        localStarted[fingerprint] = now
    }

    fun noteLocalFailed(fingerprint: String) {
        localStarted.remove(fingerprint)
    }

    fun noteLocalExecuted(fingerprint: String, now: Long = clock()) {
        localStarted.remove(fingerprint)
        localExecuted[fingerprint] = now
    }

    fun noteModelExecuted(fingerprint: String, now: Long = clock()) {
        modelExecuted[fingerprint] = now
    }

    /** True when a local dispatch should be skipped because the model (or an earlier local call) did it. */
    fun alreadyHandled(fingerprint: String, now: Long = clock()): Boolean {
        val local = localExecuted[fingerprint]
        if (local != null && now - local < claimWindow(fingerprint)) return true
        val model = modelExecuted[fingerprint]
        if (model != null && now - model < claimWindow(fingerprint)) return true
        return false
    }

    /** True when the model already executed this fingerprint recently (dedupe inside the action lock). */
    fun modelHandled(fingerprint: String, now: Long = clock()): Boolean {
        val t = modelExecuted[fingerprint] ?: return false
        return now - t < claimWindow(fingerprint)
    }

    fun isSuperseded(fingerprint: String, now: Long = clock()): Boolean {
        val t = supersededAt[fingerprint] ?: return false
        return now - t < supersedeTtlMs
    }

    // ------------------------------------------------------------------ evaluation

    private fun evaluate(raw: String, now: Long, final: Boolean): TrackerUpdate {
        val commits = ArrayList<CommitEvent>()
        val provisional = ArrayList<LocalIntent>()
        val superseded = ArrayList<String>()
        val negated = ArrayList<String>()
        var stop = false
        var pause = false
        var resume = false
        var correction = false

        var text = raw
        var explicitCorrection = false
        val marker = correctionMarker.find(raw)
        if (marker != null) {
            val before = raw.substring(0, marker.range.first).trim()
            val after = raw.substring(marker.range.last + 1).trim().trimStart(',', ':', '.', ' ')
            if (before.isEmpty()) {
                // "Actually, open Telegram" - just drop the leading marker.
                text = after
                explicitCorrection = after.isNotEmpty()
            } else if (after.isNotEmpty()) {
                // "open WhatsApp, actually open Telegram" - supersede everything before the marker.
                explicitCorrection = true
                correction = true
                for (clause in splitClauses(before)) {
                    val fp = fingerprintForClause(clause) ?: continue
                    supersededAt[fp] = now
                    superseded += fp
                }
                text = after
            }
            // A trailing "instead" is stripped by the parser, so it is not treated as a correction.
        }

        val clauses = splitClauses(text)
        var newPending: Pending? = null
        val endsSentence = text.trimEnd().lastOrNull()?.let { it in SENTENCE_END } ?: false
        val allowReissue = explicitCorrection || newTurn

        clauses.forEachIndexed { index, clause ->
            val clauseText = clause.trim()
            if (clauseText.isEmpty()) return@forEachIndexed
            when (val parsed = LocalCommandParser.parseClause(clauseText, assistantName())) {
                is ClauseParse.Ignored -> Unit
                is ClauseParse.Negated -> {
                    val fp = LocalCommandParser.fingerprintOf(parsed.intent, canonicalApp)
                    supersededAt[fp] = now
                    superseded += fp
                    negated += fp
                    if (pending?.fingerprint == fp) pending = null
                }
                is ClauseParse.Command -> {
                    val intent = parsed.intent
                    val fp = LocalCommandParser.fingerprintOf(intent, canonicalApp)
                    if (allowReissue) supersededAt.remove(fp)
                    if (isStaleForCommit(fp, now, turnId)) return@forEachIndexed

                    if (intent.sensitive) {
                        provisional += intent
                        return@forEachIndexed
                    }

                    val complete = index < clauses.lastIndex || final || endsSentence || intent.kind.isControl
                    if (complete) {
                        when (intent.kind) {
                            LocalIntentKind.STOP -> {
                                stopBlocked = true
                                stop = true
                                pending = null
                                commits += CommitEvent(intent, fp, clauseText, firstSeen(clauseText, now), now)
                            }
                            LocalIntentKind.WAIT -> {
                                paused = true
                                pause = true
                                pending = null
                                commits += CommitEvent(intent, fp, clauseText, firstSeen(clauseText, now), now)
                            }
                            LocalIntentKind.RESUME -> {
                                paused = false
                                resume = true
                                pending = null
                                commits += CommitEvent(intent, fp, clauseText, firstSeen(clauseText, now), now)
                            }
                            else -> {
                                // A new command after "stop"/"wait" overrides the hold.
                                if (stopBlocked) stopBlocked = false
                                if (paused) paused = false
                                committedAt[fp] = now
                                committedTurn[fp] = turnId
                                commits += CommitEvent(intent, fp, clauseText, firstSeen(clauseText, now), now)
                            }
                        }
                    } else {
                        newPending = Pending(clauseText, intent, fp, firstSeen(clauseText, now), turnId)
                        provisional += intent
                    }
                }
            }
        }
        pending = newPending
        newTurn = false
        return TrackerUpdate(
            commits = commits,
            provisional = provisional,
            superseded = superseded,
            negated = negated,
            stop = stop,
            paused = pause,
            resumed = resume,
            correction = correction,
        )
    }

    private fun commit(
        intent: LocalIntent,
        fp: String,
        clause: String,
        firstSeenAt: Long,
        now: Long,
        forTurn: Long,
    ): TrackerUpdate {
        return when (intent.kind) {
            LocalIntentKind.STOP -> {
                stopBlocked = true
                pending = null
                TrackerUpdate(
                    commits = listOf(CommitEvent(intent, fp, clause, firstSeenAt, now)),
                    stop = true,
                )
            }
            LocalIntentKind.WAIT -> {
                paused = true
                pending = null
                TrackerUpdate(
                    commits = listOf(CommitEvent(intent, fp, clause, firstSeenAt, now)),
                    paused = true,
                )
            }
            LocalIntentKind.RESUME -> {
                paused = false
                pending = null
                TrackerUpdate(
                    commits = listOf(CommitEvent(intent, fp, clause, firstSeenAt, now)),
                    resumed = true,
                )
            }
            else -> {
                if (stopBlocked) stopBlocked = false
                if (paused) paused = false
                committedAt[fp] = now
                committedTurn[fp] = forTurn
                TrackerUpdate(commits = listOf(CommitEvent(intent, fp, clause, firstSeenAt, now)))
            }
        }
    }

    private fun isStaleForCommit(fp: String, now: Long, forTurn: Long): Boolean {
        val last = committedAt[fp] ?: return false
        // Once committed in this utterance it is never committed again, even if the model takes a
        // long turn before turnComplete re-evaluates the accumulated transcript.
        if (committedTurn[fp] == forTurn) return true
        return now - last < 1_200L
    }

    private fun repeatWindow(fp: String): Long = when (fp.substringBefore('|')) {
        LocalIntentKind.OPEN_APP.wire -> LocalIntentKind.OPEN_APP.repeatWindowMs
        LocalIntentKind.BACK.wire -> LocalIntentKind.BACK.repeatWindowMs
        LocalIntentKind.HOME.wire -> LocalIntentKind.HOME.repeatWindowMs
        LocalIntentKind.SCROLL_UP.wire -> LocalIntentKind.SCROLL_UP.repeatWindowMs
        LocalIntentKind.SCROLL_DOWN.wire -> LocalIntentKind.SCROLL_DOWN.repeatWindowMs
        LocalIntentKind.OPEN_SEARCH.wire -> LocalIntentKind.OPEN_SEARCH.repeatWindowMs
        LocalIntentKind.CLOSE_KEYBOARD.wire -> LocalIntentKind.CLOSE_KEYBOARD.repeatWindowMs
        LocalIntentKind.PRESS_KEY.wire -> LocalIntentKind.PRESS_KEY.repeatWindowMs
        LocalIntentKind.TAP_LABEL.wire -> LocalIntentKind.TAP_LABEL.repeatWindowMs
        LocalIntentKind.SEARCH_FOR.wire -> LocalIntentKind.SEARCH_FOR.repeatWindowMs
        LocalIntentKind.STOP.wire -> LocalIntentKind.STOP.repeatWindowMs
        LocalIntentKind.WAIT.wire -> LocalIntentKind.WAIT.repeatWindowMs
        LocalIntentKind.RESUME.wire -> LocalIntentKind.RESUME.repeatWindowMs
        else -> 1_500L
    }

    private fun claimWindow(fp: String): Long = when (fp.substringBefore('|')) {
        LocalIntentKind.OPEN_APP.wire -> 15_000L
        LocalIntentKind.SEARCH_FOR.wire -> 8_000L
        LocalIntentKind.TAP_LABEL.wire -> 5_000L
        LocalIntentKind.OPEN_SEARCH.wire -> 3_000L
        else -> 2_000L
    }

    private fun firstSeen(clause: String, now: Long): Long {
        val key = clause.lowercase()
        val existing = firstSeen[key]
        if (existing != null) return existing
        if (firstSeen.size > 64) firstSeen.clear()
        firstSeen[key] = now
        return now
    }

    private fun fingerprintForClause(clause: String): String? =
        when (val parsed = LocalCommandParser.parseClause(clause, assistantName())) {
            is ClauseParse.Command -> LocalCommandParser.fingerprintOf(parsed.intent, canonicalApp)
            is ClauseParse.Negated -> LocalCommandParser.fingerprintOf(parsed.intent, canonicalApp)
            is ClauseParse.Ignored -> null
        }

    private fun splitClauses(text: String): List<String> =
        text.split(clauseSeparator).map { it.trim() }.filter { it.isNotEmpty() }

    private companion object {
        val SENTENCE_END = charArrayOf('.', '!', '?')
    }
}
