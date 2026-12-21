package com.suarez.coder.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A long GitHub CI wait is not stagnation: the watchdog must not hand a delivered job to the architect. */
class ExecutionWatchdogExternalWaitTest {
    @Test
    fun repeatedExternalWaitKeepsTheJobHealthy() {
        var now = 0L
        val w = ExecutionWatchdog(clock = { now })
        // A 20-minute CI wait, polled every 30 seconds with the same detail.
        repeat(40) {
            now += 30_000L
            w.recordExternalWait("ci_wait")
            assertTrue(w.evaluate() is ExecutionWatchdog.Verdict.Healthy)
        }
        assertFalse(w.architectHandoffTriggered)
    }

    @Test
    fun repeatedSameStageStillCountsAsStagnation() {
        var now = 0L
        val w = ExecutionWatchdog(clock = { now })
        w.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "same")
        now = 200_000L
        assertFalse(w.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "same"))
        assertTrue(w.evaluate() is ExecutionWatchdog.Verdict.HandoffToLockedArchitect)
    }
}
