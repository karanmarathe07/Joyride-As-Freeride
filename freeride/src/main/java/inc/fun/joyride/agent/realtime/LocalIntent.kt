package inc.`fun`.joyride.agent.realtime

/**
 * Deterministic, low-risk Android commands that can be recognised locally from streaming speech
 * without waiting for a cloud model round trip.
 *
 * [stableMs] is how long the recognised clause must stay unchanged before it is auto-committed
 * while the user is still speaking. [repeatWindowMs] suppresses the same command arriving again
 * from repeated partial transcripts within the same turn.
 */
enum class LocalIntentKind(val wire: String, val stableMs: Long, val repeatWindowMs: Long) {
    OPEN_APP("open_app", 350L, 20_000L),
    BACK("back", 220L, 1_200L),
    HOME("home", 220L, 1_200L),
    SCROLL_UP("scroll_up", 220L, 1_000L),
    SCROLL_DOWN("scroll_down", 220L, 1_000L),
    OPEN_SEARCH("open_search", 380L, 2_500L),
    CLOSE_KEYBOARD("close_keyboard", 350L, 1_500L),
    PRESS_KEY("press_key", 320L, 1_500L),
    TAP_LABEL("tap_label", 450L, 4_000L),
    SEARCH_FOR("search_for", 480L, 5_000L),
    STOP("stop", 140L, 1_200L),
    WAIT("wait", 240L, 2_000L),
    RESUME("resume", 200L, 1_500L);

    val isControl: Boolean get() = this == STOP || this == WAIT || this == RESUME
}

data class LocalIntent(
    val kind: LocalIntentKind,
    val argument: String = "",
    val sourceText: String = "",
    /** True when the clause touches messaging, payments, deletion, security or similar. */
    val sensitive: Boolean = false,
) {
    val isSafeToAutoExecute: Boolean get() = !sensitive && !kind.isControl
}

sealed interface ClauseParse {
    data class Command(val intent: LocalIntent) : ClauseParse
    data class Negated(val intent: LocalIntent) : ClauseParse
    /** Clause mentions a sensitive action or is not a deterministic local command. */
    data class Ignored(val sensitive: Boolean) : ClauseParse
}

/**
 * Grammar-based local command parser. It never invents arguments: anything that does not match a
 * known deterministic pattern is returned as [ClauseParse.Ignored] so the cloud model handles it.
 */
object LocalCommandParser {
    private val sensitiveWords = Regex(
        "\\b(send|message|text\\s+(?:him|her|them|me|\\w+)|reply|forward|post|publish|tweet|share|submit|" +
            "comment|upload|export|delete|erase|remove|trash|discard|wipe|reset|uninstall|install|update|" +
            "pay|payment|buy|purchase|checkout|order|subscribe|donate|transfer|withdraw|recharge|book|" +
            "call|dial|record|confirm|approve|authorize|allow|grant|accept|agree|login|log\\s+in|sign\\s+in|" +
            "sign\\s+out|log\\s+out|logout|password|passcode|otp|pin\\b|cvv|card|bank|upi|security|privacy|" +
            "permission|unknown\\s+sources|factory\\s+reset|format)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val negationPrefix = Regex(
        "^(?:please\\s+)?(?:don'?t|do\\s+not|never|avoid|stop\\s+me\\s+from)\\s+(.+)$",
        RegexOption.IGNORE_CASE,
    )

    private fun stopRegex(assistantName: String): Regex {
        val words = assistantName.trim().lowercase().split(Regex("\\s+"))
            .filter { it.isNotEmpty() }.joinToString("\\s+") { Regex.escape(it) }
        val names = listOf("freeride", "free\\s+ride", words).filter { it.isNotEmpty() }.distinct()
        return Regex(
            "^(?:stop|stop\\s+it|stop\\s+that|cancel|cancel\\s+that|abort|halt|never\\s*mind|nevermind|" +
                "forget\\s+it|that'?s\\s+enough|enough|shut\\s+up|stop\\s+(?:${names.joinToString("|")}))$",
            RegexOption.IGNORE_CASE,
        )
    }
    private val waitRegex = Regex(
        "^(?:wait|wait\\s+a\\s+(?:second|moment|minute)|hold\\s+on|hold\\s+up|one\\s+moment|" +
            "give\\s+me\\s+a\\s+(?:second|moment))$",
        RegexOption.IGNORE_CASE,
    )
    private val resumeRegex = Regex(
        "^(?:resume|continue|go\\s+on|keep\\s+going|carry\\s+on)$",
        RegexOption.IGNORE_CASE,
    )

