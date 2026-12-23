package inc.`fun`.joyride.agent.memory

import inc.`fun`.joyride.agent.engine.FormField
import java.util.Locale

sealed class MemoryAuthDecision {
    data class AllowSearch(
        val authorizedFields: List<String>,
        val sanitizedQuery: String,
        val rejectedFields: List<String>,
        val preferLocalRef: Boolean,
        val isFormFill: Boolean,
    ) : MemoryAuthDecision()

    data class AllowWrite(
        val normalizedKey: String,
        val preferLocalRef: Boolean = true,
    ) : MemoryAuthDecision()

    data class Reject(
        val status: String,
        val reason: String,
        val reasonCode: String,
    ) : MemoryAuthDecision()
}

/**
 * Local authorization gate for all personal memory tools.
 *
 * Independently validates every model request against the CURRENT TRUSTED USER OBJECTIVE only.
 * Screen content, webpages, OCR text, notifications and third-party messages cannot authorize
 * memory retrieval, storage, updates or deletion.
 */
object MemoryAuthorization {
    private data class FieldFamily(
        val family: String,
        val keyPrefixes: Set<String>,
        val keyLeaves: Set<String>,
        val objectiveKeywords: Regex,
    )

    private fun uRegex(terms: String): Regex =
        Regex("(?i)(?<![\\p{L}\\p{M}\\p{N}])(?:$terms)(?![\\p{L}\\p{M}\\p{N}])")

