package inc.`fun`.joyride.agent.engine

import inc.`fun`.joyride.draw.DrawPoint
import inc.`fun`.joyride.draw.DrawingPrivacy
import inc.`fun`.joyride.draw.NormalizedRect
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** Where a text target rectangle came from, in precision order. */
enum class TextMatchSource(val wire: String) {
    ACCESSIBILITY("accessibility"),
    OCR_WORD("ocr_word"),
    OCR_LINE("ocr_line"),
    OCR_BLOCK("ocr_block"),
}

/** How closely the query matched the candidate text; lower rank is stronger. */
enum class TextMatchKind(val wire: String, val rank: Int) {
    EXACT("exact", 0),
    CASE_INSENSITIVE("case_insensitive", 1),
    WHITESPACE_NORMALIZED("whitespace_normalized", 2),
    MULTI_WORD("multi_word", 3),
    FUZZY("fuzzy", 4),
}

/** One resolved screen text candidate with normalized bounds. */
data class TextMatch(
    val source: TextMatchSource,
    val kind: TextMatchKind,
    val text: String,
    val rect: NormalizedRect,
    val confidence: Float = 1f,
    val elementId: String? = null,
    val role: String = "",
    val label: String = "",
    val resourceShort: String = "",
    val interactive: Boolean = false,
    val score: Float = 0f,
    val lineIndex: Int = -1,
    val blockIndex: Int = -1,
    val wordStart: Int = -1,
    val wordEnd: Int = -1,
) {
    fun toJson(number: Int? = null, includeText: Boolean = true): JSONObject {
        val o = JSONObject()
        if (number != null) o.put("n", number)
        o.put("source", source.wire)
        o.put("match", kind.wire)
        o.put("rect", JSONObject()
            .put("x", rect.left).put("y", rect.top)
            .put("width", rect.width).put("height", rect.height))
        if (includeText) o.put("text", text.take(120))
        if (elementId != null) o.put("element_id", elementId)
        if (role.isNotBlank()) o.put("role", role)
        if (resourceShort.isNotBlank()) o.put("res_id", resourceShort)
        if (confidence > 0f) o.put("confidence", (confidence * 100f).toInt() / 100f)
        if (lineIndex >= 0) o.put("line", lineIndex)
        if (blockIndex >= 0) o.put("block", blockIndex)
        if (wordStart >= 0) o.put("word_start", wordStart)
        if (wordEnd >= 0) o.put("word_end", wordEnd)
        return o
    }
}

data class TextResolution(
    val status: String,
    val message: String,
    val query: String = "",
    val occurrence: String = "",
    val match: TextMatch? = null,
    val candidates: List<TextMatch> = emptyList(),
    val matchCount: Int = 0,
) {
    val ok: Boolean get() = status == "matched" && match != null

    fun toJson(): JSONObject {
        val o = JSONObject().put("status", status)
        if (query.isNotBlank()) o.put("query", if (DrawingPrivacy.looksPrivate(query)) "[hidden]" else query.take(80))
        if (occurrence.isNotBlank()) o.put("occurrence", occurrence.take(20))
        if (message.isNotBlank()) o.put("message", message.take(280))
        match?.let { o.put("match", it.toJson(includeText = !DrawingPrivacy.looksPrivate(it.text))) }
        if (candidates.isNotEmpty()) {
            val arr = JSONArray()
            for ((i, c) in candidates.withIndex()) {
                arr.put(c.toJson(number = i + 1, includeText = !DrawingPrivacy.looksPrivate(c.text)))
            }
            o.put("candidates", arr)
            if (matchCount > candidates.size) o.put("more_candidates", matchCount - candidates.size)
        }
        return o
    }
}

/** Parsed `occurrence` argument: automatic (must be unique), a 1-based position, or the last match. */
sealed interface TargetOccurrence {
    data object Auto : TargetOccurrence
    data class Nth(val zeroBased: Int, val label: String) : TargetOccurrence
    data object Last : TargetOccurrence
}

