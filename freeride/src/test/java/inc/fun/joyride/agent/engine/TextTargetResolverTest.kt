package inc.`fun`.joyride.agent.engine

import inc.`fun`.joyride.draw.NormalizedRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextTargetResolverTest {
    private fun snapshot(elements: List<UiElement> = emptyList(), lines: List<OcrLine> = emptyList(), blocks: List<OcrBlock> = emptyList()) =
        ScreenSnapshot(
            version = 3,
            screenWidth = 1000,
            screenHeight = 2000,
            packageName = "com.example",
            appLabel = "Example",
            elements = elements,
            ocrLines = lines,
            ocrBlocks = blocks,
        )

    private fun element(id: String, text: String, left: Int, top: Int, right: Int, bottom: Int) = UiElement(
        id = id, role = "button", text = text, bounds = IntRect(left, top, right, bottom), clickable = true,
    )

    @Test fun accessibilityExactAndOccurrence() {
        val snap = snapshot(elements = listOf(
            element("E1", "Continue", 100, 100, 300, 180),
            element("E2", "Continue", 100, 500, 300, 580),
        ))
        val first = TextTargetResolver.resolve(snap, "Continue", "first")
        assertTrue(first.ok)
        assertEquals("E1", first.match?.elementId)
        val second = TextTargetResolver.resolve(snap, "Continue", "second")
        assertTrue(second.ok)
        assertEquals("E2", second.match?.elementId)
        assertTrue(TextTargetResolver.resolve(snap, "Continue", null).status == "ambiguous")
        assertTrue(TextTargetResolver.resolve(snap, "missing", null).status == "not_found")
    }

    @Test fun ocrWordSpanUnion() {
        val words = listOf(
            OcrWord("Get", NormalizedRect(100f, 100f, 180f, 150f), 0.9f),
            OcrWord("started", NormalizedRect(190f, 100f, 320f, 150f), 0.9f),
        )
        val line = OcrLine(text = "Get started", x = 210, y = 125, confidence = 0.9f,
            rect = NormalizedRect(100f, 100f, 320f, 150f), words = words,
            blockIndex = 0, lineIndex = 0)
        val block = OcrBlock(index = 0, text = "Get started", rect = line.rect!!, lines = listOf(line))
        val result = TextTargetResolver.resolve(snapshot(blocks = listOf(block)), "Get started", "first")
        assertTrue(result.ok)
        assertEquals(TextMatchSource.OCR_WORD, result.match?.source)
        assertEquals(100f, result.match?.rect?.left ?: -1f, 0f)
        assertEquals(320f, result.match?.rect?.right ?: -1f, 0f)
    }

    @Test fun whitespaceCaseAndFuzzyMatch() {
        val snap = snapshot(elements = listOf(element("E1", "Sign   in", 50, 50, 250, 100)))
        assertTrue(TextTargetResolver.resolve(snap, "sign in", "first").ok)
        assertTrue(TextTargetResolver.resolve(snap, "signin", "first").status != "matched")
        assertTrue(TextTargetResolver.resolve(snap, "Sign in", "first").ok)
    }

    @Test fun privateTextIsNotUsedAsAResolverTarget() {
        val snap = snapshot(elements = listOf(element("E1", "OTP 123456", 50, 50, 250, 100)))
        val result = TextTargetResolver.resolve(snap, "OTP 123456", "first")
        assertFalse(result.ok)
    }
}
