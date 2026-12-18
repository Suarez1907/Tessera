package com.suarez.coder.vps.decision

import java.util.Locale
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Deterministic text similarity for the local fallbacks. The same inputs always give the same scores. A score is the
 * average of two cosines: TF-IDF over word tokens, which rewards exact terms, and character trigrams, which tolerate
 * inflection such as "test" and "tests" or Turkish suffixes.
 */
internal object TextSimilarity {
    private val WORD = Regex("""[\p{L}\p{N}]+""")
    private val NON_WORD = Regex("""[^\p{L}\p{N}]+""")
    private val STOP_WORDS =
        setOf("the", "a", "an", "and", "or", "of", "to", "in", "for", "on", "with", "is", "are", "be", "it", "this", "that", "as", "at", "by", "from", "ve", "bir", "bu", "için", "ile", "da", "de")

    fun tokens(text: String): List<String> =
        WORD
            .findAll(text.lowercase(Locale.ROOT))
            .map { it.value }
            .filter { it.length > 1 && it !in STOP_WORDS }
            .toList()

    fun trigrams(text: String): Map<String, Double> {
        val normalized = " " + NON_WORD.replace(text.lowercase(Locale.ROOT), " ").trim() + " "
        if (normalized.length < 3) return emptyMap()
        val counts = HashMap<String, Double>()
        for (i in 0..normalized.length - 3) counts.merge(normalized.substring(i, i + 3), 1.0, Double::plus)
        return counts
    }

    /** Similarity of [query] to each document, from 0 to 1, in the order of [documents]. */
    fun similarity(
        query: String,
        documents: List<String>,
    ): List<Double> {
        val tfidf = tfIdfSimilarity(query, documents)
        val queryTrigrams = trigrams(query)
        return documents.indices.map { i ->
            (0.5 * tfidf[i] + 0.5 * cosine(queryTrigrams, trigrams(documents[i]))).coerceIn(0.0, 1.0)
        }
    }

    /** Cosine of TF-IDF vectors. IDF is computed over the query and the documents together. */
    fun tfIdfSimilarity(
        query: String,
        documents: List<String>,
    ): List<Double> {
        val corpus = listOf(query) + documents
        val tokenized = corpus.map { tokens(it) }
        val n = corpus.size
        val documentFrequency = HashMap<String, Int>()
        tokenized.forEach { terms -> terms.toSet().forEach { documentFrequency.merge(it, 1, Int::plus) } }

        fun vector(terms: List<String>): Map<String, Double> =
            terms
                .groupingBy { it }
                .eachCount()
                .mapValues { (term, count) ->
                    val idf = ln((1.0 + n) / (1.0 + documentFrequency.getValue(term))) + 1.0
                    (1.0 + ln(count.toDouble())) * idf
                }

        val queryVector = vector(tokenized[0])
        return documents.indices.map { cosine(queryVector, vector(tokenized[it + 1])) }
    }

    fun cosine(
        a: Map<String, Double>,
        b: Map<String, Double>,
    ): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val (small, large) = if (a.size <= b.size) a to b else b to a
        var dot = 0.0
        small.forEach { (key, value) -> dot += value * (large[key] ?: 0.0) }
        val normA = sqrt(a.values.sumOf { it * it })
        val normB = sqrt(b.values.sumOf { it * it })
        if (normA == 0.0 || normB == 0.0) return 0.0
        return (dot / (normA * normB)).coerceIn(0.0, 1.0)
    }
}