/**
 * Pure, JVM-testable resolver that turns a visible text query into precise normalized bounds.
 * Priority: accessibility text/bounds -> ML Kit OCR word boxes -> OCR line -> OCR block.
 * Matching tiers: exact, case-insensitive, whitespace-normalized, multi-word and fuzzy.
 * Model-supplied coordinates are never trusted here; rectangles are derived locally.
 */
object TextTargetResolver {
    const val MAX_QUERY = 120
    const val MAX_CANDIDATES = 6
    private const val MAX_CANDIDATE_POOL = 40
    private const val MAX_QUERY_TOKENS = 10

    private val whitespace = Regex("\\s+")
    private val ordinalWords = listOf(
        "first", "second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth", "tenth",
    )

    internal data class PhraseMatch(val kind: TextMatchKind, val score: Float)

    /** Parses `occurrence`; returns null when the value is not recognized (caller rejects it). */
    fun parseOccurrence(raw: String?): TargetOccurrence? {
        val value = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (value.isEmpty() || value == "auto" || value == "any") return TargetOccurrence.Auto
        if (value == "last" || value == "final" || value == "end" || value == "-1" || value == "latest") {
            return TargetOccurrence.Last
        }
        val ordinal = ordinalWords.indexOf(value)
        if (ordinal >= 0) return TargetOccurrence.Nth(ordinal, value)
        val number = value.toIntOrNull() ?: return null
        if (number !in 1..50) return null
        return TargetOccurrence.Nth(number - 1, number.toString())
    }

    /** Returns the canonical wire value for a valid occurrence argument, or null when invalid. */
    fun canonicalOccurrence(raw: String?): String? {
        val parsed = parseOccurrence(raw) ?: return null
        return when (parsed) {
            TargetOccurrence.Auto -> null
            TargetOccurrence.Last -> "last"
            is TargetOccurrence.Nth -> ordinalWords.getOrNull(parsed.zeroBased) ?: parsed.label
        }
    }

    fun resolve(snapshot: ScreenSnapshot, query: String, occurrence: String? = null): TextResolution {
        val cleanQuery = collapse(query).take(MAX_QUERY)
        if (cleanQuery.isBlank()) {
            return TextResolution("invalid", "A non-empty text target is required.")
        }
        if (DrawingPrivacy.looksPrivate(cleanQuery)) {
            return TextResolution(
                "invalid",
                "Private text cannot be used as an annotation target. Ask the user to clarify or pass a rect.",
                query = cleanQuery,
                occurrence = occurrence.orEmpty(),
            )
        }
        val occ = parseOccurrence(occurrence)
            ?: return TextResolution(
                "invalid",
                "occurrence must be first, second, last, a number (1-50) or omitted.",
                query = cleanQuery,
            )
        val sw = snapshot.screenWidth
        val sh = snapshot.screenHeight
        val matches: List<TextMatch> = when {
            sw <= 0 || sh <= 0 -> {
                // Without screen dimensions accessibility bounds cannot be converted, but OCR
                // word rectangles are already normalized and remain usable.
                val ocr = ocrMatches(snapshot, cleanQuery)
                if (ocr.isNotEmpty()) ocr else return TextResolution(
                    "not_found",
                    "Screen dimensions are not known yet, so the target could not be located. Read the screen again.",
                    query = cleanQuery,
                    occurrence = occurrence.orEmpty(),
                )
            }
            else -> {
                val access = accessibilityMatches(snapshot, cleanQuery, sw, sh)
                val bestAccess = bestTier(access)
                if (bestAccess.isNotEmpty()) bestAccess else bestTier(ocrMatches(snapshot, cleanQuery))
            }
        }
        if (matches.isEmpty()) {
            return TextResolution(
                "not_found",
                "No visible accessibility text or OCR word matches \"${safeQuery(cleanQuery)}\". " +
                    "If the text is visible in the screenshot, use a rect fallback or draw with coordinates.",
                query = cleanQuery,
                occurrence = occurrence.orEmpty(),
            )
        }
        val selected = when (occ) {
            TargetOccurrence.Auto -> {
                if (matches.size == 1) {
                    return matched(cleanQuery, occurrence, matches[0], 1, 1)
                }
                return TextResolution(
                    "ambiguous",
                    "${matches.size} matches found for \"${safeQuery(cleanQuery)}\". " +
                        "Ask the user to clarify or pass occurrence first/second/last (or a number). " +
                        "Numbered candidates are included.",
                    query = cleanQuery,
                    occurrence = occurrence.orEmpty(),
                    candidates = matches.take(MAX_CANDIDATES),
                    matchCount = matches.size,
                )
            }
            TargetOccurrence.Last -> return matched(cleanQuery, occurrence, matches.last(), matches.size, matches.size)
            is TargetOccurrence.Nth -> {
                if (occ.zeroBased !in matches.indices) {
                    return TextResolution(
                        "not_found",
                        "Only ${matches.size} match(es) found for \"${safeQuery(cleanQuery)}\"; " +
                            "occurrence ${occ.label} is unavailable.",
                        query = cleanQuery,
                        occurrence = occurrence.orEmpty(),
                        candidates = matches.take(MAX_CANDIDATES),
                        matchCount = matches.size,
                    )
                }
                return matched(cleanQuery, occurrence, matches[occ.zeroBased], occ.zeroBased + 1, matches.size)
            }
        }
    }

