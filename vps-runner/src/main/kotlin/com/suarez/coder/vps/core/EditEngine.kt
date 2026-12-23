package com.suarez.coder.vps.core

import com.suarez.coder.vps.edit.TolerantBlockMatcher

/**
 * Applies a search-and-replace edit the way a weak model writes it. An exact match always wins; after that come copied
 * line numbers and small whitespace drift. Text that fits two places is never guessed. A failed edit answers with the
 * lines that come closest, so the model can correct it without reading the file again.
 */
internal object EditEngine {
    sealed class Outcome {
        data class Applied(
            val content: String,
            /** What had to be tolerated, or blank for an exact match. */
            val note: String = "",
        ) : Outcome()

        data class Rejected(
            val reason: String,
        ) : Outcome()
    }

    private val LINE_NUMBER = Regex("""^\s*\d+\s?[|:]\s?""")
    private val NUMBERED = Regex("""^\s*\d+(?: \| ?|\|)""")
    private const val NEAREST_CONTEXT = 3
    private const val MAX_NEAREST_LINES = 40
    private const val MIN_SIMILARITY = 0.35

    /** The share of a line that has to be the same before a difference in it is pointed out. */
    private const val MIN_SHARED = 0.7
    private const val DIFFERENCE_CONTEXT = 12
    private const val MAX_DIFFERENCE = 100

    /** A comment that stands for code the model did not write out, such as `// ... existing code ...`. */
    private val PLACEHOLDER =
        Regex("""(?im)^\s*(?://|#|/\*|<!--|\*|--)\s*(?:\.{3}|…)\s*(?:\(?\s*)?(?:existing|rest|remaining|unchanged|other|same|previous|keep|as before|omitted)\b.*$""")

    fun apply(
        content: String,
        oldText: String,
        newText: String,
        replaceAll: Boolean = false,
    ): Outcome {
        if (oldText.isEmpty()) return Outcome.Rejected("old_string must not be empty. Use write_file for a new file.")
        if (oldText == newText) return Outcome.Rejected("old_string and new_string are the same, so nothing would change.")
        placeholderIn(newText, content)?.let { return Outcome.Rejected("new_string has the placeholder line `$it`. Write the real code; text outside old_string stays as it is.") }

        val exact = occurrences(content, oldText)
        if (exact.size == 1 || (replaceAll && exact.isNotEmpty())) {
            if (exact.size == 1) return tolerant(content, oldText, newText)
            return Outcome.Applied(content.replace(oldText, newText), "replaced ${exact.size} places")
        }
        if (exact.size > 1) return ambiguous(content, exact)

        val plainOld = withoutLineNumbers(oldText)
        val plainNew = withoutLineNumbers(newText) ?: newText
        if (plainOld != null && plainOld.isNotBlank()) {
            val retry = tolerant(content, plainOld, plainNew)
            if (retry is Outcome.Applied) return retry.copy(note = "ignored the line numbers in old_string")
        }
        val outcome = tolerant(content, oldText, newText)
        val withoutBar = if (outcome is Outcome.Rejected) withoutSeparator(oldText, newText) else null
        val retry = withoutBar?.let { (old, new) -> tolerant(content, old, new) }
        return if (retry is Outcome.Applied) retry.copy(note = "ignored the | after the line number in old_string") else outcome
    }

    private fun tolerant(
        content: String,
        oldText: String,
        newText: String,
    ): Outcome =
        when (val result = TolerantBlockMatcher.replaceOnce(content, oldText, newText)) {
            is TolerantBlockMatcher.Result.Applied ->
                Outcome.Applied(
                    result.text,
                    when (result.strategy) {
                        TolerantBlockMatcher.Strategy.EXACT -> ""
                        TolerantBlockMatcher.Strategy.LINE_ENDINGS -> "ignored a line-ending difference"
                        TolerantBlockMatcher.Strategy.TRAILING_WHITESPACE -> "ignored trailing spaces"
                        TolerantBlockMatcher.Strategy.INDENTATION, TolerantBlockMatcher.Strategy.UNEVEN_INDENTATION -> "ignored an indentation difference and indented new_string to match the file"
                    },
                )
            is TolerantBlockMatcher.Result.Ambiguous -> Outcome.Rejected("old_string fits ${result.count} places. Add lines around it so it fits only one.")
            is TolerantBlockMatcher.Result.NotFound -> Outcome.Rejected(notFound(content, oldText, newText))
        }

    private fun ambiguous(
        content: String,
        at: List<Int>,
    ): Outcome {
        val lines = at.take(8).joinToString(", ") { lineOf(content, it).toString() }
        return Outcome.Rejected("old_string fits ${at.size} places (lines $lines). Add lines around it so it fits only one, or pass replace_all=true to change all of them.")
    }

