package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A shared minute quota is waited out on the same model within a budget instead of ending the job. */
class RateLimitPacingTest {
    @Test
    fun honoursRetryAfterWithinTheStepCap() {
        assertEquals(20_000L, VpsWheelJobRunner.rateLimitPaceMs("20", 0L))
        assertEquals(VpsWheelJobRunner.RATE_LIMIT_PACING_MAX_STEP_MS, VpsWheelJobRunner.rateLimitPaceMs("300", 0L))
        assertEquals(VpsWheelJobRunner.RATE_LIMIT_PACING_DEFAULT_MS, VpsWheelJobRunner.rateLimitPaceMs(null, 0L))
    }

    @Test
    fun stopsOnceTheBudgetIsSpentAndCutsTheLastWait() {
        val budget = VpsWheelJobRunner.RATE_LIMIT_PACING_BUDGET_MS
        assertEquals(10_000L, VpsWheelJobRunner.rateLimitPaceMs("60", budget - 10_000L))
        assertNull(VpsWheelJobRunner.rateLimitPaceMs("60", budget))
    }
}
