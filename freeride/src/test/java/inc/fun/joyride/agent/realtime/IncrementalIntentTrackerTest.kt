package inc.`fun`.joyride.agent.realtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IncrementalIntentTrackerTest {
    private var now = 0L
    private val tracker = IncrementalIntentTracker({ now })

    private fun partial(text: String, at: Long): TrackerUpdate {
        now = at
        return tracker.onPartial(text, at)
    }

    private fun tick(at: Long): TrackerUpdate {
        now = at
        return tracker.tick(at)
    }

    private fun final(text: String, at: Long): TrackerUpdate {
        now = at
        return tracker.onFinal(text, at)
    }

    private fun fingerprints(update: TrackerUpdate): List<String> = update.commits.map { it.fingerprint }

    @Test fun openAppCommitsBeforeTheSentenceEnds() {
        val update = partial("open WhatsApp and search for Rahul", 1_000)
        assertEquals(listOf("open_app|whatsapp"), fingerprints(update))
        assertEquals(LocalIntentKind.OPEN_APP, update.commits[0].intent.kind)
        assertEquals("WhatsApp", update.commits[0].intent.argument)
        // The trailing "search for Rahul" clause is provisional until stable or final.
        assertTrue(update.provisional.any { it.kind == LocalIntentKind.SEARCH_FOR && it.argument == "Rahul" })
    }

    @Test fun trailingClauseCommitsAfterStabilityWindow() {
        assertTrue(partial("open WhatsApp", 1_000).commits.isEmpty())
        assertTrue(tick(1_100).commits.isEmpty())
        assertTrue(tick(1_340).commits.isEmpty())
        val committed = tick(1_400)
        assertEquals(listOf("open_app|whatsapp"), fingerprints(committed))
        assertTrue(tick(1_500).commits.isEmpty())
    }

    @Test fun revisionBeforeStabilityOnlyExecutesFinalText() {
        partial("open You", 1_000)
        partial("open YouTube", 1_100)
        assertTrue(tick(1_300).commits.isEmpty())
        val committed = tick(1_500)
        assertEquals(listOf("open_app|youtube"), fingerprints(committed))
        assertEquals("YouTube", committed.commits[0].intent.argument)
    }

    @Test fun sameUtteranceIsNotRecommittedWhenTurnCompleteArrivesLate() {
        partial("open WhatsApp", 1_000)
        assertEquals(listOf("open_app|whatsapp"), fingerprints(tick(1_400)))
        // A long cloud turn (for example two tool calls) can delay turnComplete well past the
        // repeat window; the same transcript must not be committed a second time.
        assertTrue(final("open WhatsApp", 76_000).commits.isEmpty())
        tracker.onTurnComplete(76_000)
        assertTrue(tick(76_100).commits.isEmpty())
    }

    @Test fun repeatedPartialTranscriptsCommitOnce() {
        partial("open WhatsApp", 1_000)
        assertEquals(1, tick(1_400).commits.size)
        assertTrue(tick(1_500).commits.isEmpty())
        assertTrue(partial("open WhatsApp", 1_600).commits.isEmpty())
        assertTrue(final("open WhatsApp", 1_700).commits.isEmpty())
    }

    @Test fun incompleteTrailingConjunctionDoesNotBreakCommand() {
        partial("open WhatsApp and", 1_000)
        val committed = tick(1_400)
        assertEquals(listOf("open_app|whatsapp"), fingerprints(committed))
    }

    @Test fun searchQueryContainingAndIsNotSplit() {
        val update = final("search for Rahul and Rohit", 1_000)
        assertEquals(1, update.commits.size)
        assertEquals(LocalIntentKind.SEARCH_FOR, update.commits[0].intent.kind)
        assertEquals("Rahul and Rohit", update.commits[0].intent.argument)
    }

    @Test fun correctionSupersedesOldIntentAndCommitsNewOne() {
        partial("open WhatsApp", 1_000)
        assertEquals(listOf("open_app|whatsapp"), fingerprints(tick(1_400)))

        partial("open WhatsApp actually open Telegram", 2_000)
        assertEquals(ClaimDecision.SUPERSEDED, tracker.claim("open_app|whatsapp", 2_000))
        assertEquals(listOf("open_app|telegram"), fingerprints(tick(2_500)))
        assertEquals(ClaimDecision.PROCEED, tracker.claim("open_app|telegram", 2_500))
    }

    @Test fun correctionOfSearchQuerySupersedesOldQuery() {
        partial("search for Rahul", 1_000)
        assertEquals(listOf("search_for|rahul"), fingerprints(tick(1_600)))

        partial("search for Rahul, no, search for Rohit", 2_000)
        assertEquals(listOf("search_for|rohit"), fingerprints(tick(2_600)))
        assertEquals(ClaimDecision.SUPERSEDED, tracker.claim("search_for|rahul", 2_600))
    }

    @Test fun negationNeverCommitsAndBlocksCloudCall() {
        val update = final("don't open WhatsApp", 1_000)
        assertTrue(update.commits.isEmpty())
        assertEquals(listOf("open_app|whatsapp"), update.negated)
        assertEquals(ClaimDecision.SUPERSEDED, tracker.claim("open_app|whatsapp", 1_100))

        // A deliberate new command in a later turn is allowed again.
        tracker.onTurnComplete(2_000)
        partial("open WhatsApp", 2_100)
        assertEquals(listOf("open_app|whatsapp"), fingerprints(tick(2_500)))
        assertEquals(ClaimDecision.PROCEED, tracker.claim("open_app|whatsapp", 2_500))
    }

    @Test fun sensitiveCommandsAreNeverAutoCommitted() {
        val tap = final("tap send", 1_000)
        assertTrue(tap.commits.isEmpty())
        assertTrue(tap.provisional.any { it.sensitive })
        assertTrue(tick(3_000).commits.isEmpty())

        tracker.onTurnComplete(3_100)
        assertTrue(final("delete all photos", 3_200).commits.isEmpty())
    }

    @Test fun stopBlocksCloudCallsUntilTurnEnds() {
        val update = partial("stop", 1_000)
        assertTrue(update.stop)
        assertEquals(ClaimDecision.BLOCKED, tracker.claim("open_app|youtube", 1_100))
        tracker.onTurnComplete(2_000)
        assertEquals(ClaimDecision.PROCEED, tracker.claim("open_app|youtube", 2_100))
    }

    @Test fun stopFreeRideAndCustomNameAreLocalStopCommands() {
        assertTrue(partial("Stop FreeRide", 1_000).stop)
        assertTrue(final("stop free ride", 2_000).stop)
        val nova = IncrementalIntentTracker({ now }, assistantName = { "Nova" })
        now = 1_000
        assertTrue(nova.onFinal("Stop Nova", 1_000).stop)
        assertFalse(LocalCommandParser.parseClause("stop the music", "Nova") is ClauseParse.Command)
    }

    @Test fun localVoiceStopBlocksLateCloudCallsUntilNewCommand() {
        tracker.forceStop(1_000)
        assertEquals(ClaimDecision.BLOCKED, tracker.claim("open_app|youtube", 1_100))
        tracker.clearStop()
        assertEquals(ClaimDecision.PROCEED, tracker.claim("open_app|youtube", 1_200))
        tracker.forceStop(1_300)
        assertEquals(ClaimDecision.BLOCKED, tracker.claim("open_app|youtube", 1_400))
        now = 2_000
        val update = tracker.onPartial("open YouTube", 2_000)
        assertEquals(listOf("open_app|youtube"), fingerprints(tick(2_400)))
        assertEquals(ClaimDecision.PROCEED, tracker.claim("open_app|youtube", 2_500))
        assertTrue(update.commits.isEmpty())
    }

    @Test fun waitPausesUntilResume() {
        assertTrue(partial("wait", 1_000).paused)
        assertEquals(ClaimDecision.PAUSED, tracker.claim("open_app|youtube", 1_100))
        tracker.onTurnComplete(1_500)
        assertEquals(ClaimDecision.PAUSED, tracker.claim("open_app|youtube", 1_600))
        val resumed = partial("resume", 2_000)
        assertTrue(resumed.resumed)
        assertEquals(ClaimDecision.PROCEED, tracker.claim("open_app|youtube", 2_100))
    }

    @Test fun stopFollowedByNewCommandExecutesTheNewCommand() {
        val update = partial("stop, open YouTube", 1_000)
        assertTrue(update.stop)
        assertEquals(listOf("open_app|youtube"), fingerprints(tick(1_400)))
        assertEquals(ClaimDecision.PROCEED, tracker.claim("open_app|youtube", 1_500))
    }

    @Test fun cloudCallIsDuplicateAfterLocalExecution() {
        partial("open WhatsApp", 1_000)
        tick(1_400)
        tracker.noteLocalExecuted("open_app|whatsapp", 1_450)
        assertEquals(ClaimDecision.DUPLICATE, tracker.claim("open_app|whatsapp", 1_500))
        assertTrue(tracker.alreadyHandled("open_app|whatsapp", 1_500))
    }

    @Test fun inFlightLocalActionBlocksCloudDuplicateUntilFailed() {
        tracker.noteLocalStarted("open_app|whatsapp", 1_000)
        assertEquals(ClaimDecision.DUPLICATE, tracker.claim("open_app|whatsapp", 1_100))
        tracker.noteLocalFailed("open_app|whatsapp")
        assertEquals(ClaimDecision.PROCEED, tracker.claim("open_app|whatsapp", 1_200))
    }

    @Test fun modelExecutedSuppressesPendingLocalRetry() {
        tracker.noteModelExecuted("search_for|rahul", 1_000)
        assertTrue(tracker.alreadyHandled("search_for|rahul", 1_500))
        assertTrue(tracker.modelHandled("search_for|rahul", 1_500))
    }

    @Test fun canonicalAppResolverIsUsedInFingerprints() {
        val resolved = IncrementalIntentTracker(
            { now },
            canonicalApp = { if (it.equals("WhatsApp", true)) "com.whatsapp" else LocalCommandParser.normalizeArg(it) },
        )
        now = 1_000
        resolved.onPartial("open WhatsApp", 1_000)
        val commit = resolved.tick(1_400).commits.single()
        assertEquals("open_app|com.whatsapp", commit.fingerprint)
        resolved.noteLocalExecuted(commit.fingerprint, 1_450)
        assertEquals(ClaimDecision.DUPLICATE, resolved.claim("open_app|com.whatsapp", 1_500))
    }

    @Test fun parserRecognisesDeterministicCommands() {
        fun kind(text: String): LocalIntentKind? =
            (LocalCommandParser.parseClause(text) as? ClauseParse.Command)?.intent?.kind

        assertEquals(LocalIntentKind.OPEN_APP, kind("open YouTube"))
        assertEquals(LocalIntentKind.BACK, kind("go back"))
        assertEquals(LocalIntentKind.HOME, kind("go home"))
        assertEquals(LocalIntentKind.SCROLL_UP, kind("scroll up"))
        assertEquals(LocalIntentKind.SCROLL_DOWN, kind("scroll down"))
        assertEquals(LocalIntentKind.STOP, kind("never mind"))
        assertEquals(LocalIntentKind.WAIT, kind("hold on"))
        assertEquals(LocalIntentKind.RESUME, kind("continue"))
        assertEquals(LocalIntentKind.CLOSE_KEYBOARD, kind("close keyboard"))
        assertEquals(LocalIntentKind.OPEN_SEARCH, kind("open search"))
        assertEquals(LocalIntentKind.SEARCH_FOR, kind("search for Rahul"))
        assertEquals(LocalIntentKind.PRESS_KEY, kind("press enter"))
        assertEquals(LocalIntentKind.TAP_LABEL, kind("tap Settings"))
        assertEquals(LocalIntentKind.BACK, kind("press back"))
        assertEquals(LocalIntentKind.OPEN_SEARCH, kind("press search"))
    }

    @Test fun parserIgnoresIncompleteAndNonCommandClauses() {
        assertFalse(LocalCommandParser.parseClause("open") is ClauseParse.Command)
        assertFalse(LocalCommandParser.parseClause("open the") is ClauseParse.Command)
        assertFalse(LocalCommandParser.parseClause("search for") is ClauseParse.Command)
        assertFalse(LocalCommandParser.parseClause("scroll") is ClauseParse.Command)
        assertFalse(LocalCommandParser.parseClause("what is the weather") is ClauseParse.Command)
        val negated = LocalCommandParser.parseClause("do not open WhatsApp")
        assertTrue(negated is ClauseParse.Negated)
    }

    @Test fun parserMarksSensitiveClauses() {
        val tap = LocalCommandParser.parseClause("tap send") as ClauseParse.Command
        assertTrue(tap.intent.sensitive)
        val open = LocalCommandParser.parseClause("open WhatsApp") as ClauseParse.Command
        assertFalse(open.intent.sensitive)
        val search = LocalCommandParser.parseClause("search for Rahul") as ClauseParse.Command
        assertFalse(search.intent.sensitive)
    }
}
