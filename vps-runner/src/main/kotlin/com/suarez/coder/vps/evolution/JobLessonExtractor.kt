package com.suarez.coder.vps.evolution

import com.suarez.coder.vps.chat.VpsJobLifecycle
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale

/** Root cause of a terminal VPS job, or the reason a completed job is worth remembering. */
enum class LessonCategory(val guidance: String) {
    HTTP_400_ORPHAN_TOOL(
        "A tool result reached the provider without its assistant tool_call. Drop orphan tool messages before the next request.",
    ),
    HTTP_404_MODEL_NOT_FOUND(
        "The provider does not serve the configured model id. Check the model name and base URL, or switch the binding.",
    ),
    WORKTREE_SANDBOX_BLOCK(
        "A shell command tried to reach outside the job worktree and was blocked. Use paths inside the worktree.",
    ),
    WATCHDOG_STALL(
        "The job made no measurable progress until the watchdog stopped it. Split the task into smaller steps or find the stalled call.",
    ),
    TEST_FAILURE(
        "Verification tests failed. Reproduce the failing test locally and fix its cause before the next push.",
    ),
    SUCCESS_HIGH_CACHE(
        "The job completed with high KV-cache reuse. Keep the same prompt prefix layout for similar tasks.",
    ),
    UNCLASSIFIED_FAILURE(
        "The job failed without a known signature. Read the job events before retrying.",
    ),
}

/**
 * One remembered outcome. [signature] is the normalized error text (or the repo and model for a success), so jobs with
 * the same root cause share a [lessonId]. [occurrences] is only set by [JobLessonLog.recent].
 */
data class JobLesson(
    val lessonId: String,
    val category: LessonCategory,
    val jobId: String,
    val repo: String,
    val branch: String,
    val model: String,
    val status: String,
    val signature: String,
    val guidance: String,
    val cacheHitPct: Int,
    val costUsd: Double,
    val recordedAtMs: Long,
    val occurrences: Int = 1,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("lessonId", lessonId)
            .put("category", category.name)
            .put("jobId", jobId)
            .put("repo", repo)
            .put("branch", branch)
            .put("model", model)
            .put("status", status)
            .put("signature", signature)
            .put("guidance", guidance)
            .put("cacheHitPct", cacheHitPct)
            .put("costUsd", costUsd)
            .put("recordedAtMs", recordedAtMs)

    companion object {
        /** Tolerant parse: an unknown category or a missing key yields null, so one bad line never hides the rest. */
        fun fromJson(o: JSONObject): JobLesson? =
            runCatching {
                JobLesson(
                    lessonId = o.getString("lessonId"),
                    category = LessonCategory.valueOf(o.getString("category")),
                    jobId = o.getString("jobId"),
                    repo = o.optString("repo"),
                    branch = o.optString("branch"),
                    model = o.optString("model"),
                    status = o.optString("status"),
                    signature = o.optString("signature"),
                    guidance = o.optString("guidance"),
                    cacheHitPct = o.optInt("cacheHitPct", 0),
                    costUsd = o.optDouble("costUsd", 0.0),
                    recordedAtMs = o.optLong("recordedAtMs", 0L),
                )
            }.getOrNull()
    }
}

/**
 * Turns a terminal job into at most one [JobLesson]. A job that is still running, was cancelled, or completed with a
 * normal cache hit rate yields no lesson. The result is a pure function of the lifecycle, so the same job always gives
 * the same lesson.
 */
object JobLessonExtractor {
    /** A completed job at or above this KV-cache hit rate is recorded as [LessonCategory.SUCCESS_HIGH_CACHE]. */
    const val HIGH_CACHE_PCT = 80

    /** Longest normalized signature kept. Longer error texts are cut, which keeps the log concise. */
    const val SIGNATURE_CHARS = 160

    private val FAILED_STATUSES = setOf("error", "failed", "hard_stop", "stopped")
    private val HTTP_404 = Regex("""LLM HTTP 404\b|model[ _]not[ _]found|model \S+ (?:does not exist|not found)""", RegexOption.IGNORE_CASE)
    private val HTTP_400 = Regex("""LLM HTTP 400\b""")
    private val ORPHAN_TOOL =
        Regex(
            """messages? with role .{0,3}tool|must be a response to a preceding|tool_call_id|orphan""",
            RegexOption.IGNORE_CASE,
        )
    private val SANDBOX_BLOCK =
        Regex(
            """ENGELLENDİ|engellendi|worktree d[ıi]ş[ıi]|outside (?:the )?worktree|host-escape|sandbox (?:blocked|denied|violation)""",
            RegexOption.IGNORE_CASE,
        )
    private val WATCHDOG = Regex("""watchdog|stagnation|\bstall|ilerleme yok""", RegexOption.IGNORE_CASE)
    private val TEST_FAILED =
        Regex(
            """\b(?:tests? failed|test failure|assertionerror|assertionfailederror|verification failed)\b|doğrulama komutu başarısız""",
            RegexOption.IGNORE_CASE,
        )
    private val HEX_ID = Regex("""\b[0-9a-f]{8,}\b""")
    private val CALL_ID = Regex("""call_[0-9A-Za-z]+""")
    private val DIGITS = Regex("""\d+""")
    private val WHITESPACE = Regex("""\s+""")

