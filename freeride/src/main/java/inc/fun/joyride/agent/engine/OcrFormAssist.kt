package inc.`fun`.joyride.agent.engine

import inc.`fun`.joyride.draw.NormalizedRect
import java.util.Locale

/**
 * Hybrid accessibility + OCR assistance for browser and WebView forms.
 *
 * Accessibility remains the primary source. OCR lines only add location hints: a label for an
 * unlabeled field, a validation message that the tree did not expose, or a confidence signal.
 * An OCR hint never identifies an editable target by itself: the executor still focuses the
 * real editable node and verifies focus/value locally before entering anything.
 */
object OcrFormAssist {
    private val browserPackages = setOf(
        "com.android.chrome", "com.chrome.beta", "com.chrome.dev", "com.chrome.canary",
        "org.mozilla.firefox", "org.mozilla.firefox_beta", "com.brave.browser", "com.brave.browser_beta",
        "com.brave.browser_nightly", "com.microsoft.emmx", "com.opera.browser", "com.opera.mini.native",
        "com.kiwi.browser", "com.sec.android.app.sbrowser", "com.samsung.android.sbrowser",
        "com.google.android.gms", "com.google.android.googlequicksearchbox",
    )
    private val webClassHints = listOf("webview", "webviewclassic", "chromium", "contentviewrender", "geckoview")
    private val errorWords = Regex(
        "(?i)(required|invalid|cannot|can't|must|enter\\s+a\\s+valid|please\\s+(enter|select|provide|choose)|" +
            "not\\s+valid|error|too\\s+(long|short|many|few)|minimum|maximum|exceed|missing|correct|limit)",
    )
    private val allowOcrRegions = Regex("(?i)\\b(form|application|apply|registration|checkout|sign\\s*up)\\b")

    fun isWebContext(snapshot: ScreenSnapshot): Boolean {
        val pkg = snapshot.packageName.lowercase(Locale.ROOT)
        if (pkg in browserPackages) return true
        if (snapshot.elements.any { el -> webClassHints.any { hint -> el.className.contains(hint, ignoreCase = true) } }) return true
        return false
    }

    /** OCR is worth running when the tree is sparse or a browser/WebView exposes few labeled fields. */
    fun needsOcrForForm(snapshot: ScreenSnapshot): Boolean {
        if (OcrNormalizer.isSparse(snapshot)) return true
        if (!isWebContext(snapshot)) return false
        val labeledEditable = snapshot.elements.count { it.editable && it.label.isNotBlank() }
        val unlabeledEditable = snapshot.elements.count { it.editable && it.label.isBlank() }
        val editable = snapshot.elements.count { it.editable }
        if (editable == 0) return true
        if (labeledEditable < 2 && editable >= 1) return true
        if (unlabeledEditable > 0 && snapshot.elements.any { it.invalid || it.errorText.isNotBlank() }) return true
        // Web forms with clickable select-like rows often hide native labels.
        val dropdownLike = snapshot.elements.count { SelectionPlanner.looksLikeDropdown(it) }
        return dropdownLike > 0 && editable > 0
    }

    /** OCR lines are hints for forms; ignore OCR lines above/below the keyboard or in sticky chrome. */
    fun visibleOcrLines(snapshot: ScreenSnapshot): List<OcrLine> {
        if (snapshot.ocrLines.isEmpty()) return emptyList()
        val sh = snapshot.screenHeight
        if (sh <= 0) return snapshot.ocrLines
        val kbNorm = if (snapshot.keyboardVisible && snapshot.keyboardTop > 0) snapshot.keyboardTop.toFloat() / sh * 1000f else 1001f
        return snapshot.ocrLines.filter { line ->
            val rect = line.rect
            if (rect != null) {
                if (rect.top >= kbNorm - 5f) return@filter false
                // Sticky top/bottom bars are rarely field labels unless the page is a tiny form.
                val sticky = rect.bottom <= 45f || rect.top >= 945f
                if (sticky && snapshot.elements.count { it.editable && !it.bounds.isEmpty && it.bounds.top in 0..sh / 12 } == 0 && snapshot.elements.count { it.editable } < 3) {
                    return@filter false
                }
            }
            true
        }
    }

    private fun overlapX(a: NormalizedRect?, b: NormalizedRect?): Boolean {
        if (a == null || b == null) return true
        return a.left < b.right + 40f && a.right > b.left - 40f
    }

    private fun normalizedBounds(el: UiElement, snapshot: ScreenSnapshot): NormalizedRect? {
        val sw = snapshot.screenWidth
        val sh = snapshot.screenHeight
        if (sw <= 0 || sh <= 0 || el.bounds.isEmpty) return null
        return NormalizedRect(
            el.bounds.left.toFloat() / sw * 1000f,
            el.bounds.top.toFloat() / sh * 1000f,
            el.bounds.right.toFloat() / sw * 1000f,
            el.bounds.bottom.toFloat() / sh * 1000f,
        ).normalized().clamped()
    }

