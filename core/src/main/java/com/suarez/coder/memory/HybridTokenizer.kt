package com.suarez.coder.memory

import kotlin.math.ln

/**
 * Zero-API-key tokenizer for code + Turkish/English prose. Splits snake_case and camelCase and folds Turkish
 * letters to ASCII so `Turn0ContextPacker`, `turn0_context_packer` and `turn0ContextPacker` meet on the same terms.
 */
object HybridTokenizer {
    private val WORD = Regex("[^\\p{L}\\p{N}_]+")

    fun words(text: String): List<String> = text.split(WORD).filter { it.isNotBlank() }

    fun foldChar(c: Char): Char = when (c) {
        'İ', 'I', 'ı', 'i' -> 'i'
        'Ş', 'ş' -> 's'
        'Ğ', 'ğ' -> 'g'
        'Ü', 'ü' -> 'u'
        'Ö', 'ö' -> 'o'
        'Ç', 'ç' -> 'c'
        else -> c.lowercaseChar()
    }

    fun fold(word: String): String {
        val sb = StringBuilder(word.length)
        for (c in word) {
            val f = foldChar(c)
            if (f.isLetterOrDigit() || f == '_') sb.append(f)
        }
        return sb.toString()
    }

    fun tokens(text: String): List<String> {
        val out = LinkedHashSet<String>()
        for (w in words(text)) {
            val whole = fold(w)
            if (whole.length > 1) out += whole
            if (w.contains('_')) {
                for (p in w.split('_')) if (p.length > 1) out += fold(p)
            }
            val camel = camelParts(w)
            if (camel.size > 1) for (p in camel) if (p.length > 1) out += fold(p)
        }
        return out.toList()
    }

    private fun camelParts(w: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var prev: Char? = null
        for (c in w) {
            if (prev != null && sb.isNotEmpty() && c.isUpperCase() && (prev.isLowerCase() || prev.isDigit())) {
                out += sb.toString()
                sb.setLength(0)
            }
            sb.append(c)
            prev = c
        }
        if (sb.isNotEmpty()) out += sb.toString()
        return out
    }
}

/** Classic Okapi BM25 over the memory rows. Lexical only: no network, no embedding, no key. */
class Bm25Scorer(
    private val docs: List<List<String>>,
    private val k1: Double = 1.2,
    private val b: Double = 0.75,
) {
    private val tf: List<Map<String, Int>> = docs.map { d -> d.groupingBy { it }.eachCount() }
    private val df: Map<String, Int> = HashMap<String, Int>().also { m ->
        for (t in tf) for (term in t.keys) m.merge(term, 1, Int::plus)
    }
    private val lens: List<Int> = docs.map { it.size }
    private val avg: Double = if (lens.isEmpty()) 0.0 else lens.average()
    private val n: Int = docs.size

    fun idf(term: String): Double {
        val d = df[term] ?: 0
        return ln(1.0 + (n - d + 0.5) / (d + 0.5))
    }

    fun scores(query: List<String>): DoubleArray {
        val out = DoubleArray(n)
        if (n == 0 || avg <= 0.0) return out
        val terms = query.distinct()
        for (i in 0 until n) {
            var sum = 0.0
            val len = lens[i]
            for (term in terms) {
                val f = tf[i][term] ?: 0
                if (f == 0) continue
                sum += idf(term) * (f * (k1 + 1.0)) / (f + k1 * (1.0 - b + b * len / avg))
            }
            out[i] = sum
        }
        return out
    }
}
