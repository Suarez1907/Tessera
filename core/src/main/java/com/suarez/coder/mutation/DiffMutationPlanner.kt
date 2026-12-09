package com.suarez.coder.mutation

import org.json.JSONArray
import org.json.JSONObject

/** Mutation operator family applied to a single production line. */
enum class MutationOperatorKind {
    RELATIONAL_BOUNDARY,
    EQUALITY_INVERSION,
    BOOLEAN_LOGIC,
    ARITHMETIC_SIGN,
    GUARD_NEGATION,
}

/** One synthetic mutant: a single-line rewrite of an added/modified production line. */
data class SyntheticMutant(
    val id: String,
    val filePath: String,
    val lineNumber: Int,
    val operatorKind: MutationOperatorKind,
    val originalLine: String,
    val mutatedLine: String,
)

/** Outcome classification of one mutant after the test run. */
enum class MutantStatus {
    KILLED,
    SURVIVED,
    COMPILE_ERROR,
    TIMEOUT,
}

/** Result of running the test suite against one [SyntheticMutant]. */
data class MutantOutcome(
    val mutant: SyntheticMutant,
    val status: MutantStatus,
    val elapsedMs: Long,
    val detail: String = "",
)

/**
 * Aggregated mutation kill report.
 *
 * [killScorePercent] excludes compile errors (and timeouts) from the denominator:
 * `if (killed + survived == 0) 100 else (killed * 100) / (killed + survived)`.
 */
data class MutationKillReport(
    val totalAttempted: Int,
    val killed: Int,
    val survived: Int,
    val compileErrors: Int,
    val timeouts: Int,
    val killScorePercent: Int,
    val outcomes: List<MutantOutcome>,
) {
    /** Compact Markdown card for the Draft PR body / SSE summary. No secrets, only mutant metadata. */
    fun renderMarkdownCard(): String =
        buildString {
            appendLine("**Kill Score: $killScorePercent%**")
            appendLine(
                "- Attempted: $totalAttempted · Killed: $killed · Survived: $survived · " +
                    "Compile errors: $compileErrors · Timeouts: $timeouts",
            )
            val survivedOutcomes = outcomes.filter { it.status == MutantStatus.SURVIVED }
            if (survivedOutcomes.isNotEmpty()) {
                appendLine("- Survived mutants:")
                survivedOutcomes.forEach { o ->
                    appendLine("  - `${o.mutant.filePath}:${o.mutant.lineNumber}` (${o.mutant.operatorKind.name})")
                }
            }
        }.trimEnd()

    fun toJson(): JSONObject {
        val arr = JSONArray()
        outcomes.forEach { o ->
            arr.put(
                JSONObject()
                    .put("id", o.mutant.id)
                    .put("filePath", o.mutant.filePath)
                    .put("lineNumber", o.mutant.lineNumber)
                    .put("operatorKind", o.mutant.operatorKind.name)
                    .put("status", o.status.name)
                    .put("elapsedMs", o.elapsedMs)
                    .put("detail", o.detail),
            )
        }
        return JSONObject()
            .put("totalAttempted", totalAttempted)
            .put("killed", killed)
            .put("survived", survived)
            .put("compileErrors", compileErrors)
            .put("timeouts", timeouts)
            .put("killScorePercent", killScorePercent)
            .put("outcomes", arr)
    }

    companion object {
        /** Kill-score formula: compile errors excluded from the denominator; empty denominator = 100. */
        fun killScorePercent(
            killed: Int,
            survived: Int,
        ): Int = if (killed + survived == 0) 100 else (killed * 100) / (killed + survived)

        fun fromOutcomes(outcomes: List<MutantOutcome>): MutationKillReport {
            val killed = outcomes.count { it.status == MutantStatus.KILLED }
            val survived = outcomes.count { it.status == MutantStatus.SURVIVED }
            return MutationKillReport(
                totalAttempted = outcomes.size,
                killed = killed,
                survived = survived,
                compileErrors = outcomes.count { it.status == MutantStatus.COMPILE_ERROR },
                timeouts = outcomes.count { it.status == MutantStatus.TIMEOUT },
                killScorePercent = killScorePercent(killed, survived),
                outcomes = outcomes,
            )
        }
    }
}

