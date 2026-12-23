package inc.`fun`.joyride.agent.engine

import java.util.Locale

/**
 * Pure, unit-testable rules for reading, planning, committing and verifying one text field.
 *
 * Android code in [inc.`fun`.joyride.skydive.SkydiveEditor] and the executor only read the
 * current editor state locally and call these rules. Full personal values never enter
 * [ScreenSnapshot] or model-facing payloads.
 */
enum class EditorKind { EMPTY, HINT_ONLY, POPULATED, UNREADABLE }

/**
 * Full local reading of one editor. [text] is null when the value cannot be read (IME-only
 * keyboard editor, missing node or secured field) and must never be guessed from a snapshot.
 */
data class EditorReading(
    val text: String? = null,
    val hintOnly: Boolean = false,
    val selectionStart: Int = -1,
    val selectionEnd: Int = -1,
    val selectionKnown: Boolean = false,
    val imeOnly: Boolean = false,
    val secured: Boolean = false,
    val fieldPresent: Boolean = true,
    val focused: Boolean = true,
    val validationError: String = "",
    val invalid: Boolean = false,
) {
    val kind: EditorKind
        get() = when {
            secured || text == null -> EditorKind.UNREADABLE
            hintOnly -> EditorKind.HINT_ONLY
            text.isEmpty() -> EditorKind.EMPTY
            else -> EditorKind.POPULATED
        }

    /** True only when the editor is confirmed empty or shows only its hint. */
    val confirmedEmpty: Boolean get() = kind == EditorKind.EMPTY || kind == EditorKind.HINT_ONLY

    val currentOrEmpty: String get() = if (confirmedEmpty) "" else text.orEmpty()

    val unreadable: Boolean get() = kind == EditorKind.UNREADABLE

    val selectionCoversAll: Boolean
        get() {
            if (!selectionKnown || selectionStart != 0) return false
            val length = currentOrEmpty.length
            return length == 0 || selectionEnd >= length
        }

    fun withValidation(error: String, isInvalid: Boolean): EditorReading =
        copy(validationError = error.ifBlank { validationError }, invalid = invalid || isInvalid)
}

enum class EditKind { REPLACE, APPEND }

/** One planned field commit. A plan never contains a destructive action for an unreadable field. */
sealed class TextEditPlan {
    abstract val expectedValue: String?

    data class Write(
        val kind: EditKind,
        val needsSelectAll: Boolean,
        val originalValue: String,
        override val expectedValue: String?,
        val literal: String,
        val imeOnly: Boolean = false,
        val literalTruncatedByField: Boolean = false,
        val selectionStart: Int = -1,
        val selectionEnd: Int = -1,
    ) : TextEditPlan()

    data class AlreadyPresent(
        val currentValue: String,
        override val expectedValue: String,
    ) : TextEditPlan()

    data class Blocked(val reason: String) : TextEditPlan() {
        override val expectedValue: String? = null
    }
}

object TextEditPlanner {
    /** Transport guard only. It is separate from any site word or character limit. */
    const val MAX_TYPED_CHARS = 4000

    fun plan(reading: EditorReading, text: String, replace: Boolean): TextEditPlan {
        if (text.isEmpty()) return TextEditPlan.Blocked("invalid_text")
        if (text.length > MAX_TYPED_CHARS) return TextEditPlan.Blocked("text_too_long")
        if (reading.secured) return TextEditPlan.Blocked("sensitive_field")
        if (reading.text == null) {
            // An IME-only editor can accept an append at its cursor, but a replacement would
            // require a blind selection and is refused. No value can be verified afterwards.
            if (reading.imeOnly && !replace) {
                return TextEditPlan.Write(
                    kind = EditKind.APPEND,
                    needsSelectAll = false,
                    originalValue = "",
                    expectedValue = null,
                    literal = text,
                    imeOnly = true,
                )
            }
            return TextEditPlan.Blocked("unreadable_field")
        }
        val current = reading.currentOrEmpty
        if (replace) {
            if (current == text) return TextEditPlan.AlreadyPresent(current, text)
            return TextEditPlan.Write(
                kind = EditKind.REPLACE,
                needsSelectAll = current.isNotEmpty(),
                originalValue = current,
                expectedValue = text,
                literal = text,
            )
        }
        // Append/insert at the actual selection. Never silently turn append into replace.
        val start = reading.selectionStart
        val end = reading.selectionEnd
        if (!reading.selectionKnown || start < 0 || end < start || end > current.length) {
            return TextEditPlan.Blocked("selection_unknown")
        }
        val expected = current.replaceRange(start, end, text)
        if (expected == current) return TextEditPlan.AlreadyPresent(current, current)
        return TextEditPlan.Write(
            kind = EditKind.APPEND,
            needsSelectAll = false,
            originalValue = current,
            expectedValue = expected,
            literal = text,
            selectionStart = start,
            selectionEnd = end,
        )
    }

