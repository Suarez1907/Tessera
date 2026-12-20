package com.suarez.coder.vps.evolution

import com.suarez.coder.vps.chat.VpsJobLifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class JobLessonExtractorTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun failed(
        jobId: String = "job-f1",
        status: String = "error",
        lastError: String,
        finishedAtMs: Long = 2_000L,
    ) = VpsJobLifecycle(
        jobId = jobId,
        repo = "Suarez1907/Tessera",
        baseBranch = "main",
        branch = "feat/x",
        status = status,
        terminal = true,
        model = "gpt-test",
        lastError = lastError,
        createdAtMs = 1_000L,
        finishedAtMs = finishedAtMs,
    )

    private fun completed(
        jobId: String = "job-c1",
        cacheHitPct: Int,
    ) = VpsJobLifecycle(
        jobId = jobId,
        repo = "Suarez1907/Tessera",
        baseBranch = "main",
        branch = "feat/x",
        status = "completed",
        terminal = true,
        model = "gpt-test",
        cacheHitPct = cacheHitPct,
        createdAtMs = 1_000L,
        finishedAtMs = 5_000L,
    )

    @Test
    fun a_404_from_the_provider_is_model_not_found() {
        val lesson = JobLessonExtractor.extract(failed(lastError = "LLM HTTP 404 (planner): model not found"))
        assertEquals(LessonCategory.HTTP_404_MODEL_NOT_FOUND, lesson?.category)
    }

    @Test
    fun a_400_about_a_tool_message_is_an_orphan_tool_result() {
        val error =
            "LLM HTTP 400 (worker): messages with role 'tool' must be a response to a preceding message with 'tool_calls'"
        assertEquals(LessonCategory.HTTP_400_ORPHAN_TOOL, JobLessonExtractor.extract(failed(lastError = error))?.category)
    }

    @Test
    fun a_400_without_a_tool_hint_is_not_called_an_orphan() {
        val lesson = JobLessonExtractor.extract(failed(lastError = "LLM HTTP 400 (worker): invalid temperature"))
        assertEquals(LessonCategory.UNCLASSIFIED_FAILURE, lesson?.category)
    }

    @Test
    fun a_blocked_host_escape_is_a_sandbox_block_in_either_case() {
        val turkish = "ENGELLENDİ: git_inspect hedefi worktree dışına çıkamaz"
        val english = "shell command blocked: outside the worktree /etc"
        assertEquals(
            LessonCategory.WORKTREE_SANDBOX_BLOCK,
            JobLessonExtractor.extract(failed(lastError = turkish))?.category,
        )
        assertEquals(
            LessonCategory.WORKTREE_SANDBOX_BLOCK,
            JobLessonExtractor.extract(failed(lastError = english))?.category,
        )
    }

    @Test
    fun a_watchdog_hard_stop_is_a_stall_even_without_keywords() {
        val lesson = JobLessonExtractor.extract(failed(status = "hard_stop", lastError = "no progress for 15 minutes"))
        assertEquals(LessonCategory.WATCHDOG_STALL, lesson?.category)
    }

    @Test
    fun a_watchdog_message_on_an_error_status_is_a_stall() {
        val lesson = JobLessonExtractor.extract(failed(lastError = "Watchdog: 6 dk ilerleme yok"))
        assertEquals(LessonCategory.WATCHDOG_STALL, lesson?.category)
    }

    @Test
    fun failing_tests_are_test_failures() {
        val lesson = JobLessonExtractor.extract(failed(lastError = "3 tests failed in ChatSessionServiceTest"))
        assertEquals(LessonCategory.TEST_FAILURE, lesson?.category)
    }

    @Test
    fun an_unknown_failure_is_recorded_as_unclassified() {
        val lesson = JobLessonExtractor.extract(failed(lastError = "disk full"))
        assertEquals(LessonCategory.UNCLASSIFIED_FAILURE, lesson?.category)
        assertEquals(LessonCategory.UNCLASSIFIED_FAILURE.guidance, lesson?.guidance)
    }

    @Test
    fun a_completed_job_with_high_cache_reuse_is_a_success_lesson() {
        val lesson = JobLessonExtractor.extract(completed(cacheHitPct = JobLessonExtractor.HIGH_CACHE_PCT))
        assertEquals(LessonCategory.SUCCESS_HIGH_CACHE, lesson?.category)
        assertEquals(90, JobLessonExtractor.extract(completed(cacheHitPct = 90))?.cacheHitPct)
    }

    @Test
    fun a_completed_job_with_normal_cache_teaches_nothing() {
        assertNull(JobLessonExtractor.extract(completed(cacheHitPct = JobLessonExtractor.HIGH_CACHE_PCT - 1)))
    }

    @Test
    fun running_queued_and_cancelled_jobs_yield_no_lesson() {
        val running = failed(status = "running", lastError = "").copy(terminal = false)
        assertNull(JobLessonExtractor.extract(running))
        assertNull(JobLessonExtractor.extract(failed(status = "cancelled", lastError = "LLM HTTP 404 (planner)")))
        assertNull(JobLessonExtractor.extract(failed(status = "canceled", lastError = "LLM HTTP 404 (planner)")))
    }

    @Test
    fun the_lesson_is_stamped_with_the_finish_time_and_the_job_facts() {
        val lesson = JobLessonExtractor.extract(failed(lastError = "LLM HTTP 404 (planner)", finishedAtMs = 7_777L))!!
        assertEquals(7_777L, lesson.recordedAtMs)
        assertEquals("job-f1", lesson.jobId)
        assertEquals("Suarez1907/Tessera", lesson.repo)
        assertEquals("gpt-test", lesson.model)
        assertEquals("error", lesson.status)
    }

    @Test
    fun jobs_with_the_same_root_cause_share_a_lesson_id_despite_ids_and_numbers() {
        val first =
            JobLessonExtractor.extract(
                failed(jobId = "job-deadbeef1234", lastError = "LLM HTTP 404 (planner): model x-17 not found, job job-deadbeef1234 at 12:03"),
            )!!
        val second =
            JobLessonExtractor.extract(
                failed(jobId = "job-cafebabe9876", lastError = "LLM HTTP 404 (planner): model x-99 not found, job job-cafebabe9876 at 14:55"),
            )!!

        assertEquals(first.lessonId, second.lessonId)
        assertEquals(first.signature, second.signature)
        assertTrue(first.signature.contains("<id>"))
        assertFalse(first.signature.contains("deadbeef"))
    }

    @Test
    fun different_categories_never_share_a_lesson_id() {
        val a = JobLessonExtractor.extract(failed(lastError = "same text"))!!
        val b = JobLessonExtractor.extract(failed(status = "hard_stop", lastError = "same text"))!!
        assertFalse(a.lessonId == b.lessonId)
    }

    @Test
    fun signatures_are_capped_in_length() {
        val long = "LLM HTTP 404 " + "x".repeat(1_000)
        val lesson = JobLessonExtractor.extract(failed(lastError = long))!!
        assertTrue(lesson.signature.length <= JobLessonExtractor.SIGNATURE_CHARS)
    }

    @Test
    fun the_lesson_survives_a_json_round_trip() {
        val lesson = JobLessonExtractor.extract(failed(lastError = "3 tests failed"))!!
        assertEquals(lesson, JobLesson.fromJson(lesson.toJson()))
    }

    @Test
    fun a_json_line_with_an_unknown_category_parses_to_null() {
        val json = org.json.JSONObject().put("lessonId", "lesson-x").put("category", "NOPE").put("jobId", "job-1")
        assertNull(JobLesson.fromJson(json))
    }
}

class JobLessonLogTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun logFile(): File = File(temporaryFolder.root, JobLessonLog.RELATIVE_PATH)

    private fun failed(
        jobId: String,
        lastError: String,
        finishedAtMs: Long,
    ) = VpsJobLifecycle(
        jobId = jobId,
        repo = "Suarez1907/Tessera",
        baseBranch = "main",
        branch = "feat/$jobId",
        status = "error",
        terminal = true,
        model = "gpt-test",
        lastError = lastError,
        createdAtMs = 1_000L,
        finishedAtMs = finishedAtMs,
    )

    @Test
    fun record_creates_the_nested_file_and_appends_one_line_per_job() {
        val log = JobLessonLog(logFile())

        val written = log.record(failed("job-a", "LLM HTTP 404 (planner)", 2_000L))

        assertEquals("job-a", written?.jobId)
        assertTrue(logFile().isFile)
        assertEquals(1, logFile().readLines().size)
        assertTrue(logFile().readText().contains("\"category\":\"HTTP_404_MODEL_NOT_FOUND\""))
    }

    @Test
    fun recording_the_same_job_twice_is_idempotent_even_after_a_restart() {
        val first = JobLessonLog(logFile())
        assertEquals("job-a", first.record(failed("job-a", "LLM HTTP 404 (planner)", 2_000L))?.jobId)
        assertNull(first.record(failed("job-a", "LLM HTTP 404 (planner)", 2_000L)))

        val restarted = JobLessonLog(logFile())
        assertNull(restarted.record(failed("job-a", "LLM HTTP 404 (planner)", 2_000L)))
        assertEquals(1, logFile().readLines().size)
    }

    @Test
    fun a_job_without_a_lesson_writes_nothing() {
        val log = JobLessonLog(logFile())
        val running = failed("job-r", "x", 0L).copy(terminal = false)

        assertNull(log.record(running))
        assertFalse(logFile().exists())
    }

    @Test
    fun recent_collapses_one_root_cause_into_a_counted_lesson_with_the_latest_job() {
        val log = JobLessonLog(logFile())
        log.record(failed("job-old", "LLM HTTP 404 (planner): model gpt-7 not found", 2_000L))
        log.record(failed("job-new", "LLM HTTP 404 (planner): model gpt-8 not found", 9_000L))
        log.record(failed("job-other", "disk full", 5_000L))

        val recent = log.recent()

        assertEquals(2, recent.size)
        assertEquals("job-new", recent[0].jobId)
        assertEquals(2, recent[0].occurrences)
        assertEquals(LessonCategory.HTTP_404_MODEL_NOT_FOUND, recent[0].category)
        assertEquals("job-other", recent[1].jobId)
        assertEquals(1, recent[1].occurrences)
    }

    @Test
    fun recent_filters_by_time_category_and_limit() {
        val log = JobLessonLog(logFile())
        log.record(failed("job-1", "LLM HTTP 404 (planner)", 1_000L))
        log.record(failed("job-2", "3 tests failed", 2_000L))
        log.record(failed("job-3", "3 tests failed", 3_000L))

        val tests = log.recent(sinceMs = 1_500L, category = LessonCategory.TEST_FAILURE)
        assertEquals(listOf("job-3"), tests.map { it.jobId })
        assertEquals(2, tests.single().occurrences)
        assertTrue(log.recent(sinceMs = 1_500L, category = LessonCategory.HTTP_404_MODEL_NOT_FOUND).isEmpty())
        assertEquals(1, log.recent(limit = 1).size)
        assertEquals(0, log.recent(limit = 0).size)
        assertTrue(log.recent(sinceMs = 9_999L).isEmpty())
    }

    @Test
    fun a_corrupt_line_is_skipped_and_the_rest_is_still_readable() {
        val log = JobLessonLog(logFile())
        log.record(failed("job-good", "3 tests failed", 1_000L))
        logFile().appendText("{not json\n\n", Charsets.UTF_8)

        val recent = log.recent()

        assertEquals(listOf("job-good"), recent.map { it.jobId })
    }

    @Test
    fun recent_on_a_missing_log_is_empty() {
        assertTrue(JobLessonLog(logFile()).recent().isEmpty())
    }

    @Test
    fun log_keeps_only_the_newest_records_even_when_existing_file_is_oversized() {
        val log = JobLessonLog(logFile())
        val first = log.record(failed("old", "3 tests failed", 1L))!!
        logFile().writeText(
            (0..JobLessonLog.MAX_RECORDS).joinToString("\n", postfix = "\n") {
                first.copy(jobId = "job-$it", recordedAtMs = it.toLong()).toJson().toString()
            },
        )

        log.record(failed("new", "disk full", 9_000L))

        assertEquals(JobLessonLog.MAX_RECORDS, logFile().readLines().size)
        val restarted = JobLessonLog(logFile())
        assertEquals("new", restarted.recent().first().jobId)
        assertNull(restarted.record(failed("new", "disk full", 9_000L)))
        assertFalse(logFile().readText().contains("\"jobId\":\"job-0\""))
    }
}