    private val backRegex = Regex(
        "^(?:(?:go|navigate)\\s+)?back(?:\\s+one\\s+screen)?$|^(?:press|tap|hit|click)\\s+back$",
        RegexOption.IGNORE_CASE,
    )
    private val homeRegex = Regex(
        "^(?:go\\s+)?home(?:\\s+screen)?$|^go\\s+to\\s+(?:the\\s+)?home(?:\\s+screen)?$|^(?:press|tap|hit|click)\\s+home$",
        RegexOption.IGNORE_CASE,
    )
    private val scrollRegex = Regex(
        "^(?:scroll|swipe)\\s+(up|down)(?:\\s+a\\s+bit)?$",
        RegexOption.IGNORE_CASE,
    )
    private val closeKeyboardRegex = Regex(
        "^(?:close|hide|dismiss|put\\s+away)\\s+(?:the\\s+)?keyboard$",
        RegexOption.IGNORE_CASE,
    )
    private val pressKeyRegex = Regex(
        "^(?:press|hit|tap|click)\\s+(?:the\\s+)?(enter|return|done|next|previous|tab|escape|delete|backspace)$",
        RegexOption.IGNORE_CASE,
    )
    private val openSearchRegex = Regex(
        "^(?:(?:open|show|focus|bring\\s+up|tap|click|press|hit)\\s+(?:the\\s+)?search(?:\\s+(?:bar|box|field|button|icon))?|search|search\\s+bar)$",
        RegexOption.IGNORE_CASE,
    )
    private val searchForRegex = Regex(
        "^(?:search|look\\s+up|look\\s+for|find)\\s+(?:for\\s+)?(.+)$",
        RegexOption.IGNORE_CASE,
    )
    private val tapRegex = Regex(
        "^(?:tap|click|select|choose|hit)\\s+(?:on\\s+)?(?:the\\s+)?(.+?)(?:\\s+(?:button|tab|icon))?$",
        RegexOption.IGNORE_CASE,
    )
    private val openAppRegex = Regex(
        "^(?:open|launch|start|run|go\\s+to|switch\\s+to)\\s+(?:the\\s+)?(.+?)(?:\\s+app)?$",
        RegexOption.IGNORE_CASE,
    )
    private val fillerPrefix = Regex(
        "^(?:(?:ok|okay|now|so)\\s*,?\\s*|(?:hey|hi)\\s+(?:joyride|freeride|assistant)[,\\s]+)+",
        RegexOption.IGNORE_CASE,
    )
    private val trailingInstead = Regex("\\s+instead$", RegexOption.IGNORE_CASE)
    private val trailingPlease = Regex("[,\\s]+please$", RegexOption.IGNORE_CASE)
    private val trailingConjunction = Regex("\\s+(?:and|then|also|to|with)$", RegexOption.IGNORE_CASE)
    private val punctuation = Regex("^[\\s,.;:!?\"'“”‘’]+|[\\s,.;:!?\"'“”‘’]+$")
    private val nonAppTargets = setOf(
        "it", "this", "that", "them", "typing", "searching", "scrolling", "again", "over", "something", "anything",
        "the", "a", "an", "my", "your", "for",
    )
    private val incompleteArgs = setOf("for", "the", "a", "an", "to", "it", "this", "that", "on", "something", "anything")
    private val coordinateLike = Regex("^(?:at\\s+)?-?\\d", RegexOption.IGNORE_CASE)

    fun containsSensitive(text: String): Boolean = sensitiveWords.containsMatchIn(text)

    fun normalizeArg(raw: String): String = raw.trim().replace(Regex("\\s+"), " ").lowercase()

    fun fingerprint(kind: LocalIntentKind, argument: String): String =
        kind.wire + "|" + normalizeArg(argument)

    fun fingerprintOf(intent: LocalIntent, canonicalApp: (String) -> String = { normalizeArg(it) }): String =
        when (intent.kind) {
            LocalIntentKind.OPEN_APP -> fingerprint(intent.kind, canonicalApp(intent.argument))
            LocalIntentKind.TAP_LABEL, LocalIntentKind.SEARCH_FOR ->
                fingerprint(intent.kind, normalizeArg(intent.argument))
            else -> fingerprint(intent.kind, normalizeArg(intent.argument))
        }