    private fun matched(
        query: String,
        occurrence: String?,
        match: TextMatch,
        index: Int,
        total: Int,
    ): TextResolution {
        val ordinal = ordinalWords.getOrNull(index - 1) ?: index.toString()
        val chosen = canonicalOccurrence(occurrence) ?: ordinal
        val extra = if (total > 1) " ($index of $total; occurrence $chosen)" else ""
        return TextResolution(
            status = "matched",
            message = "Matched \"${safeQuery(query)}\" via ${match.source.wire.replace('_', ' ')} " +
                "(${match.kind.wire.replace('_', ' ')})$extra.",
            query = query,
            occurrence = chosen,
            match = match,
            matchCount = total,
        )
    }

    private fun safeQuery(query: String): String =
        if (DrawingPrivacy.looksPrivate(query)) "[hidden]" else query.take(60)

    private fun bestTier(matches: List<TextMatch>): List<TextMatch> {
        if (matches.isEmpty()) return emptyList()
        val bestRank = matches.minOf { it.kind.rank }
        return matches.filter { it.kind.rank == bestRank }.sortedWith(
            compareBy<TextMatch> { it.rect.top }.thenBy { it.rect.left }.thenBy { -it.score },
        )
    }

    // ----------------------------------------------------------------- accessibility

    private fun accessibilityMatches(
        snapshot: ScreenSnapshot,
        query: String,
        sw: Int,
        sh: Int,
    ): List<TextMatch> {
        val sf = sw.toFloat()
        val hf = sh.toFloat()
        val raw = ArrayList<TextMatch>()
        for (el in snapshot.elements) {
            if (el.bounds.isEmpty) continue
            val rect = NormalizedRect(
                el.bounds.left / sf * 1000f,
                el.bounds.top / hf * 1000f,
                el.bounds.right / sf * 1000f,
                el.bounds.bottom / hf * 1000f,
            ).normalized().clamped()
            if (rect.width < 0.4f || rect.height < 0.4f) continue
            val fields = ArrayList<String>(4)
            if (el.label.isNotBlank()) fields += el.label
            if (el.text.isNotBlank() && !el.sensitive && el.text != el.label) fields += el.text
            if (el.description.isNotBlank() && el.description != el.label) fields += el.description
            if (el.hint.isNotBlank() && el.hint != el.label) fields += el.hint
            if (el.editable && !el.sensitive) {
                val value = el.value
                if (value.isNotBlank() && fields.none { it == value }) fields += value
            }
            if (fields.isEmpty()) continue
            var best: PhraseMatch? = null
            var bestText = ""
            for (field in fields) {
                val m = classify(field, query) ?: continue
                if (best == null || m.kind.rank < best.kind.rank ||
                    (m.kind.rank == best.kind.rank && m.score > best.score)
                ) {
                    best = m
                    bestText = field
                }
            }
            if (best == null) continue
            raw += TextMatch(
                source = TextMatchSource.ACCESSIBILITY,
                kind = best.kind,
                text = collapse(bestText).take(160),
                rect = rect,
                confidence = 1f,
                elementId = el.id,
                role = el.role,
                label = el.label.take(120),
                resourceShort = el.resourceShort.take(80),
                interactive = el.interactive,
                score = best.score,
            )
            if (raw.size > MAX_CANDIDATE_POOL * 4) break
        }
        val bestRank = raw.minOfOrNull { it.kind.rank } ?: return emptyList()
        val tier = raw.filter { it.kind.rank == bestRank }
        return dedupe(tier).take(MAX_CANDIDATE_POOL)
    }

