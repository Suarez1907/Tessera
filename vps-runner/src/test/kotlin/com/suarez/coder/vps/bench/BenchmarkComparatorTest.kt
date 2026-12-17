package com.suarez.coder.vps.bench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchmarkComparatorTest {
    @Test
    fun `parseJsonl reads records and skips blank or corrupt lines`() {
        val records =
            parseJsonl(
                """
                {"taskId":"task-1","repo":"acme/one","passed":true,"durationSec":120.5,"costUsd":0.25,"turns":4,"cacheHitPct":80.0,"modeTag":"tessera"}

                not-json
                {"taskId":"missing-fields"}
                {"taskId":"task-2","repo":"acme/two","passed":false,"durationSec":300,"costUsd":0.5,"turns":8,"cacheHitPct":55.5,"failureCategory":"tests","modeTag":null}
                """.trimIndent(),
            )

        assertEquals(2, records.size)
        assertEquals("task-1", records[0].taskId)
        assertEquals("acme/one", records[0].repo)
        assertTrue(records[0].passed)
        assertEquals(120.5, records[0].durationSec, EPSILON)
        assertEquals(0.25, records[0].costUsd, EPSILON)
        assertEquals(4, records[0].turns)
        assertEquals(80.0, records[0].cacheHitPct, EPSILON)
        assertNull(records[0].failureCategory)
        assertEquals("tessera", records[0].modeTag)
        assertEquals("tests", records[1].failureCategory)
        assertNull(records[1].modeTag)
    }

    @Test
    fun `parseJsonl returns empty list for empty or wholly invalid input`() {
        assertTrue(parseJsonl("").isEmpty())
        assertTrue(parseJsonl("\n  \ninvalid\n[]\n").isEmpty())
    }

    @Test
    fun `summary computes odd median nearest rank p90 and averages`() {
        val summary =
            BenchmarkComparator.summarize(
                listOf(
                    record("a", duration = 30.0, cost = 0.3, turns = 3),
                    record("b", duration = 10.0, cost = 0.1, turns = 1),
                    record("c", duration = 20.0, cost = 0.2, turns = 2),
                ),
            )

        assertEquals(3, summary.total)
        assertEquals(3, summary.passed)
        assertEquals(100.0, summary.passRatePct, EPSILON)
        assertEquals(20.0, summary.medianDurationSec, EPSILON)
        assertEquals(30.0, summary.p90DurationSec, EPSILON)
        assertEquals(0.2, summary.avgCostUsd, EPSILON)
        assertEquals(2.0, summary.avgTurns, EPSILON)
    }

    @Test
    fun `summary computes even median and p90`() {
        val summary =
            BenchmarkComparator.summarize(
                listOf(
                    record("a", duration = 100.0),
                    record("b", duration = 20.0),
                    record("c", duration = 40.0),
                    record("d", duration = 60.0),
                    record("e", duration = 80.0),
                    record("f", duration = 10.0),
                    record("g", duration = 30.0),
                    record("h", duration = 50.0),
                    record("i", duration = 70.0),
                    record("j", duration = 90.0),
                ),
            )

        assertEquals(55.0, summary.medianDurationSec, EPSILON)
        assertEquals(90.0, summary.p90DurationSec, EPSILON)
    }

    @Test
    fun `summary computes pass rate and sorted failure breakdown`() {
        val summary =
            BenchmarkComparator.summarize(
                listOf(
                    record("a", passed = true),
                    record("b", passed = false, failure = "tests"),
                    record("c", passed = false, failure = "timeout"),
                    record("d", passed = false, failure = "tests"),
                    record("e", passed = true, failure = "ignored"),
                    record("f", passed = false),
                ),
            )

        assertEquals(6, summary.total)
        assertEquals(2, summary.passed)
        assertEquals(100.0 / 3.0, summary.passRatePct, EPSILON)
        assertEquals(linkedMapOf("tests" to 2, "timeout" to 1), summary.failureBreakdown)
    }

    @Test
    fun `empty summary uses zero values`() {
        val summary = BenchmarkComparator.summarize(emptyList())

        assertEquals(0, summary.total)
        assertEquals(0, summary.passed)
        assertEquals(0.0, summary.passRatePct, EPSILON)
        assertEquals(0.0, summary.medianDurationSec, EPSILON)
        assertEquals(0.0, summary.p90DurationSec, EPSILON)
        assertEquals(0.0, summary.avgCostUsd, EPSILON)
        assertEquals(0.0, summary.avgTurns, EPSILON)
        assertTrue(summary.failureBreakdown.isEmpty())
    }

    @Test
    fun `delta computes pass rate duration speed and cost changes`() {
        val baseline =
            listOf(
                record("a", passed = true, duration = 100.0, cost = 0.4),
                record("b", passed = false, duration = 300.0, cost = 0.6),
            )
        val candidate =
            listOf(
                record("a", passed = true, duration = 50.0, cost = 0.2),
                record("b", passed = true, duration = 150.0, cost = 0.4),
            )

        val delta = BenchmarkComparator.computeDelta(baseline, candidate)

        assertEquals(50.0, delta.passRateDeltaPct, EPSILON)
        assertEquals(-100.0, delta.medianDurationDeltaSec, EPSILON)
        assertEquals(50.0, delta.speedImprovementPct, EPSILON)
        assertEquals(-0.2, delta.avgCostDeltaUsd, EPSILON)
        assertEquals(listOf("b"), delta.newlyPassedTasks)
        assertTrue(delta.regressedTasks.isEmpty())
    }

    @Test
    fun `delta detects newly passed and regressed tasks but ignores new tasks`() {
        val baseline =
            listOf(
                record("pass-to-fail", passed = true),
                record("fail-to-pass", passed = false),
                record("stable-pass", passed = true),
                record("removed", passed = false),
            )
        val candidate =
            listOf(
                record("pass-to-fail", passed = false),
                record("fail-to-pass", passed = true),
                record("stable-pass", passed = true),
                record("new-pass", passed = true),
            )

        val delta = BenchmarkComparator.computeDelta(baseline, candidate)

        assertEquals(listOf("fail-to-pass"), delta.newlyPassedTasks)
        assertEquals(listOf("pass-to-fail"), delta.regressedTasks)
    }

    @Test
    fun `delta handles empty inputs and zero baseline duration`() {
        val empty = BenchmarkComparator.computeDelta(emptyList(), emptyList())
        assertEquals(0.0, empty.passRateDeltaPct, EPSILON)
        assertEquals(0.0, empty.medianDurationDeltaSec, EPSILON)
        assertEquals(0.0, empty.speedImprovementPct, EPSILON)
        assertEquals(0.0, empty.avgCostDeltaUsd, EPSILON)
        assertTrue(empty.newlyPassedTasks.isEmpty())
        assertTrue(empty.regressedTasks.isEmpty())

        val zeroBaseline =
            BenchmarkComparator.computeDelta(
                listOf(record("a", duration = 0.0)),
                listOf(record("a", duration = 10.0)),
            )
        assertEquals(0.0, zeroBaseline.speedImprovementPct, EPSILON)
    }

    @Test
    fun `markdown contains comparison metrics target and task changes`() {
        val delta =
            BenchmarkComparator.computeDelta(
                listOf(
                    record("a", passed = true, duration = 360.0, cost = 1.0, turns = 10),
                    record("b", passed = false, duration = 360.0, cost = 1.0, turns = 10),
                ),
                listOf(
                    record("a", passed = false, duration = 180.0, cost = 0.5, turns = 5),
                    record("b", passed = true, duration = 180.0, cost = 0.5, turns = 5),
                ),
            )

        val markdown = BenchmarkComparator.formatMarkdown(delta)

        assertTrue(markdown.contains("Tessera vs. Claude Code"))
        assertTrue(markdown.contains("| Metric | Baseline (Claude Code) | Candidate (Tessera) | Delta |"))
        assertTrue(markdown.contains("| Pass rate | 50.00% | 50.00% | +0.00 pp |"))
        assertTrue(markdown.contains("| Median duration | 360.00 s | 180.00 s | -180.00 s |"))
        assertTrue(markdown.contains("| Speed improvement | — | — | +50.00% |"))
        assertTrue(markdown.contains("~360 s"))
        assertTrue(markdown.contains("Newly passed tasks: `b`"))
        assertTrue(markdown.contains("Regressed tasks: `a`"))
    }

    private fun record(
        taskId: String,
        passed: Boolean = true,
        duration: Double = 100.0,
        cost: Double = 0.25,
        turns: Int = 4,
        failure: String? = null,
    ): BenchmarkRunRecord =
        BenchmarkRunRecord(
            taskId = taskId,
            repo = "acme/repo",
            passed = passed,
            durationSec = duration,
            costUsd = cost,
            turns = turns,
            cacheHitPct = 75.0,
            failureCategory = failure,
            modeTag = "test",
        )

    private companion object {
        const val EPSILON = 0.000001
    }
}
