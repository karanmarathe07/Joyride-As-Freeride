package inc.`fun`.joyride.agent.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Gate A: deterministic reader, planner and postcondition tests (no device needed). */
class FieldOperationsTest {
    private fun reading(
        text: String? = "",
        hintOnly: Boolean = false,
        start: Int = 0,
        end: Int? = null,
        selectionKnown: Boolean = text != null,
        imeOnly: Boolean = false,
        secured: Boolean = false,
        fieldPresent: Boolean = true,
        focused: Boolean = true,
        error: String = "",
        invalid: Boolean = false,
    ) = EditorReading(
        text = text,
        hintOnly = hintOnly,
        selectionStart = start,
        selectionEnd = end ?: (text?.length ?: -1),
        selectionKnown = selectionKnown,
        imeOnly = imeOnly,
        secured = secured,
        fieldPresent = fieldPresent,
        focused = focused,
        validationError = error,
        invalid = invalid,
    )

    private fun write(plan: TextEditPlan): TextEditPlan.Write {
        if (plan is TextEditPlan.Write) return plan
        throw AssertionError("expected Write but was $plan")
    }

    // ---------------------------------------------------------------- planner

    @Test fun emptyEditorReplacementSkipsSelectAll() {
        val empty = reading(text = "")
        assertEquals(EditorKind.EMPTY, empty.kind)
        assertTrue(empty.confirmedEmpty)
        val plan = write(TextEditPlanner.plan(empty, "Pune", replace = true))
        assertEquals(EditKind.REPLACE, plan.kind)
        assertFalse(plan.needsSelectAll)
        assertEquals("", plan.originalValue)
        assertEquals("Pune", plan.expectedValue)
    }

    @Test fun hintOnlyEditorSkipsSelectAllAndNeverDeletesTheHint() {
        val hintOnly = reading(text = "", hintOnly = true)
        assertEquals(EditorKind.HINT_ONLY, hintOnly.kind)
        assertTrue(hintOnly.confirmedEmpty)
        assertEquals("", hintOnly.currentOrEmpty)
        val plan = write(TextEditPlanner.plan(hintOnly, "Pune", replace = true))
        assertFalse(plan.needsSelectAll)
        assertEquals("Pune", plan.expectedValue)
    }

    @Test fun populatedEditorReplacementNeedsSelectAllAndFullSelection() {
        val populated = reading(text = "Old value", start = 4, end = 4)
        assertEquals(EditorKind.POPULATED, populated.kind)
        val plan = write(TextEditPlanner.plan(populated, "New value", replace = true))
        assertEquals(EditKind.REPLACE, plan.kind)
        assertTrue(plan.needsSelectAll)
        assertEquals("Old value", plan.originalValue)
        assertEquals("New value", plan.expectedValue)
        assertFalse(TextEditPlanner.selectionCoversOriginal(populated, 9))
        val collapsed = reading(text = "Old value", start = 4, end = 4)
        assertFalse(TextEditPlanner.selectionCoversOriginal(collapsed, 9))
        val partial = reading(text = "Old value", start = 0, end = 3)
        assertFalse(TextEditPlanner.selectionCoversOriginal(partial, 9))
        val unknown = reading(text = "Old value", selectionKnown = false)
        assertFalse(TextEditPlanner.selectionCoversOriginal(unknown, 9))
        val full = reading(text = "Old value", start = 0, end = 9)
        assertTrue(TextEditPlanner.selectionCoversOriginal(full, 9))
        // Selection that covers more than the original no longer matches the original value.
        val changed = reading(text = "Old value!", start = 0, end = 10)
        assertFalse(TextEditPlanner.selectionCoversOriginal(changed, 9))
    }

    @Test fun prefilledCorrectValueIsAVerifiedNoOp() {
        val already = reading(text = "Pune")
        val plan = TextEditPlanner.plan(already, "Pune", replace = true)
        assertTrue(plan is TextEditPlan.AlreadyPresent)
        assertEquals("Pune", plan.expectedValue)
        // The no-op never dispatches a select-all or a write.
        assertNull((plan as? TextEditPlan.Write)?.needsSelectAll)
    }

    @Test fun appendNeverBecomesReplaceAndUsesActualSelection() {
        val atEnd = reading(text = "Hello", start = 5, end = 5)
        val append = write(TextEditPlanner.plan(atEnd, " world", replace = false))
        assertEquals(EditKind.APPEND, append.kind)
        assertFalse(append.needsSelectAll)
        assertEquals("Hello", append.originalValue)
        assertEquals("Hello world", append.expectedValue)
        assertEquals(5, append.selectionStart)

        val inMiddle = reading(text = "Hello", start = 2, end = 2)
        val middlePlan = write(TextEditPlanner.plan(inMiddle, "X", replace = false))
        assertEquals("HeXllo", middlePlan.expectedValue)

        val replacingSelection = reading(text = "Hello", start = 1, end = 4)
        val selectedPlan = write(TextEditPlanner.plan(replacingSelection, "i", replace = false))
        assertEquals("Hio", selectedPlan.expectedValue)

        // Unknown selection must block instead of guessing or silently replacing.
        val unknown = reading(text = "Hello", selectionKnown = false)
        val blocked = TextEditPlanner.plan(unknown, " world", replace = false) as TextEditPlan.Blocked
        assertEquals("selection_unknown", blocked.reason)
    }