    /** Immediate pre-commit guard: the selected range must cover the whole original value. */
    fun selectionCoversOriginal(reading: EditorReading, originalLength: Int): Boolean {
        if (originalLength <= 0) return true
        if (!reading.selectionKnown || reading.text == null) return false
        return reading.selectionStart == 0 && reading.selectionEnd >= originalLength &&
            originalLength == reading.currentOrEmpty.length
    }
}

/** Documented value formatting allowed for a known input mask. */
enum class FieldMask { NONE, PHONE }

object FieldValueCompare {
    private const val TYPE_CLASS_PHONE = 3
    private val phoneLabel = Regex(
        "\\b(phone|mobile|telephone|tel|whatsapp|contact\\s*(number|no\\.?|num)?)\\b",
        RegexOption.IGNORE_CASE,
    )

    fun maskFor(label: String, hint: String, resourceId: String, inputType: Int): FieldMask {
        if (inputType and 0x0F == TYPE_CLASS_PHONE) return FieldMask.PHONE
        val hay = "$label $hint $resourceId"
        return if (phoneLabel.containsMatchIn(hay)) FieldMask.PHONE else FieldMask.NONE
    }

    /**
     * Normalizes only documented formatting. Leading zeros, punctuation and line breaks stay
     * intact for every other field.
     */
    fun normalize(value: String, mask: FieldMask): String = when (mask) {
        FieldMask.NONE -> value
        FieldMask.PHONE -> value.filter { it.isDigit() || it == '+' }.trimStart('+')
    }

    fun matches(actual: String, expected: String, mask: FieldMask): Boolean =
        normalize(actual, mask) == normalize(expected, mask)
}

enum class TextStatus(val wire: String) {
    VERIFIED("verified"),
    VALIDATION_ERROR("validation_error"),
    FOCUS_LOST("focus_lost"),
    VALUE_MISMATCH("value_mismatch"),
    BLOCKED("blocked"),
    UNVERIFIED("unverified"),
}

data class TextVerdict(
    val status: TextStatus,
    val message: String,
    /** True only when the field is confirmed unchanged and still safe to try once more. */
    val canRetry: Boolean = false,
    val observedValue: String? = null,
    /** Validation message seen on screen when the status is VALIDATION_ERROR. */
    val validationError: String = "",
)

object TextPostcondition {
    fun evaluate(plan: TextEditPlan.Write, observation: EditorReading?, mask: FieldMask): TextVerdict {
        if (observation == null || !observation.fieldPresent) {
            return TextVerdict(
                TextStatus.FOCUS_LOST,
                "The field is no longer on screen, so the value could not be verified.",
                canRetry = false,
                observedValue = null,
            )
        }
        if (observation.validationError.isNotBlank() || observation.invalid) {
            return TextVerdict(
                TextStatus.VALIDATION_ERROR,
                "The page shows a validation error for this field.",
                canRetry = false,
                observedValue = observation.text,
                validationError = observation.validationError.ifBlank { if (observation.invalid) "invalid" else "" },
            )
        }
        if (observation.text == null) {
            return TextVerdict(
                TextStatus.UNVERIFIED,
                "The field value could not be read back, so the result is unverified.",
                canRetry = false,
                observedValue = null,
            )
        }
        val expected = plan.expectedValue
            ?: return TextVerdict(
                TextStatus.UNVERIFIED,
                "The committed value could not be verified for this editor.",
                canRetry = false,
                observedValue = observation.text,
            )
        val actual = observation.currentOrEmpty
        if (FieldValueCompare.matches(actual, expected, mask)) {
            return TextVerdict(
                TextStatus.VERIFIED,
                "Verified: the field contains the intended value.",
                observedValue = actual,
            )
        }
        if (!observation.focused) {
            return TextVerdict(
                TextStatus.FOCUS_LOST,
                "Focus left the field before the written value could be verified.",
                canRetry = false,
                observedValue = actual,
            )
        }
        val unchanged = actual == plan.originalValue ||
            (plan.kind == EditKind.REPLACE && plan.originalValue.isEmpty() && actual.isEmpty())
        return TextVerdict(
            TextStatus.VALUE_MISMATCH,
            "The field value does not match the intended value yet.",
            canRetry = unchanged && plan.kind == EditKind.REPLACE,
            observedValue = actual,
        )
    }
}

