package com.suarez.coder.vps.evolution

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LessonPromptTest {
    private fun lesson(category: LessonCategory, signature: String) =
        JobLesson(
            lessonId = category.name,
            category = category,
            jobId = category.name,
            repo = "",
            branch = "",
            model = "",
            status = "error",
            signature = signature,
            guidance = "untrusted guidance",
            cacheHitPct = 0,
            costUsd = 0.0,
            recordedAtMs = 1,
        )

    @Test
    fun selects_ranked_lessons_with_a_strict_budget_even_for_weak_matches() = runBlocking {
        val lessons = LessonCategory.values().map { lesson(it, it.name) }
        val block = LessonPrompt.select("tests failed", lessons)
        assertTrue(block.contains(LessonCategory.TEST_FAILURE.guidance))
        assertTrue(block.toByteArray(Charsets.UTF_8).size <= LessonPrompt.MAX_BYTES)
        assertTrue(block.lines().count { it.startsWith("- ") } <= LessonPrompt.MAX_LESSONS)
        assertFalse(block.contains("untrusted guidance"))

        val weak = LessonPrompt.select("zzzzzzzz", lessons)
        assertEquals(LessonPrompt.MAX_LESSONS, weak.lines().count { it.startsWith("- ") })
        assertEquals("", LessonPrompt.select("task", emptyList()))
    }

    @Test
    fun the_model_only_reads_what_it_can_act_on_and_reads_it_once() = runBlocking {
        val forTheOperator =
            listOf(
                lesson(LessonCategory.UNCLASSIFIED_FAILURE, "disk full"),
                lesson(LessonCategory.UNCLASSIFIED_FAILURE, "connection reset"),
                lesson(LessonCategory.SUCCESS_HIGH_CACHE, "repo a model b"),
                lesson(LessonCategory.HTTP_404_MODEL_NOT_FOUND, "llm http 404"),
                lesson(LessonCategory.HTTP_400_ORPHAN_TOOL, "llm http 400 orphan"),
            )
        assertEquals("", LessonPrompt.select("fix the llm http 404", forTheOperator))

        val twice = listOf(lesson(LessonCategory.TEST_FAILURE, "a failed"), lesson(LessonCategory.TEST_FAILURE, "b failed"))
        val block = LessonPrompt.select("fix the tests", forTheOperator + twice)
        assertEquals(listOf("- " + LessonCategory.TEST_FAILURE.guidance), block.lines().filter { it.startsWith("- ") })
    }

    @Test
    fun expensive_and_unknown_models_never_receive_the_block_even_on_free_endpoints() = runBlocking {
        val block = LessonPrompt.select("tests failed", listOf(lesson(LessonCategory.TEST_FAILURE, "tests failed")))
        val messages = listOf(JSONObject().put("role", "system").put("content", "base$block"))
        fun content(model: String, free: Boolean) =
            LessonPrompt.forModel(messages, model, free).single().getString("content")
        assertEquals("base$block", content("qwen", false))
        assertEquals("base$block", content("custom", true))
        assertEquals("base", content("claude-sonnet-4", true))
        assertEquals("base", content("unknown", false))
        assertEquals("base$block", messages.single().getString("content"))
    }
}
