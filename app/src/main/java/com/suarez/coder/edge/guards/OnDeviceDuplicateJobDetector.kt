package com.suarez.coder.edge.guards

import java.text.Normalizer
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A past request to compare against: a merged PR title, a VPS job, or a branch summary. [ref] is shown to the user, e.g. "PR #281". */
data class PastRequest(val title: String, val ref: String)

/** Returned when a past request is similar enough to warn about before a cloud job starts. */
data class DuplicateWarning(
    val matchedTitle: String,
    val matchedRef: String,
    val similarity: Float,
    val messageTr: String,
)

/**
 * Optional semantic embedder. Returning null for either text makes the detector use the lexical score for that pair.
 * Implementations should cache vectors, because [OnDeviceDuplicateJobDetector.findDuplicate] embeds each history entry.
 */
fun interface TextEmbedder {
    fun embed(text: String): FloatArray?
}

/**
 * Finds a past PR, job, or branch that already covers a new coding request. It runs without network access.
 *
 * Without an embedder, similarity is the cosine of character-trigram counts over normalized word tokens. Turkish
 * letters fold to ASCII (ç→c, ğ→g, ı→i, ö→o, ş→s, ü→u), so "düzelt" and "duzelt" match. With an embedder that returns
 * vectors, the embedding cosine is used instead.
 */
class OnDeviceDuplicateJobDetector(
    private val embedder: TextEmbedder? = null,
    private val threshold: Float = DEFAULT_THRESHOLD,
) {
    init {
        require(threshold in 0f..1f) { "threshold must be within 0..1, was $threshold" }
    }

    /** Returns a warning for the most similar entry at or above the threshold, or null. */
    fun findDuplicate(request: String, history: List<PastRequest>): DuplicateWarning? {
        if (request.isBlank() || history.isEmpty()) return null
        var best: PastRequest? = null
        var bestScore = -1f
        for (past in history) {
            val score = similarity(request, past.title)
            if (score > bestScore) {
                best = past
                bestScore = score
            }
        }
        val match = best ?: return null
        if (bestScore < threshold) return null
        return DuplicateWarning(
            matchedTitle = match.title,
            matchedRef = match.ref,
            similarity = bestScore,
            messageTr = "${match.ref} bunu zaten yapmış olabilir (benzerlik %${(bestScore * 100).roundToInt()}).",
        )
    }

    /** Similarity in 0..1 between two texts. */
    fun similarity(a: String, b: String): Float {
        embedder?.let { e ->
            val va = e.embed(a)
            val vb = e.embed(b)
            if (va != null && vb != null && va.isNotEmpty() && va.size == vb.size) return cosine(va, vb)
        }
        return cosine(trigramCounts(a), trigramCounts(b))
    }

    companion object {
        const val DEFAULT_THRESHOLD = 0.78f

        private val SEPARATOR = Regex("[^\\p{L}\\p{N}]+")
        private val MARKS = Regex("\\p{Mn}+")

        // Common filler words in Turkish and English. They inflate similarity between unrelated requests.
        private val STOPWORDS = setOf(
            "bir", "bu", "şu", "su", "ve", "ile", "için", "icin", "de", "da", "ki", "lütfen", "lutfen", "bunu", "şunu",
            "the", "a", "an", "and", "or", "to", "for", "of", "in", "on", "is", "it", "this", "please",
        )

        internal fun tokens(text: String): List<String> {
            val folded = Normalizer.normalize(text.lowercase(Locale.ROOT).replace('ı', 'i'), Normalizer.Form.NFD)
                .let { MARKS.replace(it, "") }
            return SEPARATOR.split(folded).filter { it.length >= 2 && it !in STOPWORDS }
        }

        internal fun trigramCounts(text: String): Map<String, Int> {
            val grams = HashMap<String, Int>()
            for (token in tokens(text)) {
                val padded = "  $token "
                for (i in 0..padded.length - 3) {
                    val gram = padded.substring(i, i + 3)
                    grams[gram] = (grams[gram] ?: 0) + 1
                }
            }
            return grams
        }

        private fun cosine(a: Map<String, Int>, b: Map<String, Int>): Float {
            if (a.isEmpty() || b.isEmpty()) return 0f
            val (small, large) = if (a.size <= b.size) a to b else b to a
            var dot = 0.0
            for ((gram, count) in small) {
                val other = large[gram] ?: continue
                dot += count.toDouble() * other
            }
            val normA = sqrt(a.values.sumOf { it.toDouble() * it })
            val normB = sqrt(b.values.sumOf { it.toDouble() * it })
            return (dot / (normA * normB)).toFloat().coerceIn(0f, 1f)
        }

        private fun cosine(a: FloatArray, b: FloatArray): Float {
            var dot = 0.0
            var normA = 0.0
            var normB = 0.0
            for (i in a.indices) {
                val x = a[i].toDouble()
                val y = b[i].toDouble()
                dot += x * y
                normA += x * x
                normB += y * y
            }
            if (normA == 0.0 || normB == 0.0) return 0f
            return (dot / sqrt(normA * normB)).toFloat().coerceIn(0f, 1f)
        }
    }
}
