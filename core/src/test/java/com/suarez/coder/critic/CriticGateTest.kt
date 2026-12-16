package com.suarez.coder.critic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CriticGateTest {
    @Test
    fun passWithOnlyMediumLowFindingsAllowsPushAtCycleLimit() {
        val findings =
            listOf(
                CriticFinding("MEDIUM", "naming"),
                CriticFinding("LOW", "style"),
            )

        assertTrue(CriticGate.shouldAllowPush(findings, maxCriticReviewCycles = 1, completedCycles = 1))
        assertTrue(CriticGate.shouldAllowPush(emptyList(), maxCriticReviewCycles = 1, completedCycles = 1))
    }

    @Test
    fun unresolvedHighOrCriticalFindingsStillBlockPush() {
        assertFalse(CriticGate.shouldAllowPush(listOf(CriticFinding("HIGH", "bug")), 1, 1))
        assertFalse(CriticGate.shouldAllowPush(listOf(CriticFinding("CRITICAL", "security")), 3, 1))
    }
}