    @Test fun unreadableAndImeOnlyTargetsNeverBlindDelete() {
        val unreadable = reading(text = null, selectionKnown = false)
        assertEquals(EditorKind.UNREADABLE, unreadable.kind)
        val blocked = TextEditPlanner.plan(unreadable, "Pune", replace = true) as TextEditPlan.Blocked
        assertEquals("unreadable_field", blocked.reason)

        // An IME-only editor (keyboard without an accessibility tree) can append at its cursor,
        // but a replacement is refused because no selection can be verified.
        val imeOnly = reading(text = null, selectionKnown = false, imeOnly = true)
        val replaceBlocked = TextEditPlanner.plan(imeOnly, "Pune", replace = true) as TextEditPlan.Blocked
        assertEquals("unreadable_field", replaceBlocked.reason)
        val appendPlan = write(TextEditPlanner.plan(imeOnly, " world", replace = false))
        assertEquals(EditKind.APPEND, appendPlan.kind)
        assertTrue(appendPlan.imeOnly)
        assertNull(appendPlan.expectedValue)

        val secured = reading(text = null, secured = true)
        assertEquals("sensitive_field", (TextEditPlanner.plan(secured, "x", replace = true) as TextEditPlan.Blocked).reason)
    }

    @Test fun transportGuardRejectsOversizedTextWithoutTruncating() {
        val blocked = TextEditPlanner.plan(reading(text = ""), "x".repeat(4001), replace = true)
        assertTrue(blocked is TextEditPlan.Blocked)
        assertEquals("text_too_long", (blocked as TextEditPlan.Blocked).reason)
    }

    // ---------------------------------------------------------------- postconditions

    private fun replacePlan(original: String, target: String): TextEditPlan.Write =
        write(TextEditPlanner.plan(reading(text = original), target, replace = true))

    @Test fun focusTheftIsReportedAsFocusLost() {
        val plan = replacePlan("Old", "New")
        val verdict = TextPostcondition.evaluate(plan, reading(text = "Old", focused = false), FieldMask.NONE)
        assertEquals(TextStatus.FOCUS_LOST, verdict.status)
        assertFalse(verdict.canRetry)
    }

    @Test fun fieldGoneIsFocusLostAndUnreadableValueIsUnverified() {
        val plan = replacePlan("Old", "New")
        val gone = TextPostcondition.evaluate(plan, null, FieldMask.NONE)
        assertEquals(TextStatus.FOCUS_LOST, gone.status)

        val unreadable = TextPostcondition.evaluate(plan, reading(text = null, selectionKnown = false), FieldMask.NONE)
        assertEquals(TextStatus.UNVERIFIED, unreadable.status)
        assertFalse(unreadable.canRetry)

        val imePlan = write(TextEditPlanner.plan(reading(text = null, selectionKnown = false, imeOnly = true), "x", replace = false))
        val imeVerdict = TextPostcondition.evaluate(imePlan, reading(text = "oldx"), FieldMask.NONE)
        assertEquals(TextStatus.UNVERIFIED, imeVerdict.status)
    }

    @Test fun validationErrorWinsEvenWhenTheValueLooksRight() {
        val plan = replacePlan("", "Pune")
        val withError = TextPostcondition.evaluate(
            plan, reading(text = "Pune", error = "Enter a valid city"), FieldMask.NONE,
        )
        assertEquals(TextStatus.VALIDATION_ERROR, withError.status)
        assertFalse(withError.canRetry)

        val invalidFlag = TextPostcondition.evaluate(plan, reading(text = "Pune", invalid = true), FieldMask.NONE)
        assertEquals(TextStatus.VALIDATION_ERROR, invalidFlag.status)
    }

    @Test fun focusMovedAfterBlurStillVerifiesTheValueAndChecksErrors() {
        val plan = replacePlan("Old", "New")
        val blurredOk = TextPostcondition.evaluate(plan, reading(text = "New", focused = false), FieldMask.NONE)
        assertEquals(TextStatus.VERIFIED, blurredOk.status)
        val blurredError = TextPostcondition.evaluate(
            plan, reading(text = "New", focused = false, error = "Already used"), FieldMask.NONE,
        )
        assertEquals(TextStatus.VALIDATION_ERROR, blurredError.status)
    }

