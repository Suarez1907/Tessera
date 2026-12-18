package com.suarez.coder.vps.decision

import com.suarez.coder.vps.evolution.JobLesson
import java.util.Locale

/** A skill a job could load. [name] is the identifier written to the audit event. */
data class DietSkill(
    val name: String,
    val description: String,
)

enum class DietScoringSource { DECISION2, LOCAL_SIMILARITY }

/**
 * The skills and lessons a job receives. [usedFullSkillList] or [usedFullLessonList] is true when the top score was
 * below the confidence floor, so every item of that kind was kept.
 */
data class DietSelection(
    val skills: List<DietSkill>,
    val lessons: List<JobLesson>,
    val usedFullSkillList: Boolean,
    val usedFullLessonList: Boolean,
    val scoringSource: DietScoringSource,
    val topSkillScore: Float,
    val topLessonScore: Float,
) {
    val skillNames: List<String> get() = skills.map { it.name }
    val lessonIds: List<String> get() = lessons.map { it.lessonId }
}

/** Receives audit events. The caller maps them to job events. The default drops them. */
fun interface DietAuditSink {
    fun emit(
        event: String,
        fields: Map<String, String>,
    )

    companion object {
        val NONE = DietAuditSink { _, _ -> }
    }
}

/**
 * Picks the skills and lessons for one task. Scores come from [Decision2Client] when it is available, otherwise from
 * [TextSimilarity]. Up to [DietConfig.maxSkills] skills and [DietConfig.maxLessons] lessons are kept. If the top score
 * of a kind is below [DietConfig.minConfidence], that whole kind is returned in full, so a weak match never drops
 * a useful item.
 */
class SkillAndLessonDietSelector(
    private val decision2: Decision2Client? = null,
    private val config: DietConfig = DietConfig(),
    private val audit: DietAuditSink = DietAuditSink.NONE,
) {
    data class DietConfig(
        val maxSkills: Int = 3,
        /** Skills kept even when they score below [minConfidence], as long as they exist. */
        val minSkills: Int = 2,
        val maxLessons: Int = 3,
        val minConfidence: Float = 0.20f,
        /** The task prompt is cut to this length before scoring. */
        val maxPromptChars: Int = 4_000,
    ) {
        init {
            require(maxSkills >= 0 && minSkills in 0..maxSkills) { "need 0 <= minSkills <= maxSkills" }
            require(maxLessons >= 0) { "maxLessons must not be negative" }
            require(minConfidence in 0f..1f) { "minConfidence must be between 0 and 1" }
        }
    }

    suspend fun select(
        taskPrompt: String,
        skills: List<DietSkill>,
        lessons: List<JobLesson>,
    ): DietSelection {
        val task = taskPrompt.take(config.maxPromptChars)
        val skillTexts = skills.map { "${it.name}: ${it.description}" }
        val lessonTexts = lessons.map { "${it.category.name} ${it.signature} ${it.guidance}" }
        val scores = score(task, skills, skillTexts, lessons, lessonTexts)

        val pickedSkills = pick(skills, scores.skills, max = config.maxSkills, min = config.minSkills)
        val pickedLessons = pick(lessons, scores.lessons, max = config.maxLessons, min = 0)
        val selection =
            DietSelection(
                skills = pickedSkills.items,
                lessons = pickedLessons.items,
                usedFullSkillList = pickedSkills.full,
                usedFullLessonList = pickedLessons.full,
                scoringSource = scores.source,
                topSkillScore = pickedSkills.top,
                topLessonScore = pickedLessons.top,
            )
        audit.emit(
            AUDIT_EVENT,
            mapOf(
                "skills" to selection.skillNames.joinToString(","),
                "lessons" to selection.lessonIds.joinToString(","),
                "fullSkillList" to selection.usedFullSkillList.toString(),
                "fullLessonList" to selection.usedFullLessonList.toString(),
                "scoring" to selection.scoringSource.name,
                "topSkillScore" to String.format(Locale.ROOT, "%.3f", selection.topSkillScore),
                "topLessonScore" to String.format(Locale.ROOT, "%.3f", selection.topLessonScore),
            ),
        )
        return selection
    }

    private data class Scores(
        val source: DietScoringSource,
        val skills: List<Double>,
        val lessons: List<Double>,
    )

    private suspend fun score(
        task: String,
        skills: List<DietSkill>,
        skillTexts: List<String>,
        lessons: List<JobLesson>,
        lessonTexts: List<String>,
    ): Scores {
        val client = decision2
        val total = skills.size + lessons.size
        if (client != null && total in 1..MAX_API_ITEMS) {
            val questions =
                skillTexts.mapIndexed { i, text ->
                    ScoreQuestion("skill_$i", "How useful is this skill for the task? ${text.take(QUESTION_TEXT_CHARS)}", RELEVANCE_LEVELS)
                } +
                    lessonTexts.mapIndexed { i, text ->
                        ScoreQuestion("lesson_$i", "How useful is this past lesson for the task? ${text.take(QUESTION_TEXT_CHARS)}", RELEVANCE_LEVELS)
                    }
            val result = client.decide(task, questions)
            if (result is Decision2Result.Answered) {
                return Scores(
                    source = DietScoringSource.DECISION2,
                    skills = skills.indices.map { (result.answers["skill_$it"] as? ScoreAnswer)?.normalized ?: 0.0 },
                    lessons = lessons.indices.map { (result.answers["lesson_$it"] as? ScoreAnswer)?.normalized ?: 0.0 },
                )
            }
        }
        return Scores(
            source = DietScoringSource.LOCAL_SIMILARITY,
            skills = if (skillTexts.isEmpty()) emptyList() else TextSimilarity.similarity(task, skillTexts),
            lessons = if (lessonTexts.isEmpty()) emptyList() else TextSimilarity.similarity(task, lessonTexts),
        )
    }

    private data class Picked<T>(
        val items: List<T>,
        val full: Boolean,
        val top: Float,
    )

    private fun <T> pick(
        items: List<T>,
        scores: List<Double>,
        max: Int,
        min: Int,
    ): Picked<T> {
        if (items.isEmpty()) return Picked(emptyList(), full = false, top = 0f)
        val ranked = items.indices.sortedWith(compareByDescending<Int> { scores[it] }.thenBy { it })
        val top = scores[ranked.first()].toFloat()
        if (top < config.minConfidence) return Picked(items, full = true, top = top)
        val confident = ranked.filter { scores[it].toFloat() >= config.minConfidence }.take(max)
        val chosen = if (confident.size >= min) confident else ranked.take(min)
        return Picked(chosen.map { items[it] }, full = false, top = top)
    }

    companion object {
        const val AUDIT_EVENT = "skill_lesson_diet.selected"

        /** More items than this are scored locally, which keeps one API request small. */
        const val MAX_API_ITEMS = 40
        private const val QUESTION_TEXT_CHARS = 300

        private val RELEVANCE_LEVELS =
            listOf(
                "Unrelated: no bearing on the task.",
                "Weakly related: a general topic that touches the task.",
                "Related: useful background for the task.",
                "Directly applies: the task needs this skill or lesson.",
            )
    }
}