    /**
     * Nested containers often share the same label as their child; keep the most specific
     * (smallest) rectangle when two identical-text matches overlap heavily.
     */
    private fun dedupe(matches: List<TextMatch>): List<TextMatch> {
        val out = ArrayList<TextMatch>(matches.size)
        for (m in matches) {
            val key = collapse(m.text).lowercase(Locale.ROOT)
            val duplicateIndex = out.indexOfFirst { existing ->
                collapse(existing.text).lowercase(Locale.ROOT) == key && overlapsMostly(existing.rect, m.rect)
            }
            if (duplicateIndex < 0) {
                out += m
            } else {
                val existing = out[duplicateIndex]
                if (m.rect.area < existing.rect.area && existing.rect.overlapArea(m.rect) > 0f) {
                    out[duplicateIndex] = m
                }
            }
        }
        return out
    }

    private fun overlapsMostly(a: NormalizedRect, b: NormalizedRect): Boolean {
        val overlap = a.overlapArea(b)
        if (overlap <= 0f) return false
        val smaller = min(a.area, b.area).coerceAtLeast(1f)
        return overlap / smaller >= 0.6f
    }

    // ----------------------------------------------------------------- OCR

    private fun ocrMatches(snapshot: ScreenSnapshot, query: String): List<TextMatch> {
        val qTokens = tokens(query)
        if (qTokens.isEmpty()) return emptyList()
        val blocks: List<OcrBlock> = when {
            snapshot.ocrBlocks.isNotEmpty() -> snapshot.ocrBlocks
            snapshot.ocrLines.isNotEmpty() -> snapshot.ocrLines.groupBy { it.blockIndex }.values.mapIndexed { i, lines ->
                val l = lines.minOfOrNull { it.rect?.left ?: it.x.toFloat() } ?: 0f
                val t = lines.minOfOrNull { it.rect?.top ?: it.y.toFloat() } ?: 0f
                val r = lines.maxOfOrNull { it.rect?.right ?: it.x.toFloat() } ?: 0f
                val b = lines.maxOfOrNull { it.rect?.bottom ?: it.y.toFloat() } ?: 0f
                OcrBlock(index = i, text = lines.joinToString(" ") { it.text }, rect = NormalizedRect(l, t, r, b).normalized(), lines = lines)
            }
            else -> emptyList()
        }
        if (blocks.isEmpty()) return emptyList()
        val wordMatches = ArrayList<TextMatch>()
        val lineMatches = ArrayList<TextMatch>()
        val blockMatches = ArrayList<TextMatch>()
        blocks.take(24).forEachIndexed { bOrder, block ->
            val blockIndex = if (block.index >= 0) block.index else bOrder
            block.lines.take(60).forEachIndexed { lOrder, line ->
                val lineIndex = if (line.lineIndex >= 0) line.lineIndex else lOrder
                val words = line.words.take(64)
                if (words.isNotEmpty() && qTokens.size <= MAX_QUERY_TOKENS) {
                    val span = qTokens.size
                    if (span <= words.size) {
                        for (start in 0..(words.size - span)) {
                            val window = words.subList(start, start + span)
                            val joined = window.joinToString(" ") { it.text }
                            val m = classify(joined, query)
                            if (m == null) continue
                            val union = unionRect(window.map { it.rect })
                            if (union == null) continue
                            val conf = wordConfidence(window, line)
                            val text = if (words.size == 1 || window.size == words.size) line.text.ifBlank { joined } else joined
                            wordMatches += TextMatch(
                                source = TextMatchSource.OCR_WORD,
                                kind = m.kind,
                                text = collapse(text).take(160),
                                rect = union,
                                confidence = conf,
                                score = m.score,
                                lineIndex = lineIndex,
                                blockIndex = blockIndex,
                                wordStart = start,
                                wordEnd = start + span - 1,
                            )
                            if (wordMatches.size >= MAX_CANDIDATE_POOL * 3) break
                        }
                    }
                }
                // Line-level fallback for lines without word boxes or when words miss the phrase.
                val lineRect = line.rect ?: syntheticLineRect(line)
                if (lineRect != null) {
                    val m = classify(line.text, query)
                    if (m != null) {
                        lineMatches += TextMatch(
                            source = TextMatchSource.OCR_LINE,
                            kind = m.kind,
                            text = collapse(line.text).take(160),
                            rect = lineRect.normalized().clamped(),
                            confidence = line.confidence.coerceIn(0f, 1f),
                            score = m.score,
                            lineIndex = lineIndex,
                            blockIndex = blockIndex,
                        )
                    }
                }
            }
            if (block.text.isNotBlank()) {
                val m = classify(block.text, query)
                if (m != null) {
                    blockMatches += TextMatch(
                        source = TextMatchSource.OCR_BLOCK,
                        kind = m.kind,
                        text = collapse(block.text).take(160),
                        rect = block.rect.normalized().clamped(),
                        confidence = block.lines.map { it.confidence }.filter { it > 0f }.average().toFloat().takeIf { it.isFinite() } ?: 0f,
                        score = m.score,
                        blockIndex = blockIndex,
                    )
                }
            }
        }
        return chooseOcrTier(wordMatches, lineMatches, blockMatches)
    }

