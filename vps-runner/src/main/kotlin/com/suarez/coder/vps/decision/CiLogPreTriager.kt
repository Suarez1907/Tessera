package com.suarez.coder.vps.decision

import com.suarez.coder.vps.evolution.JobLesson
import com.suarez.coder.vps.evolution.LessonCategory

/** Failure kinds found in a CI log. [lessonCategory] links the kind to a remembered lesson, or null when none fits. */
enum class CiFailureCategory(
    val lessonCategory: LessonCategory?,
) {
    COMPILE_ERROR(null),
    DEPENDENCY_RESOLUTION(null),
    TEST_FAILURE(LessonCategory.TEST_FAILURE),
    SANDBOX_BLOCK(LessonCategory.WORKTREE_SANDBOX_BLOCK),
    TIMEOUT(LessonCategory.WATCHDOG_STALL),
    UNKNOWN(null),
}

/**
 * A pre-triaged CI failure. [excerpt] is a short window around the first root-cause line. [logLines] and [logChars]
 * describe the original log, so the reduction can be measured.
 */
data class CiTriage(
    val category: CiFailureCategory,
    val excerpt: List<String>,
    val logLines: Int,
    val logChars: Int,
    val pastFix: JobLesson?,
    val pastFixScore: Float,
) {
    /** The compact block that replaces the full log in a repair prompt. */
    fun promptBlock(): String =
        buildString {
            appendLine("CI failure: ${category.name} (excerpt of ${excerpt.size} of $logLines log lines)")
            excerpt.forEach { appendLine(it) }
            pastFix?.let { appendLine("Past fix (${it.category.name}): ${it.guidance}") }
        }.trimEnd()
}

/**
 * Reduces a large Gradle or CI log to a category, a root-cause excerpt of at most [maxExcerptLines] lines, and the most
 * similar past fix. This is a pure function of its inputs, so the same log always gives the same triage.
 */
class CiLogPreTriager(
    private val maxExcerptLines: Int = MAX_EXCERPT_LINES,
    private val maxLineChars: Int = MAX_LINE_CHARS,
    private val minLessonScore: Float = MIN_LESSON_SCORE,
) {
    init {
        require(maxExcerptLines > 0 && maxLineChars > 0) { "excerpt limits must be positive" }
    }

    fun triage(
        log: String,
        lessons: List<JobLesson> = emptyList(),
    ): CiTriage {
        val lines = log.lines()
        val (category, anchor) = detect(lines)
        val excerpt = window(lines, anchor, tail = category == CiFailureCategory.UNKNOWN && anchor == NO_MATCH)
        val (pastFix, score) = bestPastFix(category, excerpt.joinToString("\n"), lessons)
        return CiTriage(
            category = category,
            excerpt = excerpt,
            logLines = if (log.isBlank()) 0 else lines.size,
            logChars = log.length,
            pastFix = pastFix,
            pastFixScore = score,
        )
    }

    private fun detect(lines: List<String>): Pair<CiFailureCategory, Int> {
        for ((category, pattern) in PATTERNS) {
            val index = lines.indexOfFirst { pattern.containsMatchIn(it) }
            if (index >= 0) return category to index
        }
        val wentWrong = lines.indexOfFirst { it.contains("What went wrong") }
        if (wentWrong >= 0) return CiFailureCategory.UNKNOWN to wentWrong
        val lastGeneric = lines.indexOfLast { GENERIC_FAILURE.containsMatchIn(it) }
        return CiFailureCategory.UNKNOWN to (if (lastGeneric >= 0) lastGeneric else NO_MATCH)
    }

    /** Up to [maxExcerptLines] lines with the anchor near the top, or the log tail when there is no anchor. */
    private fun window(
        lines: List<String>,
        anchor: Int,
        tail: Boolean,
    ): List<String> {
        if (lines.isEmpty()) return emptyList()
        val start =
            when {
                tail -> (lines.size - maxExcerptLines).coerceAtLeast(0)
                // Near the end of the log there is more to see before the anchor than after it.
                else -> minOf(anchor - CONTEXT_BEFORE, lines.size - maxExcerptLines).coerceAtLeast(0)
            }
        val end = (start + maxExcerptLines).coerceAtMost(lines.size)
        return lines.subList(start, end).map { it.trimEnd().take(maxLineChars) }.filter { it.isNotEmpty() }
    }

    private fun bestPastFix(
        category: CiFailureCategory,
        excerpt: String,
        lessons: List<JobLesson>,
    ): Pair<JobLesson?, Float> {
        val candidates = lessons.filter { it.category != LessonCategory.SUCCESS_HIGH_CACHE }
        if (candidates.isEmpty() || excerpt.isBlank()) return null to 0f
        val similarity = TextSimilarity.similarity(excerpt, candidates.map { "${it.category.name} ${it.signature} ${it.guidance}" })
        val adjusted =
            candidates.indices.map { i ->
                val sameKind = category.lessonCategory != null && candidates[i].category == category.lessonCategory
                (similarity[i] + if (sameKind) CATEGORY_BONUS else 0.0).coerceAtMost(1.0)
            }
        val best = adjusted.indices.maxByOrNull { adjusted[it] } ?: return null to 0f
        val score = adjusted[best].toFloat()
        return if (score >= minLessonScore) candidates[best] to score else null to score
    }

    companion object {
        const val MAX_EXCERPT_LINES = 20
        const val MAX_LINE_CHARS = 300
        const val MIN_LESSON_SCORE = 0.20f

        /** Added to the text similarity when a lesson has the same failure kind. */
        const val CATEGORY_BONUS = 0.15

        private const val CONTEXT_BEFORE = 3
        private const val NO_MATCH = -1

        /** Checked in this order. The first kind with any matching line wins. */
        private val PATTERNS: List<Pair<CiFailureCategory, Regex>> =
            listOf(
                CiFailureCategory.COMPILE_ERROR to Regex("""^e: |: error: |Compilation error"""),
                CiFailureCategory.DEPENDENCY_RESOLUTION to
                    Regex("""Could not (?:resolve|find|determine)|Plugin \[id: .*\] was not found""", RegexOption.IGNORE_CASE),
                CiFailureCategory.TEST_FAILURE to Regex("""\bFAILED\b|AssertionError|AssertionFailedError|Tests? failed|failing tests"""),
                CiFailureCategory.SANDBOX_BLOCK to
                    Regex(
                        """ENGELLENDİ|engellendi|outside (?:the )?worktree|host-escape|sandbox (?:blocked|denied|violation)""",
                        RegexOption.IGNORE_CASE,
                    ),
                CiFailureCategory.TIMEOUT to
                    Regex("""watchdog|timed out|timeout exceeded|ilerleme yok""", RegexOption.IGNORE_CASE),
            )

        private val GENERIC_FAILURE = Regex("""error|exception|failed""", RegexOption.IGNORE_CASE)
    }
}