/**
 * Pure-JVM, diff-scoped mutant planner.
 *
 * Only added/modified production lines under `src/main/` (`.kt`/`.java`) are mutated.
 * Test files, imports, package declarations, comments, annotations and string-literal-only
 * lines are skipped. Selection is deterministic: files sorted by path, lines by number,
 * candidates spread round-robin across files up to `maxMutants.coerceIn(1, 12)`.
 */
object DiffMutationPlanner {
    const val MIN_MUTANTS = 1
    const val MAX_MUTANTS = 12
    const val DEFAULT_MAX_MUTANTS = 6

    fun generateMutants(
        changedFiles: Map<String, Pair<String, Set<Int>>>,
        maxMutants: Int = DEFAULT_MAX_MUTANTS,
    ): List<SyntheticMutant> {
        val cap = maxMutants.coerceIn(MIN_MUTANTS, MAX_MUTANTS)
        // Per-file candidate queues (deterministic order), then round-robin across files.
        val perFile: List<List<Pair<Int, Pair<String, MutationOperatorKind>>>> =
            changedFiles.entries
                .sortedBy { it.key }
                .mapNotNull { (path, contentAndLines) ->
                    if (!isProductionSourcePath(path)) return@mapNotNull null
                    val (content, changedLines) = contentAndLines
                    val lines = content.split('\n')
                    val candidates =
                        changedLines.sorted().mapNotNull { lineNo ->
                            val raw = lines.getOrNull(lineNo - 1) ?: return@mapNotNull null
                            mutateLine(raw)?.let { lineNo to it }
                        }
                    candidates.takeIf { it.isNotEmpty() }
                }
        if (perFile.isEmpty()) return emptyList()
        val picked = ArrayList<Pair<String, Pair<Int, Pair<String, MutationOperatorKind>>>>()
        // Paths aligned to perFile order (both sorted by path, empties removed).
        val alignedPaths =
            changedFiles.entries
                .sortedBy { it.key }
                .mapNotNull { (path, contentAndLines) ->
                    if (!isProductionSourcePath(path)) return@mapNotNull null
                    val (content, changedLines) = contentAndLines
                    val lines = content.split('\n')
                    val has = changedLines.any { ln -> lines.getOrNull(ln - 1)?.let { mutateLine(it) != null } == true }
                    if (has) path else null
                }
        var round = 0
        while (picked.size < cap) {
            var progressed = false
            for ((idx, queue) in perFile.withIndex()) {
                if (picked.size >= cap) break
                val cand = queue.getOrNull(round) ?: continue
                picked += alignedPaths[idx] to cand
                progressed = true
            }
            if (!progressed) break
            round++
        }
        return picked.mapIndexed { i, (path, cand) ->
            val (lineNo, mutated) = cand
            val original = changedFiles.getValue(path).first.split('\n')[lineNo - 1]
            SyntheticMutant(
                id = "M${i + 1}",
                filePath = path,
                lineNumber = lineNo,
                operatorKind = mutated.second,
                originalLine = original,
                mutatedLine = mutated.first,
            )
        }
    }

    /** Builds a [MutationKillReport] from outcomes using the canonical kill-score formula. */
    fun buildReport(outcomes: List<MutantOutcome>): MutationKillReport = MutationKillReport.fromOutcomes(outcomes)

    fun isProductionSourcePath(path: String): Boolean {
        val normalized = path.replace('\\', '/').trim().removePrefix("./")
        if (!normalized.contains("src/main/")) return false
        if (normalized.contains("/src/test/") || normalized.contains("src/test/")) return false
        if (!normalized.endsWith(".kt") && !normalized.endsWith(".java")) return false
        val name = normalized.substringAfterLast('/')
        if (name.endsWith("Test.kt") || name.endsWith("Test.java") || name.endsWith("Tests.kt")) return false
        return true
    }

