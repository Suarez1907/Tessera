package com.suarez.coder.wheel

import com.suarez.coder.wheel.WheelGearAndThinkingController.MeasuredEffortSignals
import com.suarez.coder.wheel.WheelGearAndThinkingController.TurnEffortContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G4: pure measured-signal rules for the auto effort choice. */
class WheelGearAndThinkingMeasuredEffortTest {
    private val controller = WheelGearAndThinkingController()

    private fun signals(
        streak: Int = 0,
        spent: Double = 0.0,
        budget: Double = 0.0,
    ) = MeasuredEffortSignals(failureStreak = streak, spentUsd = spent, budgetUsd = budget)

    @Test
    fun streak_of_two_raises_one_step() {
        val adj = MeasuredEffortRules.adjust("medium", signals(streak = 2))
        assertEquals("medium", adj?.from)
        assertEquals("high", adj?.to)
        assertTrue(adj!!.reason.contains("2 art arda"))
    }

    @Test
    fun streak_below_two_changes_nothing() {
        assertNull(MeasuredEffortRules.adjust("low", signals(streak = 1)))
        assertNull(MeasuredEffortRules.adjust("medium", signals(streak = 0)))
    }

    @Test
    fun streak_never_raises_above_high() {
        // high is the ceiling, so a high base stays put and returns no adjustment.
        assertNull(MeasuredEffortRules.adjust("high", signals(streak = 5)))
        // xhigh from the controller's repeated-error branch is brought down to high, never kept above it.
        val adj = MeasuredEffortRules.adjust("xhigh", signals(streak = 2))
        assertEquals("high", adj?.to)
    }

    @Test
    fun spend_over_seventy_percent_drops_one_step() {
        val adj = MeasuredEffortRules.adjust("high", signals(spent = 7.1, budget = 10.0))
        assertEquals("high", adj?.from)
        assertEquals("medium", adj?.to)
        assertTrue(adj!!.reason.contains("%70"))
    }

    @Test
    fun spend_at_or_below_seventy_percent_does_not_drop() {
        assertNull(MeasuredEffortRules.adjust("high", signals(spent = 7.0, budget = 10.0)))
        assertNull(MeasuredEffortRules.adjust("high", signals(spent = 3.0, budget = 10.0)))
    }

    @Test
    fun budget_drop_never_goes_below_low() {
        assertNull(MeasuredEffortRules.adjust("low", signals(spent = 9.0, budget = 10.0)))
        val adj = MeasuredEffortRules.adjust("medium", signals(spent = 9.0, budget = 10.0))
        assertEquals("low", adj?.to)
    }

    @Test
    fun uncapped_job_never_triggers_the_budget_rule() {
        assertNull(MeasuredEffortRules.adjust("high", signals(spent = 1_000.0, budget = 0.0)))
    }

    @Test
    fun budget_pressure_wins_over_streak() {
        val adj = MeasuredEffortRules.adjust("medium", signals(streak = 3, spent = 8.0, budget = 10.0))
        assertEquals("low", adj?.to)
    }

    @Test
    fun xhigh_is_never_produced_by_the_rules() {
        for (base in listOf("low", "medium", "high", "xhigh")) {
            for (streak in 0..4) {
                for (spent in listOf(0.0, 5.0, 9.0)) {
                    val adj = MeasuredEffortRules.adjust(base, signals(streak = streak, spent = spent, budget = 10.0))
                    if (adj != null) {
                        assertFalse("xhigh produced from $base streak=$streak spent=$spent", adj.to == "xhigh")
                    }
                }
            }
        }
    }

    @Test
    fun unknown_base_is_left_alone() {
        assertNull(MeasuredEffortRules.adjust("minimal", signals(streak = 2)))
    }

    @Test
    fun controller_applies_measured_signal_in_auto_mode() {
        val ctx =
            TurnEffortContext(
                modelId = "qwen/qwen4-max",
                isSingleFilePatch = true,
                touchedFileCount = 1,
                measured = signals(streak = 2),
            )
        val decision = controller.resolveTurnEffort(ctx)
        assertEquals("high", decision.wireValue)
        assertEquals("medium", decision.measuredAdjustment?.from)
        assertTrue(decision.reason.contains("2 art arda"))
    }

    @Test
    fun controller_leaves_manual_lock_untouched() {
        val ctx =
            TurnEffortContext(
                modelId = "qwen/qwen4-max",
                manualThinkingOverride = "low",
                measured = signals(streak = 3, spent = 9.0, budget = 10.0),
            )
        val decision = controller.resolveTurnEffort(ctx)
        assertEquals("low", decision.wireValue)
        assertNull(decision.measuredAdjustment)
    }

    @Test
    fun controller_reports_no_adjustment_when_signals_change_nothing() {
        val ctx =
            TurnEffortContext(
                modelId = "qwen/qwen4-max",
                isSingleFilePatch = true,
                touchedFileCount = 1,
                measured = signals(streak = 0, spent = 1.0, budget = 10.0),
            )
        val decision = controller.resolveTurnEffort(ctx)
        assertNull(decision.measuredAdjustment)
        assertEquals("medium", decision.wireValue)
    }
}
