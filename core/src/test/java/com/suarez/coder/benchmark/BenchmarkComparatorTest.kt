package com.suarez.coder.benchmark

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A→B delta matematiği: `(B - A) / abs(A) * 100`, sıfıra bölme güvenliği ve yuvarlama YAPILMAMASI.
 */
class BenchmarkComparatorTest {
    private fun record(
        jobId: String = "job-a",
        elapsedMs: Long = 0L,
        totalSteps: Int = 0,
        inputTokens: Long = 0L,
        outputTokens: Long = 0L,
        actualCostUsd: Double = 0.0,
    ) = SessionBenchmarkRecord(
        jobId = jobId,
        timestampIso = "2026-01-01T00:00:00Z",
        repo = "Suarez1907/Tessera",
        branch = "feat/benchmark",
        elapsedMs = elapsedMs,
        totalSteps = totalSteps,
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        actualCostUsd = actualCostUsd,
    )

    @Test
    fun positive_delta_is_reported_with_sign_magnitude() {
        assertEquals(50.0, BenchmarkComparator.deltaPct(100.0, 150.0)!!, 0.0)
    }

    @Test
    fun negative_delta_means_improvement() {
        assertEquals(-50.0, BenchmarkComparator.deltaPct(200.0, 100.0)!!, 0.0)
    }

    @Test
    fun zero_to_zero_is_exactly_zero() {
        assertEquals(0.0, BenchmarkComparator.deltaPct(0.0, 0.0)!!, 0.0)
        assertEquals(0.0, BenchmarkComparator.deltaPct(0L, 0L)!!, 0.0)
    }

    @Test
    fun zero_to_nonzero_is_null_not_infinity() {
        assertNull(BenchmarkComparator.deltaPct(0.0, 5.0))
        assertNull(BenchmarkComparator.deltaPct(0.0, -5.0))
        assertNull(BenchmarkComparator.deltaPct(0L, 1L))
    }

    @Test
    fun negative_baseline_uses_absolute_value() {
        // (-50 - (-100)) / |-100| * 100 = +50
        assertEquals(50.0, BenchmarkComparator.deltaPct(-100.0, -50.0)!!, 0.0)
    }

    @Test
    fun comparator_does_not_round_results() {
        val delta = BenchmarkComparator.deltaPct(3.0, 4.0)
        assertNotNull(delta)
        assertEquals(100.0 / 3.0, delta!!, 1e-12)
        assertTrue("Comparator yuvarlama yapmamalı: $delta", delta != 33.33)
    }

    @Test
    fun non_finite_inputs_are_neutralized() {
        assertNull(BenchmarkComparator.deltaPct(Double.NaN, 4.0))
        assertEquals(0.0, BenchmarkComparator.deltaPct(Double.POSITIVE_INFINITY, 0.0)!!, 0.0)
    }

    @Test
    fun compare_wires_all_five_metrics() {
        val a =
            record(
                jobId = "job-a",
                elapsedMs = 1_000L,
                totalSteps = 10,
                inputTokens = 1_000L,
                outputTokens = 500L,
                actualCostUsd = 0.5,
            )
        val b =
            record(
                jobId = "job-b",
                elapsedMs = 800L,
                totalSteps = 8,
                inputTokens = 1_200L,
                outputTokens = 400L,
                actualCostUsd = 0.4,
            )
        val cmp = BenchmarkComparator.compare(a, b)
        assertEquals(-20.0, cmp.elapsedDeltaPct!!, 1e-9)
        assertEquals(-20.0, cmp.stepsDeltaPct!!, 1e-9)
        assertEquals(20.0, cmp.inputTokensDeltaPct!!, 1e-9)
        assertEquals(-20.0, cmp.outputTokensDeltaPct!!, 1e-9)
        assertEquals(-20.0, cmp.costDeltaPct!!, 1e-9)
        assertEquals(a, cmp.a)
        assertEquals(b, cmp.b)
    }

    @Test
    fun zero_cost_runs_do_not_divide_by_zero() {
        val free = record(jobId = "free", actualCostUsd = 0.0)
        val alsoFree = record(jobId = "free2", actualCostUsd = 0.0)
        val paid = record(jobId = "paid", actualCostUsd = 0.25)
        assertEquals(0.0, BenchmarkComparator.compare(free, alsoFree).costDeltaPct!!, 0.0)
        assertNull(BenchmarkComparator.compare(free, paid).costDeltaPct)
    }

    @Test
    fun delta_list_order_is_fixed() {
        val cmp = BenchmarkComparator.compare(record(), record(jobId = "job-b"))
        assertEquals(
            listOf("elapsedMs", "totalSteps", "inputTokens", "outputTokens", "actualCostUsd"),
            cmp.deltas().map { it.first },
        )
    }
}