    /**
     * Picks the strongest OCR tier across word/line/block sources. Word spans win at equal
     * quality because their rectangles come from ML Kit word boxes.
     */
    private fun chooseOcrTier(
        words: List<TextMatch>,
        lines: List<TextMatch>,
        blocks: List<TextMatch>,
    ): List<TextMatch> {
        val all = ArrayList<TextMatch>(words.size + lines.size + blocks.size)
        all += dedupe(words)
        all += dedupe(lines)
        all += dedupe(blocks)
        if (all.isEmpty()) return emptyList()
        val bestRank = all.minOf { it.kind.rank }
        val bestKind = all.first { it.kind.rank == bestRank }.kind
        // A word-span match at the best kind is preferred over a whole-line match of the same kind.
        val bestWords = dedupe(words).filter { it.kind.rank == bestRank }
        val chosen = if (bestWords.isNotEmpty()) bestWords
        else {
            val bestLines = dedupe(lines).filter { it.kind.rank == bestRank }
            bestLines.ifEmpty { dedupe(blocks).filter { it.kind.rank == bestRank } }
        }
        return chosen.sortedWith(
            compareBy<TextMatch> { it.rect.top }.thenBy { it.rect.left }
                .thenBy { if (it.kind == bestKind) 0 else 1 },
        ).take(MAX_CANDIDATE_POOL)
    }

