package inc.`fun`.joyride.agent.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VerificationAndDetectionTest {
    private fun snap(
        signature: Long = 1,
        keyboard: Boolean = false,
        dialog: Boolean = false,
        permission: Boolean = false,
        title: String = "",
        focused: String? = null,
        pkg: String = "com.example",
    ) = ScreenSnapshot(
        signature = signature,
        keyboardVisible = keyboard,
        dialogVisible = dialog,
        permissionDialog = permission,
        windowTitle = title,
        focusedElementId = focused,
        focusedEditableId = focused,
        packageName = pkg,
    )

    private fun ctx(before: ScreenSnapshot, after: ScreenSnapshot, frameChanged: Boolean = false) =
        VerificationPolicy.Context(before, after, frameChanged)

    @Test fun changeExpectationUsesTreeOrFrame() {
        val before = snap(signature = 1)
        assertFalse(VerificationPolicy.conditionMet(Expectation.CHANGE, ctx(before, snap(signature = 1))))
        assertTrue(VerificationPolicy.conditionMet(Expectation.CHANGE, ctx(before, snap(signature = 2))))
        assertTrue(VerificationPolicy.conditionMet(Expectation.CHANGE, ctx(before, snap(signature = 1), frameChanged = true)))
        assertTrue(VerificationPolicy.conditionMet(Expectation.NO_CHANGE, ctx(before, snap(signature = 1))))
        assertFalse(VerificationPolicy.conditionMet(Expectation.NO_CHANGE, ctx(before, snap(signature = 2))))
    }

    @Test fun keyboardDialogAndFocusExpectations() {
        val before = snap()
        assertTrue(
            VerificationPolicy.conditionMet(
                Expectation.KEYBOARD,
                ctx(before, snap(keyboard = true)),
            ),
        )
        assertFalse(
            VerificationPolicy.conditionMet(
                Expectation.KEYBOARD,
                ctx(before, snap(signature = 9)),
            ),
        )
        assertTrue(
            VerificationPolicy.conditionMet(
                Expectation.DIALOG,
                ctx(before, snap(dialog = true, signature = 9)),
            ),
        )
        assertTrue(
            VerificationPolicy.conditionMet(
                Expectation.DIALOG,
                ctx(before, snap(permission = true, signature = 9)),
            ),
        )
        assertTrue(
            VerificationPolicy.conditionMet(
                Expectation.FOCUS,
                ctx(before, snap(focused = "E3", signature = 1)),
            ),
        )
        assertFalse(
            VerificationPolicy.conditionMet(Expectation.FOCUS, ctx(before, snap())),
        )
    }

    @Test fun launchVerifiedChecksPackageOnly() {
        assertTrue(VerificationPolicy.launchVerified("com.whatsapp", snap(pkg = "com.whatsapp")))
        assertFalse(VerificationPolicy.launchVerified("com.whatsapp", snap(pkg = "com.android.settings")))
        assertFalse(VerificationPolicy.launchVerified(null, snap(pkg = "com.whatsapp")))
        assertFalse(VerificationPolicy.launchVerified("", snap(pkg = "com.whatsapp")))
    }

    private val installed = listOf(
        "WhatsApp" to "com.whatsapp",
        "Chrome" to "com.android.chrome",
        "YouTube" to "com.google.android.youtube",
        "Google Maps" to "com.google.android.apps.maps",
        "Google Pay" to "com.google.android.apps.nbu.paisa.user",
        "Gallery" to "com.google.android.apps.photos",
        "Joyride Free" to "inc.fun.joyride.free",
    )
    private val self = setOf("inc.fun.joyride.free")

    @Test fun resolveOpenAppExactLabelAndPackage() {
        assertEquals(
            AppResolution.Found("com.whatsapp", "WhatsApp"),
            VerificationPolicy.resolveOpenApp("WhatsApp", installed, self),
        )
        assertEquals(
            AppResolution.Found("com.android.chrome", "Chrome"),
            VerificationPolicy.resolveOpenApp("com.android.chrome", installed, self),
        )
        assertEquals(
            AppResolution.Found("com.whatsapp", "WhatsApp"),
            VerificationPolicy.resolveOpenApp("whatsapp", installed, self),
        )
    }

    @Test fun resolveOpenAppPrefixThenContains() {
        assertEquals(
            AppResolution.Found("com.android.chrome", "Chrome"),
            VerificationPolicy.resolveOpenApp("chr", installed, self),
        )
        assertEquals(
            AppResolution.Found("com.google.android.youtube", "YouTube"),
            VerificationPolicy.resolveOpenApp("tube", installed, self),
        )
    }

    @Test fun resolveOpenAppAmbiguousAndMissing() {
        val ambiguous = VerificationPolicy.resolveOpenApp("Google", installed, self)
        assertTrue(ambiguous is AppResolution.Error)
        assertTrue((ambiguous as AppResolution.Error).message.contains("ambiguous"))
        val missing = VerificationPolicy.resolveOpenApp("NoSuchAppXYZ", installed, self)
        assertTrue(missing is AppResolution.Error)
        val empty = VerificationPolicy.resolveOpenApp("  ", installed, self)
        assertTrue(empty is AppResolution.Error)
    }

    @Test fun resolveOpenAppRefusesSelf() {
        val byLabel = VerificationPolicy.resolveOpenApp("Joyride Free", installed, self)
        assertTrue(byLabel is AppResolution.Error)
        val byPackage = VerificationPolicy.resolveOpenApp("inc.fun.joyride.free", installed, self)
        assertTrue(byPackage is AppResolution.Error)
    }

    @Test fun frameDetectorIgnoresTinyBlinksButCatchesBigChanges() {
        val detector = FrameChangeDetector()
        val base = IntArray(FrameSignature.CELLS) { 100 }
        assertFalse(detector.isMeaningful(base, base.copyOf()))

        val blink = base.copyOf().also { it[0] = 255 }
        assertFalse(detector.isMeaningful(base, blink))

        val bigChange = base.copyOf().also { for (i in 0 until 128) it[i] = 255 }
        assertTrue(detector.isMeaningful(base, bigChange))
        val diff = detector.diff(base, bigChange)
        assertEquals(128, diff.changedCells)
        assertEquals(0.5, diff.fraction, 0.001)
    }

    @Test fun frameDetectorHandlesSizeMismatchAndEmpty() {
        val detector = FrameChangeDetector()
        assertTrue(detector.isMeaningful(intArrayOf(1, 2), intArrayOf(1, 2, 3)))
        val emptyDiff = detector.diff(intArrayOf(), intArrayOf())
        assertEquals(0, emptyDiff.totalCells)
    }

    @Test fun frameSignatureLumaSyntheticAndEquality() {
        assertEquals(0, FrameSignature.luma(0xFF000000.toInt()))
        assertEquals(255, FrameSignature.luma(0xFFFFFFFF.toInt()))
        assertEquals(76, FrameSignature.luma(0xFFFF0000.toInt()))
        val sig = FrameSignature.synthetic(0, listOf(FrameSignature.Companion.Block(0, 0, 1, 1, 255)))
        assertEquals(255, sig.cells[0])
        assertEquals(255, sig.cells[17])
        assertEquals(0, sig.cells[2])
        assertEquals(sig, FrameSignature.synthetic(0, listOf(FrameSignature.Companion.Block(0, 0, 1, 1, 255))))
        assertEquals(FrameSignature.CELLS, FrameSignature.fromPixels(intArrayOf(0xFFFFFFFF.toInt())).cells.size)
    }

    @Test fun ocrNormalizerCentersSortsDedupesAndCaps() {
        val raw = listOf(
            RawOcrLine("second", left = 0, top = 500, right = 100, bottom = 600),
            RawOcrLine("first", left = 0, top = 0, right = 100, bottom = 100),
            RawOcrLine("  ", left = 0, top = 0, right = 10, bottom = 10),
            RawOcrLine("bad box", left = 50, top = 50, right = 50, bottom = 90),
        )
        val lines = OcrNormalizer.normalize(raw, frameWidth = 1000, frameHeight = 2000)
        assertEquals(listOf("first", "second"), lines.map { it.text })
        assertEquals(50, lines[0].x)
        assertEquals(25, lines[0].y)

        val duplicates = OcrNormalizer.normalize(
            listOf(
                RawOcrLine("Hello", 0, 0, 100, 100),
                RawOcrLine("Hello", 5, 5, 105, 105),
            ),
            frameWidth = 1000, frameHeight = 1000,
        )
        assertEquals(1, duplicates.size)

        val many = (1..40).map { i ->
            RawOcrLine("Line $i", left = i * 10, top = i * 10, right = i * 10 + 50, bottom = i * 10 + 20)
        }
        assertEquals(OcrNormalizer.MAX_LINES, OcrNormalizer.normalize(many, 2000, 2000).size)
        assertTrue(OcrNormalizer.normalize(raw, 0, 100).isEmpty())
    }

    @Test fun ocrSparsenessDetection() {
        assertTrue(OcrNormalizer.isSparse(ScreenSnapshot(elements = emptyList())))
        val rich = ScreenSnapshot(
            elements = listOf(
                UiElement(id = "E1", role = "button", text = "Send", bounds = IntRect(0, 0, 10, 10), clickable = true),
                UiElement(id = "E2", role = "button", text = "Cancel", bounds = IntRect(0, 20, 10, 30), clickable = true),
            ),
        )
        assertFalse(OcrNormalizer.isSparse(rich))
    }

    @Test fun progressFormatting() {
        val progress = TaskProgress(
            phase = AgentPhase.ACTING,
            title = "Working",
            detail = "Tap E1",
            plan = listOf(
                PlanStep("Open app", StepStatus.DONE),
                PlanStep("Send message", StepStatus.ACTIVE),
                PlanStep("Report", StepStatus.PENDING),
            ),
            activeStep = 1,
            actions = 3,
            elapsedMs = 6500,
            lastLatencyMs = 250,
        )
        assertEquals("Acting", progress.phaseLabel())
        assertEquals("Send message", progress.activeStepText)
        assertTrue(progress.planText().contains("✓ Open app"))
        assertTrue(progress.planText().contains("▶ Send message"))
        assertTrue(progress.metricsLine().contains("3 steps"))
        assertTrue(progress.oneLine().contains("Tap E1"))
        assertEquals("", TaskProgress().planText())
        assertEquals("Ready", TaskProgress().phaseLabel())
        assertEquals("", TaskProgress().metricsLine())
    }

    @Test fun appProfileResolution() {
        val whatsapp = AppProfileRegistry.profileFor("com.whatsapp")
        assertEquals(AppCategory.MESSAGING, whatsapp.category)
        assertEquals("WhatsApp", whatsapp.displayName)
        assertFalse(whatsapp.sensitiveCategory)

        val bank = AppProfile.generic("com.example.bankapp", "MyBank")
        assertEquals(AppCategory.FINANCIAL, bank.category)
        assertTrue(bank.sensitiveCategory)
        assertTrue(bank.promptHint().contains("sensitive=true"))

        val unknown = AppProfileRegistry.profileFor("com.example.unknownthing", "Mystery")
        assertEquals(AppCategory.GENERIC, unknown.category)

        assertTrue(AppProfileRegistry.isPermissionPackage("com.android.permissioncontroller"))
        assertFalse(AppProfileRegistry.isPermissionPackage("com.whatsapp"))
        assertTrue(AppProfileRegistry.knownPackages().contains("com.whatsapp"))
    }
}
