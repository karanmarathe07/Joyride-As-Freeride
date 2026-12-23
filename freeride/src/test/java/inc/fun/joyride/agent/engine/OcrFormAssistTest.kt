package inc.`fun`.joyride.agent.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrFormAssistTest {
    private fun normalized(l: Int, t: Int, r: Int, b: Int) =
        inc.`fun`.joyride.draw.NormalizedRect(
            l / 1080f * 1000f, t / 2400f * 1000f, r / 1080f * 1000f, b / 2400f * 1000f,
        )

    @Test fun ocrLabelFillsAnUnlabeledWebField() {
        val field = UiElement(
            id = "E1", role = "textbox", hint = "", resourceId = "", className = "android.widget.EditText",
            packageName = "com.android.chrome", bounds = IntRect(60, 400, 900, 500), editable = true,
        )
        val snap = TestScreens.snap(
            listOf(field),
            packageName = "com.android.chrome",
            ocrLines = listOf(OcrLine(text = "Email address", x = 200, y = 380, rect = normalized(60, 360, 600, 390))),
        )
        val index = FormFieldIndex.build(snap)
        assertEquals(1, index.fields.size)
        assertEquals("Email address", index.fields[0].label)
    }

    @Test fun ocrValidationMessageMarksTheFieldInvalid() {
        val field = UiElement(
            id = "E1", role = "textbox", hint = "", resourceId = "", className = "android.widget.EditText",
            packageName = "com.android.chrome", bounds = IntRect(60, 400, 900, 500), editable = true,
        )
        val snap = TestScreens.snap(
            listOf(field),
            packageName = "com.android.chrome",
            ocrLines = listOf(
                OcrLine(text = "Email address", x = 200, y = 380, rect = normalized(60, 360, 600, 390)),
                OcrLine(text = "Enter a valid email address", x = 300, y = 520, rect = normalized(60, 505, 900, 535)),
            ),
        )
        val index = FormFieldIndex.build(snap)
        assertTrue(index.fields[0].invalid)
        assertTrue(index.fields[0].error.contains("valid email", ignoreCase = true))
    }

    @Test fun browserPagesWithFewLabelsRequestOcr() {
        val chromeField = UiElement(
            id = "E1", role = "textbox", hint = "", resourceId = "", className = "android.widget.EditText",
            packageName = "com.android.chrome", bounds = IntRect(60, 400, 900, 500), editable = true,
        )
        val chrome = TestScreens.snap(listOf(chromeField), packageName = "com.android.chrome")
        assertTrue(OcrFormAssist.isWebContext(chrome))
        assertTrue(OcrFormAssist.needsOcrForForm(chrome))

        val native = TestScreens.snap(
            listOf(
                TestScreens.label("H", "Personal details", 100),
                TestScreens.label("L1", "Full name", 200), TestScreens.textbox("E1", "Full name", 250),
                TestScreens.label("L2", "Email", 400), TestScreens.textbox("E2", "Email", 450),
            ),
        )
        assertFalse(OcrFormAssist.isWebContext(native))
        assertFalse(OcrFormAssist.needsOcrForForm(native))
    }

    @Test fun keyboardAndStickyFooterOcrLinesAreNotHints() {
        val field = TestScreens.textbox("E1", "Notes", 1500)
        val snap = TestScreens.snap(
            listOf(field),
            keyboard = true,
            keyboardTop = 1400,
            ocrLines = listOf(
                OcrLine(text = "Notes", x = 200, y = 1160, rect = normalized(60, 1140, 600, 1180)),
                OcrLine(text = "hidden under keyboard", x = 300, y = 1600, rect = normalized(60, 1580, 900, 1620)),
                OcrLine(text = "Sticky footer", x = 300, y = 2380, rect = normalized(60, 2360, 900, 2390)),
            ),
        )
        val visible = OcrFormAssist.visibleOcrLines(snap)
        assertEquals(listOf("Notes"), visible.map { it.text })
        assertTrue(OcrFormAssist.obscuredByKeyboard(field, snap))
    }

    @Test fun ocrTargetsSkipSensitiveAndAccessibleText() {
        val accessible = TestScreens.label("L1", "Full name", 100)
        val snap = TestScreens.snap(
            listOf(accessible),
            packageName = "com.android.chrome",
            ocrLines = listOf(
                OcrLine(text = "Full name", x = 200, y = 120, rect = normalized(60, 100, 700, 140)),
                OcrLine(text = "Card 4111 1111 1111 1111", x = 300, y = 800, rect = normalized(60, 780, 900, 820)),
                OcrLine(text = "Apply now", x = 300, y = 2200, rect = normalized(60, 2180, 900, 2220)),
            ),
        )
        val targets = OcrFormAssist.targets(snap)
        assertEquals(listOf("Apply now"), targets.map { it.label })
        assertNotNull(targets.first())
    }

    @Test fun duplicateFloatingLabelStillProducesOneFieldPerControl() {
        val name1 = TestScreens.textbox("E1", "", 400)
        val name2 = TestScreens.textbox("E2", "", 800)
        val snap = TestScreens.snap(
            listOf(name1, name2),
            packageName = "com.android.chrome",
            ocrLines = listOf(
                OcrLine(text = "First name", x = 200, y = 380, rect = normalized(60, 360, 600, 390)),
                OcrLine(text = "Last name", x = 200, y = 780, rect = normalized(60, 760, 600, 790)),
            ),
        )
        val index = FormFieldIndex.build(snap)
        assertEquals(2, index.fields.size)
        assertEquals(listOf("First name", "Last name"), index.fields.map { it.label })
    }
}
