package com.suarez.coder.vps.bench

import java.util.Locale
import kotlin.math.ceil

data class BenchmarkSummary(
    val total: Int,
    val passed: Int,
    val passRatePct: Double,
    val medianDurationSec: Double,
    val p90DurationSec: Double,
    val avgCostUsd: Double,
    val avgTurns: Double,
    val failureBreakdown: Map<String, Int>,
)

data class BenchmarkDelta(
    val baseline: BenchmarkSummary,
    val candidate: BenchmarkSummary,
    val passRateDeltaPct: Double,
    val medianDurationDeltaSec: Double,
    val speedImprovementPct: Double,
    val avgCostDeltaUsd: Double,
    val newlyPassedTasks: List<String>,
    val regressedTasks: List<String>,
)

object BenchmarkComparator {
    fun summarize(records: List<BenchmarkRunRecord>): BenchmarkSummary {
        if (records.isEmpty()) {
            return BenchmarkSummary(
                total = 0,
                passed = 0,
                passRatePct = 0.0,
                medianDurationSec = 0.0,
                p90DurationSec = 0.0,
                avgCostUsd = 0.0,
                avgTurns = 0.0,
                failureBreakdown = emptyMap(),
            )
        }

        val durations = records.map { it.durationSec }.sorted()
        val passed = records.count { it.passed }
        return BenchmarkSummary(
            total = records.size,
            passed = passed,
            passRatePct = passed * 100.0 / records.size,
            medianDurationSec = median(durations),
            p90DurationSec = durations[ceil(durations.size * 0.9).toInt() - 1],
            avgCostUsd = records.sumOf { it.costUsd } / records.size,
            avgTurns = records.sumOf { it.turns.toDouble() } / records.size,
            failureBreakdown =
                records
                    .asSequence()
                    .filter { !it.passed }
                    .mapNotNull { it.failureCategory?.trim()?.takeIf(String::isNotEmpty) }
                    .groupingBy { it }
                    .eachCount()
                    .toSortedMap(),
        )
    }

    fun computeDelta(
        baselineRecords: List<BenchmarkRunRecord>,
        candidateRecords: List<BenchmarkRunRecord>,
    ): BenchmarkDelta {
        val baseline = summarize(baselineRecords)
        val candidate = summarize(candidateRecords)
        val baselineByTask = baselineRecords.associateBy { it.taskId }
        val candidateByTask = candidateRecords.associateBy { it.taskId }

        val newlyPassed =
            candidateByTask.values
                .asSequence()
                .filter { it.passed && baselineByTask[it.taskId]?.passed == false }
                .map { it.taskId }
                .sorted()
                .toList()
        val regressed =
            candidateByTask.values
                .asSequence()
                .filter { !it.passed && baselineByTask[it.taskId]?.passed == true }
                .map { it.taskId }
                .sorted()
                .toList()

        return BenchmarkDelta(
            baseline = baseline,
            candidate = candidate,
            passRateDeltaPct = candidate.passRatePct - baseline.passRatePct,
            medianDurationDeltaSec = candidate.medianDurationSec - baseline.medianDurationSec,
            speedImprovementPct =
                if (baseline.medianDurationSec == 0.0) {
                    0.0
                } else {
                    (baseline.medianDurationSec - candidate.medianDurationSec) *
                        100.0 / baseline.medianDurationSec
                },
            avgCostDeltaUsd = candidate.avgCostUsd - baseline.avgCostUsd,
            newlyPassedTasks = newlyPassed,
            regressedTasks = regressed,
        )
    }

    fun formatMarkdown(delta: BenchmarkDelta): String {
        val baseline = delta.baseline
        val candidate = delta.candidate
        return buildString {
            appendLine("## Benchmark Comparison: Tessera vs. Claude Code")
            appendLine()
            appendLine("| Metric | Baseline (Claude Code) | Candidate (Tessera) | Delta |")
            appendLine("|---|---:|---:|---:|")
            appendLine(
                "| Tasks passed | ${baseline.passed}/${baseline.total} | " +
                    "${candidate.passed}/${candidate.total} | ${signed(delta.passRateDeltaPct)} pp |",
            )
            appendLine(
                "| Pass rate | ${percent(baseline.passRatePct)} | ${percent(candidate.passRatePct)} | " +
                    "${signed(delta.passRateDeltaPct)} pp |",
            )
            appendLine(
                "| Median duration | ${seconds(baseline.medianDurationSec)} | " +
                    "${seconds(candidate.medianDurationSec)} | ${signed(delta.medianDurationDeltaSec)} s |",
            )
            appendLine(
                "| P90 duration | ${seconds(baseline.p90DurationSec)} | " +
                    "${seconds(candidate.p90DurationSec)} | — |",
            )
            appendLine(
                "| Average cost | ${money(baseline.avgCostUsd)} | ${money(candidate.avgCostUsd)} | " +
                    "${signedMoney(delta.avgCostDeltaUsd)} |",
            )
            appendLine(
                "| Average turns | ${decimal(baseline.avgTurns)} | ${decimal(candidate.avgTurns)} | " +
                    "${signed(candidate.avgTurns - baseline.avgTurns)} |",
            )
            appendLine("| Speed improvement | — | — | ${signed(delta.speedImprovementPct)}% |")
            appendLine()
            appendLine("Candidate median target: ~360 s.")
            appendLine("Newly passed tasks: ${taskList(delta.newlyPassedTasks)}")
            append("Regressed tasks: ${taskList(delta.regressedTasks)}")
        }
    }

    private fun median(sorted: List<Double>): Double {
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 0) {
            (sorted[middle - 1] + sorted[middle]) / 2.0
        } else {
            sorted[middle]
        }
    }

    private fun percent(value: Double): String = "${decimal(value)}%"

    private fun seconds(value: Double): String = "${decimal(value)} s"

    private fun money(value: Double): String = String.format(Locale.ROOT, "$%.4f", value)

    private fun signedMoney(value: Double): String = String.format(Locale.ROOT, "%s$%.4f", if (value > 0.0) "+" else "", value)

    private fun decimal(value: Double): String = String.format(Locale.ROOT, "%.2f", value)

    private fun signed(value: Double): String = String.format(Locale.ROOT, "%+.2f", value)

    private fun taskList(tasks: List<String>): String = if (tasks.isEmpty()) "None" else tasks.joinToString(", ") { "`$it`" }
}
