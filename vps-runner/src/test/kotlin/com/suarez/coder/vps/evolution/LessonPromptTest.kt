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
        val block = LessonPrompt.select("model not found http 404", lessons)
        assertTrue(block.contains(LessonCategory.HTTP_404_MODEL_NOT_FOUND.guidance))
        assertTrue(block.toByteArray(Charsets.UTF_8).size <= LessonPrompt.MAX_BYTES)
        assertTrue(block.lines().count { it.startsWith("- ") } <= LessonPrompt.MAX_LESSONS)
        assertFalse(block.contains("untrusted guidance"))

        val weak = LessonPrompt.select("zzzzzzzz", lessons)
        assertEquals(LessonPrompt.MAX_LESSONS, weak.lines().count { it.startsWith("- ") })
        assertEquals("", LessonPrompt.select("task", emptyList()))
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
