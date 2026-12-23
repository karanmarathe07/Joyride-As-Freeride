package inc.`fun`.joyride.agent.memory

import java.util.Locale

/**
 * Category grouping, display masking and redaction helpers for personal memory.
 * Pure Kotlin so both UI and JVM unit tests share one privacy definition.
 */
object MemoryPrivacy {
    private val emailRegex = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val phoneRegex = Regex("(?<!\\d)(?:\\+?\\d[\\d\\s-]{7,}\\d)(?!\\d)")
    private val cardDigitsRegex = Regex("(?<!\\d)(?:\\d[ -]?){13,19}(?!\\d)")
    private val memoryStatementRegex = Regex(
        "(?i)(?:remember|save|store|update|change|yaad\\s+rakh(?:na)?|save\\s+kar(?:o)?|badal(?:o)?|याद\\s+रख(?:ना)?|सेव\\s+कर(?:ो)?)\\s+(.{1,160})",
    )

    fun categoryOf(rawKey: String): String {
        val k = MemoryKeys.normalize(rawKey)
        val prefix = k.substringBefore('.')
        return when (prefix) {
            "identity", "profile" -> "Identity"
            "contact" -> "Contact"
            "address" -> "Address"
            "education" -> "Education"
            "work", "employment", "career" -> "Work"
            "links", "social" -> "Links"
            "emergency" -> "Emergency"
            "travel" -> "Travel"
            "preferences", "prefs" -> "Preferences"
            else -> "Other"
        }
    }

    /** True for personal keys whose values should always be masked by default in management UI. */
    fun isSensitiveDisplayKey(rawKey: String): Boolean {
        val k = MemoryKeys.normalize(rawKey)
        return k.startsWith("contact.") ||
            k.startsWith("address.") ||
            k.startsWith("emergency.") ||
            k.contains("dob") ||
            k.contains("birth") ||
            k.contains("phone") ||
            k.contains("email") ||
            k.contains("postal") ||
            k.contains("pin") ||
            k.contains("passport") ||
            k.contains("ssn") ||
            k.contains("aadhaar")
    }

    /** Masks a stored memory value for display without revealing its contents. */
    fun maskValue(value: String): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return ""
        val bulletCount = trimmed.length.coerceIn(4, 10)
        return "•".repeat(bulletCount)
    }

    /**
     * Redacts active personal memory values, email addresses, phone numbers, card-like digits and
     * dictated memory-write payloads from logs, action histories and continuity records.
     */
    fun redact(text: String, activeValues: Collection<String> = emptyList()): String {
        if (text.isEmpty()) return ""
        var out = text
        for (v in activeValues) {
            val secret = v.trim()
            if (secret.length >= 3 && out.contains(secret, ignoreCase = true)) {
                out = out.replace(Regex(Regex.escape(secret), RegexOption.IGNORE_CASE), "[redacted]")
            }
        }
        out = emailRegex.replace(out, "[email]")
        out = cardDigitsRegex.replace(out, "[number]")
        out = phoneRegex.replace(out, "[phone]")
        if (memoryStatementRegex.containsMatchIn(out)) {
            out = memoryStatementRegex.replace(out) { m ->
                val full = m.value
                val captured = m.groupValues[1]
                full.removeSuffix(captured) + "[redacted]"
            }
        }
        return out
    }

    /** Checks whether [text] contains any active local-only personal value (min length 3). */
    fun containsLocalValue(text: String, localValues: Set<String>): Boolean {
        if (text.isEmpty() || localValues.isEmpty()) return false
        val lower = text.lowercase(Locale.ROOT)
        return localValues.any { v ->
            val needle = v.trim().lowercase(Locale.ROOT)
            needle.length >= 3 && lower.contains(needle)
        }
    }
}
