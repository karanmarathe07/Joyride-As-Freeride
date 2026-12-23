package inc.`fun`.joyride.agent.engine

import java.util.Locale

/**
 * Central sensitivity classification shared by the tree builder, the safety policy and the form
 * index. One place decides whether a field is blocked for automatic entry or can follow the
 * normal private-information confirmation path.
 */
enum class PinKind { NONE, POSTAL, AMBIGUOUS }

data class FieldClassification(
    /** True when the field must stay manual-entry only. */
    val sensitive: Boolean,
    /** True when the field is a corroborated postal PIN code (private, confirmable). */
    val postalPin: Boolean,
    val pinFamily: Boolean,
    val reason: String,
)

object SensitiveClassifier {
    /** Password input type classes: password, visible password, web password, numeric password. */
    fun isPasswordInputType(type: Int): Boolean = when (type and (0x0F or 0xF0)) {
        0x81, 0x91, 0xe1, 0x12 -> true
        else -> false
    }

    private val hardSensitive = Regex(
        "password|passcode|pass\\s*code|\\bcvv\\b|\\bcvc\\b|card\\s*(number|details|no\\.?)|" +
            "credit\\s*card|debit\\s*card|\\botp\\b|one[-\\s]?time|verification\\s*code|" +
            "secret|seed\\s*phrase|recovery\\s*(phrase|code)|\\bssn\\b|social\\s*security|" +
            "aadhaar|aadhar|\\biban\\b|\\bpan\\s*(number|card|no\\.?)?\\b|passport\\s*number|" +
            "driving\\s*licen[cs]e|voter\\s*id|upi\\s*pin|atm\\s*pin|login\\s*pin|sign[-\\s]?in\\s*pin|" +
            "security\\s*pin|transaction\\s*pin|\\bmpin\\b",
        RegexOption.IGNORE_CASE,
    )

    private val authOrPaymentContext = Regex(
        "\\b(sign\\s*in|log\\s*in|login|authenticat\\w*|verify|verification|unlock|" +
            "password|card|cvv|payment|pay|bank|upi|wallet|atm|transaction|debit|credit|net\\s*banking|sim)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val postalLabel = Regex(
        "\\bpin\\s*code\\b|\\bpincode\\b|\\bpostal\\s*(code|pin|index)\\b|\\bzip\\s*code\\b|\\bzip\\b",
        RegexOption.IGNORE_CASE,
    )

    private val barePin = Regex("\\bpin\\b", RegexOption.IGNORE_CASE)

