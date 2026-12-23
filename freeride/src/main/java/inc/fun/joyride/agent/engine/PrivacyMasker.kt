package inc.`fun`.joyride.agent.engine

import inc.`fun`.joyride.draw.NormalizedRect
import java.util.Locale

/**
 * Local privacy planner for everything that leaves the phone: frames sent to Gemini Live or
 * REST providers and OCR text added to snapshots. Sensitive regions come from accessibility
 * bounds plus [SensitiveClassifier]. When a sensitive region cannot be masked safely (missing
 * bounds, unknown orientation or scaling), the whole frame is withheld.
 */
data class PrivacyMaskPlan(
    /** Rects in physical screen pixels (the same coordinate space as element bounds). */
    val screenRects: List<IntRect>,
    val withholdFrame: Boolean,
    val reason: String,
)

object PrivacyMasker {
    private val otpContext = Regex("(?i)\\b(otp|one[-\\s]?time|verification\\s*code|authentication\\s*code|2fa|security\\s*code)\\b")
    private val numericEditable = setOf(2, 4) // TYPE_CLASS_NUMBER, TYPE_CLASS_PHONE low nibble is 1/3; see checkWord
    private val otpLabel = Regex("(?i)\\b(otp|code|passcode|pin|password|card|cvv|cvc|aadhaar|aadhar|pan|ssn|account|ifsc|upi)\\b")
    private val longNumber = Regex("(?<!\\d)\\d{12,19}(?!\\d)")
    private val groupedCard = Regex("(?<!\\d)(?:\\d[ -]?){13,19}(?!\\d)")
    private val secretCode = Regex("(?i)\\b(?:otp|pin|cvv|cvc|code|password)\\b\\s*[:=#-]?\\s*(?:[A-Za-z]*\\d[\\d*•-]{2,}|[*•]{3,})\\b")
    private val maskedDots = Regex("[•*●]{3,}")

    private const val PAD_PX = 10

    private fun isSensitiveElement(el: UiElement, snapshot: ScreenSnapshot): Boolean {
        if (el.sensitive || el.pinFamily) return true
        if (el.className.contains("Password", ignoreCase = true)) return true
        val c = SensitiveClassifier.classifyElement(el, snapshot)
        return c.sensitive || c.postalPin
    }

    private fun padded(bounds: IntRect, pad: Int = PAD_PX): IntRect =
        if (bounds.isEmpty) bounds else IntRect(bounds.left - pad, bounds.top - pad, bounds.right + pad, bounds.bottom + pad)

    /** All sensitive regions that must be blacked out before a frame is encoded or sent. */
    fun plan(snapshot: ScreenSnapshot): PrivacyMaskPlan {
        val sw = snapshot.screenWidth
        val sh = snapshot.screenHeight
        val sensitiveElements = snapshot.elements.filter { isSensitiveElement(it, snapshot) }
        // OTP/authentication groups: numeric one-box-per-digit inputs near an OTP heading.
        val pageText = (snapshot.elements.joinToString(" ") { "${it.label} ${it.text} ${it.description} ${it.hint}" } + " " + snapshot.ocrText)
        val otpScreen = otpContext.containsMatchIn(pageText)
        val otpBoxes = if (otpScreen) snapshot.elements.filter { el ->
            el.editable && el.bounds.width > 0 && el.bounds.width <= sw / 4 &&
                (el.maxLength in 1..8 || el.inputType and 0x0F == 1 || el.inputType and 0x0F == 2)
        } else emptyList()
        val targets = (sensitiveElements + otpBoxes).distinctBy { it.id }

        if (targets.isEmpty()) return PrivacyMaskPlan(emptyList(), false, "")
        if (sw <= 0 || sh <= 0) {
            return PrivacyMaskPlan(emptyList(), true, "sensitive_without_screen_size")
        }
        val rects = ArrayList<IntRect>(targets.size)
        for (el in targets) {
            if (el.bounds.isEmpty) {
                // A sensitive node with no usable bounds cannot be masked safely: withhold.
                return PrivacyMaskPlan(emptyList(), true, "sensitive_without_bounds")
            }
            val clipped = el.bounds.intersect(IntRect(0, 0, sw, sh))
            if (clipped.isEmpty) {
                return PrivacyMaskPlan(emptyList(), true, "sensitive_outside_screen")
            }
            rects += padded(clipped)
        }
        // Sensitive OCR lines also become mask regions when their bounds are known.
        for (line in snapshot.ocrLines) {
            if (isSensitiveOcrText(line.text)) {
                val normalized = line.rect
                if (normalized != null) {
                    rects += normalizedToScreen(normalized, sw, sh)
                } else {
                    // A sensitive OCR line with only a center point cannot be masked tightly.
                    return PrivacyMaskPlan(emptyList(), true, "sensitive_ocr_without_bounds")
                }
            }
        }
        val merged = merge(rects)
        return PrivacyMaskPlan(merged, false, "")
    }

