package inc.`fun`.joyride.wake

/** Tunable keyword-spotter scores. Smaller threshold / larger score makes detection easier. */
data class WakeTuning(val threshold: Float, val score: Float) {
    companion object {
        val NORMAL = WakeTuning(threshold = .10f, score = 1.85f)

        fun forSensitivity(value: String): WakeTuning = when (value) {
            "low" -> WakeTuning(threshold = .17f, score = 1.60f)
            "high" -> WakeTuning(threshold = .06f, score = 2.00f)
            else -> NORMAL
        }
    }
}

/** English unigram segmentation using the model's SentencePiece vocabulary and scores. */
internal object WakeNames {
    const val DEFAULT = "Freeride"
    fun valid(name: String) = name.length in 2..24 &&
        name.matches(Regex("[A-Za-z]+(?: [A-Za-z]+)?")) && !name.equals("Hey", true)

    fun wakePhrase(name: String) = "Hey $name"
    fun stopPhrase(name: String) = "Stop $name"

    /** True only when the whole utterance is a stop phrase for this assistant name. */
    fun isStopUtterance(text: String, name: String): Boolean {
        val clean = text.trim().trim { it in ",.;:!?\"'“”‘’" }.replace(Regex("\\s+"), " ").lowercase()
        val names = nameVariants(name).joinToString("|") { variant ->
            variant.lowercase().split(Regex("\\s+")).joinToString("\\s+") { Regex.escape(it) }
        }
        return Regex("^(?:hey\\s+)?stop\\s+(?:$names)$").matches(clean)
    }

    fun keywords(name: String, vocabulary: Map<String, Double>): String =
        phraseKeywords("Hey", name, vocabulary, "wake")

    fun stopKeywords(name: String, vocabulary: Map<String, Double>): String =
        listOf(phraseKeywords("Stop", name, vocabulary, "stop"),
            phraseKeywords("Cancel", name, vocabulary, "stop"),
            nameVariants(name).joinToString("/") { variant ->
                (variant + " STOP").split(' ').joinToString(" ") { segment("▁$it", vocabulary) } + " @stop"
            }).joinToString("/")

    private fun phraseKeywords(prefix: String, name: String, vocabulary: Map<String, Double>, tag: String): String {
        require(valid(name))
        val phrases = nameVariants(name)
        return phrases.joinToString("/") { phrase ->
            ("${prefix.uppercase()} $phrase").split(' ').joinToString(" ") { segment("▁$it", vocabulary) } + " @$tag"
        }
    }

    private fun nameVariants(name: String): List<String> {
        val word = name.uppercase()
        return when {
            word.replace(" ", "") == DEFAULT.uppercase() -> listOf("FREERIDE", "FREE RIDE", "FREE RID")
            // The English model often spells a final /i/ as IE, or uses a single consonant.
            word.endsWith("GGY") -> listOf(word, word.dropLast(1) + "IE", word.dropLast(2) + "Y")
            else -> listOf(word)
        }
    }

    private fun segment(text: String, vocabulary: Map<String, Double>): String {
        val best = DoubleArray(text.length + 1) { Double.NEGATIVE_INFINITY }
        val previous = IntArray(best.size) { -1 }
        best[0] = 0.0
        for (end in 1..text.length) {
            for (start in 0 until end) {
                val score = vocabulary[text.substring(start, end)] ?: continue
                if (best[start] + score > best[end]) {
                    best[end] = best[start] + score
                    previous[end] = start
                }
            }
        }
        val tokens = mutableListOf<String>()
        var end = text.length
        while (end > 0) {
            val start = previous[end]
            check(start >= 0)
            tokens.add(text.substring(start, end))
            end = start
        }
        return tokens.asReversed().joinToString(" ")
    }
}