    private val addressContext = Regex(
        "\\b(address|addresses|city|state|district|post\\s*office|postal|pincode|pin\\s*code|country|" +
            "street|village|tehsil|taluka|landmark|locality|residence|permanent|current)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val requiredMarker = Regex("\\*|\\brequired\\b|\\bmandatory\\b", RegexOption.IGNORE_CASE)

    fun haystack(label: String, hint: String, resourceId: String, description: String = ""): String =
        "$label $hint $resourceId $description".lowercase(Locale.ROOT)

    /** Password flags, secure input types, payment and authentication context always win. */
    fun hardSensitive(hay: String): Boolean = hardSensitive.containsMatchIn(hay)

    fun pinCandidate(hay: String): PinKind = when {
        postalLabel.containsMatchIn(hay) -> PinKind.POSTAL
        barePin.containsMatchIn(hay) -> PinKind.AMBIGUOUS
        else -> PinKind.NONE
    }

    fun hasAuthOrPaymentContext(hay: String): Boolean = authOrPaymentContext.containsMatchIn(hay)

    fun hasAddressContext(hay: String): Boolean = addressContext.containsMatchIn(hay)

    fun hasRequiredMarker(text: String): Boolean = requiredMarker.containsMatchIn(text)

    fun classify(
        label: String,
        hint: String,
        resourceId: String,
        description: String = "",
        password: Boolean = false,
        inputType: Int = 0,
        sectionText: String = "",
        nearbyText: String = "",
    ): FieldClassification {
        val hay = haystack(label, hint, resourceId, description)
        val pin = pinCandidate(hay)
        if (password || isPasswordInputType(inputType)) {
            return FieldClassification(
                sensitive = true, postalPin = false, pinFamily = pin != PinKind.NONE, reason = "secure_input",
            )
        }
        if (hardSensitive(hay)) {
            return FieldClassification(
                sensitive = true, postalPin = false, pinFamily = pin != PinKind.NONE, reason = "sensitive_field",
            )
        }
        if (pin == PinKind.NONE) {
            return FieldClassification(sensitive = false, postalPin = false, pinFamily = false, reason = "")
        }
        // Payment or authentication context always takes precedence, even in an address-like page.
        if (hasAuthOrPaymentContext(hay) || hasAuthOrPaymentContext(sectionText)) {
            return FieldClassification(
                sensitive = true, postalPin = false, pinFamily = true, reason = "sensitive_field",
            )
        }
        // A clearly labelled postal PIN inside a corroborated address section follows the
        // normal private-address confirmation path. The value itself is never inspected.
        val address = hasAddressContext(sectionText) || hasAddressContext(nearbyText) ||
            hasAddressContext(label) || hasAddressContext(hint)
        if (address && (pin == PinKind.POSTAL || pin == PinKind.AMBIGUOUS)) {
            return FieldClassification(
                sensitive = false, postalPin = true, pinFamily = true, reason = "postal_pin",
            )
        }
        // An ambiguous PIN (no address corroboration) stays manual entry.
        return FieldClassification(
            sensitive = true, postalPin = false, pinFamily = true, reason = "sensitive_field",
        )
    }

    /** Node-level classification used by the tree builder, without section context. */
    fun classifyNode(
        label: String,
        hint: String,
        resourceId: String,
        description: String = "",
        password: Boolean = false,
        inputType: Int = 0,
    ): FieldClassification {
        val hay = haystack(label, hint, resourceId, description)
        if (password || isPasswordInputType(inputType)) {
            return FieldClassification(true, false, pinCandidate(hay) != PinKind.NONE, "secure_input")
        }
        if (hardSensitive(hay)) {
            return FieldClassification(true, false, pinCandidate(hay) != PinKind.NONE, "sensitive_field")
        }
        val pin = pinCandidate(hay)
        if (pin == PinKind.NONE) return FieldClassification(false, false, false, "")
        // PIN-family fields are redacted at capture time regardless of context so a PIN value
        // never enters a reusable snapshot. The section-aware classification decides later
        // whether a corroborated postal PIN may be filled with confirmation.
        if (hasAuthOrPaymentContext(hay)) {
            return FieldClassification(true, false, true, "sensitive_field")
        }
        return FieldClassification(sensitive = true, postalPin = false, pinFamily = true, reason = "pin_family")
    }

    /** Section context text around an element in one snapshot (heading + nearby labels). */
    fun contextFor(element: UiElement, snapshot: ScreenSnapshot): Pair<String, String> {
        val section = FormFieldIndex.sectionHeadingFor(element, snapshot)
        val nearby = FormFieldIndex.nearbyTextFor(element, snapshot, limit = 4)
        return section to nearby
    }

    fun classifyElement(element: UiElement, snapshot: ScreenSnapshot): FieldClassification {
        val (section, nearby) = contextFor(element, snapshot)
        return classify(
            label = element.label,
            hint = element.hint,
            resourceId = element.resourceId,
            description = element.description,
            password = element.className.contains("Password", ignoreCase = true),
            inputType = element.inputType,
            sectionText = section,
            nearbyText = nearby,
        )
    }
}

/** Legal terms, declarations and optional marketing consent are never accepted automatically. */
object ConsentPolicy {
    private val consentLabel = Regex(
        "\\b(i\\s+agree|agree|terms|conditions|privacy\\s+policy|consent|declaration|authori[sz]e|certify|" +
            "marketing|newsletter|opt[-\\s]?in|subscribe|keep\\s+me\\s+informed|accept\\s+all|legal)\\b",
        RegexOption.IGNORE_CASE,
    )

    fun isConsentLabel(label: String): Boolean = consentLabel.containsMatchIn(label)

    fun isConsentControl(role: String, label: String): Boolean =
        role in setOf("checkbox", "switch", "radio") && isConsentLabel(label)
}

/** Session-local store of user-approved values. References are never persisted. */
class ApprovedValues {
    private val values = HashMap<String, String>()

    fun register(ref: String, value: String) {
        val key = ref.trim()
        if (key.isNotEmpty()) values[key] = value
    }

    fun resolve(ref: String): String? = values[ref.trim()]

    fun remove(ref: String) {
        values.remove(ref.trim())
    }

    fun removeByPrefix(prefix: String) {
        values.keys.removeAll { it.startsWith(prefix) }
    }

    fun clear() = values.clear()

    fun has(ref: String): Boolean = values.containsKey(ref.trim())
}
