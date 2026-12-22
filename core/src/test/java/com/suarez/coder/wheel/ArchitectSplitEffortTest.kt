package com.suarez.coder.wheel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** F7: the architect's split never asks for xhigh. Plan or audit turns get high, and small plans get medium. */
class ArchitectSplitEffortTest {
    private val model = "claude-sonnet-5-5"

    private fun effort(ctx: WheelGearAndThinkingController.TurnEffortContext): String =
        WheelGearAndThinkingController().resolveTurnEffort(ctx).wireValue

    @Test
    fun split_with_unknown_part_count_is_high_and_never_xhigh() {
        val wire = effort(WheelGearAndThinkingController.TurnEffortContext(modelId = model, isSplitTurn = true, isPlanOrAuditTurn = true))
        assertEquals("high", wire)
    }

    @Test
    fun small_split_with_two_or_three_parts_is_medium() {
        for (parts in listOf(2, 3)) {
            val wire = effort(
                WheelGearAndThinkingController.TurnEffortContext(modelId = model, isSplitTurn = true, splitPartCount = parts),
            )
            assertEquals("parts=$parts", "medium", wire)
        }
    }

    @Test
    fun larger_split_is_high() {
        val wire = effort(WheelGearAndThinkingController.TurnEffortContext(modelId = model, isSplitTurn = true, splitPartCount = 7))
        assertEquals("high", wire)
    }

    @Test
    fun a_split_is_never_xhigh_even_with_a_repeated_error_or_architect_recovery() {
        val repeated =
            effort(WheelGearAndThinkingController.TurnEffortContext(modelId = model, isSplitTurn = true, repeatedErrorCount = 3, isArchitectRecovery = true))
        assertNotEquals("xhigh", repeated)
        assertEquals("high", repeated)
    }

    @Test
    fun the_turn_after_a_cut_thought_thinks_little_whatever_else_holds() {
        val wire =
            effort(
                WheelGearAndThinkingController.TurnEffortContext(modelId = model, followsCutThought = true, isVerifierBackpressure = true, repeatedErrorCount = 3),
            )
        assertEquals("low", wire)
    }

    @Test
    fun plan_or_audit_turn_outside_a_split_is_still_high() {
        val wire = effort(WheelGearAndThinkingController.TurnEffortContext(modelId = model, isPlanOrAuditTurn = true, activeRing = WheelRing.INNER_STRATEGY))
        assertEquals("high", wire)
    }

    @Test
    fun architect_recovery_outside_a_split_keeps_xhigh() {
        val wire = effort(WheelGearAndThinkingController.TurnEffortContext(modelId = model, isArchitectRecovery = true))
        assertEquals("xhigh", wire)
    }
}
