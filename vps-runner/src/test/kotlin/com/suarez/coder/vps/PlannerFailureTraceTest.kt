package com.suarez.coder.vps

import com.suarez.coder.wheel.SemanticWheelBus
import com.suarez.coder.wheel.WheelGear
import com.suarez.coder.wheel.WheelNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** D12: a planner fallback keeps the error type and a short message, and shows them in the job summary. */
class PlannerFailureTraceTest {
    @Test
    fun trace_records_the_error_class_and_its_message() {
        val trace = PlannerFailureTrace.from(IllegalStateException("LLM HTTP 400"))
        assertEquals("IllegalStateException", trace.errorType)
        assertEquals("LLM HTTP 400", trace.message)
    }

    @Test
    fun trace_message_is_capped_for_the_summary() {
        val json = PlannerFailureTrace("X", "a".repeat(2_000)).toJson()
        assertEquals(PlannerFailureTrace.MAX_MESSAGE_CHARS, json.getString("message").length)
    }

    @Test
    fun job_summary_shows_the_planner_error_type() {
        val summary =
            JobOutcomeSummary(
                status = "completed",
                plannerFailure = PlannerFailureTrace.from(IllegalArgumentException("bad plan request")),
            ).toJson()
        val planner = summary.getJSONObject("plannerFailure")
        assertEquals("IllegalArgumentException", planner.getString("errorType"))
        assertEquals("bad plan request", planner.getString("message"))
    }

    @Test
    fun job_summary_without_a_planner_failure_says_null() {
        val summary = JobOutcomeSummary(status = "completed").toJson()
        assertTrue(summary.isNull("plannerFailure"))
    }

    @Test
    fun recordPlannerFailure_reports_the_throwing_planner_and_rethrows() = runBlocking {
        var recorded: PlannerFailureTrace? = null
        try {
            recordPlannerFailure(onFailure = { recorded = it }) {
                throw IllegalStateException("planner exploded")
            }
            fail("the planner error must still propagate")
        } catch (e: IllegalStateException) {
            assertEquals("planner exploded", e.message)
        }
        assertEquals("IllegalStateException", recorded?.errorType)
    }

    @Test
    fun recordPlannerFailure_does_not_record_a_cancellation() = runBlocking {
        var recorded: PlannerFailureTrace? = null
        try {
            recordPlannerFailure(onFailure = { recorded = it }) {
                throw CancellationException("user stopped")
            }
            fail("cancellation must propagate")
        } catch (ce: CancellationException) {
            assertEquals("user stopped", ce.message)
        }
        assertNull(recorded)
    }

    @Test
    fun a_planner_that_throws_inside_the_bypass_shows_its_error_type() = runBlocking {
        // Same wiring as the runner: the planner call runs inside executeNodeWithBypass, and the throw is recorded.
        var captured: PlannerFailureTrace? = null
        val bus = SemanticWheelBus()
        val result =
            bus.executeNodeWithBypass(
                node = WheelNode.PLANNER,
                timeoutMs = 2_000L,
                currentGear = WheelGear.GEAR_2_BALANCED,
            ) {
                recordPlannerFailure(onFailure = { captured = it }) {
                    throw IllegalStateException("LLM HTTP 400")
                }
            }
        assertTrue(result.bypassed)
        assertFalse(result.value != null)
        assertEquals("IllegalStateException", captured?.errorType)
        assertEquals("LLM HTTP 400", captured?.message)
    }
}
