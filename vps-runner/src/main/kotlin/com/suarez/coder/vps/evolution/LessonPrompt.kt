package com.suarez.coder.vps.evolution

import com.suarez.coder.vps.decision.SkillAndLessonDietSelector
import com.suarez.coder.vps.harness.CheapTierGate
import org.json.JSONObject

internal object LessonPrompt {
    const val MAX_LESSONS = 3
    const val MAX_BYTES = 600
    private const val START = "\n\n[Past job lessons]\n"
    private const val END = "\n[/Past job lessons]"

    /** What the model itself can do better. The other lessons are for whoever looks after the runner. */
    private val FOR_THE_MODEL = setOf(LessonCategory.WORKTREE_SANDBOX_BLOCK, LessonCategory.WATCHDOG_STALL, LessonCategory.TEST_FAILURE)

    suspend fun select(task: String, lessons: List<JobLesson>): String {
        val selected =
            SkillAndLessonDietSelector(
                config = SkillAndLessonDietSelector.DietConfig(maxLessons = MAX_LESSONS, minConfidence = 0f),
            ).select(task, emptyList(), lessons.filter { it.category in FOR_THE_MODEL }.distinctBy { it.category }).lessons
        val lines = mutableListOf<String>()
        for (lesson in selected) {
            val line = "- ${lesson.category.guidance}"
            val candidate = START + (lines + line).joinToString("\n") + END
            if (candidate.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) lines += line
        }
        return if (lines.isEmpty()) "" else START + lines.joinToString("\n") + END
    }

    fun forModel(messages: List<JSONObject>, model: String, zeroMarginalCost: Boolean): List<JSONObject> {
        if (CheapTierGate.isCheapTier(model, zeroMarginalCost)) return messages
        return messages.mapIndexed { index, message ->
            if (index != 0 || message.optString("role") != "system") return@mapIndexed message
            val content = message.optString("content")
            val start = content.lastIndexOf(START)
            if (start < 0 || !content.endsWith(END)) return@mapIndexed message
            JSONObject(message.toString()).put("content", content.substring(0, start))
        }
    }
}