    /**
     * Checks the frame orientation/scaling against the snapshot before it is transmitted.
     * Returns true when the frame must not be sent at all.
     */
    fun mustWithhold(plan: PrivacyMaskPlan, snapshot: ScreenSnapshot, frameWidth: Int, frameHeight: Int): Boolean {
        if (plan.withholdFrame) return true
        if (plan.screenRects.isEmpty()) return false
        if (frameWidth <= 0 || frameHeight <= 0 || snapshot.screenWidth <= 0 || snapshot.screenHeight <= 0) return true
        val screenRatio = snapshot.screenWidth.toDouble() / snapshot.screenHeight
        val frameRatio = frameWidth.toDouble() / frameHeight
        val ratioDelta = kotlin.math.abs(screenRatio - frameRatio) / screenRatio
        // A rotated or mismatched frame would put masks in the wrong place: withhold.
        return ratioDelta > 0.12
    }

    fun normalizedToScreen(rect: NormalizedRect, screenWidth: Int, screenHeight: Int): IntRect =
        IntRect(
            (rect.left / 1000f * screenWidth).toInt() - PAD_PX,
            (rect.top / 1000f * screenHeight).toInt() - PAD_PX,
            (rect.right / 1000f * screenWidth).toInt() + PAD_PX,
            (rect.bottom / 1000f * screenHeight).toInt() + PAD_PX,
        )

    /** Converts a privacy plan to frame pixel coordinates. */
    fun toFrameRects(plan: PrivacyMaskPlan, snapshot: ScreenSnapshot, frameWidth: Int, frameHeight: Int): List<IntRect> {
        if (plan.screenRects.isEmpty()) return emptyList()
        val sx = frameWidth.toFloat() / snapshot.screenWidth.coerceAtLeast(1)
        val sy = frameHeight.toFloat() / snapshot.screenHeight.coerceAtLeast(1)
        return plan.screenRects.map { r ->
            IntRect(
                kotlin.math.floor(r.left * sx).toInt() - 1,
                kotlin.math.floor(r.top * sy).toInt() - 1,
                kotlin.math.ceil(r.right * sx).toInt() + 1,
                kotlin.math.ceil(r.bottom * sy).toInt() + 1,
            )
        }
    }

    private fun merge(rects: List<IntRect>): List<IntRect> {
        if (rects.size <= 1) return rects
        val sorted = rects.sortedWith(compareBy({ it.top }, { it.left }))
        val out = ArrayList<IntRect>()
        for (r in sorted) {
            val last = out.lastOrNull()
            if (last != null && r.left <= last.right + 2 && r.top <= last.bottom + 2) {
                out[out.lastIndex] = IntRect(
                    minOf(last.left, r.left), minOf(last.top, r.top),
                    maxOf(last.right, r.right), maxOf(last.bottom, r.bottom),
                )
            } else out += r
        }
        return out
    }

    fun isSensitiveOcrText(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (maskedDots.containsMatchIn(t)) return true
        if (longNumber.containsMatchIn(t) && groupedCard.containsMatchIn(t)) return true
        if (secretCode.containsMatchIn(t) && otpLabel.containsMatchIn(t)) return true
        if (otpLabel.containsMatchIn(t) && Regex("\\d[\\d\\s*•-]{3,}").containsMatchIn(t)) return true
        // A 12-digit Aadhaar-like number or grouped card number without context is still protected.
        if (Regex("(?<!\\d)(?:\\d{4}[ -]?){3}\\d{4}(?!\\d)").containsMatchIn(t)) return true
        return false
    }

