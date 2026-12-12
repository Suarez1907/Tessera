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
    fun ledgerRecordsPassRateAndCostPerSolvedOnTheProbe() {
        val l = CapabilityLedger(tmp.newFile("cap.json").also { it.delete() })
        val runs = (1..10).map { ScenarioRun("s$it", it <= 6, 0.02, 3) }
        val p = l.record(1, runs, "c1")
        assertEquals(60.0, p.capability, 1e-9)
        assertEquals(6, p.solved)
        assertEquals(0.2 / 6, p.usdPerSolved, 1e-9)
        assertEquals(30.0, p.solvedPerUsd, 1e-9)
        assertEquals(1, l.points().size)
        assertTrue(l.csv().lines().size == 2)
        // Old-format lines (growing-pool counts) are ignored, not mixed into the curve.
        java.io.File(tmp.root, "cap.json.points").appendText("{\"round\":0,\"at\":0,\"capability\":99,\"solved\":9,\"pool\":9}\n")
        assertEquals(1, l.points().size)
    }

    @Test
    fun probeSetFreezesOnceAndNeverChanges() {
        val pool = ReplayScenarioPool(null)
        val f = tmp.newFile("probe.json").also { it.delete() }
        val probe = ProbeSet(f)
        val few = (1..5).map { sc(it) }
        few.forEach { pool.add(it) }
        assertTrue(probe.ensure(pool, few).isEmpty())
        val many = (1..30).map { sc(it) }
        many.forEach { pool.add(it) }
        val frozen = probe.ensure(pool, many)
        assertEquals(ProbeSet.DEFAULT_SIZE, frozen.size)
        assertEquals(frozen, ProbeSet(f).ensure(pool, (31..60).map { sc(it) }))
    }

    @Test
    fun compoundingIsJudgedOnSolvedPerDollarNotOnTheBoundedPassRate() {
        val pts = (1..8).map { CapabilityLedger.Point(it, it.toLong(), 70.0, 7, 10, 0.1 / 2.0.pow(it / 4.0), 10 * 2.0.pow(it / 4.0)) }
        val f = ExponentialFit.ofLedger(pts)
        assertTrue(f.compounding)
        assertEquals(4.0, f.doublingRounds, 1e-6)
    }

    private fun sc(i: Int) = ReplayScenario(
        id = "p$i", repo = "o/r", baseSha = "a".repeat(40), prompt = "task $i", targetFiles = listOf("A$i.kt"),
        verifyCommand = "./gradlew test", category = listOf("bugfix", "ui", "feature")[i % 3], difficulty = 1 + i % 3,
        createdAt = 0L, sourceTaskId = "t$i",
    )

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
    fun reportIsSerializable() {
        val o = CompoundingReport.json(listOf(pt(1, 1, true)), emptyList(), null, listOf(1))
        assertNotNull(o.getJSONArray("arms"))
    }
}