    private fun wordConfidence(window: List<OcrWord>, line: OcrLine): Float {
        val known = window.map { it.confidence }.filter { it > 0f }
        if (known.isNotEmpty()) return known.average().toFloat().coerceIn(0f, 1f)
        return line.confidence.coerceIn(0f, 1f)
    }

    private fun unionRect(rects: List<NormalizedRect>): NormalizedRect? {
        if (rects.isEmpty()) return null
        var l = Float.MAX_VALUE
        var t = Float.MAX_VALUE
        var r = -Float.MAX_VALUE
        var b = -Float.MAX_VALUE
        for (rect in rects) {
            if (rect.left < l) l = rect.left
            if (rect.top < t) t = rect.top
            if (rect.right > r) r = rect.right
            if (rect.bottom > b) b = rect.bottom
        }
        if (r <= l || b <= t) return null
        return NormalizedRect(l, t, r, b).clamped()
    }

    /** Legacy OCR data without bounds: approximate a line box around its normalized center. */
    private fun syntheticLineRect(line: OcrLine): NormalizedRect? {
        if (line.x !in 0..1000 || line.y !in 0..1000) return null
        val w = (max(48, line.text.length * 16)).coerceAtMost(640).toFloat()
        val h = 30f
        val cx = line.x.toFloat()
        val cy = line.y.toFloat()
        return NormalizedRect(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f).clamped()
    }

    // ----------------------------------------------------------------- text matching

    private fun collapse(value: String): String = value.trim().replace(whitespace, " ")

    private fun tokens(value: String): List<String> =
        collapse(value).lowercase(Locale.ROOT).split(' ').filter { it.isNotEmpty() }

    /**
     * Classifies one candidate string against the query. Returns the strongest match tier and a
     * relative score (0..1) used to rank ties, or null when the strings are not similar enough.
     */
    internal fun classify(candidate: String, query: String): PhraseMatch? {
        val qRaw = query.trim()
        val cRaw = candidate.trim()
        if (qRaw.isEmpty() || cRaw.isEmpty()) return null
        if (cRaw == qRaw) return PhraseMatch(TextMatchKind.EXACT, 1f)
        val cCollapsed = collapse(candidate)
        val qCollapsed = collapse(query)
        if (cCollapsed.equals(qCollapsed, ignoreCase = true)) {
            return if (cRaw.equals(qRaw, ignoreCase = true)) {
                PhraseMatch(TextMatchKind.CASE_INSENSITIVE, 0.97f)
            } else {
                PhraseMatch(TextMatchKind.WHITESPACE_NORMALIZED, 0.94f)
            }
        }
        val cLow = cCollapsed.lowercase(Locale.ROOT)
        val qLow = qCollapsed.lowercase(Locale.ROOT)
        // Ignore punctuation-only and spacing differences around hyphens/slashes as whitespace tier.
        if (squash(cLow) == squash(qLow)) {
            return PhraseMatch(TextMatchKind.WHITESPACE_NORMALIZED, 0.9f)
        }
        val cTokens = cLow.split(' ').filter { it.isNotEmpty() }
        val qTokens = qLow.split(' ').filter { it.isNotEmpty() }
        if (qTokens.isEmpty()) return null

        if (qTokens.size >= 2) {
            val contiguous = contiguousIndex(cTokens, qTokens)
            if (contiguous >= 0) {
                val coverage = qTokens.size.toFloat() / cTokens.size
                return PhraseMatch(TextMatchKind.MULTI_WORD, 0.78f + 0.16f * coverage)
            }
        }
        if (qTokens.size == 1 && cTokens.size > 1 && cTokens.contains(qTokens[0])) {
            return PhraseMatch(TextMatchKind.MULTI_WORD, 0.74f)
        }
        if (qTokens.size >= 2 && qTokens.all { cTokens.contains(it) }) {
            return PhraseMatch(TextMatchKind.MULTI_WORD, 0.68f)
        }
        if (qLow.length >= 3 && cLow.contains(qLow)) {
            val coverage = qLow.length.toFloat() / cLow.length.coerceAtLeast(1)
            return PhraseMatch(TextMatchKind.MULTI_WORD, 0.62f + 0.12f * coverage)
        }
        // Token-level fuzzy windows (handles OCR splitting or merging words).
        val fuzzyWindow = fuzzyTokenWindow(cTokens, qTokens)
        if (fuzzyWindow != null) return fuzzyWindow
        // Whole-string fuzzy match for spelling noise; keep word boundaries intact.
        if (qLow.length >= 3 && cLow.length >= 3 && qTokens.size == cTokens.size) {
            val allowed = fuzzyDistanceLimit(qLow.length)
            if (allowed > 0) {
                val dist = editDistance(qLow, cLow, allowed)
                if (dist <= allowed) {
                    val sim = 1f - dist.toFloat() / max(qLow.length, cLow.length)
                    if (sim >= 0.72f) return PhraseMatch(TextMatchKind.FUZZY, 0.42f + 0.26f * sim)
                }
            }
        }
        return null
    }