    /**
     * Removes OCR lines that overlap a sensitive region or look like secrets before they enter
     * the snapshot. Redacted lines are dropped, not shortened.
     */
    fun sanitizeOcr(snapshot: ScreenSnapshot, lines: List<OcrLine>, blocks: List<OcrBlock>): Pair<List<OcrLine>, List<OcrBlock>> {
        if (lines.isEmpty() && blocks.isEmpty()) return lines to blocks
        val plan = plan(snapshot)
        val sw = snapshot.screenWidth
        val sh = snapshot.screenHeight
        val maskNormalized: List<NormalizedRect> = plan.screenRects.map { r ->
            NormalizedRect(
                r.left.toFloat() / sw.coerceAtLeast(1) * 1000f,
                r.top.toFloat() / sh.coerceAtLeast(1) * 1000f,
                r.right.toFloat() / sw.coerceAtLeast(1) * 1000f,
                r.bottom.toFloat() / sh.coerceAtLeast(1) * 1000f,
            ).normalized().clamped()
        }
        fun overlaps(rect: NormalizedRect?): Boolean {
            if (rect == null) return false
            return maskNormalized.any { m ->
                rect.left < m.right && rect.right > m.left && rect.top < m.bottom && rect.bottom > m.top
            }
        }
        fun insideKeyboard(rect: NormalizedRect?): Boolean {
            if (!snapshot.keyboardVisible || snapshot.keyboardTop <= 0 || sh <= 0 || rect == null) return false
            val kbNorm = snapshot.keyboardTop.toFloat() / sh * 1000f
            return rect.top >= kbNorm - 5f
        }
        val safeLines = lines.filter { line ->
            !isSensitiveOcrText(line.text) && !overlaps(line.rect) && !insideKeyboard(line.rect)
        }
        val safeLineIds = safeLines.map { it.text + "@" + it.x / 25 + "," + it.y / 25 }.toSet()
        val safeBlocks = blocks.mapNotNull { block ->
            if (isSensitiveOcrText(block.text) || overlaps(block.rect) || insideKeyboard(block.rect)) return@mapNotNull null
            val keptLines = block.lines.filter { l -> (l.text + "@" + l.x / 25 + "," + l.y / 25) in safeLineIds }
            if (keptLines.isEmpty()) null
            else block.copy(lines = keptLines, text = keptLines.joinToString(" ") { it.text }.take(300))
        }
        return safeLines to safeBlocks
    }

    /**
     * Redacts locally-resolved personal memory values (from `search_memory(local_only=true)` /
     * `fill_field(value_ref="mem:...")`) from a snapshot before it is turned into `briefJson()`,
     * `promptText()`, or passed to `plan()` for screenshot masking.
     *
     * Keeps element bounds, role and id intact so `plan()` automatically blacks out the field in
     * outgoing screenshots while hiding the raw personal text from the model.
     */
    fun redactLocalValues(snapshot: ScreenSnapshot, localValues: Set<String>): ScreenSnapshot {
        if (localValues.isEmpty()) return snapshot
        val needles = localValues.map { it.trim().lowercase(Locale.ROOT) }.filter { it.length >= 3 }.distinct()
        if (needles.isEmpty()) return snapshot
        fun hits(text: String): Boolean {
            if (text.isEmpty()) return false
            val lower = text.lowercase(Locale.ROOT)
            return needles.any { lower.contains(it) }
        }
        var changed = false
        val safeElements = snapshot.elements.map { el ->
            val hitText = hits(el.text)
            val hitState = hits(el.stateDescription)
            val hitDesc = hits(el.description)
            val hitSelected = hits(el.selectedText)
            if (!hitText && !hitState && !hitDesc && !hitSelected) el
            else {
                changed = true
                el.copy(
                    text = if (hitText) "" else el.text,
                    stateDescription = if (hitState) "" else el.stateDescription,
                    description = if (hitDesc) "" else el.description,
                    selectedText = if (hitSelected) "" else el.selectedText,
                    sensitive = true,
                    valueTruncated = false,
                )
            }
        }
        val safeOcr = snapshot.ocrLines.filterNot { hits(it.text) }
        if (safeOcr.size != snapshot.ocrLines.size) changed = true
        val safeBlocks = snapshot.ocrBlocks.filterNot { hits(it.text) }
        if (safeBlocks.size != snapshot.ocrBlocks.size) changed = true
        return if (!changed) snapshot else snapshot.copy(
            elements = safeElements,
            ocrLines = safeOcr,
            ocrBlocks = safeBlocks,
        )
    }

    /** Safe description for logs and diagnostics. Never contains field values. */
    fun describe(plan: PrivacyMaskPlan): String =
        if (plan.withholdFrame) "withhold:${plan.reason}"
        else "masks=${plan.screenRects.size}"

    @Suppress("unused")
    private fun debugHaystack(snapshot: ScreenSnapshot): String =
        snapshot.elements.joinToString(" ") { it.label.lowercase(Locale.ROOT) }.take(200)
}
