package inc.`fun`.joyride.agent.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyMaskerTest {
    private fun sensitiveField(id: String, hint: String, top: Int, emptyBounds: Boolean = false): UiElement =
        UiElement(
            id = id,
            role = "textbox",
            hint = hint,
            resourceId = "com.example.jobs:id/et_$id",
            className = "android.widget.EditText",
            packageName = "com.example.jobs",
            bounds = if (emptyBounds) IntRect(0, 0, 0, 0) else IntRect(60, top, 900, top + 100),
            editable = true,
            sensitive = true,
            inputType = 0x81,
        )

    @Test fun sensitiveFieldBoundsBecomeMaskRegions() {
        val snap = TestScreens.snap(
            listOf(TestScreens.textbox("E1", "Full name", 200), sensitiveField("E2", "Password", 400)),
        )
        val plan = PrivacyMasker.plan(snap)
        assertFalse(plan.withholdFrame)
        assertEquals(1, plan.screenRects.size)
        assertTrue(plan.screenRects.first().top <= 400)
        assertTrue(plan.screenRects.first().bottom >= 500)
    }

    @Test fun unmaskableSensitiveFieldWithholdsTheWholeFrame() {
        val snap = TestScreens.snap(listOf(sensitiveField("E2", "OTP", 400, emptyBounds = true)))
        val plan = PrivacyMasker.plan(snap)
        assertTrue(plan.withholdFrame)
        assertEquals("sensitive_without_bounds", plan.reason)
        assertTrue(PrivacyMasker.mustWithhold(plan, snap, 720, 1600))
    }

    @Test fun orientationMismatchWithSensitiveRegionsWithholdsTheFrame() {
        val snap = TestScreens.snap(listOf(sensitiveField("E2", "Password", 400)))
        val plan = PrivacyMasker.plan(snap)
        assertTrue(PrivacyMasker.mustWithhold(plan, snap, 720, 720))
        assertFalse(PrivacyMasker.mustWithhold(plan, snap, 720, 1600))
    }

    @Test fun postalPinRegionIsMaskedButLoginPinStaysBlocked() {
        val postal = UiElement(
            id = "E1", role = "textbox", hint = "PIN code", resourceId = "com.example:id/et_pin",
            className = "android.widget.EditText", packageName = "com.example.jobs",
            bounds = IntRect(60, 500, 900, 600), editable = true, sensitive = true, pinFamily = true,
        )
        val heading = TestScreens.label("H", "Permanent address", 400)
        val snap = TestScreens.snap(listOf(heading, postal))
        val plan = PrivacyMasker.plan(snap)
        assertTrue(plan.screenRects.isNotEmpty())
        val index = FormFieldIndex.build(snap)
        val field = index.fields.first { it.postalPin }
        assertTrue(field.postalPin)
        assertFalse(field.sensitive)
        assertTrue(field.redacted)
        val login = SensitiveClassifier.classify(
            label = "Login PIN", hint = "Login PIN", resourceId = "et_login_pin",
            sectionText = "Sign in", nearbyText = "",
        )
        assertTrue(login.sensitive)
        assertFalse(login.postalPin)
    }

    @Test fun ocrSanitizerDropsSecretLinesAndMaskedRegionsButKeepsOrdinaryLabels() {
        val password = sensitiveField("E2", "Password", 400)
        val snap = TestScreens.snap(listOf(TestScreens.textbox("E1", "Full name", 200), password))
        val lines = listOf(
            OcrLine(text = "Full name", x = 200, y = 120, rect = normalized(100, 90, 400, 130)),
            OcrLine(text = "hunter2", x = 300, y = 450, rect = normalized(100, 430, 500, 470)),
            OcrLine(text = "Card 4111 1111 1111 1111", x = 400, y = 800, rect = normalized(100, 780, 900, 820)),
            OcrLine(text = "OTP: 483920", x = 400, y = 900, rect = normalized(100, 880, 700, 920)),
            OcrLine(text = "PIN code", x = 300, y = 1200, rect = normalized(100, 1180, 500, 1220)),
        )
        val sanitized = PrivacyMasker.sanitizeOcr(snap, lines, emptyList()).first
        assertEquals(listOf("Full name", "PIN code"), sanitized.map { it.text })
        assertTrue(PrivacyMasker.isSensitiveOcrText("••••••"))
        assertTrue(PrivacyMasker.isSensitiveOcrText("Aadhaar 1234 5678 9012"))
        assertFalse(PrivacyMasker.isSensitiveOcrText("Permanent address"))
    }

    private fun normalized(l: Int, t: Int, r: Int, b: Int) =
        inc.`fun`.joyride.draw.NormalizedRect(
            l / 1080f * 1000f, t / 2400f * 1000f, r / 1080f * 1000f, b / 2400f * 1000f,
        )
}