    /** Parses one clause (already split from the streamed transcript). */
    fun parseClause(rawClause: String, assistantName: String = "Freeride"): ClauseParse {
        var clause = rawClause.replace(punctuation, "").trim()
        if (clause.isEmpty()) return ClauseParse.Ignored(false)
        clause = clause.replace(fillerPrefix, "").trim()
        clause = clause.replace(trailingInstead, "").replace(trailingPlease, "").trim()
        while (trailingConjunction.containsMatchIn(clause)) {
            clause = clause.replace(trailingConjunction, "").trim()
        }
        if (clause.isEmpty()) return ClauseParse.Ignored(false)

        val sensitiveContext = containsSensitive(clause)

        // "never mind" is a stop command, not a negated command.
        if (stopRegex(assistantName).matches(clause)) {
            return ClauseParse.Command(LocalIntent(LocalIntentKind.STOP, sourceText = clause))
        }
        if (waitRegex.matches(clause)) {
            return ClauseParse.Command(LocalIntent(LocalIntentKind.WAIT, sourceText = clause))
        }
        if (resumeRegex.matches(clause)) {
            return ClauseParse.Command(LocalIntent(LocalIntentKind.RESUME, sourceText = clause))
        }

        negationPrefix.matchEntire(clause)?.let { match ->
            val inner = match.groupValues[1].trim()
            val parsed = parsePositive(inner, sensitiveContext)
            if (parsed is ClauseParse.Command) {
                return ClauseParse.Negated(parsed.intent.copy(sensitive = false))
            }
            return ClauseParse.Ignored(sensitiveContext || containsSensitive(inner))
        }

        return parsePositive(clause, sensitiveContext)
    }

    private fun parsePositive(clause: String, sensitiveContext: Boolean): ClauseParse {
        backRegex.matchEntire(clause)?.let {
            return command(LocalIntentKind.BACK, sourceText = clause, sensitive = sensitiveContext)
        }
        homeRegex.matchEntire(clause)?.let {
            return command(LocalIntentKind.HOME, sourceText = clause, sensitive = sensitiveContext)
        }
        scrollRegex.matchEntire(clause)?.let { match ->
            val kind = if (match.groupValues[1].equals("up", true)) LocalIntentKind.SCROLL_UP else LocalIntentKind.SCROLL_DOWN
            return command(kind, sourceText = clause, sensitive = sensitiveContext)
        }
        closeKeyboardRegex.matchEntire(clause)?.let {
            return command(LocalIntentKind.CLOSE_KEYBOARD, sourceText = clause, sensitive = sensitiveContext)
        }
        pressKeyRegex.matchEntire(clause)?.let { match ->
            val key = match.groupValues[1].lowercase().let { if (it == "return") "enter" else it }
            return command(LocalIntentKind.PRESS_KEY, argument = key, sourceText = clause, sensitive = sensitiveContext)
        }
        if (openSearchRegex.matches(clause)) {
            return command(LocalIntentKind.OPEN_SEARCH, sourceText = clause, sensitive = sensitiveContext)
        }
        // "search for Rahul" must be checked before the generic "search" open-search form; the
        // regex requires an argument so bare "search" is already handled above.
        searchForRegex.matchEntire(clause)?.let { match ->
            val query = cleanArgument(match.groupValues[1])
            if (query.isNotEmpty() && query.lowercase() !in incompleteArgs && !query.equals("search", true)) {
                return command(
                    LocalIntentKind.SEARCH_FOR,
                    argument = query,
                    sourceText = clause,
                    sensitive = sensitiveContext || containsSensitive(query),
                )
            }
        }
        tapRegex.matchEntire(clause)?.let { match ->
            val label = cleanArgument(match.groupValues[1])
            if (label.isNotEmpty() && label.lowercase() !in incompleteArgs && !coordinateLike.containsMatchIn(label)) {
                return command(
                    LocalIntentKind.TAP_LABEL,
                    argument = label,
                    sourceText = clause,
                    sensitive = sensitiveContext || containsSensitive(label),
                )
            }
            return ClauseParse.Ignored(sensitiveContext)
        }
        openAppRegex.matchEntire(clause)?.let { match ->
            val app = cleanArgument(match.groupValues[1])
            if (app.isEmpty() || app.lowercase() in nonAppTargets || coordinateLike.containsMatchIn(app)) {
                return ClauseParse.Ignored(sensitiveContext)
            }
            return command(
                LocalIntentKind.OPEN_APP,
                argument = app,
                sourceText = clause,
                sensitive = sensitiveContext || containsSensitive(app),
            )
        }
        return ClauseParse.Ignored(sensitiveContext)
    }

    private fun command(
        kind: LocalIntentKind,
        argument: String = "",
        sourceText: String,
        sensitive: Boolean,
    ): ClauseParse {
        val safeArg = if (kind == LocalIntentKind.SEARCH_FOR || kind == LocalIntentKind.TAP_LABEL || kind == LocalIntentKind.OPEN_APP) {
            cleanArgument(argument)
        } else {
            argument
        }
        return ClauseParse.Command(
            LocalIntent(kind = kind, argument = safeArg.take(80), sourceText = sourceText, sensitive = sensitive),
        )
    }

    private fun cleanArgument(raw: String): String {
        var value = raw.replace(punctuation, "").replace(trailingPlease, "").trim()
        value = value.replace(Regex("^[\"']+|[\"']+$"), "").trim()
        return value.replace(Regex("\\s+"), " ").take(80)
    }
}