    private fun notFound(
        content: String,
        oldText: String,
        newText: String,
    ): String {
        if (newText.isNotBlank() && newText.trim().length > 20 && occurrences(content, newText.trim()).size == 1) {
            return "old_string is not in the file, but new_string is already there (line ${lineOf(content, content.indexOf(newText.trim()))}). The edit may be done already."
        }
        val nearest = nearestLines(content, oldText) ?: return "old_string is not in the file. Read the lines you want to change and copy them exactly."
        val shown = nearest.joinToString("\n") { (i, line) -> "${i + 1}|${line.take(300)}" }
        val difference = differenceTo(nearest, oldText)?.let { "$it\n" }.orEmpty()
        return "old_string is not in the file. The closest lines are:\n$shown\n${difference}Copy the text exactly (without line numbers) and send the edit again."
    }

    /** The first line of [oldText] that is almost in [nearest], and how it differs. A model reads over one character and sends the same text again. */
    private fun differenceTo(
        nearest: List<IndexedValue<String>>,
        oldText: String,
    ): String? {
        val lines = nearest.map { IndexedValue(it.index, it.value.trim()) }
        val old = (withoutLineNumbers(oldText) ?: oldText).lines()
        val wanted = old.map { it.trim() }.firstOrNull { line -> line.length > 2 && lines.none { it.value == line } } ?: return indentDifference(nearest, old)
        val (i, there) = lines.maxBy { sharedEnds(it.value, wanted).let { (start, end) -> start + end } }
        val (start, end) = sharedEnds(there, wanted)
        if (start + end < MIN_SHARED * maxOf(there.length, wanted.length)) return null

        fun around(text: String): String = text.substring((start - DIFFERENCE_CONTEXT).coerceAtLeast(0), (text.length - end + DIFFERENCE_CONTEXT).coerceAtMost(text.length)).take(MAX_DIFFERENCE)
        return "Line ${i + 1} has `${around(there)}` where old_string has `${around(wanted)}`."
    }

    private fun indentDifference(
        nearest: List<IndexedValue<String>>,
        old: List<String>,
    ): String? {
        val wrong = old.drop(1).firstOrNull { line -> line.isNotBlank() && nearest.none { it.value.trimEnd() == line.trimEnd() } } ?: return null
        val (i, there) = nearest.firstOrNull { it.value.trim() == wrong.trim() } ?: return null

        fun depth(line: String): Int = line.length - line.trimStart().length
        return "Line ${i + 1} is indented by ${depth(there)}, in old_string by ${depth(wrong)}."
    }

    /** How many characters [a] and [b] share at the start, and how many of the others at the end. */
    private fun sharedEnds(
        a: String,
        b: String,
    ): Pair<Int, Int> {
        val start = a.commonPrefixWith(b).length
        return start to a.drop(start).commonSuffixWith(b.drop(start)).length
    }

    /** The window of the file that shares the most lines with [oldText]. */
    private fun nearestLines(
        content: String,
        oldText: String,
    ): List<IndexedValue<String>>? {
        val fileLines = content.lines()
        val wanted = (withoutLineNumbers(oldText) ?: oldText).lines().map { it.trim() }.filter { it.length > 2 }
        if (wanted.isEmpty()) return null
        val size = wanted.size.coerceAtMost(MAX_NEAREST_LINES)
        val wantedSet = wanted.toHashSet()
        val wantedTokens = wanted.flatMap { tokens(it) }.toHashSet()
        var bestScore = 0.0
        var bestStart = -1
        val exactHits = IntArray(fileLines.size) { if (fileLines[it].trim() in wantedSet) 1 else 0 }
        val tokenHits =
            DoubleArray(fileLines.size) { i ->
                val here = tokens(fileLines[i])
                if (here.isEmpty()) 0.0 else here.count { it in wantedTokens }.toDouble() / here.size
            }
        for (start in fileLines.indices) {
            val end = minOf(start + size, fileLines.size)
            var score = 0.0
            for (i in start until end) score += if (exactHits[i] == 1) 1.0 else tokenHits[i] * 0.6
            score /= size
            if (score > bestScore) {
                bestScore = score
                bestStart = start
            }
        }
        if (bestStart < 0 || bestScore < MIN_SIMILARITY) return null
        val from = (bestStart - NEAREST_CONTEXT).coerceAtLeast(0)
        val to = minOf(bestStart + size + NEAREST_CONTEXT, fileLines.size, from + MAX_NEAREST_LINES)
        return (from until to).map { IndexedValue(it, fileLines[it]) }
    }

    private fun tokens(line: String): List<String> = TOKEN.findAll(line).map { it.value }.toList()

    private val TOKEN = Regex("""\w{2,}""")

