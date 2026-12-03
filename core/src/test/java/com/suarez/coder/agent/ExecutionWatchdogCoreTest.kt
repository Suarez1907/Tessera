package com.suarez.coder.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun architectHandoffGrantsOneTime180sGraceBeforeHardStop() {
        // 1. Mimar devri OLMADAN Seviye 3 tam 6 dk'da keser (nefes payı yalnızca devirle kazanılır).
        var noHandoffNow = 0L
        val noHandoff = ExecutionWatchdog(
            architectHandoffMs = Long.MAX_VALUE / 4,
            clock = { noHandoffNow },
        )
        noHandoffNow = 359_000L
        assertTrue(noHandoff.evaluate() is ExecutionWatchdog.Verdict.Healthy)
        noHandoffNow = 360_000L
        assertTrue(noHandoff.evaluate() is ExecutionWatchdog.Verdict.HardStopStagnation)
        assertFalse(noHandoff.architectGraceApplied)

        // 2. Mimar devri sonrası tek seferlik +180 sn: 6. dk Sağlıklı, 9. dk Kesin Durdurma.
        var now = 500_000L
        val w = ExecutionWatchdog(clock = { now })
        assertEquals(180_000L, ExecutionWatchdog.ARCHITECT_HANDOFF_GRACE_MS)

        now += 180_000L // 3 dk: Seviye 2 devir
        assertTrue(w.evaluate() is ExecutionWatchdog.Verdict.HandoffToLockedArchitect)
        assertTrue(w.architectGraceApplied)

        now += 180_000L // 6 dk: nefes payı sayesinde hâlâ Sağlıklı
        assertTrue(w.evaluate() is ExecutionWatchdog.Verdict.Healthy)
        now += 179_000L // 8 dk 59 sn
        assertTrue(w.evaluate() is ExecutionWatchdog.Verdict.Healthy)
        now += 1_000L // 9 dk: 6 dk + 3 dk nefes payı doldu
        assertTrue(w.evaluate() is ExecutionWatchdog.Verdict.HardStopStagnation)

        // 3. Nefes payı TEK SEFERLİK: ilk gerçek ilerlemede tüketilir; yeni 6 dk ilerlemesizlikte tekrar keser.
        w.recordProgress(ExecutionWatchdog.ProgressKind.FILE_CHANGED, "core/src/Architect.kt")
        assertTrue(w.evaluate() is ExecutionWatchdog.Verdict.Healthy)
        assertFalse(w.architectGraceApplied)
        now += 360_000L
        assertTrue(w.evaluate() is ExecutionWatchdog.Verdict.HardStopStagnation)
    }
}