    @Test fun mismatchWithUnchangedValueAllowsOneRetryButInsertNeverRetries() {
        val replace = replacePlan("Old", "New")
        val noWrite = TextPostcondition.evaluate(replace, reading(text = "Old", focused = true), FieldMask.NONE)
        assertEquals(TextStatus.VALUE_MISMATCH, noWrite.status)
        assertTrue(noWrite.canRetry)

        val appendPlan = write(TextEditPlanner.plan(reading(text = "Old", start = 3, end = 3), "!", replace = false))
        val uncertainInsert = TextPostcondition.evaluate(appendPlan, reading(text = "Old", focused = true), FieldMask.NONE)
        assertEquals(TextStatus.VALUE_MISMATCH, uncertainInsert.status)
        assertFalse("an uncertain insertion is never repeated", uncertainInsert.canRetry)
    }

    @Test fun delayedCommitIsVerifiedWhileUnrelatedUiChangesAreIgnored() {
        val plan = replacePlan("Old", "New")
        // Delayed commit: first reading is still the old value, second reading has the value.
        val delayed = TextVerificationSession(plan, timeoutMs = 1800L)
        assertNull(delayed.observe(100L, reading(text = "Old", focused = true)))
        val ok = delayed.observe(420L, reading(text = "New", focused = true))
        assertNotNull(ok)
        assertEquals(TextStatus.VERIFIED, ok!!.status)

        // Unrelated UI change: the screen changed elsewhere but this field stayed original.
        val unrelated = TextVerificationSession(plan, timeoutMs = 1800L)
        assertNull(unrelated.observe(100L, reading(text = "Old", focused = true)))
        assertNull(unrelated.observe(500L, reading(text = "Old", focused = true)))
        val timedOut = unrelated.timeout()
        assertEquals(TextStatus.VALUE_MISMATCH, timedOut.status)
        assertTrue(timedOut.canRetry)
        assertTrue(unrelated.hasEvidenceNoWrite())
        assertTrue(unrelated.safetyForRetry(reading(text = "Old", focused = true)))
        assertFalse(unrelated.safetyForRetry(reading(text = "Old", focused = false)))
        assertFalse(unrelated.safetyForRetry(reading(text = "Changed", focused = true)))
    }

    @Test fun interruptedAppendReconcilesByReadingAndDoesNotRetry() {
        val plan = write(TextEditPlanner.plan(reading(text = "Hello", start = 5, end = 5), " world", replace = false))
        val session = TextVerificationSession(plan, timeoutMs = 1800L)

        val landed = session.reconcileCancelled(200L, reading(text = "Hello world"))
        assertEquals(TextStatus.VERIFIED, landed.status)
        assertFalse(landed.canRetry)

        val unchanged = session.reconcileCancelled(200L, reading(text = "Hello"))
        assertEquals(TextStatus.VALUE_MISMATCH, unchanged.status)
        assertFalse("cancellation never retries", unchanged.canRetry)

        val partial = session.reconcileCancelled(200L, reading(text = "Hello wor"))
        assertEquals(TextStatus.VALUE_MISMATCH, partial.status)
        assertFalse(partial.canRetry)

        val unknown = session.reconcileCancelled(200L, null)
        assertEquals(TextStatus.UNVERIFIED, unknown.status)
    }

    @Test fun longAnswersWithSamePreviewButDifferentEndingAreNotVerifiedFromPreview() {
        val original = "a".repeat(300) + "OLD-ENDING"
        val target = "a".repeat(300) + "NEW-ENDING"
        val plan = replacePlan(original, target)
        val oldText = TextPostcondition.evaluate(plan, reading(text = original), FieldMask.NONE)
        assertEquals(TextStatus.VALUE_MISMATCH, oldText.status)
        val newText = TextPostcondition.evaluate(plan, reading(text = target), FieldMask.NONE)
        assertEquals(TextStatus.VERIFIED, newText.status)
        // The snapshot preview (300 chars) of both answers is identical, so it can never prove success.
        assertEquals(original.take(300), target.take(300))
        val preview = reading(text = target.take(300))
        assertFalse(TextPostcondition.evaluate(plan, preview, FieldMask.NONE).status == TextStatus.VERIFIED)
    }

    // ---------------------------------------------------------------- masks