    /** Nearest sensible OCR label above (or left of) an unlabeled field. Never uses sensitive text. */
    fun labelFor(field: UiElement, snapshot: ScreenSnapshot): String? {
        if (field.sensitive) return null
        val fb = normalizedBounds(field, snapshot) ?: return null
        val lines = visibleOcrLines(snapshot).filter { line ->
            if (PrivacyMasker.isSensitiveOcrText(line.text)) return@filter false
            val text = UiTreeBuilder.clean(line.text)
            text.isNotEmpty() && text.length <= 60 && !errorWords.containsMatchIn(text) && !text.matches(Regex("^\\d{1,2}$"))
        }
        // Above the field within a reasonable vertical gap, aligned horizontally.
        val above = lines.filter { line ->
            val r = line.rect
            if (r != null) {
                r.bottom <= fb.top + 14f && fb.top - r.bottom <= 110f && overlapX(r, fb)
            } else {
                val y = line.y.toFloat()
                val x = line.x.toFloat()
                y <= fb.top + 14f && fb.top - y <= 110f && x >= fb.left - 80f && x <= fb.right + 80f
            }
        }.map { it to (it.rect?.bottom ?: it.y.toFloat()) }.maxByOrNull { it.second }?.first
        if (above != null) return UiTreeBuilder.clean(above.text).trimEnd(':', '*').trim().take(80).ifBlank { null }
        // Left-side label on the same row.
        val beside = lines.filter { line ->
            val r = line.rect
            if (r != null) {
                r.right <= fb.left + 10f && fb.left - r.right <= 220f &&
                    r.bottom >= fb.top - 10f && r.top <= fb.bottom + 10f
            } else {
                line.x <= (fb.left - 10f).toInt() && line.y >= fb.top.toInt() - 15 && line.y <= fb.bottom.toInt() + 15
            }
        }.map { it to (it.rect?.right ?: it.x.toFloat()) }.maxByOrNull { it.second }?.first
        return beside?.let { UiTreeBuilder.clean(it.text).trimEnd(':', '*').trim().take(80).ifBlank { null } }
    }

    /** Validation message rendered in the page canvas/WebView below or beside a field. */
    fun errorFor(field: UiElement, snapshot: ScreenSnapshot, effectiveLabel: String): String? {
        val fb = normalizedBounds(field, snapshot) ?: return null
        val lines = visibleOcrLines(snapshot).filter { line ->
            val text = UiTreeBuilder.clean(line.text)
            text.isNotEmpty() && errorWords.containsMatchIn(text) &&
                (effectiveLabel.isBlank() || FormFieldIndex.norm(text) != FormFieldIndex.norm(effectiveLabel))
        }
        val below = lines.filter { line ->
            val r = line.rect
            if (r != null) {
                r.top >= fb.bottom - 12f && r.top - fb.bottom <= 110f && overlapX(r, fb)
            } else {
                val y = line.y.toFloat()
                y >= fb.bottom - 12f && y - fb.bottom <= 110f && line.x >= fb.left.toInt() - 60 && line.x <= fb.right.toInt() + 60
            }
        }.map { it to (it.rect?.top ?: it.y.toFloat()) }.minByOrNull { it.second }?.first
        val right = below ?: lines.filter { line ->
            val r = line.rect
            if (r != null) {
                r.left >= fb.right - 12f && r.left - fb.right <= 260f && r.bottom >= fb.top && r.top <= fb.bottom
            } else {
                line.x >= fb.right.toInt() - 12 && line.y >= fb.top.toInt() && line.y <= fb.bottom.toInt()
            }
        }.minByOrNull { (it.rect?.left ?: it.x.toFloat()) }
        return right?.let { UiTreeBuilder.clean(it.text).take(160).ifBlank { null } }
    }

    /**
     * OCR-derived touch targets for the model when accessibility exposes too little. These are
     * location hints only; the model must use tap_at and then read the focused field back.
     */
    fun targets(snapshot: ScreenSnapshot, limit: Int = 12): List<OcrTargetHint> {
        val lines = visibleOcrLines(snapshot).filter { !PrivacyMasker.isSensitiveOcrText(it.text) }
        val editableBounds = snapshot.elements.filter { it.editable }.mapNotNull { normalizedBounds(it, snapshot) }
        return lines.filter { line ->
            val text = UiTreeBuilder.clean(line.text)
            if (text.isEmpty() || text.length > 50) return@filter false
            if (errorWords.containsMatchIn(text)) return@filter false
            // Skip text already covered by an accessible element.
            val rect = line.rect
            val covered = rect != null && snapshot.elements.any { el ->
                val nb = normalizedBounds(el, snapshot) ?: return@any false
                nb.left <= rect.left + 10f && nb.right >= rect.right - 10f &&
                    nb.top <= rect.top + 10f && nb.bottom >= rect.bottom - 10f
            }
            !covered && !editableBounds.any { b -> rect != null && rect.top >= b.top - 10f && rect.bottom <= b.bottom + 10f }
        }.take(limit).map { line ->
            OcrTargetHint(
                label = UiTreeBuilder.clean(line.text).take(60),
                x = line.x, y = line.y, confidence = line.confidence,
                mayBeField = line.text.trimEnd(':', '*').matches(Regex("(?i).*\\b(name|email|phone|city|state|country|date|pin|code|address|experience|education|company|role|title|summary|about)\\b.*")),
            )
        }
    }

    /** Field is completely covered by the open keyboard and cannot be edited until scrolled. */
    fun obscuredByKeyboard(el: UiElement, snapshot: ScreenSnapshot): Boolean {
        if (!snapshot.keyboardVisible || snapshot.keyboardTop <= 0) return false
        if (!el.editable) return false
        return el.bounds.top >= snapshot.keyboardTop - 4
    }

    /** A field under the keyboard but in the tree is still a valid scroll target; do not drop it
     *  from the index blindly. This helper only reports how much is hidden. */
    fun keyboardOverlap(el: UiElement, snapshot: ScreenSnapshot): Int {
        if (!snapshot.keyboardVisible || snapshot.keyboardTop <= 0) return 0
        return (el.bounds.bottom - snapshot.keyboardTop).coerceAtLeast(0)
    }

    @Suppress("unused")
    private fun looksLikeFormPage(snapshot: ScreenSnapshot): Boolean =
        allowOcrRegions.containsMatchIn(snapshot.elements.joinToString(" ") { it.label }.take(400))
}

data class OcrTargetHint(
    val label: String,
    val x: Int,
    val y: Int,
    val confidence: Float,
    val mayBeField: Boolean,
)