    /** The lesson for [lifecycle], or null when the job teaches nothing new. */
    fun extract(lifecycle: VpsJobLifecycle): JobLesson? {
        if (!lifecycle.terminal) return null
        val status = lifecycle.status.trim().lowercase(Locale.ROOT)
        val category: LessonCategory
        val signature: String
        when {
            status == "completed" -> {
                if (lifecycle.cacheHitPct < HIGH_CACHE_PCT) return null
                category = LessonCategory.SUCCESS_HIGH_CACHE
                signature = normalize("repo ${lifecycle.repo} model ${lifecycle.model}")
            }
            status in FAILED_STATUSES -> {
                category = classify(status, lifecycle.lastError)
                signature = normalize(lifecycle.lastError)
            }
            else -> return null
        }
        return JobLesson(
            lessonId = lessonIdFor(category, signature),
            category = category,
            jobId = lifecycle.jobId,
            repo = lifecycle.repo,
            branch = lifecycle.branch,
            model = lifecycle.model,
            status = lifecycle.status,
            signature = signature,
            guidance = category.guidance,
            cacheHitPct = lifecycle.cacheHitPct,
            costUsd = lifecycle.costUsd.takeIf { it.isFinite() && it > 0.0 } ?: 0.0,
            recordedAtMs = lifecycle.finishedAtMs.takeIf { it > 0L } ?: lifecycle.createdAtMs,
        )
    }

    /**
     * Failure category from the status and the redacted last error. The order runs from the most specific signature to
     * the least. A `hard_stop` status is a watchdog stop even when its text has no keyword.
     */
    internal fun classify(
        status: String,
        lastError: String,
    ): LessonCategory =
        when {
            HTTP_404.containsMatchIn(lastError) -> LessonCategory.HTTP_404_MODEL_NOT_FOUND
            HTTP_400.containsMatchIn(lastError) && ORPHAN_TOOL.containsMatchIn(lastError) -> LessonCategory.HTTP_400_ORPHAN_TOOL
            SANDBOX_BLOCK.containsMatchIn(lastError) -> LessonCategory.WORKTREE_SANDBOX_BLOCK
            status == "hard_stop" || WATCHDOG.containsMatchIn(lastError) -> LessonCategory.WATCHDOG_STALL
            TEST_FAILED.containsMatchIn(lastError) -> LessonCategory.TEST_FAILURE
            else -> LessonCategory.UNCLASSIFIED_FAILURE
        }

    /** Lowercase, with ids and numbers replaced by placeholders, so one root cause maps to one signature. */
    internal fun normalize(text: String): String =
        text
            .lowercase(Locale.ROOT)
            .replace(HEX_ID, "<id>")
            .replace(CALL_ID, "call_<id>")
            .replace(DIGITS, "#")
            .replace(WHITESPACE, " ")
            .trim()
            .take(SIGNATURE_CHARS)

    internal fun lessonIdFor(
        category: LessonCategory,
        signature: String,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("${category.name}|$signature".toByteArray(Charsets.UTF_8))
        return "lesson-" + digest.take(6).joinToString("") { "%02x".format(it) }
    }
}

/**
 * Bounded `job-lessons.jsonl` under a runner root. Each retained job is recorded at most once.
 * [recent] collapses lines that share a [JobLesson.lessonId] into one lesson with a count.
 */
class JobLessonLog(
    private val file: File,
) {
    private val lock = Any()
    /** Appends the lesson for a terminal [lifecycle]. Returns the lesson written, or null when there is none or the job is already logged. */
    fun record(lifecycle: VpsJobLifecycle): JobLesson? =
        synchronized(lock) {
            val lesson = JobLessonExtractor.extract(lifecycle) ?: return null
            val retained = readAll()
            if (retained.any { it.jobId == lesson.jobId }) return null
            file.parentFile?.mkdirs()
            val updated = (retained + lesson).takeLast(MAX_RECORDS)
            val temp = Files.createTempFile(file.absoluteFile.parentFile.toPath(), ".job-lessons-", ".tmp")
            try {
                Files.newBufferedWriter(temp, Charsets.UTF_8).use { writer ->
                    updated.forEach { writer.write(it.toJson().toString() + "\n") }
                }
                try {
                    Files.move(temp, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(temp, file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(temp)
            }
            lesson
        }

    /**
     * Newest-first lessons recorded at or after [sinceMs], optionally of one [category]. Lessons with the same
     * [JobLesson.lessonId] appear once, carrying the latest job and the number of occurrences.
     */
    fun recent(
        limit: Int = DEFAULT_LIMIT,
        sinceMs: Long = 0L,
        category: LessonCategory? = null,
    ): List<JobLesson> =
        synchronized(lock) {
            readAll()
                .filter { it.recordedAtMs >= sinceMs && (category == null || it.category == category) }
                .groupBy { it.lessonId }
                .values
                .map { group ->
                    val latest = group.reduce { a, b -> if (b.recordedAtMs >= a.recordedAtMs) b else a }
                    latest.copy(occurrences = group.size)
                }
                .sortedByDescending { it.recordedAtMs }
                .take(limit.coerceAtLeast(0))
        }

    private fun readAll(): List<JobLesson> {
        if (!file.isFile) return emptyList()
        val retained = java.util.ArrayDeque<JobLesson>()
        file.useLines(Charsets.UTF_8) { lines ->
            lines.forEach { line ->
                val lesson = runCatching { JobLesson.fromJson(JSONObject(line)) }.getOrNull()
                if (lesson != null) {
                    if (retained.size == MAX_RECORDS) retained.removeFirst()
                    retained.addLast(lesson)
                }
            }
        }
        return retained.toList()
    }

    companion object {
        /** Path of the log below the runner root, the same place as the other job stores. */
        const val RELATIVE_PATH = ".tessera/evolution/job-lessons.jsonl"
        const val DEFAULT_LIMIT = 20
        const val MAX_RECORDS = 500
    }
}
