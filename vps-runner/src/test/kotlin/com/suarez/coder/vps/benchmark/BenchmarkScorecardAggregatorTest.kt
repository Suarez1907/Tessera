package com.suarez.coder.vps.benchmark

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchmarkScorecardAggregatorTest {
    private val outcomes =
        listOf(
            outcome("tessera-01", "bugfix", "model-a", true, 0.20, 100, repo = "Suarez1907/Tessera"),
            outcome("tessera-02", "bugfix", "model-a", false, 0.40, 300, repo = "Suarez1907/Tessera"),
            outcome("taktikx-01", "feature", "model-b", true, 0.60, 200, repo = "Suarez1907/TaktikX"),
            outcome("taktikx-02", "feature", "model-b", true, 0.80, 500, repo = "Suarez1907/TaktikX"),
        )

    @Test
    fun `computes pass rate cost average and even median duration`() {
        val scorecard = BenchmarkScorecardAggregator.aggregate(outcomes)
        assertEquals(4, scorecard.totalTasks)
        assertEquals(3, scorecard.passedTasks)
        assertEquals(75.0, scorecard.passRatePct, 0.000001)
        assertEquals(2.0, scorecard.totalCostUsd, 0.000001)
        assertEquals(0.5, scorecard.avgCostUsd, 0.000001)
        assertEquals(275.0, scorecard.avgDurationMs, 0.000001)
        assertEquals(250.0, scorecard.medianDurationMs, 0.000001)
    }

    @Test
    fun `computes odd median and empty scorecard`() {
        val odd = BenchmarkScorecardAggregator.aggregate(outcomes.take(3))
        assertEquals(200.0, odd.medianDurationMs, 0.000001)

        val empty = BenchmarkScorecardAggregator.aggregate(emptyList())
        assertEquals(0, empty.totalTasks)
        assertEquals(0.0, empty.passRatePct, 0.0)
        assertEquals(0.0, empty.avgCostUsd, 0.0)
        assertEquals(0.0, empty.medianDurationMs, 0.0)
        assertTrue(empty.byCategory.isEmpty())
    }

    @Test
    fun `groups category model and repository with independent statistics`() {
        val scorecard = BenchmarkScorecardAggregator.aggregate(outcomes)
        assertEquals(setOf("bugfix", "feature"), scorecard.byCategory.keys)
        assertEquals(50.0, scorecard.byCategory.getValue("bugfix").passRatePct, 0.000001)
        assertEquals(100.0, scorecard.byCategory.getValue("feature").passRatePct, 0.000001)
        assertEquals(200.0, scorecard.byCategory.getValue("bugfix").medianDurationMs, 0.000001)

        assertEquals(setOf("model-a", "model-b"), scorecard.byModel.keys)
        assertEquals(0.3, scorecard.byModel.getValue("model-a").avgCostUsd, 0.000001)
        assertEquals(350.0, scorecard.byModel.getValue("model-b").avgDurationMs, 0.000001)

        assertEquals(setOf("Suarez1907/Tessera", "Suarez1907/TaktikX"), scorecard.byRepo.keys)
        assertEquals(2, scorecard.byRepo.getValue("Suarez1907/Tessera").totalTasks)
        assertEquals(1, scorecard.byRepo.getValue("Suarez1907/Tessera").passedTasks)
        assertEquals(2, scorecard.byRepo.getValue("Suarez1907/TaktikX").passedTasks)
    }

    @Test
    fun `baseline comparison detects regression only beyond two point drop`() {
        val baseline = BenchmarkScorecardAggregator.aggregate(outcomes)
        val improved = BenchmarkScorecardAggregator.aggregate(outcomes.map { it.copy(passed = true, costUsd = 0.25, durationMs = 150) })
        val delta = improved.compareToBaseline(baseline)
        assertEquals(25.0, delta.passRateDeltaPct, 0.000001)
        assertEquals(-0.25, delta.avgCostDeltaUsd, 0.000001)
        assertEquals(-125.0, delta.avgDurationDeltaMs, 0.000001)
        assertFalse(delta.regressed)

        val smallDrop = scorecard(passRatePct = 73.0).compareToBaseline(scorecard(passRatePct = 75.0))
        assertEquals(-2.0, smallDrop.passRateDeltaPct, 0.000001)
        assertFalse(smallDrop.regressed)

        val regression = scorecard(passRatePct = 72.9).compareToBaseline(scorecard(passRatePct = 75.0))
        assertTrue(regression.regressed)
    }

    @Test
    fun `json exposes aggregate groups delta and parses outcomes`() {
        val scorecard = BenchmarkScorecardAggregator.aggregate(outcomes)
        val json = scorecard.toJson()
        assertEquals(75.0, json.getDouble("passRatePct"), 0.000001)
        assertEquals(2, json.getJSONObject("byCategory").length())
        assertEquals(2, json.getJSONObject("byModel").length())
        assertEquals(2, json.getJSONObject("byRepo").length())

        val array = JSONArray(outcomes.map(BenchmarkTaskOutcome::toJson))
        assertEquals(outcomes, BenchmarkScorecardAggregator.outcomesFromJson(array))
        val baseline = BenchmarkScorecard.fromJson(json)
        assertEquals(0.0, scorecard.compareToBaseline(baseline).passRateDeltaPct, 0.000001)
        assertFalse(scorecard.compareToBaseline(baseline).toJson().getBoolean("regressed"))
    }

    private fun outcome(
        id: String,
        category: String,
        model: String,
        passed: Boolean,
        cost: Double,
        duration: Long,
        repo: String,
    ) = BenchmarkTaskOutcome(id, repo, category, model, passed, cost, duration, turns = 3)

    private fun scorecard(passRatePct: Double): BenchmarkScorecard =
        BenchmarkScorecard(
            totalTasks = 100,
            passedTasks = passRatePct.toInt(),
            passRatePct = passRatePct,
            totalCostUsd = 10.0,
            avgCostUsd = 0.1,
            avgDurationMs = 100.0,
            medianDurationMs = 100.0,
            byCategory = emptyMap(),
            byModel = emptyMap(),
            byRepo = emptyMap(),
        )
}
