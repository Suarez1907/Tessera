package com.suarez.coder.repair

/**
 * Finds the single region of a file that a SEARCH block refers to when the text drifted slightly: whitespace
 * differences, a renamed token, or a dropped character.
 *
 * Matching is strict about ambiguity. When two or more regions reach [threshold], the result is [Result.Ambiguous]
 * and the caller must reject the edit instead of guessing.
 *
 * Scoring: each line is compared after whitespace normalization with `1 - levenshtein / maxLength`. A window scores
 * the mean of its line similarities. A window qualifies only when every line reaches [MIN_LINE_SIMILARITY] and the
 * mean reaches the threshold.
 */
object FuzzyBlockMatcher {
    const val DEFAULT_THRESHOLD = 0.92
    const val MIN_LINE_SIMILARITY = 0.75

    /** Shorter SEARCH text matches too many places by accident (for example a lone `}`), so it is never fuzzy-matched. */
    const val MIN_SEARCH_CHARS = 12
    const val MAX_FILE_LINES = 5_000

    /** Upper bound on search-lines × windows, so a pathological file cannot stall the edit loop. */
    const val MAX_WINDOW_LINE_COMPARES = 200_000
    private const val MAX_LINE_CHARS = 300

    sealed class Result {
        /** [start] is the 0-based index of the first matched file line. The window spans [searchSize] lines. */
        data class Unique(
            val start: Int,
            val score: Double,
        ) : Result()

        /** Several regions qualify. [starts] are 0-based and sorted. The edit must be rejected. */
        data class Ambiguous(
            val starts: List<Int>,
        ) : Result()

        object NotFound : Result()

        data class Skipped(
            val reason: String,
        ) : Result()
    }

    private val whitespace = Regex("\\s+")

    fun find(
        fileLines: List<String>,
        searchLines: List<String>,
        threshold: Double = DEFAULT_THRESHOLD,
    ): Result {
        val search = trimBlankEdges(searchLines).map(::normalize)
        if (search.isEmpty()) return Result.Skipped("SEARCH bölümü boş.")
        val chars = search.sumOf { it.length }
        if (chars < MIN_SEARCH_CHARS) {
            return Result.Skipped("SEARCH çok kısa ($chars karakter); yakın eşleşme bu uzunlukta güvenilir değil.")
        }
        if (fileLines.size > MAX_FILE_LINES) {
            return Result.Skipped("Dosya yakın eşleşme için çok büyük (${fileLines.size} satır).")
        }
        val n = search.size
        if (fileLines.size < n) return Result.NotFound
        val windows = fileLines.size - n + 1
        if (windows.toLong() * n > MAX_WINDOW_LINE_COMPARES) {
            return Result.Skipped("Yakın eşleşme arama bütçesi aşıldı ($windows pencere × $n satır).")
        }
        val file = fileLines.map(::normalize)

        val candidates = ArrayList<Pair<Int, Double>>()
        for (start in 0 until windows) {
            val score = windowScore(search, file, start, threshold) ?: continue
            candidates += start to score
        }
        if (candidates.isEmpty()) return Result.NotFound

        val ranked = candidates.sortedWith(compareByDescending<Pair<Int, Double>> { it.second }.thenBy { it.first })
        val (bestStart, bestScore) = ranked.first()
        // Equal scores on two windows are a tie, even when the windows overlap. Nothing is chosen then.
        val tied = ranked.filter { it.second == bestScore }.map { it.first }
        if (tied.size > 1) return Result.Ambiguous(tied.sorted())
        // A rival window counts only when it does not overlap the best one. Shifted copies of the same region are not rivals.
        val rivals = candidates.map { it.first }.filter { s -> s != bestStart && (s + n <= bestStart || s >= bestStart + n) }
        if (rivals.isNotEmpty()) return Result.Ambiguous((listOf(bestStart) + rivals).sorted())
        return Result.Unique(bestStart, bestScore)
    }

    /** Mean line similarity of the window at [start], or null when it fails the per-line or mean threshold. */
    private fun windowScore(
        search: List<String>,
        file: List<String>,
        start: Int,
        threshold: Double,
    ): Double? {
        val n = search.size
        var sum = 0.0
        for (k in 0 until n) {
            val s = lineSimilarity(search[k], file[start + k])
            if (s < MIN_LINE_SIMILARITY) return null
            sum += s
            // Early exit: even perfect remaining lines could not lift the mean to the threshold.
            if ((sum + (n - k - 1)) / n < threshold) return null
        }
        val mean = sum / n
        return if (mean >= threshold) mean else null
    }

    fun lineSimilarity(
        a: String,
        b: String,
    ): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val longest = maxOf(a.length, b.length)
        return 1.0 - levenshtein(a, b).toDouble() / longest
    }

    private fun normalize(line: String): String = whitespace.replace(line.trim(), " ").take(MAX_LINE_CHARS)

    private fun trimBlankEdges(lines: List<String>): List<String> {
        var a = 0
        var b = lines.size
        while (a < b && lines[a].isBlank()) a++
        while (b > a && lines[b - 1].isBlank()) b--
        return lines.subList(a, b)
    }

    private fun levenshtein(
        a: String,
        b: String,
    ): Int {
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        return prev[b.length]
    }
}