    private fun squash(value: String): String =
        collapse(value.replace(Regex("[-_/.,:;()\\[\\]\"']+"), " "))

    private fun contiguousIndex(haystack: List<String>, needle: List<String>): Int {
        if (needle.isEmpty() || needle.size > haystack.size) return -1
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun fuzzyTokenWindow(candidateTokens: List<String>, queryTokens: List<String>): PhraseMatch? {
        if (candidateTokens.isEmpty() || queryTokens.isEmpty()) return null
        if (queryTokens.size > candidateTokens.size) return null
        var best: PhraseMatch? = null
        val limit = queryTokens.size
        for (start in 0..(candidateTokens.size - limit)) {
            var sum = 0f
            var matched = 0
            for (j in 0 until limit) {
                val q = queryTokens[j]
                val c = candidateTokens[start + j]
                if (q == c) {
                    sum += 1f
                    matched++
                    continue
                }
                if (q.length < 3 || c.length < 3) continue
                val allowed = fuzzyDistanceLimit(min(q.length, c.length))
                if (allowed <= 0) continue
                val dist = editDistance(q, c, allowed)
                val sim = 1f - dist.toFloat() / max(q.length, c.length)
                if (dist <= allowed && sim >= 0.72f) {
                    sum += sim
                    matched++
                }
            }
            if (matched == limit) {
                val avg = sum / limit
                val coverage = limit.toFloat() / candidateTokens.size
                val score = 0.4f + 0.2f * avg + 0.08f * coverage
                if (best == null || score > best.score) best = PhraseMatch(TextMatchKind.FUZZY, score)
            }
        }
        return best
    }

    private fun fuzzyDistanceLimit(length: Int): Int = when {
        length <= 3 -> 0
        length <= 5 -> 1
        length <= 9 -> 2
        else -> 3
    }

    /** Bounded Levenshtein distance: returns max+1 as soon as the budget would be exceeded. */
    internal fun editDistance(a: String, b: String, maxDistance: Int): Int {
        if (a == b) return 0
        if (kotlin.math.abs(a.length - b.length) > maxDistance) return maxDistance + 1
        val previous = IntArray(b.length + 1) { it }
        val current = IntArray(b.length + 1)
        for (i in 1..a.length) {
            current[0] = i
            var rowMin = current[0]
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = min(
                    min(current[j - 1] + 1, previous[j] + 1),
                    previous[j - 1] + cost,
                )
                if (current[j] < rowMin) rowMin = current[j]
            }
            if (rowMin > maxDistance) return maxDistance + 1
            System.arraycopy(current, 0, previous, 0, current.size)
        }
        return previous[b.length]
    }
}
