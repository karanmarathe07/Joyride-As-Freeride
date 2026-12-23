package inc.`fun`.joyride.agent.engine

import java.util.Locale

sealed class PolicyDecision {
    object Allow : PolicyDecision()
    data class Block(val status: String, val reason: String) : PolicyDecision()
    data class Confirm(val title: String, val detail: String, val category: String) : PolicyDecision()
}

/** Decides which actions are safe, which need explicit user confirmation, and which are blocked. */
object SafetyPolicy {
    private val destructive = Regex(
        "\\b(delete|erase|remove|trash|discard|clear\\s+all|reset|factory\\s+reset|uninstall|wipe|format)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val payment = Regex(
        "\\b(pay|payment|buy|purchase|checkout|place\\s+order|order\\s+now|subscribe|donate|transfer|" +
            "withdraw|send\\s+money|top\\s*up|recharge|add\\s+card|save\\s+card|confirm\\s+order|confirm\\s+payment)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val sendShare = Regex(
        "\\b(send|post|publish|tweet|share|submit|comment|checkout|forward|upload|export)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val security = Regex(
        "\\b(password|passcode|security|privacy|permissions?|device\\s+admin|find\\s+my\\s+device|" +
            "two[-\\s]?factor|2fa|encryption|unknown\\s+sources|sign\\s+out|log\\s+out|delete\\s+account|" +
            "deactivate|accessibility|lock\\s+screen|screen\\s+lock|sim\\s+lock|app\\s+lock)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val allowPermission = Regex(
        "\\b(allow|grant|while\\s+using\\s+the\\s+app|only\\s+this\\s+time|accept|agree)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val negativePermission = Regex(
        "\\b(don'?t\\s+allow|deny|not\\s+now|cancel|never|no\\s+thanks|decline|reject)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val installRisk = Regex("\\b(install|update|allow\\s+from\\s+this\\s+source|unknown\\s+app)\\b", RegexOption.IGNORE_CASE)
    private val financialContext = Regex(
        "\\b(amount|balance|upi|payee|card|bank|account|payment|order\\s+total|total|price|checkout|cart)\\b|[$₹€£]",
        RegexOption.IGNORE_CASE,
    )
    private val confirmButton = Regex("\\b(confirm|continue|proceed|done|ok|yes|authorize|approve)\\b", RegexOption.IGNORE_CASE)
    private val emailRegex = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val phoneRegex = Regex("(?<!\\d)(?:\\+?\\d[\\d\\s-]{7,}\\d)(?!\\d)")
    private val longDigitsRegex = Regex("(?<!\\d)\\d{12,19}(?!\\d)")
    private val sensitiveInput = Regex(
        "\\b(password|passcode|\\bpin\\b|cvv|cvc|card\\s*number|credit\\s*card|debit\\s*card|otp|one[-\\s]?time|" +
            "verification\\s*code|secret|seed\\s*phrase|recovery\\s*phrase|ssn|social\\s*security|aadhaar|aadhar|iban)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val messagingContext = Regex(
        "\\b(message|chat|comment|reply|caption|post|email|mail|compose|body|text\\s+message|whatsapp|telegram|dm)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val searchContext = Regex("\\b(search|query|look\\s*up|filter)\\b", RegexOption.IGNORE_CASE)
    private val confirmWords = Regex("\\b(confirm|place\\s+order|proceed\\s+to\\s+pay|pay\\s+now)\\b", RegexOption.IGNORE_CASE)

    fun classify(
        action: AgentAction,
        snapshot: ScreenSnapshot,
        packageName: String = snapshot.packageName,
        appLabel: String = snapshot.appLabel,
        answerOnly: Boolean = false,
    ): PolicyDecision {
        val profile = AppProfileRegistry.profileFor(packageName.ifBlank { snapshot.packageName }, appLabel.ifBlank { snapshot.appLabel })
        if (answerOnly && isMutation(action)) {
            return PolicyDecision.Block(
                "answer_only",
                "Answer-only mode is ON. Never touch the phone; answer questions without device actions.",
            )
        }
        return when (action) {
            is TapAction -> classifyTap(action, snapshot, profile)
            is TypeTextAction -> classifyType(action, snapshot, profile)
            is FillFieldAction -> classifyFill(action, snapshot, profile)
            is PressKeyAction -> classifyKey(action, snapshot, profile)
            is InspectFormAction, is SearchMemoryAction, is SaveMemoryAction,
            is UpdateMemoryAction, is ForgetMemoryAction -> PolicyDecision.Allow
            is OpenAppAction -> PolicyDecision.Allow
            is ScrollAction, is SwipeAction, is WaitAction, is ReadScreenAction,
            is GuidanceAction, is PlanAction, is FinishAction,
            is AnnotateElementAction, is DrawShapeAction, is DrawDiagramAction,
            is StyleDrawingAction, is TransformDrawingAction, is RemoveDrawingAction,
            is ClearDrawingsAction, is ClearAnnotationsAction, is UndoAnnotationAction,
            is RedoAnnotationAction, is StopDrawingAction, is KeepDrawingAction -> PolicyDecision.Allow
        }
    }

    fun isMutation(action: AgentAction): Boolean = when (action) {
        is TapAction, is TypeTextAction, is PressKeyAction, is ScrollAction, is SwipeAction, is OpenAppAction,
        is FillFieldAction -> true
        else -> false
    }

    fun requiresConfirmation(action: AgentAction, snapshot: ScreenSnapshot): Boolean =
        classify(action, snapshot) is PolicyDecision.Confirm

    /** Resolve the element an action will touch, if any. */
    fun targetElement(action: AgentAction, snapshot: ScreenSnapshot): UiElement? = when (action) {
        is TapAction -> snapshot.element(action.elementId)
        is TypeTextAction -> snapshot.element(action.elementId) ?: snapshot.element(snapshot.focusedEditableId)
        is FillFieldAction -> snapshot.element(action.elementId)
        is ScrollAction -> snapshot.element(action.elementId)
        is PressKeyAction -> snapshot.element(snapshot.focusedEditableId)
        else -> null
    }

    private data class TapTarget(val element: UiElement?, val label: String)

    private fun labelOf(e: UiElement?): String {
        if (e == null) return ""
        return listOf(e.label, e.text, e.description, e.hint, e.stateDescription, e.resourceShort)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .trim()
    }

    /**
     * Element taps use the element's own labels. Coordinate taps have no id, so they are mapped
     * back to the smallest containing element or the nearest OCR line before the safety rules run.
     */
    private fun resolveTapTarget(action: TapAction, snapshot: ScreenSnapshot): TapTarget {
        if (action.elementId != null) {
            val e = snapshot.element(action.elementId)
            return TapTarget(e, labelOf(e))
        }
        val x = action.x
        val y = action.y
        if (x == null || y == null) return TapTarget(null, "")
        val sw = snapshot.screenWidth
        val sh = snapshot.screenHeight
        if (sw > 0 && sh > 0) {
            val px = (x / 1000.0 * sw).toInt()
            val py = (y / 1000.0 * sh).toInt()
            val containing = snapshot.elements
                .filter { !it.bounds.isEmpty && it.bounds.contains(px, py) && (it.label.isNotBlank() || it.interactive) }
                .sortedBy { it.bounds.width.toLong() * it.bounds.height.toLong() }
            val hit = containing.firstOrNull { it.label.isNotBlank() } ?: containing.firstOrNull()
            if (hit != null) {
                val label = labelOf(hit)
                if (label.isNotBlank()) return TapTarget(hit, label)
            }
        }
        val nearest = snapshot.ocrLines.minByOrNull { line ->
            kotlin.math.hypot(line.x - x, line.y - y)
        }
        if (nearest != null && kotlin.math.hypot(nearest.x - x, nearest.y - y) <= 70.0) {
            return TapTarget(null, nearest.text)
        }
        return TapTarget(null, "")
    }

    private fun classifyTap(action: TapAction, snapshot: ScreenSnapshot, profile: AppProfile): PolicyDecision {
        val resolved = resolveTapTarget(action, snapshot)
        val label = resolved.label
        val context = snapshot.elements.joinToString(" ") { it.label.take(40) }.take(1500)

        if (snapshot.permissionDialog) {
            val negative = negativePermission.containsMatchIn(label)
            val positive = allowPermission.containsMatchIn(label) || label.isBlank()
            if (positive && !negative) {
                val appName = snapshot.appLabel.ifBlank { snapshot.packageName.ifBlank { "this app" } }
                val where = if (label.isNotBlank()) " (button: “${label.take(60)}”)" else " (at the tapped location)"
                return PolicyDecision.Confirm(
                    "Allow permission?",
                    "Grant the permission requested by $appName$where.",
                    "permission",
                )
            }
            return PolicyDecision.Allow
        }

        fun match(regex: Regex): String? = regex.find(label)?.value?.takeIf { it.isNotBlank() }

        if (label.isNotBlank()) {
            val delete = match(destructive)
            if (delete != null) {
                return confirm("Confirm deletion", "Tap “${label.take(70)}” — this may delete or discard data.", "destructive")
            }
            val pay = match(payment)
            if (pay != null) {
                return confirm("Confirm payment", "Tap “${label.take(70)}” — this may pay, transfer, order or subscribe.", "payment")
            }
            val send = match(sendShare)
            if (send != null) {
                val where = profile.displayName
                return confirm("Confirm sharing action", "Tap “${label.take(70)}” in $where — this may send or share information.", "sharing")
            }
            val sec = match(security)
            if (sec != null) {
                return confirm("Confirm security change", "Tap “${label.take(70)}” — this may change security, privacy or account settings.", "security")
            }
            val install = match(installRisk)
            if (install != null) {
                return confirm("Confirm app change", "Tap “${label.take(70)}” — this may install or update software.", "install")
            }
            if (profile.category == AppCategory.FINANCIAL && financialContext.containsMatchIn(context) &&
                confirmButton.containsMatchIn(label)
            ) {
                return confirm("Confirm financial action", "Tap “${label.take(70)}” in ${profile.displayName} — this may move money or place an order.", "payment")
            }
            if ((profile.category == AppCategory.SHOPPING || profile.category == AppCategory.FINANCIAL) &&
                confirmWords.containsMatchIn(label)
            ) {
                return confirm("Confirm purchase", "Tap “${label.take(70)}” in ${profile.displayName}.", "payment")
            }
        }
        if (action.longPress && resolved.element?.editable == true) {
            // Long-press on an editable field often opens selection/clipboard menus; keep it safe.
            return PolicyDecision.Allow
        }
        return PolicyDecision.Allow
    }

    private fun classifyFieldTarget(
        target: UiElement,
        snapshot: ScreenSnapshot,
        profile: AppProfile,
        value: String,
    ): PolicyDecision {
        if (ConsentPolicy.isConsentControl(target.role, target.label + " " + target.hint)) {
            return PolicyDecision.Block(
                "consent_required",
                "Legal terms, declarations and optional consent are never accepted automatically. The user must choose them.",
            )
        }
        val classification = SensitiveClassifier.classifyElement(target, snapshot)
        if (classification.sensitive) {
            return PolicyDecision.Block(
                "sensitive_field",
                "Passwords, PINs, OTPs, card numbers and other sensitive fields are never filled automatically. Ask the user to type it themselves.",
            )
        }
        if (classification.postalPin) {
            return confirm(
                "Fill postal PIN code?",
                "Type the postal PIN code into the ${target.label.take(40).ifBlank { "focused" }} field? It is shown only on the phone. Confirm that this field is a postal address PIN, not a login or payment PIN.",
                "private_info",
            )
        }
        val kind = privateInfoKind(value)
        if (kind != null) {
            return confirm(
                "Share private information?",
                "Type a ${kind} into the ${target.label.take(40).ifBlank { "focused" }} field? The value is hidden here.",
                "private_info",
            )
        }
        if (profile.category == AppCategory.FINANCIAL) {
            val label = target.label + " " + target.resourceShort
            if (Regex("\\b(amount|payee|upi|account|ifsc|card|bank|beneficiary)\\b", RegexOption.IGNORE_CASE)
                    .containsMatchIn(label)
            ) {
                return confirm(
                    "Confirm financial details",
                    "Type details into “${target.label.take(50)}” in ${profile.displayName}?",
                    "payment",
                )
            }
        }
        return PolicyDecision.Allow
    }

    private fun classifyType(action: TypeTextAction, snapshot: ScreenSnapshot, profile: AppProfile): PolicyDecision {
        val target = snapshot.element(action.elementId) ?: snapshot.element(snapshot.focusedEditableId)
        if (action.elementId != null && target == null) return PolicyDecision.Allow // executor reports missing element
        if (target != null) return classifyFieldTarget(target, snapshot, profile, action.text)
        val kind = privateInfoKind(action.text)
        if (kind != null) {
            return confirm(
                "Share private information?",
                "Type a ${kind} into the focused field? The value is hidden here.",
                "private_info",
            )
        }
        return PolicyDecision.Allow
    }

    private fun classifyFill(action: FillFieldAction, snapshot: ScreenSnapshot, profile: AppProfile): PolicyDecision {
        val target = snapshot.element(action.elementId)
        val value = action.resolvedValue ?: action.value.orEmpty()
        if (target != null) return classifyFieldTarget(target, snapshot, profile, value)
        val kind = privateInfoKind(value)
        if (kind != null) {
            return confirm(
                "Share private information?",
                "Type a ${kind} into the form field? The value is hidden here.",
                "private_info",
            )
        }
        return PolicyDecision.Allow
    }

    private fun classifyKey(action: PressKeyAction, snapshot: ScreenSnapshot, profile: AppProfile): PolicyDecision {
        val key = action.key.lowercase()
        if (key == "enter" || key == "return" || key in setOf("search", "done", "next")) {
            val field = snapshot.element(snapshot.focusedEditableId)
            val label = (field?.label.orEmpty() + " " + field?.hint.orEmpty() + " " + field?.resourceShort.orEmpty()).trim()
            val value = field?.value.orEmpty()
            if ((key == "enter" || key == "return") && field != null) {
                val inMessaging = profile.category in setOf(AppCategory.MESSAGING, AppCategory.EMAIL, AppCategory.SOCIAL) &&
                    messagingContext.containsMatchIn(label)
                val messageField = messagingContext.containsMatchIn(label) && !searchContext.containsMatchIn(label)
                if ((inMessaging || messageField) && value.isNotEmpty()) {
                    return confirm("Confirm send", "Press Enter in “${field.label.take(50).ifBlank { "message" }}”? This may send the text.", "sharing")
                }
            }
        }
        return PolicyDecision.Allow
    }

    private fun confirm(title: String, detail: String, category: String) = PolicyDecision.Confirm(title, detail, category)

    /** Returns a privacy-safe description of private content, or null when it looks ordinary. */
    fun privateInfoKind(text: String): String? {
        val t = text.trim()
        if (t.isEmpty()) return null
        if (longDigitsRegex.containsMatchIn(t)) return "card-like number"
        if (emailRegex.matches(t) || (t.length <= 120 && emailRegex.containsMatchIn(t) && t.count { it == '@' } == 1 && !t.contains(' '))) {
            return "email address"
        }
        if (phoneRegex.matches(t) && t.count { it.isDigit() } >= 8) return "phone number"
        if (Regex("(?i)\\b(password|passcode|otp|pin|cvv|cvc)\\b").containsMatchIn(t) && t.any { it.isDigit() }) {
            return "sensitive code"
        }
        if (t.length in 12..40 && t.count { it.isDigit() } >= 10 && t.none { it == ' ' }) return "long number"
        return null
    }

    /** Never echo full private strings in logs, progress UI or confirmation prompts. */
    fun safeExcerpt(text: String, max: Int = 24): String {
        val kind = privateInfoKind(text)
        if (kind != null) return "[$kind hidden]"
        return text.replace(Regex("\\s+"), " ").take(max) + if (text.length > max) "…" else ""
    }
}
