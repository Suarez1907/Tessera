package com.suarez.coder.vps.decision

import com.suarez.coder.vps.evolution.JobLesson
import com.suarez.coder.vps.evolution.LessonCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CiLogPreTriagerTest {
    private val triager = CiLogPreTriager()

    private fun lesson(
        id: String,
        category: LessonCategory,
        signature: String,
        guidance: String = category.guidance,
    ) = JobLesson(
        lessonId = id,
        category = category,
        jobId = "job-$id",
        repo = "Suarez1907/Tessera",
        branch = "feat/x",
        model = "gpt-test",
        status = "error",
        signature = signature,
        guidance = guidance,
        cacheHitPct = 0,
        costUsd = 0.0,
        recordedAtMs = 1L,
    )

    /** A long Gradle log: thousands of task lines around one failure in the middle. */
    private fun bigGradleLog(
        noiseBefore: Int = 2_000,
        noiseAfter: Int = 3_000,
    ): String {
        val lines = ArrayList<String>()
        repeat(noiseBefore) { lines += "> Task :core:compileJava UP-TO-DATE  /repo/build/$it" }
        lines += "e: /repo/vps-runner/src/main/kotlin/Foo.kt:12:5 Unresolved reference: parseRoot"
        lines += "e: /repo/vps-runner/src/main/kotlin/Foo.kt:19:9 Type mismatch: inferred type is Int but String was expected"
        repeat(noiseAfter) { lines += "> Task :vps-runner:compileKotlin  progress $it" }
        lines += "BUILD FAILED in 4m 12s"
        return lines.joinToString("\n")
    }

    @Test
    fun a_huge_compile_log_becomes_a_short_excerpt_with_the_first_error() {
        val log = bigGradleLog()

        val triage = triager.triage(log)

        assertEquals(CiFailureCategory.COMPILE_ERROR, triage.category)
        assertTrue(triage.excerpt.size <= CiLogPreTriager.MAX_EXCERPT_LINES)
        assertTrue(triage.excerpt.any { it.contains("Unresolved reference: parseRoot") })
        assertEquals(log.lines().size, triage.logLines)
        assertEquals(log.length, triage.logChars)
        val block = triage.promptBlock()
        assertTrue("block is ${block.length} chars", block.length < 2_000)
        assertTrue(block.length * 20 < log.length)
    }

    @Test
    fun a_failing_test_is_a_test_failure_with_its_assertion() {
        val log =
            """
            > Task :vps-runner:test
            com.suarez.coder.vps.ParserTest > parsesRoot() FAILED
                java.lang.AssertionError: expected:<[a]> but was:<[b]>
                    at ParserTest.parsesRoot(ParserTest.kt:31)
            1 test completed, 1 failed
            """.trimIndent()

        val triage = triager.triage(log)

        assertEquals(CiFailureCategory.TEST_FAILURE, triage.category)
        assertTrue(triage.excerpt.any { it.contains("parsesRoot() FAILED") })
    }

    @Test
    fun a_missing_dependency_is_dependency_resolution() {
        val log = "Could not resolve com.example:missing-lib:1.0\n  Required by: :vps-runner:compileKotlin"

        assertEquals(CiFailureCategory.DEPENDENCY_RESOLUTION, triager.triage(log).category)
    }

    @Test
    fun a_compile_error_takes_precedence_over_a_later_failed_test_line() {
        val log = "e: Foo.kt:1:1 Syntax error\n> Task :test FAILED"

        assertEquals(CiFailureCategory.COMPILE_ERROR, triager.triage(log).category)
    }

    @Test
    fun a_sandbox_block_and_a_timeout_are_recognised() {
        assertEquals(
            CiFailureCategory.SANDBOX_BLOCK,
            triager.triage("step 3: shell command blocked: outside the worktree /etc/passwd").category,
        )
        assertEquals(CiFailureCategory.TIMEOUT, triager.triage("job stopped by watchdog after 900s").category)
    }

    @Test
    fun a_very_long_line_is_cut_to_the_line_limit() {
        val log = "e: Foo.kt:1:1 " + "x".repeat(5_000)

        val triage = triager.triage(log)

        assertTrue(triage.excerpt.all { it.length <= CiLogPreTriager.MAX_LINE_CHARS })
    }

    @Test
    fun a_what_went_wrong_block_without_a_known_kind_is_unknown_and_kept() {
        val log = "noise\n* What went wrong:\nExecution failed for task ':app:lintVital'.\n> Something odd happened\n* Try:"

        val triage = triager.triage(log)

        assertEquals(CiFailureCategory.UNKNOWN, triage.category)
        assertTrue(triage.excerpt.any { it.contains("What went wrong") })
    }

    @Test
    fun an_unrecognised_log_keeps_its_last_lines() {
        val log = (1..200).joinToString("\n") { "plain line $it" }

        val triage = triager.triage(log)

        assertEquals(CiFailureCategory.UNKNOWN, triage.category)
        assertEquals(CiLogPreTriager.MAX_EXCERPT_LINES, triage.excerpt.size)
        assertEquals("plain line 200", triage.excerpt.last())
    }

    @Test
    fun an_empty_log_gives_an_empty_triage() {
        val triage = triager.triage("", listOf(lesson("l1", LessonCategory.TEST_FAILURE, "parser test failed")))

        assertEquals(0, triage.logLines)
        assertTrue(triage.excerpt.isEmpty())
        assertNull(triage.pastFix)
    }

    @Test
    fun the_most_similar_past_fix_of_the_same_kind_is_attached() {
        val log =
            """
            com.suarez.coder.vps.ParserTest > parsesRoot() FAILED
                java.lang.AssertionError: expected token root but was empty
            """.trimIndent()
        val lessons =
            listOf(
                lesson("model", LessonCategory.HTTP_404_MODEL_NOT_FOUND, "llm http 404 model not found gpt-x"),
                lesson(
                    "parser",
                    LessonCategory.TEST_FAILURE,
                    "parsesroot assertionerror expected token root",
                    "Reproduce the failing parser test locally and fix its cause.",
                ),
            )

        val triage = triager.triage(log, lessons)

        assertNotNull(triage.pastFix)
        assertEquals("parser", triage.pastFix!!.lessonId)
        assertTrue(triage.pastFixScore >= CiLogPreTriager.MIN_LESSON_SCORE)
        assertTrue(triage.promptBlock().contains("Past fix (TEST_FAILURE): Reproduce the failing parser test locally"))
    }

    @Test
    fun a_lesson_with_no_shared_terms_is_not_attached() {
        val log = "e: Foo.kt:1:1 Syntax error"
        val lessons = listOf(lesson("model", LessonCategory.HTTP_404_MODEL_NOT_FOUND, "llm http 404 model not found gpt-x"))

        assertNull(triager.triage(log, lessons).pastFix)
    }

    @Test
    fun success_lessons_are_never_offered_as_a_fix() {
        val log = "> Task :test FAILED\njava.lang.AssertionError: parser root"
        val lessons =
            listOf(
                lesson(
                    "success",
                    LessonCategory.SUCCESS_HIGH_CACHE,
                    "parser root assertionerror test failed",
                    "Keep the same prompt prefix layout.",
                ),
            )

        assertNull(triager.triage(log, lessons).pastFix)
    }
}