    /** [text] without the `12|` that read_file puts before each line, or null unless every non-blank line has one. */
    private fun withoutLineNumbers(text: String): String? {
        val lines = text.split("\n")
        val filled = lines.filter { it.isNotBlank() }
        if (filled.isEmpty() || !filled.all { LINE_NUMBER.containsMatchIn(it) } || filled.none { NUMBERED.containsMatchIn(it) }) return null
        return lines.joinToString("\n") { it.replaceFirst(NUMBERED, "") }
    }

    /**
     * Both texts without the `|` that read_file puts between number and line, or null when it is not on every line. In a
     * table, where `7|| a | b |` shows the row `| a | b |`, a model easily takes it for part of the row.
     */
    private fun withoutSeparator(
        oldText: String,
        newText: String,
    ): Pair<String, String>? {
        val lines = oldText.split("\n").filter { it.isNotBlank() }
        val copied = if (lines.all { it.startsWith("||") }) "||" else "|"
        if (lines.isEmpty() || !lines.all { it.startsWith(copied) }) return null

        fun clean(text: String): String = text.split("\n").joinToString("\n") { if (it.startsWith(copied)) it.drop(1) else it }
        return clean(oldText) to clean(newText)
    }

    /** The first placeholder line in [text] that [existing] does not already have. */
    fun placeholderIn(
        text: String,
        existing: String?,
    ): String? = PLACEHOLDER.findAll(text).map { it.value.trim() }.firstOrNull { existing == null || !existing.contains(it) }?.take(120)

    private fun occurrences(
        text: String,
        needle: String,
    ): List<Int> {
        val out = ArrayList<Int>()
        var at = text.indexOf(needle)
        while (at >= 0) {
            out += at
            at = text.indexOf(needle, at + needle.length)
        }
        return out
    }

    fun lineOf(
        text: String,
        offset: Int,
    ): Int = text.substring(0, offset.coerceIn(0, text.length)).count { it == '\n' } + 1

    /**
     * A warning when an edit changed how many brackets stay open in a file that was balanced before it. Strings, character
     * literals and comments do not count.
     */
    fun bracketWarning(
        path: String,
        before: String,
        after: String,
    ): String? {
        if (path.substringAfterLast('.').lowercase() !in BRACE_LANGUAGES) return null
        val old = openBrackets(before)
        val new = openBrackets(after)
        val broken = BRACKETS.keys.filter { (old[it] ?: 0) == 0 && (new[it] ?: 0) != 0 }
        if (broken.isEmpty()) return null
        return broken.joinToString("; ", prefix = "Brackets are now unbalanced: ") { open ->
            val n = new.getValue(open)
            if (n > 0) "$n '$open' never closed" else "${-n} '${BRACKETS[open]}' too many"
        } + ". Check the end of your edit."
    }

    private val BRACE_LANGUAGES = setOf("kt", "kts", "java", "rs", "ts", "tsx", "js", "jsx", "go", "c", "cpp", "h", "cs", "swift", "gradle", "json")
    private val BRACKETS = mapOf('{' to '}', '(' to ')', '[' to ']')

    private fun openBrackets(text: String): Map<Char, Int> {
        val count = HashMap<Char, Int>()
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            when {
                text.startsWith("//", i) -> i = text.indexOf('\n', i).let { if (it < 0) n else it }
                text.startsWith("/*", i) -> i = text.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                text.startsWith("\"\"\"", i) -> i = text.indexOf("\"\"\"", i + 3).let { if (it < 0) n else it + 3 }
                c == '"' -> i = endOfString(text, i)
                // A character literal such as '{' or '\''; a lifetime such as 'a is left alone.
                c == '\'' && i + 2 < n && (text[i + 2] == '\'' || text[i + 1] == '\\') -> i = text.indexOf('\'', if (text[i + 1] == '\\') i + 3 else i + 2).let { if (it < 0) n else it + 1 }
                else -> {
                    BRACKETS.forEach { (open, close) ->
                        if (c == open) count.merge(open, 1, Int::plus)
                        if (c == close) count.merge(open, -1, Int::plus)
                    }
                    i++
                }
            }
        }
        return count
    }

    /** The index after a one-line string that starts at [start]; `${...}` inside it is skipped as a whole. */
    private fun endOfString(
        text: String,
        start: Int,
    ): Int {
        var i = start + 1
        var depth = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\\' -> i++
                c == '\n' && depth == 0 -> return i
                depth == 0 && text.startsWith("\${", i) -> {
                    depth = 1
                    i++
                }
                depth > 0 && c == '{' -> depth++
                depth > 0 && c == '}' -> depth--
                depth == 0 && c == '"' -> return i + 1
            }
            i++
        }
        return text.length
    }
}
