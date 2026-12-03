package com.suarez.coder.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Saf JVM watchdog sözleşmesi: ilerleme bazlı 3 seviye (toplam süre tavanı yok). */
class ExecutionWatchdogCoreTest {

    @Test
    fun handoffAndHardStopFollowProgressNotTotalTime() {
        var now = 0L
        val w = ExecutionWatchdog(clock = { now })
        now = 180_000L
        val handoff = w.evaluate()
        assertTrue(handoff is ExecutionWatchdog.Verdict.HandoffToLockedArchitect)
        assertTrue(w.architectHandoffTriggered)
        // Mimar devri bir kez tetiklenir; aynı seviyede tekrar Healthy döner.
        assertTrue(w.evaluate() is ExecutionWatchdog.Verdict.Healthy)
        now = 540_000L
        val stop = w.evaluate()
        assertTrue(stop is ExecutionWatchdog.Verdict.HardStopStagnation)
        val verdict = stop as ExecutionWatchdog.Verdict.HardStopStagnation
        assertEquals(3, verdict.rootCause3Lines.lines().size)
    }

    @Test
    fun progressResetsHeartbeatAndHeavyToolsGet180sIdle() {
        var now = 0L
        val w = ExecutionWatchdog(clock = { now })
        now = 170_000L
        assertTrue(w.recordProgress(ExecutionWatchdog.ProgressKind.FILE_CHANGED, "a.kt"))
        assertEquals(0L, w.idleSinceLastProgressMs())
        assertTrue(w.evaluate() is ExecutionWatchdog.Verdict.Healthy)
        assertEquals(180_000L, ExecutionWatchdog.idleTimeoutForTool("run_gradle"))
        assertEquals(180_000L, ExecutionWatchdog.idleTimeoutForTool("patch_file"))
        assertEquals(60_000L, ExecutionWatchdog.idleTimeoutForTool("read_file"))
        assertEquals("1 dk 42 sn", DurationFormatter.formatDurationTr(102_000L))
        assertEquals("02:14", DurationFormatter.formatLiveClock(134_000L))
    }
}