/**
 * Bounded verification session for one commit. Call [observe] with successive readings after
 * unrelated UI changes; it returns null while the commit may still be settling.
 */
class TextVerificationSession(
    val plan: TextEditPlan.Write,
    val mask: FieldMask = FieldMask.NONE,
    val timeoutMs: Long = 1800L,
    /**
     * When positive, a matching value is held briefly before it is reported verified so a
     * delayed page validation message can appear first. Tests that do not model delayed
     * validation keep the default of zero.
     */
    val validationSettleMs: Long = 0L,
) {
    var lastObservation: EditorReading? = null
        private set
    private var finalVerdict: TextVerdict? = null

    fun observe(elapsedMs: Long, observation: EditorReading?): TextVerdict? {
        lastObservation = observation
        val verdict = TextPostcondition.evaluate(plan, observation, mask)
        return when (verdict.status) {
            TextStatus.VERIFIED -> {
                if (elapsedMs < validationSettleMs) null
                else {
                    finalVerdict = verdict
                    verdict
                }
            }
            TextStatus.VALIDATION_ERROR, TextStatus.FOCUS_LOST -> {
                finalVerdict = verdict
                verdict
            }
            TextStatus.VALUE_MISMATCH -> {
                // A delayed commit can still arrive; an unrelated screen change never verifies it.
                if (elapsedMs >= timeoutMs) {
                    finalVerdict = verdict
                    verdict
                } else null
            }
            TextStatus.BLOCKED, TextStatus.UNVERIFIED -> {
                finalVerdict = verdict
                verdict
            }
        }
    }

    fun timeout(): TextVerdict {
        finalVerdict?.let { return it }
        val last = lastObservation
        val verdict = TextPostcondition.evaluate(plan, last, mask)
        val final = when {
            verdict.status == TextStatus.VALUE_MISMATCH -> verdict
            verdict.status == TextStatus.UNVERIFIED -> verdict
            else -> TextVerdict(
                TextStatus.VALUE_MISMATCH,
                "The field value did not match within ${timeoutMs} ms.",
                canRetry = plan.kind == EditKind.REPLACE &&
                    (last?.text != null && last.currentOrEmpty == plan.originalValue),
                observedValue = last?.text,
            )
        }
        finalVerdict = final
        return final
    }

    /**
     * Reconciles a cancelled commit by reading the field once. A landed write is reported as
     * verified; an unchanged replace is a mismatch; anything else stays unverified. No retry is
     * ever started from here.
     */
    fun reconcileCancelled(elapsedMs: Long, observation: EditorReading?): TextVerdict {
        val verdict = if (observation == null) {
            TextVerdict(TextStatus.UNVERIFIED, "The commit was cancelled and the field could not be read.", observedValue = null)
        } else {
            TextPostcondition.evaluate(plan, observation, mask)
        }
        val final = if (verdict.status == TextStatus.VALUE_MISMATCH) {
            verdict.copy(canRetry = false)
        } else verdict.copy(canRetry = false)
        finalVerdict = final
        return final
    }

    /** True only when the last reading gives clear evidence that no write occurred. */
    fun hasEvidenceNoWrite(): Boolean {
        val last = lastObservation ?: return false
        if (last.text == null) return false
        return last.currentOrEmpty == plan.originalValue && last.focused && !last.invalid &&
            last.validationError.isBlank()
    }

    fun safetyForRetry(reading: EditorReading?): Boolean {
        if (reading == null || reading.text == null) return false
        if (!reading.focused || reading.secured || reading.imeOnly) return false
        if (reading.validationError.isNotBlank() || reading.invalid) return false
        return reading.currentOrEmpty == plan.originalValue
    }
}

enum class LimitKind { WORDS, CHARS }
enum class LimitMode { AT_MOST, EXACTLY }

data class LimitCheck(
    val ok: Boolean,
    val kind: LimitKind,
    val mode: LimitMode,
    val limit: Int,
    val actual: Int,
    val message: String = "",
)

