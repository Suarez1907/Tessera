package com.suarez.coder.vps.decision

import com.suarez.coder.vps.evolution.JobLesson
import com.suarez.coder.vps.evolution.LessonCategory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillAndLessonDietSelectorTest {
    private val skills =
        listOf(
            DietSkill("web-research", "Search the web and cite sources for current facts."),
            DietSkill("browser-ui-verify", "Open the app in a browser and verify the UI with screenshots."),
            DietSkill("security-audit", "Review code for secrets, injection and authentication flaws."),
            DietSkill("git-pr-hygiene", "Branch, commit, push and open pull requests that pass CI."),
            DietSkill("perf-profiling", "Profile CPU and memory hot paths and remove allocation churn."),
        )

    private fun lesson(
        id: String,
        category: LessonCategory,
        signature: String,
    ) = JobLesson(
        lessonId = id,
        category = category,
        jobId = "job-$id",
        repo = "Suarez1907/Tessera",
        branch = "feat/x",
        model = "gpt-test",
        status = "error",
        signature = signature,
        guidance = category.guidance,
        cacheHitPct = 0,
        costUsd = 0.0,
        recordedAtMs = 1L,
    )

    private val lessons =
        listOf(
            lesson("lesson-test", LessonCategory.TEST_FAILURE, "parser test failed assertionerror expected token"),
            lesson("lesson-404", LessonCategory.HTTP_404_MODEL_NOT_FOUND, "llm http 404 model not found gpt-x"),
            lesson("lesson-watchdog", LessonCategory.WATCHDOG_STALL, "watchdog stalled no progress in long build"),
        )

    /** Decision2 stub that answers every score question in [scores] with its value. */
    private fun scoringTransport(
        scores: Map<String, Double>,
        onCall: () -> Unit = {},
    ) = Decision2Transport { _, _ ->
        onCall()
        val answers = scores.entries.joinToString(",", prefix = "{", postfix = "}") { (key, value) ->
            "\"$key\":{\"type\":\"score\",\"score\":$value,\"confidence\":0.9}"
        }
        Decision2HttpResponse(200, """{"answers":$answers,"usage":{"total_input_tokens":300}}""")
    }

    private fun allKeys(): Map<String, Double> =
        skills.indices.associate { "skill_$it" to 0.0 } + lessons.indices.associate { "lesson_$it" to 0.0 }

    @Test
    fun with_the_flag_off_the_local_scorer_picks_the_matching_skill_and_audits_the_names() = runBlocking {
        val events = mutableListOf<Pair<String, Map<String, String>>>()
        val client = Decision2Client(Decision2Config(enabled = false, apiKey = null), Decision2Transport { _, _ -> error("no call") })
        val selector =
            SkillAndLessonDietSelector(client, audit = DietAuditSink { event, fields -> events += event to fields })

        val selection =
            selector.select(
                "Profile the CPU hot path and remove allocation churn in the parser",
                skills,
                lessons,
            )

        assertEquals(DietScoringSource.LOCAL_SIMILARITY, selection.scoringSource)
        assertTrue(selection.skillNames.contains("perf-profiling"))
        assertFalse(selection.usedFullSkillList)
        assertTrue(selection.skills.size in 2..3)
        assertEquals(1, events.size)
        assertEquals(SkillAndLessonDietSelector.AUDIT_EVENT, events[0].first)
        assertTrue(events[0].second.getValue("skills").contains("perf-profiling"))
        assertEquals("LOCAL_SIMILARITY", events[0].second["scoring"])
        assertEquals(0L, client.telemetry.snapshot().calls)
        assertEquals(1L, client.telemetry.snapshot().fallbackCalls)
    }

    @Test
    fun a_weak_top_score_keeps_the_full_skill_list_so_recall_is_not_hurt() = runBlocking {
        val selection = SkillAndLessonDietSelector().select("zzqx qwv", skills, lessons)

        assertTrue(selection.usedFullSkillList)
        assertTrue(selection.usedFullLessonList)
        assertEquals(skills.map { it.name }, selection.skillNames)
        assertEquals(lessons.map { it.lessonId }, selection.lessonIds)
    }

    @Test
    fun at_most_three_skills_and_three_lessons_are_selected_when_many_match() = runBlocking {
        val prompt = "web research browser ui security audit git pr hygiene perf profiling parser test failed assertionerror"

        val selection = SkillAndLessonDietSelector().select(prompt, skills, lessons)

        assertFalse(selection.usedFullSkillList)
        assertTrue("skills=${selection.skillNames}", selection.skills.size in 2..3)
        assertTrue(selection.lessons.size <= 3)
    }

    @Test
    fun the_minimum_of_two_skills_is_kept_even_when_only_one_clears_the_floor() = runBlocking {
        val selection =
            SkillAndLessonDietSelector(config = SkillAndLessonDietSelector.DietConfig(minConfidence = 0.05f))
                .select("perf profiling of memory", skills, emptyList())

        assertTrue(selection.skills.size >= 2)
        assertTrue(selection.skillNames.first() == "perf-profiling")
    }

    @Test
    fun a_failing_decision2_call_uses_the_local_scores_instead() = runBlocking {
        val client = Decision2Client(Decision2Config(enabled = true, apiKey = "k"), Decision2Transport { _, _ -> Decision2HttpResponse(500, "x") })
        val prompt = "Profile the CPU hot path and remove allocation churn"

        val withFailure = SkillAndLessonDietSelector(client).select(prompt, skills, lessons)
        val local = SkillAndLessonDietSelector().select(prompt, skills, lessons)

        assertEquals(DietScoringSource.LOCAL_SIMILARITY, withFailure.scoringSource)
        assertEquals(local.skillNames, withFailure.skillNames)
        assertEquals(1L, client.telemetry.snapshot().fallbackCalls)
    }

    @Test
    fun the_decision2_scores_drive_the_selection_and_cost_one_call() = runBlocking {
        var calls = 0
        val scores = allKeys().toMutableMap()
        scores["skill_2"] = 3.0
        scores["lesson_0"] = 2.0
        val client =
            Decision2Client(
                Decision2Config(enabled = true, apiKey = "k"),
                scoringTransport(scores) { calls++ },
            )

        // The words here would score the perf skill locally. The API answer must win.
        val selection =
            SkillAndLessonDietSelector(client).select("Profile the CPU hot path", skills, lessons)

        assertEquals(DietScoringSource.DECISION2, selection.scoringSource)
        assertEquals(1, calls)
        assertEquals("security-audit", selection.skillNames.first())
        assertEquals("lesson-test", selection.lessonIds.first())
        val snap = client.telemetry.snapshot()
        assertEquals(1L, snap.calls)
        assertEquals(1L, snap.freeTierCalls)
    }

    @Test
    fun a_decision2_top_score_below_the_floor_returns_the_full_lists() = runBlocking {
        val client = Decision2Client(Decision2Config(enabled = true, apiKey = "k"), scoringTransport(allKeys()))

        val selection = SkillAndLessonDietSelector(client).select("anything", skills, lessons)

        assertEquals(DietScoringSource.DECISION2, selection.scoringSource)
        assertTrue(selection.usedFullSkillList)
        assertTrue(selection.usedFullLessonList)
        assertEquals(skills.map { it.name }, selection.skillNames)
    }

    @Test
    fun the_audit_event_lists_the_selected_names_and_how_they_were_scored() = runBlocking {
        val events = mutableListOf<Map<String, String>>()
        val selector = SkillAndLessonDietSelector(audit = DietAuditSink { _, fields -> events += fields })

        val selection = selector.select("Profile the CPU hot path and remove allocation churn in the parser", skills, lessons)

        val fields = events.single()
        assertEquals(selection.skillNames.joinToString(","), fields.getValue("skills"))
        assertEquals(selection.lessonIds.joinToString(","), fields.getValue("lessons"))
        assertEquals("false", fields.getValue("fullSkillList"))
        assertEquals("LOCAL_SIMILARITY", fields.getValue("scoring"))
    }

    @Test
    fun an_empty_skill_and_lesson_catalog_gives_an_empty_selection() = runBlocking {
        val selection = SkillAndLessonDietSelector().select("anything", emptyList(), emptyList())

        assertTrue(selection.skills.isEmpty())
        assertTrue(selection.lessons.isEmpty())
        assertFalse(selection.usedFullSkillList)
    }

    @Test
    fun invalid_config_is_rejected() {
        assertTrue(runCatching { SkillAndLessonDietSelector.DietConfig(maxSkills = 1, minSkills = 2) }.isFailure)
        assertTrue(runCatching { SkillAndLessonDietSelector.DietConfig(minConfidence = 1.5f) }.isFailure)
    }
}