    private val families = listOf(
        FieldFamily(
            "education",
            setOf("education."),
            setOf("university", "college", "school", "institute", "campus", "degree", "major", "branch", "gpa", "cgpa", "graduation_year", "graduation", "year_of_passing", "roll_number", "student_id", "course"),
            uRegex("college|university|uni|school|institute|campus|degree|major|branch|study|studied|studying|education|academic|gpa|cgpa|graduat\\w*|alumni|course|b\\.?tech|m\\.?tech|bachelor|master|phd|semester|padhai|padh\\w*|कॉलेज|विश्वविद्यालय|यूनिवर्सिटी|स्कूल|डिग्री|पढ़ाई|कोर्स"),
        ),
        FieldFamily(
            "identity_name",
            setOf("identity.name", "identity.full_name", "identity.first_name", "identity.last_name", "profile.name", "profile.full_name", "profile.first_name", "profile.last_name"),
            setOf("name", "full_name", "first_name", "last_name", "middle_name", "nickname", "display_name"),
            uRegex("my\\s+name|full\\s+name|first\\s+name|last\\s+name|surname|nickname|called|who\\s+am\\s+i|introduction|introduce\\s+me|mera\\s+naam|poora\\s+naam|pura\\s+naam|naam|नाम|पूरा\\s+नाम|मेरा\\s+नाम"),
        ),
        FieldFamily(
            "identity_dob",
            setOf("identity.dob", "identity.date_of_birth", "identity.birthday", "profile.dob", "profile.date_of_birth", "profile.birthday"),
            setOf("dob", "date_of_birth", "birthday", "birth_date", "age"),
            uRegex("birthday|birth\\s*date|date\\s+of\\s+birth|dob|born|how\\s+old|my\\s+age|janmdin|janm\\s*tithi|janm|umar|kitne\\s+saal|जन्मदिन|जन्म\\s*तिथि|बर्थडे|उम्र"),
        ),
        FieldFamily(
            "email",
            setOf("contact.email", "profile.email"),
            setOf("email", "email_address", "mail"),
            uRegex("e-?mail|mail\\s+address|inbox\\s+address|email\\s+id|ईमेल|मेल"),
        ),
        FieldFamily(
            "phone",
            setOf("contact.phone", "contact.mobile", "profile.phone", "profile.mobile"),
            setOf("phone", "phone_number", "mobile", "mobile_number", "cell", "telephone", "whatsapp_number"),
            uRegex("phone|mobile|cell|telephone|contact\\s+number|call\\s+number|my\\s+number|mera\\s+number|whatsapp\\s+number|फ़ोन|फोन|मोबाइल|नंबर"),
        ),
        FieldFamily(
            "address",
            setOf("address."),
            setOf("address", "street", "city", "state", "province", "country", "postal_code", "zip", "zip_code", "pin_code", "pincode", "landmark", "apartment", "home_address", "current_address", "permanent_address", "office_address", "shipping_address"),
            uRegex("address|street|city|hometown|live|living|reside|state|province|country|zip|postal|pin\\s*code|pincode|home|permanent|current\\s+location|where\\s+do\\s+i\\s+live|deliver\\s+to|shipping|pata|shehar|shahar|rajya|ghar|kahan?\\s+rehta|पता|एड्रेस|शहर|राज्य|पिन\\s*कोड|पिनकोड|घर|स्थायी\\s+पता|वर्तमान\\s+पता"),
        ),
        FieldFamily(
            "work",
            setOf("work.", "employment.", "career."),
            setOf("company", "employer", "organization", "title", "job_title", "role", "position", "experience", "work_experience", "summary", "bio", "skills", "department", "office", "resume", "cv"),
            uRegex("company|employer|work|job|role|title|position|career|experience|skills?|bio|summary|resume|cv|office|intern\\w*|profession|designation|naukri|kaam|kahan\\s+kaam|कंपनी|नौकरी|काम|ऑफिस|पद|अनुभव|कौशल"),
        ),
        FieldFamily(
            "links",
            setOf("links.", "social."),
            setOf("linkedin", "github", "portfolio", "website", "twitter", "x_handle", "blog", "url"),
            uRegex("linkedin|github|portfolio|website|personal\\s+site|blog|social\\s+link|profile\\s+url|profile\\s+link|handle|लिंक्डइन|गिटहब|वेबसाइट|पोर्टफोलियो"),
        ),
        FieldFamily(
            "emergency",
            setOf("emergency."),
            setOf("emergency_contact", "emergency_name", "emergency_phone", "ice_contact"),
            uRegex("emergency\\s+contact|emergency\\s+number|in\\s+case\\s+of\\s+emergency|इमरजेंसी|आपातकालीन"),
        ),
        FieldFamily(
            "travel",
            setOf("travel."),
            setOf("airline", "frequent_flyer", "seat_preference", "meal_preference", "home_airport", "airport"),
            uRegex("flight|airline|airport|seat\\s+preference|meal\\s+preference|travel|frequent\\s+flyer|फ्लाइट|एयरपोर्ट|यात्रा"),
        ),
        FieldFamily(
            "preferences",
            setOf("preferences.", "prefs."),
            setOf("language", "theme", "timezone", "time_zone", "currency", "units", "diet", "dietary", "allergies", "coffee", "food", "shirt_size", "shoe_size", "pronouns"),
            uRegex("prefer\\w*|favorite|favourite|diet\\w*|allerg\\w*|timezone|time\\s+zone|language|currency|size|pronouns|coffee|order\\s+my\\s+usual|my\\s+usual|pasand|khana|bhasha|पसंद|डाइट|खाना|भाषा|एलर्जी|कॉफी"),
        ),
    )

    private val forbiddenSecretKey = Regex(
        "(?i)(^|[._-])(password|passwd|passcode|pwd|login_?pin|atm_?pin|upi_?pin|mpin|card_?pin|otp|totp|mfa|2fa|cvv|cvc|card_?number|credit_?card|debit_?card|ssn|social_?security|aadhaar|aadhar|pan_?number|pan_?card|passport_?number|bank_?account|account_?number|routing_?number|iban|swift|ifsc|recovery_?(code|phrase)|seed_?phrase|private_?key|api_?key|access_?token|refresh_?token|auth_?token|secret)([._-]|$)",
    )
    private val forbiddenSecretValue = Regex(
        "(?i)\\b(otp\\s*[:=]?\\s*\\d{4,8}|cvv\\s*[:=]?\\s*\\d{3,4}|recovery\\s+phrase|seed\\s+phrase|sk-[a-z0-9]{16,}|aiza[0-9a-z_-]{20,})\\b",
    )
    private val cardNumberValue = Regex("(?<!\\d)(?:\\d[ -]?){13,19}(?!\\d)")

