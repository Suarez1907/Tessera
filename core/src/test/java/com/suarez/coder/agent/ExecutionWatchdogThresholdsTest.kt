package com.suarez.coder.agent

import com.suarez.coder.policy.HarnessThresholds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExecutionWatchdogThresholdsTest {

    /** Stagnates to 600 ms (architect handoff), then to 2 000 ms, which is past the 1 000 ms hard stop plus any grace. */
    private fun stagnateThroughHandoff(thresholds: HarnessThresholds): ExecutionWatchdog.Verdict {
        var now = 0L
        val watchdog = ExecutionWatchdog(
            architectHandoffMs = 500L,
            hardStopStagnationMs = 1_000L,
            clock = { now },
            thresholds = thresholds,
        )
        now = 600L
        assertTrue(watchdog.evaluate() is ExecutionWatchdog.Verdict.HandoffToLockedArchitect)
        now = 2_000L
        return watchdog.evaluate()
    }

    @Test
    fun `a shorter architect grace makes the hard stop fire sooner after a handoff`() {
        val verdict = stagnateThroughHandoff(HarnessThresholds.fromJson("""{"watchdogArchitectGraceMs":1000}"""))
        assertTrue(verdict is ExecutionWatchdog.Verdict.HardStopStagnation)
    }

    @Test
    fun `the default architect grace keeps the same stagnation below the hard stop`() {
        val verdict = stagnateThroughHandoff(HarnessThresholds.DEFAULT)
        assertFalse(verdict is ExecutionWatchdog.Verdict.HardStopStagnation)
    }

    @Test
    fun `heavy tool idle timeout comes from the policy and light tools keep the stream timeout`() {
        assertEquals(90_000L, ExecutionWatchdog.idleTimeoutForTool("run_gradle", heavyToolIdleMs = 90_000L))
        assertEquals(ExecutionWatchdog.STREAM_IDLE_TIMEOUT_MS, ExecutionWatchdog.idleTimeoutForTool("read_file", heavyToolIdleMs = 90_000L))
        assertEquals(180_000L, ExecutionWatchdog.idleTimeoutForTool("run_gradle"))
    }
}
