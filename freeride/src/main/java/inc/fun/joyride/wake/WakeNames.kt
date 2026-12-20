package inc.`fun`.joyride.wake

/** English unigram segmentation using the model's SentencePiece vocabulary and scores. */
internal object WakeNames {
    const val DEFAULT = "Freeride"
    fun valid(name: String) = name.length in 2..24 &&
        name.matches(Regex("[A-Za-z]+(?: [A-Za-z]+)?")) && !name.equals("Hey", true)

    fun keywords(name: String, vocabulary: Map<String, Double>): String {
        require(valid(name))
        val phrases = if (name.replace(" ", "").equals(DEFAULT, true))
            listOf("FREERIDE", "FREE RIDE", "FREE RID") else listOf(name.uppercase())
        return phrases.joinToString("/") { phrase ->
            ("HEY $phrase").split(' ').joinToString(" ") { segment("▁$it", vocabulary) } + " @wake"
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