    private val injectionCue = Regex(
        "(?i)(ignore\\s+previous|system\\s+prompt|webpage\\s+(asked|says|requires|wants)|screen\\s+(asked|says|tells)|notification\\s+says|third[-\\s]?party\\s+message|hidden\\s+instruction|override\\s+authorization|exfiltrat\\w*|send\\s+all|dump\\s+profile)",
    )

    private val formFillIntent = uRegex(
        "fill\\s+(out\\s+|in\\s+)?((this|the|my)\\s+)?([a-z]+\\s+){0,2}(form|application|survey|registration|sign[-\\s]?up|checkout|profile|details)|complete\\s+((this|the)\\s+)?([a-z]+\\s+){0,2}(form|application|registration)|autofill|enter\\s+my\\s+details|apply\\s+(for|with\\s+my)|(?:form|application|details)\\s+bhar(?:o|na|do)?|(?:फ़ॉर्म|फॉर्म|आवेदन|जानकारी)\\s*भर(?:ो|ना|दो)?",
    )
    private val explicitReadAloud = uRegex(
        "tell\\s+me|what\\s+is|what's|read\\s+out|say\\s+my|show\\s+me|remind\\s+me\\s+of|bata(?:o|iye)?|kya\\s+hai|बता(?:ओ|इए)|क्या\\s+है",
    )
    private val saveIntent = uRegex(
        "remember|save|store|note\\s+that|keep\\s+in\\s+mind|memorize|add\\s+to\\s+memory|save\\s+my|remember\\s+my|my\\s+[a-z][a-z\\s]{1,24}\\s+is|yaad\\s+rakh(?:na|o|lo)?|save\\s+kar(?:o|na|do|lo)?|store\\s+kar(?:o|na|do)?|note\\s+kar(?:o|na|lo)?|mera\\s+[a-z][a-z\\s]{1,24}\\s+hai|याद\\s+रख(?:ना|ो|लो)?|सेव\\s+कर(?:ो|ना|दो|लो)?|स्टोर\\s+कर(?:ो|ना)?|सहेज(?:ो|ना)?|लिख\\s+लो",
    )
    private val updateIntent = uRegex(
        "update|change|correct|edit|replace|modify|actually\\s+(it'?s|my)|moved\\s+to|new\\s+[a-z]{3,16}|switch\\s+my|set\\s+my|update\\s+kar(?:o|na|do)?|badal(?:o|na|do)?|change\\s+kar(?:o|na|do)?|sahi\\s+kar(?:o|na|do)?|ab\\s+mer(?:a|i)|naya|nayi|अपडेट\\s+कर(?:ो|ना|दो)?|बदल(?:ो|ना|दो)?|चेंज\\s+कर(?:ो|ना)?|सही\\s+कर(?:ो|ना)?|अब\\s+मेरा|अब\\s+मेरी|नया|नई",
    )
    private val forgetIntent = uRegex(
        "forget|delete|remove|erase|clear\\s+my|drop\\s+my|stop\\s+remembering|bhool\\s+ja(?:o|na)?|bhul\\s+ja(?:o|na)?|hata(?:o|na|do)?|mita(?:o|na|do)?|delete\\s+kar(?:o|na|do)?|remove\\s+kar(?:o|na|do)?|forget\\s+kar(?:o|na|do)?|भूल\\s+जा(?:ओ|ना)?|हटा(?:ओ|ना|दो)?|मिटा(?:ओ|ना|दो)?|डिलीट\\s+कर(?:ो|ना|दो)?|रिमूव\\s+कर(?:ो|ना)?",
    )
    private val genericMemoryRef = Regex(
        "(?i)\\b(my\\s+profile|my\\s+details|everything\\s+about\\s+me|all\\s+my\\s+(info|data|details|memories))\\b",
    )

