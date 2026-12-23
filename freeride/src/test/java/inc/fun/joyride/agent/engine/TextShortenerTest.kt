package inc.`fun`.joyride.agent.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextShortenerTest {
    private fun words(n: Int): String = (1..n).joinToString(" ") { "word$it" }

    @Test fun textWithinTheLimitIsNeverChanged() {
        val result = TextShortener.shorten("I led a team of five engineers.", maxWords = 300)
        assertFalse(result.changed)
        assertEquals("I led a team of five engineers.", result.text)
    }

    @Test fun shortensAtAWordBoundaryWithoutInventingFacts() {
        val original = words(360)
        val result = TextShortener.shorten(original, maxWords = 300)
        assertTrue(result.changed)
        assertEquals(300, result.words)
        assertEquals(360, result.originalWords)
        assertTrue(300 >= TextLimits.wordCount(result.text))
        // Every output token exists in the original, in the same order.
        val originalTokens = original.split(" ")
        val outputTokens = result.text.split(" ")
        assertEquals(originalTokens.take(outputTokens.size), outputTokens)
        assertNull(LimitGuard.validate(result.text, 300, null, LimitMode.AT_MOST))
    }

    @Test fun keepsCompleteLeadingSentencesWhenTheyFit() {
        val text = "First sentence. Second sentence. Third sentence is longer."
        val result = TextShortener.shorten(text, maxWords = 4)
        assertTrue(result.changed)
        assertTrue(result.text.startsWith("First sentence."))
        assertTrue(TextLimits.wordCount(result.text) <= 4)
    }

    @Test fun shortensByCharactersAndHandlesASingleLongToken() {
        val text = "alpha beta gamma delta epsilon"
        val byChars = TextShortener.shorten(text, maxChars = 12)
        assertTrue(TextLimits.codePointLength(byChars.text) <= 12)
        assertEquals("alpha beta", byChars.text)

        val oneToken = "x".repeat(50)
        val longToken = TextShortener.shorten(oneToken, maxChars = 20)
        assertEquals(20, TextLimits.codePointLength(longToken.text))
        assertEquals("x".repeat(20), longToken.text)
    }

    @Test fun detectsLimitsFromLabelsHintsAndValidationMessages() {
        assertEquals(300 to null, LimitGuard.detectLimits("Work experience (max 300 words)"))
        assertEquals(null to 300, LimitGuard.detectLimits("Cover letter: maximum 300 characters"))
        assertEquals(300 to null, LimitGuard.detectLimits("Maximum 300 words allowed"))
        assertEquals(500 to null, LimitGuard.detectLimits("Keep this under 500 words"))
        assertEquals(null to 250, LimitGuard.detectLimits("250-character limit"))
        assertEquals(null to null, LimitGuard.detectLimits("No limit mentioned here"))
    }
}
