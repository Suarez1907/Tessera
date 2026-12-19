package com.suarez.coder.vps.harness

/**
 * P21b: deterministic multi-tier search/replace block matcher for cheap-model patches.
 *
 * Tiers (first tier with at least one hit decides; more than one hit is never applied):
 *  1. exact substring match
 *  2. line-wise match ignoring CRLF/LF and trailing whitespace, and blank edge lines of the search block
 *  3. line-wise match ignoring indentation (same line count, every line equal after trim);
 *     the replacement is re-indented by the indentation delta of the first non-blank line
 *
 * Feature flag `TESSERA_FUZZY_PATCH=on`, default OFF. Fail-open: any exception yields [Result.Failed]
 * and the original content is never modified.
 */
object FuzzyPatchMatcher {
    const val ENV_FLAG = "TESSERA_FUZZY_PATCH"

    sealed class Result {
        /** The block was replaced; [tier] is 1..3. */
        data class Applied(
            val content: String,
            val tier: Int,
        ) : Result()

        data object NoMatch : Result()

        /** More than one candidate location matched at [tier]; nothing was changed. */
        data class AmbiguousMatch(
            val candidates: Int,
            val tier: Int,
        ) : Result()

        /** Feature flag is off; caller keeps its existing behavior. */
        data object Disabled : Result()

        /** Unexpected exception; caller keeps its existing behavior. */
        data class Failed(
            val reason: String,
        ) : Result()
    }

    fun isEnabled(env: Map<String, String> = System.getenv()): Boolean =
        try {
            env[ENV_FLAG]?.trim()?.equals("on", ignoreCase = true) == true
        } catch (_: Exception) {
            false
        }

    fun apply(
        original: String,
        search: String,
        replace: String,
        env: Map<String, String> = System.getenv(),
    ): Result {
        if (!isEnabled(env)) return Result.Disabled
        return try {
            applyUnchecked(original, search, replace)
        } catch (e: Exception) {
            Result.Failed(e.javaClass.simpleName + ": " + (e.message ?: ""))
        }
    }

    private class Line(
        val body: String,
        val ending: String,
    )

    private fun splitLines(text: String): List<Line> {
        val out = ArrayList<Line>()
        var start = 0
        while (start < text.length) {
            val nl = text.indexOf('\n', start)
            val end = if (nl < 0) text.length else nl + 1
            val raw = text.substring(start, end)
            val ending =
                when {
                    raw.endsWith("\r\n") -> "\r\n"
                    raw.endsWith("\n") -> "\n"
                    else -> ""
                }
            out += Line(raw.substring(0, raw.length - ending.length), ending)
            start = end
        }
        return out
    }

    private fun applyUnchecked(
        original: String,
        search: String,
        replace: String,
    ): Result {
        if (search.isBlank()) return Result.NoMatch

        // Tier 1
        val hits = ArrayList<Int>()
        var from = 0
        while (true) {
            val i = original.indexOf(search, from)
            if (i < 0) break
            hits += i
            from = i + 1
        }
        if (hits.size == 1) {
            val i = hits[0]
            return Result.Applied(original.substring(0, i) + replace + original.substring(i + search.length), 1)
        }
        if (hits.size > 1) return Result.AmbiguousMatch(hits.size, 1)

        val fileLines = splitLines(original)
        val searchLines = splitLines(search).toMutableList()
        while (searchLines.isNotEmpty() && searchLines.first().body.isBlank()) searchLines.removeAt(0)
        while (searchLines.isNotEmpty() && searchLines.last().body.isBlank()) searchLines.removeAt(searchLines.size - 1)
        if (searchLines.isEmpty()) return Result.NoMatch
        val replaceLines = splitLines(replace).map { it.body }

        // Tier 2
        val t2 = windows(fileLines, searchLines) { a, b -> a.trimEnd() == b.trimEnd() }
        if (t2.size == 1) return Result.Applied(splice(fileLines, t2[0], searchLines.size, replaceLines), 2)
        if (t2.size > 1) return Result.AmbiguousMatch(t2.size, 2)

        // Tier 3
        val t3 = windows(fileLines, searchLines) { a, b -> a.trim() == b.trim() }
        if (t3.size == 1) {
            val at = t3[0]
            val searchIndent = indentOf(searchLines.first().body)
            val fileIndent = indentOf(fileLines[at].body)
            val adjusted =
                replaceLines.map { l ->
                    when {
                        l.isBlank() -> l
                        l.startsWith(searchIndent) -> fileIndent + l.substring(searchIndent.length)
                        else -> l
                    }
                }
            return Result.Applied(splice(fileLines, at, searchLines.size, adjusted), 3)
        }
        if (t3.size > 1) return Result.AmbiguousMatch(t3.size, 3)
        return Result.NoMatch
    }

    private fun indentOf(s: String): String = s.takeWhile { it == ' ' || it == '\t' }

    private fun windows(
        file: List<Line>,
        search: List<Line>,
        eq: (String, String) -> Boolean,
    ): List<Int> {
        val out = ArrayList<Int>()
        var i = 0
        while (i + search.size <= file.size) {
            var ok = true
            for (j in search.indices) {
                if (!eq(file[i + j].body, search[j].body)) {
                    ok = false
                    break
                }
            }
            if (ok) out += i
            i++
        }
        return out
    }

    private fun splice(
        file: List<Line>,
        at: Int,
        count: Int,
        replacement: List<String>,
    ): String {
        val sb = StringBuilder()
        for (k in 0 until at) sb.append(file[k].body).append(file[k].ending)
        val eol = file[at].ending.ifEmpty { "\n" }
        val lastEnding = file[at + count - 1].ending
        replacement.forEachIndexed { idx, l ->
            sb.append(l)
            sb.append(if (idx == replacement.lastIndex) lastEnding else eol)
        }
        for (k in at + count until file.size) sb.append(file[k].body).append(file[k].ending)
        return sb.toString()
    }
}
