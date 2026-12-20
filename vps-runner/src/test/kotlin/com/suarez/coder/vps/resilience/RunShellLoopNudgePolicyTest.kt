package com.suarez.coder.vps.resilience

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RunShellLoopNudgePolicyTest {
    private fun feed(
        policy: RunShellLoopNudgePolicy,
        counts: IntRange,
    ): List<RunShellLoopNudgePolicy.Action> = counts.map { policy.onGuardCount(it) }

    @Test
    fun defaultThresholdsFollowTheGuardLimits() {
        val policy = RunShellLoopNudgePolicy()
        assertEquals(12, policy.softNudgeThreshold)
        assertEquals(18, policy.urgentNudgeThreshold)
        assertEquals(24, policy.hardStopThreshold)
    }

    @Test
    fun softNudgeFiresOnlyOnTheCallThatReachesTwelve() {
        val policy = RunShellLoopNudgePolicy()
        val actions = feed(policy, 1..17)
        assertTrue(actions.take(11).all { it is RunShellLoopNudgePolicy.Action.CONTINUE })
        val twelfth = actions[11]
        assertTrue(twelfth is RunShellLoopNudgePolicy.Action.SOFT_NUDGE)
        assertTrue((twelfth as RunShellLoopNudgePolicy.Action.SOFT_NUDGE).message.contains("read_file"))
        assertTrue(actions.drop(12).all { it is RunShellLoopNudgePolicy.Action.CONTINUE })
    }

    @Test
    fun urgentNudgeFiresOnceAtEighteen() {
        val policy = RunShellLoopNudgePolicy()
        feed(policy, 1..17)
        val eighteenth = policy.onGuardCount(18)
        assertTrue(eighteenth is RunShellLoopNudgePolicy.Action.URGENT_NUDGE)
        assertTrue((eighteenth as RunShellLoopNudgePolicy.Action.URGENT_NUDGE).message.contains("write_file"))
        assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onGuardCount(19))
    }

    @Test
    fun oneNudgePerThresholdAcrossTheWholeStreak() {
        val policy = RunShellLoopNudgePolicy()
        // Counts 1..24 are the whole streak up to the guard's hard stop.
        val nudges = feed(policy, 1..24).filter { it !is RunShellLoopNudgePolicy.Action.CONTINUE }
        assertEquals(2, nudges.size)
        assertTrue(nudges[0] is RunShellLoopNudgePolicy.Action.SOFT_NUDGE)
        assertTrue(nudges[1] is RunShellLoopNudgePolicy.Action.URGENT_NUDGE)
    }

    @Test
    fun repeatedCallsAtTheSameCountDoNotRepeatTheNudge() {
        // Non-shell tools leave the guard count unchanged, so the policy sees the same count again.
        val policy = RunShellLoopNudgePolicy()
        feed(policy, 1..12)
        assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onGuardCount(12))
        assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onGuardCount(12))
    }

    @Test
    fun guardResetRearmsTheNudges() {
        val policy = RunShellLoopNudgePolicy()
        feed(policy, 1..18)
        // The guard resets to 0 after a file edit.
        assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onGuardCount(0))
        val nudgesAfterReset = feed(policy, 1..12).filter { it !is RunShellLoopNudgePolicy.Action.CONTINUE }
        assertEquals(1, nudgesAfterReset.size)
        assertTrue(nudgesAfterReset[0] is RunShellLoopNudgePolicy.Action.SOFT_NUDGE)
    }

    @Test
    fun jumpStraightToUrgentFiresUrgentOnce() {
        val policy = RunShellLoopNudgePolicy()
        assertTrue(policy.onGuardCount(20) is RunShellLoopNudgePolicy.Action.URGENT_NUDGE)
        assertEquals(RunShellLoopNudgePolicy.Action.CONTINUE, policy.onGuardCount(21))
    }

    @Test
    fun customThresholdsDeriveTheUrgentLevelAndNameTheLimit() {
        val policy = RunShellLoopNudgePolicy(softNudgeThreshold = 4, hardStopThreshold = 8)
        assertEquals(6, policy.urgentNudgeThreshold)
        val actions = feed(policy, 1..8)
        assertTrue(actions[3] is RunShellLoopNudgePolicy.Action.SOFT_NUDGE)
        assertTrue(actions[5] is RunShellLoopNudgePolicy.Action.URGENT_NUDGE)
        val soft = actions[3] as RunShellLoopNudgePolicy.Action.SOFT_NUDGE
        assertTrue(soft.message.contains("stopped at 8 counted calls"))
        assertEquals(2, actions.count { it !is RunShellLoopNudgePolicy.Action.CONTINUE })
    }
}