    @Test fun phoneMaskAllowsDocumentedSpacingButPreservesLeadingZerosAndOtherFields() {
        val mask = FieldValueCompare.maskFor("Phone number", "", "et_phone", 0)
        assertEquals(FieldMask.PHONE, mask)
        assertTrue(FieldValueCompare.matches("98765 43210", "9876543210", mask))
        assertTrue(FieldValueCompare.matches("+91 98765-43210", "919876543210", mask))
        assertFalse("leading zeros must be preserved", FieldValueCompare.matches("0123456789", "123456789", mask))

        // Other fields keep spaces, punctuation and line breaks exactly.
        val plain = FieldValueCompare.maskFor("Nickname", "", "et_nick", 0)
        assertEquals(FieldMask.NONE, plain)
        assertFalse(FieldValueCompare.matches("A B", "AB", plain))
        assertFalse(FieldValueCompare.matches("line1 line2", "line1\nline2", plain))
        assertTrue(FieldValueCompare.matches("line1\nline2", "line1\nline2", plain))
        assertEquals(FieldMask.PHONE, FieldValueCompare.maskFor("", "", "", 0x03))

        val plan = replacePlan("", "9876543210")
        val spaced = TextPostcondition.evaluate(plan, reading(text = "98765 43210"), FieldMask.PHONE)
        assertEquals(TextStatus.VERIFIED, spaced.status)
    }

    // ---------------------------------------------------------------- limits

    private fun words(n: Int): String = (1..n).joinToString(" ") { "word$it" }

    @Test fun wordLimitAndCharacterLimitAreSeparate() {
        val threeHundredWords = words(300)
        val checkWords = TextLimits.check(threeHundredWords, LimitKind.WORDS, LimitMode.AT_MOST, 300)
        assertTrue(checkWords.ok)
        assertEquals(300, checkWords.actual)
        // 300 words are far more than 300 characters.
        val overChars = TextLimits.check(threeHundredWords, LimitKind.CHARS, LimitMode.AT_MOST, 300)
        assertFalse(overChars.ok)
        assertTrue(overChars.actual > 300)

        val overWords = TextLimits.check(words(301), LimitKind.WORDS, LimitMode.AT_MOST, 300)
        assertFalse(overWords.ok)
        assertEquals(301, overWords.actual)
        assertTrue(overWords.message.contains("at most 300"))
        assertFalse(overWords.message.contains("word1"))
    }

    @Test fun atMostAndExactlyUseDifferentChecks() {
        val text = words(200)
        assertTrue(TextLimits.check(text, LimitKind.WORDS, LimitMode.AT_MOST, 300).ok)
        val exact = TextLimits.check(text, LimitKind.WORDS, LimitMode.EXACTLY, 300)
        assertFalse(exact.ok)
        assertTrue(exact.message.contains("exactly 300"))
        assertTrue(TextLimits.check(text, LimitKind.WORDS, LimitMode.EXACTLY, 200).ok)
    }

    @Test fun unicodeCountingHandlesHindiEnglishAndEmojiCharacters() {
        val mixed = "I worked on React and Node.js. मैंने तीन साल तक टीम का नेतृत्व किया।"
        // Tokens: I, worked, on, React, and, Node.js., मैंने, तीन, साल, तक, टीम, का, नेतृत्व, किया।
        assertEquals(14, TextLimits.wordCount(mixed))
        assertEquals(TextLimits.codePointLength(mixed), mixed.length) // BMP text
        val emoji = "Hi 😀😀"
        assertEquals(2, TextLimits.wordCount(emoji))
        assertEquals("emoji is one code point each", 5, TextLimits.codePointLength(emoji))
        val separators = "one — two ... three"
        assertEquals(3, TextLimits.wordCount(separators))
        assertEquals(0, TextLimits.wordCount("   "))
    }

    @Test fun limitGuardRejectsWithoutTruncatingOrSplitting() {
        val violation = LimitGuard.validate(words(301), maxWords = 300)
        assertNotNull(violation)
        assertEquals(LimitKind.WORDS, violation!!.kind)
        assertEquals(301, violation.actual)
        assertTrue(violation.message.contains("was not written"))

        val charsViolation = LimitGuard.validate("abc".repeat(500), maxChars = 1400)
        assertNotNull(charsViolation)
        assertEquals(LimitKind.CHARS, charsViolation!!.kind)

        assertNull(LimitGuard.validate(words(300), maxWords = 300, mode = LimitMode.AT_MOST))
        assertNotNull(LimitGuard.validate(words(299), maxWords = 300, mode = LimitMode.EXACTLY))
        assertNull(LimitGuard.validate(words(300), maxWords = 300, mode = LimitMode.EXACTLY))
    }

    @Test fun instructionLimitDetectionDistinguishesWordsAndCharacters() {
        assertEquals(300 to null, LimitGuard.limitsDetectedInInstruction("shorten Work Experience to at most 300 words"))
        assertEquals(null to 300, LimitGuard.limitsDetectedInInstruction("keep it under 300 characters"))
        assertEquals(300 to 1500, LimitGuard.limitsDetectedInInstruction("max 300 words and exactly 1500 chars"))
        assertEquals(LimitMode.AT_MOST, LimitGuard.modeDetectedInInstruction("at most 300 words"))
        assertEquals(LimitMode.EXACTLY, LimitGuard.modeDetectedInInstruction("exactly 300 words"))
    }
}