    /**
     * Returns the mutated line + operator kind, or null when the line must be skipped
     * (blank, import/package, comment, annotation, string-literal-only, or no operator).
     * Operators inside string/char literals are never mutated.
     */
    internal fun mutateLine(rawLine: String): Pair<String, MutationOperatorKind>? {
        val trimmed = rawLine.trim()
        if (trimmed.isBlank()) return null
        if (trimmed.startsWith("import ") || trimmed.startsWith("package ")) return null
        if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*") || trimmed.startsWith("@")) return null
        val masked = maskLiterals(rawLine)
        if (masked.isBlank()) return null
        // String-literal-only line: nothing left outside literals except punctuation/whitespace.
        if (masked.trim().all { it.isWhitespace() || it in "{}();," }) return null

        // 1) Relational boundary: >= -> >, <= -> <, > -> >=, < -> <=
        relationalRegex.find(masked)?.let { m ->
            val replacement =
                when (m.value) {
                    ">=" -> ">"
                    "<=" -> "<"
                    ">" -> ">="
                    else -> "<="
                }
            return applyReplacement(rawLine, m.range, replacement) to MutationOperatorKind.RELATIONAL_BOUNDARY
        }
        // 2) Equality inversion: == -> !=, != -> ==
        equalityRegex.find(masked)?.let { m ->
            val replacement = if (m.value == "==") "!=" else "=="
            return applyReplacement(rawLine, m.range, replacement) to MutationOperatorKind.EQUALITY_INVERSION
        }
        // 3) Boolean logic: && -> ||, || -> &&
        booleanRegex.find(masked)?.let { m ->
            val replacement = if (m.value == "&&") "||" else "&&"
            return applyReplacement(rawLine, m.range, replacement) to MutationOperatorKind.BOOLEAN_LOGIC
        }
        // 4) Guard negation: if ( -> if (!, while/require/check likewise.
        guardRegex.find(masked)?.let { m ->
            val insertAt = m.range.last // index of '('
            if (masked.getOrNull(insertAt + 1) == '!') return null
            val mutated = rawLine.substring(0, insertAt + 1) + "!" + rawLine.substring(insertAt + 1)
            return mutated to MutationOperatorKind.GUARD_NEGATION
        }
        // 5) Arithmetic sign: a + b -> a - b, a - b -> a + b (standalone operators only).
        arithmeticRegex.find(masked)?.let { m ->
            val replacement = if (m.value == "+") "-" else "+"
            return applyReplacement(rawLine, m.range, replacement) to MutationOperatorKind.ARITHMETIC_SIGN
        }
        return null
    }

    private fun applyReplacement(
        line: String,
        range: IntRange,
        replacement: String,
    ): String = line.substring(0, range.first) + replacement + line.substring(range.last + 1)

    /** Replaces string/char literal contents with spaces (same length) so operators inside literals are invisible. */
    private fun maskLiterals(line: String): String {
        val out = StringBuilder(line.length)
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' && line.startsWith("\"\"\"", i) -> {
                    val end = line.indexOf("\"\"\"", i + 3)
                    val stop = if (end < 0) line.length else end + 3
                    repeat(stop - i) { out.append(' ') }
                    i = stop
                }

                c == '"' || c == '\'' -> {
                    val quote = c
                    out.append(' ')
                    i++
                    while (i < line.length) {
                        val ch = line[i]
                        out.append(' ')
                        i++
                        if (ch == '\\' && i < line.length) {
                            out.append(' ')
                            i++
                        } else if (ch == quote) {
                            break
                        }
                    }
                }

                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    // >= / <= first, then bare > / < not part of >=, <=, ->, =>, >>, <<
    private val relationalRegex = Regex(">=(?![=])|<=|(?<![<>=!+\\-*/%&|^])>(?![>=])|(?<![<>=!+\\-*/%&|^])<(?![<=])")
    private val equalityRegex = Regex("(?<![=!<>])==(?!=)|!=(?!=)")
    private val booleanRegex = Regex("&&|\\|\\|")
    private val guardRegex = Regex("\\b(if|while|require|check)\\s*\\(")

    // Standalone + / - : not ++, --, +=, -=, ->, .. and not part of a number exponent.
    private val arithmeticRegex = Regex("(?<![+\\-*/%<>=!&|^~])([+\\-])(?![+\\-*/%<>=!&|^~])")
}