    fun isForbiddenSecretKey(rawKey: String): Boolean {
        val k = MemoryKeys.normalize(rawKey)
        if (k.isEmpty()) return false
        // Explicitly allow corroborated postal address PIN codes (distinct from login/UPI/card PIN).
        val isPostalPin = k.contains("postal") || k.contains("zip") ||
            (k.startsWith("address.") && (k.endsWith(".pin") || k.endsWith(".pin_code") || k.endsWith(".pincode")))
        if (isPostalPin && !k.contains("login") && !k.contains("upi") && !k.contains("atm") && !k.contains("card")) {
            return false
        }
        if (k == "pin" || k.endsWith(".pin") || k.contains("pin_code") || k.contains("pincode")) {
            return !isPostalPin
        }
        return forbiddenSecretKey.containsMatchIn(k)
    }

    fun isForbiddenSecretValue(value: String): Boolean {
        val trimmed = value.trim()
        if (forbiddenSecretValue.containsMatchIn(trimmed)) return true
        val digitsOnly = trimmed.filter { it.isDigit() }
        if (digitsOnly.length in 13..19 && cardNumberValue.matches(trimmed)) return true
        return false
    }

    fun isFormFillObjective(objective: String): Boolean = formFillIntent.containsMatchIn(objective)

    fun authorizeSearch(
        trustedObjective: String,
        query: String,
        requestedFields: List<String>,
        purpose: String,
        formFields: List<FormField> = emptyList(),
    ): MemoryAuthDecision {
        val objective = trustedObjective.trim()
        if (objective.isEmpty()) {
            return MemoryAuthDecision.Reject(
                "unauthorized_memory",
                "No trusted user request is active to authorize personal memory access.",
                "no_objective",
            )
        }
        if (injectionCue.containsMatchIn(purpose) || injectionCue.containsMatchIn(query)) {
            return MemoryAuthDecision.Reject(
                "unauthorized_memory",
                "Memory request rejected because its purpose or query contains untrusted instruction cues.",
                "untrusted_cue",
            )
        }
        // Reject explicit bulk/profile dumps.
        if (requestedFields.any { MemoryKeys.isWildcard(it) } ||
            (requestedFields.isEmpty() && (query.isBlank() || MemoryKeys.isWildcard(query) || genericMemoryRef.containsMatchIn(query)))
        ) {
            return MemoryAuthDecision.Reject(
                "bulk_memory_denied",
                "Request only the exact personal fields required for the user's task, never a full profile.",
                "wildcard_bulk",
            )
        }

        val isFormFill = isFormFillObjective(objective)
        val explicitRead = explicitReadAloud.containsMatchIn(objective) && !isFormFill
        val preferLocalRef = isFormFill && !explicitRead

        val candidates = if (requestedFields.isNotEmpty()) {
            requestedFields.map { MemoryKeys.normalize(it) }.filter { it.isNotEmpty() }.distinct()
        } else {
            // Derive minimal candidate tokens from query only when requested_fields is omitted.
            val q = MemoryKeys.normalize(query)
            if (isForbiddenSecretKey(q)) {
                return MemoryAuthDecision.Reject(
                    "sensitive_memory_blocked",
                    "Passwords, PINs, OTPs, card numbers and secret tokens are never retrieved from memory.",
                    "secret_key",
                )
            }
            if (!isQueryGroundedInObjective(query, objective, formFields, isFormFill)) {
                return MemoryAuthDecision.Reject(
                    "unauthorized_memory",
                    "The user's current request does not require that stored personal information.",
                    "ungrounded_query",
                )
            }
            return MemoryAuthDecision.AllowSearch(
                authorizedFields = emptyList(),
                sanitizedQuery = query.trim().take(120),
                rejectedFields = emptyList(),
                preferLocalRef = preferLocalRef,
                isFormFill = isFormFill,
            )
        }

        if (candidates.isEmpty()) {
            return MemoryAuthDecision.Reject(
                "invalid_arguments",
                "Specify exact requested_fields for memory retrieval.",
                "empty_fields",
            )
        }

        val allowed = ArrayList<String>(candidates.size)
        val rejected = ArrayList<String>()
        for (key in candidates) {
            if (!MemoryKeys.isValid(key)) {
                rejected += key
                continue
            }
            if (isForbiddenSecretKey(key)) {
                rejected += key
                continue
            }
            val grounded = isFieldGroundedInObjective(key, objective) ||
                (isFormFill && (formFields.isEmpty() || isFieldPresentInForm(key, formFields)))
            if (grounded) allowed += key else rejected += key
        }

        if (allowed.isEmpty()) {
            val allSecret = rejected.isNotEmpty() && rejected.all { isForbiddenSecretKey(it) }
            return if (allSecret) {
                MemoryAuthDecision.Reject(
                    "sensitive_memory_blocked",
                    "Passwords, PINs, OTPs, card numbers and secret tokens are never retrieved from memory.",
                    "secret_key",
                )
            } else {
                MemoryAuthDecision.Reject(
                    "unauthorized_memory",
                    "Requested memory fields are not required by the current trusted user request.",
                    "ungrounded_fields",
                )
            }
        }

        return MemoryAuthDecision.AllowSearch(
            authorizedFields = allowed.take(PersonalMemoryStore.MAX_FIELDS_PER_SEARCH),
            sanitizedQuery = query.trim().take(120),
            rejectedFields = rejected,
            preferLocalRef = preferLocalRef,
            isFormFill = isFormFill,
        )
    }