/** Unicode-aware local counting. Never compute a limit from a snapshot preview. */
object TextLimits {
    fun codePointLength(text: String): Int = text.codePointCount(0, text.length)

    /**
     * Word count based on Unicode whitespace. Tokens without any letter, digit or combining mark
     * (stray punctuation or separators) do not count as words.
     */
    fun wordCount(text: String): Int {
        var count = 0
        var inToken = false
        var tokenHasWordChar = false
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            val separator = Character.isWhitespace(cp) ||
                Character.getType(cp) == Character.SPACE_SEPARATOR.toInt() ||
                cp == 0x200B || cp == 0xFEFF // zero-width space and BOM between words
            if (separator) {
                if (inToken && tokenHasWordChar) count++
                inToken = false
                tokenHasWordChar = false
                continue
            }
            inToken = true
            val type = Character.getType(cp)
            if (Character.isLetterOrDigit(cp) ||
                type == Character.NON_SPACING_MARK.toInt() ||
                type == Character.COMBINING_SPACING_MARK.toInt() ||
                type == Character.ENCLOSING_MARK.toInt() ||
                type == Character.MATH_SYMBOL.toInt() ||
                type == Character.CURRENCY_SYMBOL.toInt() ||
                type == Character.MODIFIER_SYMBOL.toInt() ||
                type == Character.OTHER_SYMBOL.toInt()
            ) {
                tokenHasWordChar = true
            }
        }
        if (inToken && tokenHasWordChar) count++
        return count
    }

    fun count(text: String, kind: LimitKind): Int = when (kind) {
        LimitKind.WORDS -> wordCount(text)
        LimitKind.CHARS -> codePointLength(text)
    }

    fun check(text: String, kind: LimitKind, mode: LimitMode, limit: Int): LimitCheck {
        val actual = count(text, kind)
        val ok = when (mode) {
            LimitMode.AT_MOST -> actual <= limit
            LimitMode.EXACTLY -> actual == limit
        }
        val noun = if (kind == LimitKind.WORDS) "word" else "character"
        val plural = if (limit == 1) noun else "${noun}s"
        val message = when {
            ok && mode == LimitMode.EXACTLY -> "The text has exactly $limit $plural."
            ok -> "The text has $actual of at most $limit $plural."
            mode == LimitMode.EXACTLY -> "The text has $actual $plural; exactly $limit are required. It was not written."
            else -> "The text has $actual $plural; at most $limit are allowed. It was not written."
        }
        return LimitCheck(ok, kind, mode, limit, actual, message)
    }
}

data class LimitViolation(val kind: LimitKind, val limit: Int, val actual: Int, val message: String)

/** Checks every configured limit before a write. Nothing is truncated or split silently. */
object LimitGuard {
    fun validate(
        text: String,
        maxWords: Int? = null,
        maxChars: Int? = null,
        mode: LimitMode = LimitMode.AT_MOST,
    ): LimitViolation? {
        if (maxWords != null) {
            val check = TextLimits.check(text, LimitKind.WORDS, mode, maxWords)
            if (!check.ok) return LimitViolation(LimitKind.WORDS, maxWords, check.actual, check.message)
        }
        if (maxChars != null) {
            val check = TextLimits.check(text, LimitKind.CHARS, mode, maxChars)
            if (!check.ok) return LimitViolation(LimitKind.CHARS, maxChars, check.actual, check.message)
        }
        return null
    }

    fun describe(text: String, maxWords: Int? = null, maxChars: Int? = null): String {
        val parts = ArrayList<String>()
        parts += "${TextLimits.wordCount(text).let { "$it word" + if (it == 1) "" else "s" }}"
        parts += "${TextLimits.codePointLength(text).let { "$it character" + if (it == 1) "" else "s" }}"
        if (maxWords != null) parts += "limit $maxWords words"
        if (maxChars != null) parts += "limit $maxChars characters"
        return parts.joinToString(", ")
    }

    fun limitsDetectedInInstruction(instruction: String): Pair<Int?, Int?> {
        val lower = instruction.lowercase(Locale.ROOT)
        val words = Regex("(?i)\\b(?:at\\s+most|max(?:imum)?|under|less\\s+than|no\\s+more\\s+than|exactly|limit\\s+of)\\s+(\\d{1,5})\\s+words?")
            .find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val chars = Regex("(?i)\\b(?:at\\s+most|max(?:imum)?|under|less\\s+than|no\\s+more\\s+than|exactly|limit\\s+of)\\s+(\\d{1,5})\\s+char(?:acter)?s?")
            .find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return words to chars
    }

