package com.suarez.coder.evolution.science

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.pow
import kotlin.random.Random

class CompoundingTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun pt(round: Int, axis: Int, accepted: Boolean, gain: Double = if (accepted) 2.0 else 0.0, cost: Double = 0.01) =
        CurvePoint(round, 0L, axis, 0.5, cost, 5.0, 50.0, accepted, gain)

    @Test
    fun banditLearnsWhichAxisPays() {
        val history = (1..30).map { pt(it, if (it % 2 == 0) 1 else 2, accepted = it % 2 == 0) }
        val r = Random(7)
        val picks = (1..400).map { AxisBandit.pick(history, listOf(1, 2), emptySet(), r) }
        assertTrue("axis 1 always wins, axis 2 never: ${picks.count { it == 1 }}", picks.count { it == 1 } > 360)
    }

    @Test
    fun banditStillExploresAnUntriedAxis() {
        val history = (1..6).map { pt(it, 1, accepted = it % 3 == 0) }
        val r = Random(3)
        val picks = (1..400).map { AxisBandit.pick(history, listOf(1, 2), emptySet(), r) }
        assertTrue(picks.count { it == 2 } > 100)
    }

    @Test
    fun banditSkipsSaturatedAxesWhileOthersAreOpen() {
        val r = Random(1)
        assertTrue((1..50).all { AxisBandit.pick(emptyList(), listOf(1, 2, 3), setOf(1, 2), r) == 3 })
    }

    @Test
    fun betaSamplesStayInRangeWithTheRightMean() {
        val r = Random(11)
        val xs = (1..4000).map { AxisBandit.betaSample(8.0, 2.0, r) }
        assertTrue(xs.all { it in 0.0..1.0 })
        assertEquals(0.8, xs.average(), 0.02)
    }

    @Test
    fun crossoverAddsTheOtherChampionsChanges() {
        val base = EvolvableConfig.DEFAULT
        val a = EvolvableConfig(base.values + ("router.riskLow" to 20), id = "a")
        val b = EvolvableConfig(base.values + ("tools.readBatch" to 60) + ("router.riskLow" to 45), id = "b")
        val child = Crossover.combine(a, b)!!
        assertEquals(20, child.int("router.riskLow"))
        assertEquals(60, child.int("tools.readBatch"))
        assertEquals("a", child.parentId)
        assertNull(Crossover.combine(a, a))
    }

    @Test
    fun ledgerCountsEachScenarioOnceAtItsBestWeight() {
        val l = CapabilityLedger(tmp.newFile("cap.json").also { it.delete() })
        l.record(1, mapOf("s1" to 2.0, "s2" to 1.0), poolSize = 10)
        val p = l.record(2, mapOf("s1" to 3.0, "s3" to 1.0), poolSize = 12)
        assertEquals(5.0, p.capability, 1e-9)
        assertEquals(3, p.solved)
        assertEquals(2, l.points().size)
        assertTrue(l.csv().lines().size == 3)
        assertEquals(1.0, l.weight(1, 1.0), 1e-9)
        assertEquals(6.0, l.weight(3, 0.0), 1e-9)
    }

    @Test
    fun exponentialFitFindsTheDoublingTime() {
        val pts = (1..8).map { it.toDouble() to 3.0 * 2.0.pow(it / 4.0) }
        val f = ExponentialFit.fit(pts)
        assertTrue(f.compounding)
        assertEquals(4.0, f.doublingRounds, 1e-6)
        val flat = ExponentialFit.fit((1..8).map { it.toDouble() to 5.0 })
        assertFalse(flat.compounding)
    }

    @Test
    fun budgetBuysMoreRoundsWhenRoundsPayAndStopsAtTheCap() {
        val paying = (1..10).map { pt(it, 1, accepted = true, gain = 5.0, cost = 0.001) }
        val plan = CompoundingBudget.plan(paying, dailyCapUsd = 10.0, spentTodayUsd = 0.0, roundCostUsd = 0.5)
        assertEquals(8, plan.rounds)
        val capped = CompoundingBudget.plan(paying, dailyCapUsd = 1.0, spentTodayUsd = 0.0, roundCostUsd = 0.5)
        assertEquals(2, capped.rounds)
        val dry = (1..10).map { pt(it, 1, accepted = false, cost = 0.01) }
        assertEquals(1, CompoundingBudget.plan(dry, 10.0, 0.0, 0.5).rounds)
        assertEquals(0, CompoundingBudget.plan(paying, 1.0, 1.0, 0.5).rounds)
    }

    @Test
    fun growthIsClaimedOnFrozenEfficiencyNotOnTheCumulativeLedger() {
        // Efficiency doubles every 3 measurements: compounding. A flat one is not, whatever the ledger does.
        val doubling = (1..6).map { FrozenBenchmark.Point(it, 0L, 0.6, 6, 10, 6.0 / 2.0.pow(it / 3.0)) }
        assertTrue(ExponentialFit.ofEfficiency(doubling).compounding)
        val flat = (1..6).map { FrozenBenchmark.Point(it, 0L, 0.6, 6, 10, 6.0) }
        assertFalse(ExponentialFit.ofEfficiency(flat).compounding)
        val o = CompoundingReport.json(emptyList(), emptyList(), null, listOf(1), doubling)
        assertEquals(0.6, o.getDouble("frozenPassRate"), 1e-9)
        assertTrue(o.getBoolean("compounding"))
    }

    @Test
    fun reportIsSerializable() {
        val o = CompoundingReport.json(listOf(pt(1, 1, true)), emptyList(), null, listOf(1))
        assertNotNull(o.getJSONArray("arms"))
    }
}