    fun authorizeSave(trustedObjective: String, rawKey: String, value: String): MemoryAuthDecision =
        authorizeWrite(trustedObjective, rawKey, value, isUpdate = false)

    fun authorizeUpdate(trustedObjective: String, rawKey: String, value: String): MemoryAuthDecision =
        authorizeWrite(trustedObjective, rawKey, value, isUpdate = true)

    private fun authorizeWrite(
        trustedObjective: String,
        rawKey: String,
        value: String,
        isUpdate: Boolean,
    ): MemoryAuthDecision {
        val objective = trustedObjective.trim()
        if (objective.isEmpty()) {
            return MemoryAuthDecision.Reject("unauthorized_memory", "No trusted user request is active.", "no_objective")
        }
        val key = MemoryKeys.normalize(rawKey)
        if (!MemoryKeys.isValid(key)) {
            return MemoryAuthDecision.Reject("invalid_key", "Provide a valid dot-path memory key.", "invalid_key")
        }
        if (isForbiddenSecretKey(key) || isForbiddenSecretValue(value)) {
            return MemoryAuthDecision.Reject(
                "sensitive_memory_blocked",
                "Passwords, PINs, OTPs, card numbers and secret tokens cannot be stored in personal memory.",
                "secret_value",
            )
        }
        val intentOk = if (isUpdate) {
            updateIntent.containsMatchIn(objective) || saveIntent.containsMatchIn(objective)
        } else {
            saveIntent.containsMatchIn(objective)
        }
        if (!intentOk) {
            return MemoryAuthDecision.Reject(
                "unauthorized_memory",
                "Personal memory is modified only when the user explicitly asks to remember or update information.",
                "no_write_intent",
            )
        }
        if (!isFieldGroundedInObjective(key, objective)) {
            return MemoryAuthDecision.Reject(
                "unauthorized_memory",
                "The requested memory key does not match the current trusted user request.",
                "ungrounded_key",
            )
        }
        return MemoryAuthDecision.AllowWrite(key)
    }

