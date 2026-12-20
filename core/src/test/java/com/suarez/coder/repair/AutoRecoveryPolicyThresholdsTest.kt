package com.suarez.coder.repair

import com.suarez.coder.policy.HarnessThresholds
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoRecoveryPolicyThresholdsTest {

    private val unknownObstacle = "beklenmeyen bir sorun"

    @Test
    fun `default worker rounds hand the obstacle to the architect on the third identical block`() {
        val policy = AutoRecoveryPolicy()
        assertEquals(AutoRecoveryPolicy.Action.FEED_WORKER, policy.onBlocked(unknownObstacle).action)
        assertEquals(AutoRecoveryPolicy.Action.FEED_WORKER, policy.onBlocked(unknownObstacle).action)
        assertEquals(AutoRecoveryPolicy.Action.ESCALATE_ARCHITECT, policy.onBlocked(unknownObstacle).action)
    }

    @Test
    fun `a raised worker round limit keeps the worker on the third and fourth block`() {
        val rounds = HarnessThresholds.fromJson("""{"autoRecoveryWorkerRounds":4}""").autoRecoveryWorkerRounds
        val policy = AutoRecoveryPolicy(maxWorkerRounds = rounds)
        repeat(3) { assertEquals(AutoRecoveryPolicy.Action.FEED_WORKER, policy.onBlocked(unknownObstacle).action) }
        assertEquals(AutoRecoveryPolicy.Action.FEED_WORKER, policy.onBlocked(unknownObstacle).action)
        assertEquals(AutoRecoveryPolicy.Action.ESCALATE_ARCHITECT, policy.onBlocked(unknownObstacle).action)
    }
}
