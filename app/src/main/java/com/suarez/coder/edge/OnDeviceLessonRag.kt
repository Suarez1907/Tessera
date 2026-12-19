package com.suarez.coder.edge

import java.util.Locale
import kotlin.math.sqrt

/**
 * A lesson entry the offline RAG can index. Kept as a plain data class so the app module does not need
 * a dependency on the vps-runner module; callers can map their own `JobLesson` into this shape.
 */
data class LessonEntry(
    val id: String,
    val text: String,
    val category: String = "",
    val metadata: Map<String, String> = emptyMap(),
)

/** One retrieved lesson with its similarity score in `[0,1]`. */
data class LessonHit(
    val lesson: LessonEntry,
    val score: Double,
)

/**
 * Optional embedding seam. When provided, [OnDeviceLessonRag] embeds text with this function instead of
 * the built-in normalized bag-of-words/trigram vector. Implementations must be deterministic and must
 * never call the network.
 */
fun interface LessonEmbedder {
    fun embed(text: String): DoubleArray
}

/**
 * Lightweight offline lesson retrieval store.
 *
 * Indexes [LessonEntry] items as normalized bag-of-words vectors blended with character-trigram
 * similarity, and retrieves the top-K (default `K=3`) most relevant lessons for a query with **zero
 * cloud calls**. The store is fail-open: blank/corrupt entries are skipped, an empty index returns an
 * empty list, and nothing ever throws to the caller.
 */
class OnDeviceLessonRag(
    private val topK: Int = DEFAULT_TOP_K,
    private val embedder: LessonEmbedder? = null,
) {
    private data class Indexed(
        val lesson: LessonEntry,
        val vector: DoubleArray,
        val norm: Double,
        val terms: Set<String>,
    )

    private val index = ArrayList<Indexed>()

    /** Number of indexed lessons. */
    val size: Int get() = index.size

    /**
     * Index [lessons]. Entries with a blank id or blank text are skipped. Re-indexing the same id
     * replaces the previous entry. Returns the number of entries actually indexed.
     */
    fun index(lessons: List<LessonEntry>): Int {
        var added = 0
        for (lesson in lessons) {
            if (runCatching { addOne(lesson) }.getOrDefault(false)) added++
        }
        return added
    }

    private fun addOne(lesson: LessonEntry): Boolean {
        if (lesson.id.isBlank() || lesson.text.isBlank()) return false
        val combined =
            buildString {
                append(lesson.text)
                if (lesson.category.isNotBlank()) {
                    append(' ')
                    append(lesson.category)
                }
            }
        val vector = embedder?.embed(combined) ?: defaultVector(combined)
        val norm = l2Norm(vector)
        if (norm <= 0.0) return false
        val terms = tokenize(combined).toSet()
        synchronized(index) {
            val existing = index.indexOfFirst { it.lesson.id == lesson.id }
            val entry = Indexed(lesson, vector, norm, terms)
            if (existing >= 0) index[existing] = entry else index.add(entry)
        }
        return true
    }

    /**
     * Retrieve up to [topK] lessons most similar to [query], highest score first. A blank query or an
     * empty index yields an empty list. Scores are cosine similarities in `[0,1]`.
     */
    fun retrieve(query: String?): List<LessonHit> {
        val q = query.orEmpty().trim()
        if (q.isEmpty()) return emptyList()
        val snapshot = synchronized(index) { index.toList() }
        if (snapshot.isEmpty()) return emptyList()
        val qVector = embedder?.embed(q) ?: defaultVector(q)
        val qNorm = l2Norm(qVector)
        if (qNorm <= 0.0) return emptyList()
        val qTerms = tokenize(q).toSet()
        return runCatching {
            snapshot
                .map { entry ->
                    val cosine = cosine(qVector, qNorm, entry.vector, entry.norm)
                    val overlap = if (qTerms.isEmpty()) 0.0 else qTerms.count { it in entry.terms }.toDouble() / qTerms.size
                    val score = maxOf(cosine, overlap)
                    LessonHit(entry.lesson, score.coerceIn(0.0, 1.0))
                }.sortedWith(compareByDescending<LessonHit> { it.score }.thenBy { it.lesson.id })
                .filter { it.score > 0.0 }
                .take(topK.coerceAtLeast(1))
        }.getOrDefault(emptyList())
    }

    /** Remove all indexed lessons. */
    fun clear() {
        synchronized(index) { index.clear() }
    }

    private fun cosine(
        a: DoubleArray,
        aNorm: Double,
        b: DoubleArray,
        bNorm: Double,
    ): Double {
        if (a.size != b.size) return 0.0
        var dot = 0.0
        for (i in a.indices) dot += a[i] * b[i]
        return dot / (aNorm * bNorm)
    }

    private fun l2Norm(v: DoubleArray): Double = sqrt(v.sumOf { it * it })

    companion object {
        const val DEFAULT_TOP_K = 3

        /**
         * Deterministic default embedding: normalized bag-of-words over word tokens blended with a
         * character-trigram histogram. The vector length depends only on the vocabulary seen so far,
         * so callers should index and query through the same store instance.
         */
        internal fun defaultVector(text: String): DoubleArray {
            val tokens = tokenize(text)
            val counts = HashMap<String, Int>()
            for (t in tokens) counts[t] = (counts[t] ?: 0) + 1
            val trigrams = trigramCounts(text)
            val vocab = (counts.keys + trigrams.keys).sorted()
            val vec = DoubleArray(vocab.size)
            for ((i, term) in vocab.withIndex()) {
                val w = (counts[term] ?: 0) + (trigrams[term] ?: 0)
                vec[i] = w.toDouble()
            }
            return vec
        }

        internal fun tokenize(text: String): List<String> =
            text
                .lowercase(Locale.ROOT)
                .split(NON_WORD)
                .filter { it.isNotBlank() && it.length > 1 }

        internal fun trigramCounts(text: String): Map<String, Int> {
            val padded = "  ${text.lowercase(Locale.ROOT)}  "
            val counts = HashMap<String, Int>()
            for (i in 0..padded.length - 3) {
                val g = padded.substring(i, i + 3)
                counts[g] = (counts[g] ?: 0) + 1
            }
            return counts
        }

        private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
    }
}