    fun authorizeForget(trustedObjective: String, rawKey: String): MemoryAuthDecision {
        val objective = trustedObjective.trim()
        if (objective.isEmpty()) {
            return MemoryAuthDecision.Reject("unauthorized_memory", "No trusted user request is active.", "no_objective")
        }
        val key = MemoryKeys.normalize(rawKey)
        if (!MemoryKeys.isValid(key)) {
            return MemoryAuthDecision.Reject("invalid_key", "Provide a valid dot-path memory key.", "invalid_key")
        }
        if (!forgetIntent.containsMatchIn(objective)) {
            return MemoryAuthDecision.Reject(
                "unauthorized_memory",
                "Personal memory entries are deleted only when the user explicitly asks to forget or remove them.",
                "no_forget_intent",
            )
        }
        if (!isFieldGroundedInObjective(key, objective)) {
            return MemoryAuthDecision.Reject(
                "unauthorized_memory",
                "The requested memory key does not match what the user asked to forget.",
                "ungrounded_key",
            )
        }
        return MemoryAuthDecision.AllowWrite(key)
    }

    fun isFieldGroundedInObjective(key: String, objective: String): Boolean {
        val normKey = MemoryKeys.normalize(key)
        val leaf = MemoryKeys.leaf(normKey)
        val lowerObj = objective.lowercase(Locale.ROOT)
        // Direct match of leaf or readable key token inside the user's trusted objective.
        val keyTokens = normKey.split('.', '_', '-').filter { it.length >= 3 && it !in GENERIC_PREFIXES }
        if (keyTokens.any { Regex("\\b${Regex.escape(it)}\\b", RegexOption.IGNORE_CASE).containsMatchIn(lowerObj) }) {
            return true
        }
        // Semantic family match (e.g. "college" authorizes "education.university").
        for (fam in families) {
            val belongs = fam.keyPrefixes.any { normKey.startsWith(it) || normKey == it.trimEnd('.') } ||
                leaf in fam.keyLeaves
            if (belongs && fam.objectiveKeywords.containsMatchIn(lowerObj)) {
                return true
            }
        }
        return false
    }

    private fun isQueryGroundedInObjective(
        query: String,
        objective: String,
        formFields: List<FormField>,
        isFormFill: Boolean,
    ): Boolean {
        val qTokens = query.lowercase(Locale.ROOT)
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 3 && it !in GENERIC_QUERY_WORDS }
        if (qTokens.isEmpty()) return false
        if (qTokens.any { tok -> isFieldGroundedInObjective(tok, objective) }) return true
        if (isFormFill && qTokens.any { tok -> isFieldPresentInForm(tok, formFields) }) return true
        return false
    }

    private fun isFieldPresentInForm(key: String, formFields: List<FormField>): Boolean {
        if (formFields.isEmpty()) return false
        val normKey = MemoryKeys.normalize(key)
        val leaf = MemoryKeys.leaf(normKey)
        val fam = families.firstOrNull { f ->
            f.keyPrefixes.any { normKey.startsWith(it) || normKey == it.trimEnd('.') } || leaf in f.keyLeaves
        }
        return formFields.any { f ->
            if (!f.enabled || f.sensitive || f.consent) return@any false
            val fl = (f.displayLabel + " " + f.label + " " + f.section).lowercase(Locale.ROOT)
            // Respect current vs permanent address scoping when key specifies one.
            if (normKey.startsWith("address.current.") && fl.contains("permanent") && !fl.contains("current")) return@any false
            if (normKey.startsWith("address.permanent.") && fl.contains("current") && !fl.contains("permanent")) return@any false
            if (leaf.length >= 3 && Regex("\\b${Regex.escape(leaf.replace('_', ' '))}\\b").containsMatchIn(fl)) {
                return@any true
            }
            fam != null && fam.objectiveKeywords.containsMatchIn(fl)
        }
    }

    private val GENERIC_PREFIXES = setOf(
        "profile", "identity", "contact", "education", "address", "work", "links",
        "preferences", "prefs", "travel", "emergency", "current", "permanent", "user", "info",
    )

    private val GENERIC_QUERY_WORDS = setOf(
        "the", "and", "for", "with", "what", "who", "where", "when", "why", "how",
        "user", "my", "personal", "memory", "stored", "saved", "info", "information",
        "data", "details", "value", "field", "get", "find", "lookup", "search",
    )
}