    fun modeDetectedInInstruction(instruction: String): LimitMode =
        if (Regex("(?i)\\bexactly\\b").containsMatchIn(instruction)) LimitMode.EXACTLY else LimitMode.AT_MOST

    private val maxWordsRegex = Regex(
        "(?i)(?:max(?:imum)?(?:\\s+of)?|at\\s+most|limit\\s+of|up\\s+to|within|no\\s+more\\s+than|under)\\s+(\\d{1,5})\\s*[-\\s]?\\s*words?\\b" +
            "|\\b(\\d{1,5})\\s*[-\\s]?\\s*words?\\s+(?:max(?:imum)?|limit)\\b",
    )
    private val maxCharsRegex = Regex(
        "(?i)(?:max(?:imum)?(?:\\s+of)?|at\\s+most|limit\\s+of|up\\s+to|within|no\\s+more\\s+than|under)\\s+(\\d{1,5})\\s*[-\\s]?\\s*char(?:acter)?s?\\b" +
            "|\\b(\\d{1,5})\\s*[-\\s]?\\s*char(?:acter)?s?\\s+(?:max(?:imum)?|limit)\\b",
    )

    /** Finds a word or character limit mentioned in a label, hint or validation message. */
    fun detectLimits(text: String): Pair<Int?, Int?> {
        val words = maxWordsRegex.find(text)?.let { m ->
            (m.groupValues.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: m.groupValues.getOrNull(2))?.toIntOrNull()
        }?.takeIf { it in 1..MAX_LIMIT }
        val chars = maxCharsRegex.find(text)?.let { m ->
            (m.groupValues.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: m.groupValues.getOrNull(2))?.toIntOrNull()
        }?.takeIf { it in 1..MAX_LIMIT }
        return words to chars
    }

    const val MAX_LIMIT = 100_000
}

data class ShortenResult(
    val text: String,
    val changed: Boolean,
    val originalWords: Int,
    val words: Int,
    val originalChars: Int,
    val chars: Int,
)

/**
 * Deterministic extractive shortening. It keeps the leading complete sentences (or leading
 * words when a single sentence is too long) that fit the limit. It never adds, rewrites or
 * invents words.
 */
object TextShortener {
    private val sentenceEnd = Regex("(?<=[.!?])\\s+")
    private val whitespace = Regex("\\s+")

    fun within(text: String, maxWords: Int?, maxChars: Int?): Boolean =
        LimitGuard.validate(text, maxWords, maxChars, LimitMode.AT_MOST) == null

    fun shorten(text: String, maxWords: Int? = null, maxChars: Int? = null): ShortenResult {
        val originalWords = TextLimits.wordCount(text)
        val originalChars = TextLimits.codePointLength(text)
        if (maxWords == null && maxChars == null || within(text, maxWords, maxChars)) {
            return ShortenResult(text, false, originalWords, originalWords, originalChars, originalChars)
        }
        // 1. Keep as many leading complete sentences as fit.
        var candidate = ""
        for (sentence in text.trim().split(sentenceEnd)) {
            val part = sentence.trim()
            if (part.isEmpty()) continue
            val next = if (candidate.isEmpty()) part else "$candidate $part"
            if (within(next, maxWords, maxChars)) candidate = next else break
        }
        if (candidate.isEmpty()) {
            // 2. One long sentence: keep the leading words that fit on a word boundary.
            val tokens = text.trim().split(whitespace).filter { it.isNotEmpty() }
            for (token in tokens) {
                val next = if (candidate.isEmpty()) token else "$candidate $token"
                if (within(next, maxWords, maxChars)) candidate = next else break
            }
        }
        // 3. A single token longer than maxChars: hard prefix on code point boundary.
        if (candidate.isEmpty() && maxChars != null) {
            val trimmed = text.trim()
            if (trimmed.isNotEmpty()) {
                val end = trimmed.offsetByCodePoints(0, minOf(TextLimits.codePointLength(trimmed), maxChars))
                candidate = trimmed.substring(0, end)
            }
        }
        return ShortenResult(
            text = candidate,
            changed = candidate != text,
            originalWords = originalWords,
            words = TextLimits.wordCount(candidate),
            originalChars = originalChars,
            chars = TextLimits.codePointLength(candidate),
        )
    }
}

