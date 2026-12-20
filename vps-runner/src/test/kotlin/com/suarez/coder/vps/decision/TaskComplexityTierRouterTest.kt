package com.suarez.coder.vps.decision

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskComplexityTierRouterTest {
    private fun choiceTransport(
        choice: String,
        confidence: Double,
    ) = Decision2Transport { _, _ ->
        Decision2HttpResponse(
            200,
            """{"answers":{"tier":{"type":"choice","choice":"$choice","confidence":$confidence}},"usage":{"total_input_tokens":40}}""",
        )
    }

    private fun router(
        decision2: Decision2Client? = null,
        now: Long = 1_000L,
    ) = TaskComplexityTierRouter(decision2 = decision2, nowMs = { now })

    private val simple = TierClassification(TaskTier.SIMPLE_FIX, TierSource.LOCAL_RULES, emptyList())
    private val complex = TierClassification(TaskTier.COMPLEX_ARCH, TierSource.LOCAL_RULES, emptyList())

    // --- classification -------------------------------------------------------------------------------------

    @Test
    fun a_narrow_fix_with_a_simple_signal_is_a_simple_fix_and_skips_the_planner() {
        val result = router().classifyLocally("Fix a typo in the README intro")

        assertEquals(TaskTier.SIMPLE_FIX, result.tier)
        assertTrue(result.skipPlanner)
        assertEquals(TierSource.LOCAL_RULES, result.source)
    }

    @Test
    fun a_design_or_multi_file_request_is_complex_even_when_it_also_says_rename() {
        val result = router().classifyLocally("Refactor the scheduler architecture across several files and rename the queue")

        assertEquals(TaskTier.COMPLEX_ARCH, result.tier)
        assertFalse(result.skipPlanner)
        assertTrue(result.reasons.single().contains("refactor"))
    }

    @Test
    fun an_unclear_request_gets_the_full_pipeline() {
        assertEquals(TaskTier.COMPLEX_ARCH, router().classifyLocally("Make the app feel faster").tier)
    }

    @Test
    fun a_long_prompt_is_complex_even_with_a_simple_word() {
        val long = "Fix the typo in the log message. " + "context ".repeat(300)

        assertEquals(TaskTier.COMPLEX_ARCH, router().classifyLocally(long).tier)
    }

    @Test
    fun a_simple_term_wins_when_no_complex_term_is_present() {
        assertEquals(TaskTier.SIMPLE_FIX, router().classifyLocally("Rename the helper variable in the readme").tier)
    }

    @Test
    fun with_the_flag_off_the_router_uses_local_rules_and_makes_no_call() = runBlocking {
        var calls = 0
        val client = Decision2Client(Decision2Config(enabled = false, apiKey = null), Decision2Transport { _, _ -> calls++; error("no") })

        val result = router(client).classify("Fix a typo in the README")

        assertEquals(TierSource.LOCAL_RULES, result.source)
        assertEquals(TaskTier.SIMPLE_FIX, result.tier)
        assertEquals(0, calls)
    }

    @Test
    fun a_confident_decision2_choice_overrides_the_local_rules() = runBlocking {
        val client = Decision2Client(Decision2Config(enabled = true, apiKey = "k"), choiceTransport("SIMPLE_FIX", 0.9))

        val result = router(client).classify("Refactor the architecture across several files")

        assertEquals(TierSource.DECISION2, result.source)
        assertEquals(TaskTier.SIMPLE_FIX, result.tier)
    }

    @Test
    fun a_low_confidence_decision2_choice_is_ignored_for_local_rules() = runBlocking {
        val client = Decision2Client(Decision2Config(enabled = true, apiKey = "k"), choiceTransport("SIMPLE_FIX", 0.3))

        val result = router(client).classify("Fix a typo in the README")

        assertEquals(TierSource.LOCAL_RULES, result.source)
        assertEquals(TaskTier.SIMPLE_FIX, result.tier)
    }

    @Test
    fun a_failed_decision2_call_falls_back_to_local_rules() = runBlocking {
        val client = Decision2Client(Decision2Config(enabled = true, apiKey = "k"), Decision2Transport { _, _ -> throw java.io.IOException("down") })

        val result = router(client).classify("Redesign the pipeline")

        assertEquals(TierSource.LOCAL_RULES, result.source)
        assertEquals(TaskTier.COMPLEX_ARCH, result.tier)
        assertEquals(1L, client.telemetry.snapshot().fallbackCalls)
    }

    @Test
    fun a_malformed_decision2_answer_falls_back_to_local_rules() = runBlocking {
        val client = Decision2Client(
            Decision2Config(enabled = true, apiKey = "k"),
            Decision2Transport { _, _ ->
                Decision2HttpResponse(200, """{"answers":{"tier":{"choice":"SIMPLE_FIX","confidence":"invalid"}}}""")
            },
        )

        val result = router(client).classify("Redesign the pipeline")

        assertEquals(TierSource.LOCAL_RULES, result.source)
        assertEquals(TaskTier.COMPLEX_ARCH, result.tier)
        assertEquals(1L, client.telemetry.snapshot().fallbackCalls)
    }

    // --- escalation -----------------------------------------------------------------------------------------

    @Test
    fun one_build_failure_on_a_simple_fix_does_not_escalate() {
        val r = router()
        val state = r.start("job-1", simple).withBuildFailure()

        assertFalse(r.shouldEscalateToFullPipeline(state))
        assertTrue(r.escalationEvents.isEmpty())
    }

    @Test
    fun two_build_failures_on_a_simple_fix_escalate_and_record_one_event() {
        val r = router(now = 42L)
        val state = r.start("job-1", simple).withBuildFailure().withBuildFailure()

        assertTrue(r.shouldEscalateToFullPipeline(state))
        assertTrue(r.shouldEscalateToFullPipeline(state))

        val events = r.escalationEvents
        assertEquals(1, events.size)
        assertEquals("job-1", events[0].jobId)
        assertEquals("build_failures=2", events[0].reason)
        assertEquals(2, events[0].buildFailures)
        assertEquals(42L, events[0].atMs)
    }

    @Test
    fun one_critic_rejection_on_a_simple_fix_escalates() {
        val r = router()
        val state = r.start("job-2", simple).withCriticRejection()

        assertTrue(r.shouldEscalateToFullPipeline(state))
        assertEquals("critic_rejections=1", r.escalationEvents.single().reason)
    }

    @Test
    fun a_complex_job_never_escalates_and_records_nothing() {
        val r = router()
        val state = r.start("job-3", complex).withBuildFailure().withBuildFailure().withCriticRejection()

        assertFalse(r.shouldEscalateToFullPipeline(state))
        assertTrue(r.escalationEvents.isEmpty())
    }

    @Test
    fun escalate_moves_a_simple_fix_to_the_full_pipeline_and_marks_it() {
        val r = router()
        val start = r.start("job-4", simple)

        val afterOneFailure = r.escalate(start.withBuildFailure())
        assertEquals(TaskTier.SIMPLE_FIX, afterOneFailure.tier)
        assertFalse(afterOneFailure.escalated)

        val afterTwo = r.escalate(afterOneFailure.withBuildFailure())
        assertEquals(TaskTier.COMPLEX_ARCH, afterTwo.tier)
        assertTrue(afterTwo.escalated)
        assertEquals(2, afterTwo.buildFailures)

        // Once escalated, further calls change nothing and add no event.
        assertEquals(afterTwo, r.escalate(afterTwo))
        assertEquals(1, r.escalationEvents.size)
    }

    @Test
    fun escalation_events_are_kept_per_job() {
        val r = router()
        r.shouldEscalateToFullPipeline(r.start("a", simple).withCriticRejection())
        r.shouldEscalateToFullPipeline(r.start("b", simple).withCriticRejection())

        assertEquals(listOf("a", "b"), r.escalationEvents.map { it.jobId })
    }
}
