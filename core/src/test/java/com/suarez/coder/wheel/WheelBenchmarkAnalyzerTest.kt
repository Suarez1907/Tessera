package com.suarez.coder.wheel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WheelBenchmarkAnalyzerTest {

    private fun sample(
        mode: WheelRunMode = WheelRunMode.HYBRID,
        gear: Int = 2,
        durationMs: Long = 1000L,
        input: Long = 1000L,
        output: Long = 100L,
        cached: Long = 500L,
        l2Hits: Int = 0,
        chords: Int = 0,
        workers: Int = 1,
        cost: Double = 0.025,
        success: Boolean = true,
    ) = WheelRunSample(mode, gear, durationMs, input, output, cached, l2Hits, chords, workers, cost, success)

    @Test
    fun emptyListProducesZeroedReportWithoutCrash() {
        val r = WheelBenchmarkAnalyzer.analyze(emptyList(), singleModelBaselineUsd = 1.0)
        assertEquals(0, r.runCount)
        assertEquals(0, r.successCount)
        assertEquals(0.0, r.successRatePercent, 0.0)
        assertEquals(0.0, r.avgCachePercent, 0.0)
        assertEquals(0L, r.p50DurationMs)
        assertEquals(0L, r.p95DurationMs)
        assertEquals(mapOf(1 to 0, 2 to 0, 3 to 0), r.gearDistribution)
        assertEquals(0, r.totalFailureChords)
        assertEquals(0.0, r.totalCostUsd, 0.0)
        assertEquals(0.0, r.savingsPercent, 0.0)
        assertNull(r.recommendedMode)
    }

    @Test
    fun singleRecordPercentilesEqualItsDuration() {
        val r = WheelBenchmarkAnalyzer.analyze(listOf(sample(durationMs = 777L, gear = 3)))
        assertEquals(1, r.runCount)
        assertEquals(100.0, r.successRatePercent, 0.0)
        assertEquals(777L, r.p50DurationMs)
        assertEquals(777L, r.p95DurationMs)
        assertEquals(mapOf(1 to 0, 2 to 0, 3 to 1), r.gearDistribution)
        assertEquals(50.0, r.avgCachePercent, 0.0)
        assertEquals(WheelRunMode.HYBRID, r.recommendedMode)
    }

    @Test
    fun tenMixedRunsComputeP50P95DistributionAndSavings() {
        val runs = (1..10).map { i ->
            sample(
                gear = ((i - 1) % 3) + 1,
                durationMs = i * 100L,
                l2Hits = i,
                chords = if (i > 8) 2 else 0,
                workers = 2,
                success = i <= 8,
            )
        }
        val r = WheelBenchmarkAnalyzer.analyze(runs, singleModelBaselineUsd = 1.0)
        assertEquals(10, r.runCount)
        assertEquals(8, r.successCount)
        assertEquals(80.0, r.successRatePercent, 1e-9)
        assertEquals(500L, r.p50DurationMs)
        assertEquals(1000L, r.p95DurationMs)
        assertEquals(mapOf(1 to 4, 2 to 3, 3 to 3), r.gearDistribution)
        assertEquals(4, r.totalFailureChords)
        assertEquals(55, r.totalL2PageHits)
        assertEquals(2.0, r.avgParallelWorkers, 1e-9)
        assertEquals(10_000L, r.totalInputTokens)
        assertEquals(1_000L, r.totalOutputTokens)
        assertEquals(5_000L, r.totalCachedTokens)
        assertEquals(50.0, r.avgCachePercent, 1e-9)
        assertEquals(0.25, r.totalCostUsd, 1e-9)
        assertEquals(75.0, r.savingsPercent, 1e-9)
    }

    @Test
    fun zeroTokensAndZeroCostDoNotCrashOrDivideByZero() {
        val r = WheelBenchmarkAnalyzer.analyze(
            listOf(sample(input = 0L, output = 0L, cached = 0L, cost = 0.0)),
            singleModelBaselineUsd = 0.0,
        )
        assertEquals(0.0, r.avgCachePercent, 0.0)
        assertEquals(0.0, r.savingsPercent, 0.0)
        assertEquals(0.0, r.totalCostUsd, 0.0)
    }

    @Test
    fun negativeAndNaNInputsAreSanitized() {
        val bad = WheelRunSample(
            mode = WheelRunMode.ZERO_VPS,
            gear = 9,
            durationMs = -50L,
            inputTokens = -10L,
            outputTokens = -1L,
            cachedTokens = 999L,
            l2PageHits = -3,
            failureChords = -2,
            parallelWorkers = 0,
            costUsd = Double.NaN,
            success = true,
        )
        val r = WheelBenchmarkAnalyzer.analyze(listOf(bad), singleModelBaselineUsd = Double.NaN)
        assertEquals(0L, r.totalInputTokens)
        assertEquals(0L, r.totalOutputTokens)
        assertEquals(0L, r.totalCachedTokens)
        assertEquals(0L, r.p50DurationMs)
        assertEquals(0, r.totalFailureChords)
        assertEquals(0, r.totalL2PageHits)
        assertEquals(1.0, r.avgParallelWorkers, 0.0)
        assertEquals(0.0, r.totalCostUsd, 0.0)
        assertEquals(0.0, r.baselineCostUsd, 0.0)
        assertEquals(0.0, r.savingsPercent, 0.0)
        assertEquals(mapOf(1 to 0, 2 to 0, 3 to 1), r.gearDistribution)
    }

    @Test
    fun cachedTokensClampedToInputTokens() {
        val r = WheelBenchmarkAnalyzer.analyze(listOf(sample(input = 100L, cached = 500L)))
        assertEquals(100L, r.totalCachedTokens)
        assertEquals(100.0, r.avgCachePercent, 1e-9)
    }

    @Test
    fun savingsClampedAtHundredPercentAndNegativeWhenOverBaseline() {
        val free = WheelBenchmarkAnalyzer.analyze(listOf(sample(cost = 0.0)), singleModelBaselineUsd = 1.0)
        assertEquals(100.0, free.savingsPercent, 1e-9)
        val pricey = WheelBenchmarkAnalyzer.analyze(listOf(sample(cost = 2.0)), singleModelBaselineUsd = 1.0)
        assertEquals(-100.0, pricey.savingsPercent, 1e-9)
    }

    @Test
    fun recommendationPrefersCheapestSuccessfulModeWithDeterministicTieBreak() {
        val runs = listOf(
            sample(mode = WheelRunMode.ZERO_VPS, cost = 0.10),
            sample(mode = WheelRunMode.VPS_PERSISTENT, cost = 0.01),
            sample(mode = WheelRunMode.HYBRID, cost = 0.01),
            sample(mode = WheelRunMode.ZERO_VPS, cost = 0.0, success = false),
        )
        val r = WheelBenchmarkAnalyzer.analyze(runs)
        assertEquals(WheelRunMode.HYBRID, r.recommendedMode)
    }

    @Test
    fun noSuccessfulRunsMeansNoRecommendation() {
        val r = WheelBenchmarkAnalyzer.analyze(listOf(sample(success = false), sample(success = false)))
        assertNull(r.recommendedMode)
        assertEquals(0.0, r.successRatePercent, 0.0)
    }

    @Test
    fun percentileNearestRankOnTwelveSortedValues() {
        val sorted = (1..12).map { it * 10L }
        assertEquals(60L, WheelBenchmarkAnalyzer.percentile(sorted, 0.50))
        assertEquals(120L, WheelBenchmarkAnalyzer.percentile(sorted, 0.95))
        assertEquals(0L, WheelBenchmarkAnalyzer.percentile(emptyList(), 0.95))
        assertTrue(WheelBenchmarkAnalyzer.percentile(sorted, 0.50) <= WheelBenchmarkAnalyzer.percentile(sorted, 0.95))
    }
}
