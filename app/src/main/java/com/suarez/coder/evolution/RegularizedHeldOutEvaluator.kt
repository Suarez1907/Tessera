package com.suarez.coder.evolution

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs

/**
 * V3 Bileşen 4: Kör Genelleme ve Karmaşıklık Cezalı Değerlendirici (`RegularizedHeldOutEvaluator` — RRSI).
 *
 *  1. `GoldenEvalSuite` senaryolarını deterministik SHA-256 hash ile ikiye böler:
 *     - **Seçim Seti (%70)**: mutasyon adayı üretilirken kullanılabilir.
 *     - **Kör Genelleme / Held-Out Seti (%30)**: mutasyon üretim promptuna ASLA gösterilmez.
 *  2. Düzenlileştirilmiş skor formülü:
 *     `netScore = 0.60 * heldOutPassAt1 + 0.40 * selectionPassAt1 - 0.15 * normalizedCostDelta - 0.10 * complexityBloatPenalty`
 *  3. Hem `heldOutPassAt1` düşmeyen hem de `netScore` artıran adaylar kazanır; aşırı uyum (overfitting)
 *     ve kod/prompt şişmesi otomatik reddedilir.
 */
class RegularizedHeldOutEvaluator(
    private val splitSalt: String = DEFAULT_SPLIT_SALT,
) {
    data class SplitSuite(
        val selectionSet: List<GoldenEvalSuite.GoldenScenario>,
        val heldOutSet: List<GoldenEvalSuite.GoldenScenario>,
    ) {
        val totalCount: Int get() = selectionSet.size + heldOutSet.size
        val selectionRatio: Double get() = if (totalCount == 0) 0.0 else selectionSet.size.toDouble() / totalCount
        val heldOutRatio: Double get() = if (totalCount == 0) 0.0 else heldOutSet.size.toDouble() / totalCount
    }

    data class ComplexityDiffStats(
        val addedLines: Int = 0,
        val newFilesCount: Int = 0,
        val promptTokenDelta: Int = 0,
    )

    data class EvaluationReport(
        val candidateId: String,
        val selectionBaseline: ParetoEvolutionGate.EvalMetrics,
        val selectionCandidate: ParetoEvolutionGate.EvalMetrics,
        val heldOutBaseline: ParetoEvolutionGate.EvalMetrics,
        val heldOutCandidate: ParetoEvolutionGate.EvalMetrics,
        val baselineNetScore: Double,
        val candidateNetScore: Double,
        val normalizedCostDelta: Double,
        val complexityBloatPenalty: Double,
        val accepted: Boolean,
        val reason: String,
        val allowAutoMerge: Boolean = false,
    ) {
        val selectionPassAt1BeforePct: Int get() = (selectionBaseline.passAt1Rate * 100.0).toInt().coerceIn(0, 100)
        val selectionPassAt1AfterPct: Int get() = (selectionCandidate.passAt1Rate * 100.0).toInt().coerceIn(0, 100)
        val heldOutPassAt1BeforePct: Int get() = (heldOutBaseline.passAt1Rate * 100.0).toInt().coerceIn(0, 100)
        val heldOutPassAt1AfterPct: Int get() = (heldOutCandidate.passAt1Rate * 100.0).toInt().coerceIn(0, 100)

        fun formatComparisonCard(): String = String.format(
            Locale.US,
            "Selection (%%70): %%%d → %%%d | Held-Out Kör (%%30): %%%d → %%%d | Net: %.3f → %.3f | Bloat: %.2f",
            selectionPassAt1BeforePct,
            selectionPassAt1AfterPct,
            heldOutPassAt1BeforePct,
            heldOutPassAt1AfterPct,
            baselineNetScore,
            candidateNetScore,
            complexityBloatPenalty,
        )
    }

    /** Deterministik %70 Seçim / %30 Kör Held-Out ayrımı. */
    fun split(scenarios: List<GoldenEvalSuite.GoldenScenario>): SplitSuite {
        if (scenarios.isEmpty()) return SplitSuite(emptyList(), emptyList())
        if (scenarios.size == 1) return SplitSuite(scenarios, emptyList())

        val buckets = scenarios.map { sc -> sc to deterministicBucket(sc.id) }
        val selection = ArrayList<GoldenEvalSuite.GoldenScenario>()
        val heldOut = ArrayList<GoldenEvalSuite.GoldenScenario>()
        for ((sc, bucket) in buckets) {
            if (bucket < SELECTION_BUCKET_CUTOFF) selection += sc else heldOut += sc
        }
        // Küçük havuzlarda (ör. 3 çekirdek fixture) kör setin boş kalmasını deterministik olarak önle.
        if (heldOut.isEmpty()) {
            val highest = buckets.maxByOrNull { it.second }!!.first
            selection.remove(highest)
            heldOut += highest
        } else if (selection.isEmpty()) {
            val lowest = buckets.minByOrNull { it.second }!!.first
            heldOut.remove(lowest)
            selection += lowest
        }
        return SplitSuite(selectionSet = selection, heldOutSet = heldOut)
    }

    /**
     * Mutasyon üretim promptuna ASLA Held-Out (%30) senaryoları sızdırmaz;
     * yalnızca Seçim Seti (%70) senaryolarını döndürür.
     */
    fun selectionScenariosForPrompt(suite: GoldenEvalSuite): List<GoldenEvalSuite.GoldenScenario> =
        split(suite.listBlocking()).selectionSet

    /**
     * Prompt üretiminde yalnızca Seçim Seti (%70) özetleri gösterilir; Held-Out id'leri hariç tutulur.
     */
    fun formatPromptContextFromSelectionOnly(suite: GoldenEvalSuite, maxItems: Int = 8): String {
        val selection = selectionScenariosForPrompt(suite).take(maxItems.coerceAtLeast(1))
        if (selection.isEmpty()) return ""
        return buildString {
            appendLine("## Seçim Seti Senaryoları (%70 — Held-Out kör set hariç)")
            for (sc in selection) {
                appendLine("- [${sc.id}] (${sc.category.name}): ${sc.anonymizedSummary.take(140)}")
            }
        }.trim()
    }

    fun deterministicBucket(scenarioId: String): Int {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$splitSalt:$scenarioId".toByteArray(Charsets.UTF_8))
        val raw = abs(ByteBuffer.wrap(digest, 0, 4).int)
        return raw % 100
    }

    suspend fun evaluate(
        candidateId: String,
        suite: GoldenEvalSuite,
        diffStats: ComplexityDiffStats = ComplexityDiffStats(),
        baselineRunner: suspend (GoldenEvalSuite.GoldenScenario) -> GoldenEvalSuite.ScenarioOutcome = { sc ->
            GoldenEvalSuite.ScenarioOutcome(
                scenarioId = sc.id,
                passed = sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE,
                costUsd = sc.baselineCostUsd,
                turns = sc.baselineTurns,
            )
        },
        candidateRunner: suspend (GoldenEvalSuite.GoldenScenario) -> GoldenEvalSuite.ScenarioOutcome,
    ): EvaluationReport = withContext(Dispatchers.IO) {
        val splitSuite = split(suite.listBlocking())
        val selBase = runSubset(splitSuite.selectionSet, baselineRunner)
        val selCand = runSubset(splitSuite.selectionSet, candidateRunner)
        val heldBase = runSubset(splitSuite.heldOutSet, baselineRunner)
        val heldCand = runSubset(splitSuite.heldOutSet, candidateRunner)

        judgeMetrics(
            candidateId = candidateId,
            selectionBaseline = selBase,
            selectionCandidate = selCand,
            heldOutBaseline = heldBase,
            heldOutCandidate = heldCand,
            diffStats = diffStats,
        )
    }

    private suspend fun runSubset(
        scenarios: List<GoldenEvalSuite.GoldenScenario>,
        runner: suspend (GoldenEvalSuite.GoldenScenario) -> GoldenEvalSuite.ScenarioOutcome,
    ): ParetoEvolutionGate.EvalMetrics {
        if (scenarios.isEmpty()) {
            return ParetoEvolutionGate.EvalMetrics(1.0, 0.0, 1.0, 0, 0)
        }
        val outcomes = scenarios.map { sc ->
            runCatching { runner(sc) }.getOrElse {
                GoldenEvalSuite.ScenarioOutcome(sc.id, passed = false, costUsd = sc.baselineCostUsd, turns = sc.baselineTurns + 1)
            }
        }
        val passed = outcomes.count { it.passed }
        val total = outcomes.size
        return ParetoEvolutionGate.EvalMetrics(
            passAt1Rate = passed.toDouble() / total.toDouble(),
            avgCostToGreenUsd = outcomes.sumOf { it.costUsd } / total.toDouble(),
            avgTurnsToGreen = outcomes.sumOf { it.turns }.toDouble() / total.toDouble(),
            passedCount = passed,
            totalCount = total,
        )
    }

    fun judgeMetrics(
        candidateId: String,
        selectionBaseline: ParetoEvolutionGate.EvalMetrics,
        selectionCandidate: ParetoEvolutionGate.EvalMetrics,
        heldOutBaseline: ParetoEvolutionGate.EvalMetrics,
        heldOutCandidate: ParetoEvolutionGate.EvalMetrics,
        diffStats: ComplexityDiffStats = ComplexityDiffStats(),
    ): EvaluationReport {
        val baseTotalCost = (0.60 * heldOutBaseline.avgCostToGreenUsd) + (0.40 * selectionBaseline.avgCostToGreenUsd)
        val candTotalCost = (0.60 * heldOutCandidate.avgCostToGreenUsd) + (0.40 * selectionCandidate.avgCostToGreenUsd)
        val normalizedCostDelta = ((candTotalCost - baseTotalCost) / maxOf(baseTotalCost, 0.005))
            .coerceIn(-1.0, 2.0)
        val bloatPenalty = computeBloatPenalty(diffStats)

        val baseNet = computeNetScore(
            heldOutPassAt1 = heldOutBaseline.passAt1Rate,
            selectionPassAt1 = selectionBaseline.passAt1Rate,
            normalizedCostDelta = 0.0,
            complexityBloatPenalty = 0.0,
        )
        val candNet = computeNetScore(
            heldOutPassAt1 = heldOutCandidate.passAt1Rate,
            selectionPassAt1 = selectionCandidate.passAt1Rate,
            normalizedCostDelta = normalizedCostDelta,
            complexityBloatPenalty = bloatPenalty,
        )

        val heldOutNonRegressive = heldOutCandidate.passAt1Rate + 1e-9 >= heldOutBaseline.passAt1Rate
        val netImproved = candNet > baseNet + 1e-6
        val accepted = heldOutNonRegressive && netImproved

        val reason = when {
            !heldOutNonRegressive -> String.format(
                Locale.US,
                "Held-Out kör genelleme geriledi (%.1f%% → %.1f%%); overfitting nedeniyle reddedildi.",
                heldOutBaseline.passAt1Rate * 100.0,
                heldOutCandidate.passAt1Rate * 100.0,
            )
            !netImproved -> String.format(
                Locale.US,
                "Düzenlileştirilmiş netScore artmadı (%.4f → %.4f, bloat=%.2f, costDelta=%.2f); reddedildi.",
                baseNet,
                candNet,
                bloatPenalty,
                normalizedCostDelta,
            )
            else -> String.format(
                Locale.US,
                "RRSI kabul: Held-Out %.1f%% → %.1f%%, Selection %.1f%% → %.1f%%, netScore %.4f → %.4f.",
                heldOutBaseline.passAt1Rate * 100.0,
                heldOutCandidate.passAt1Rate * 100.0,
                selectionBaseline.passAt1Rate * 100.0,
                selectionCandidate.passAt1Rate * 100.0,
                baseNet,
                candNet,
            )
        }

        return EvaluationReport(
            candidateId = candidateId,
            selectionBaseline = selectionBaseline,
            selectionCandidate = selectionCandidate,
            heldOutBaseline = heldOutBaseline,
            heldOutCandidate = heldOutCandidate,
            baselineNetScore = baseNet,
            candidateNetScore = candNet,
            normalizedCostDelta = normalizedCostDelta,
            complexityBloatPenalty = bloatPenalty,
            accepted = accepted,
            reason = reason,
            allowAutoMerge = false,
        )
    }

    companion object {
        const val DEFAULT_SPLIT_SALT = "hyperagent-rsi-v3"
        const val SELECTION_BUCKET_CUTOFF = 70
        const val WEIGHT_HELD_OUT = 0.60
        const val WEIGHT_SELECTION = 0.40
        const val WEIGHT_COST_DELTA = 0.15
        const val WEIGHT_BLOAT_PENALTY = 0.10

        fun computeBloatPenalty(stats: ComplexityDiffStats): Double {
            val linePenalty = (stats.addedLines.coerceAtLeast(0) / 200.0).coerceAtMost(1.0)
            val filePenalty = (stats.newFilesCount.coerceAtLeast(0) / 4.0).coerceAtMost(1.0)
            val tokenPenalty = (stats.promptTokenDelta.coerceAtLeast(0) / 400.0).coerceAtMost(1.0)
            return ((0.40 * linePenalty) + (0.35 * filePenalty) + (0.25 * tokenPenalty)).coerceIn(0.0, 1.0)
        }

        fun computeNetScore(
            heldOutPassAt1: Double,
            selectionPassAt1: Double,
            normalizedCostDelta: Double,
            complexityBloatPenalty: Double,
        ): Double = (WEIGHT_HELD_OUT * heldOutPassAt1) +
            (WEIGHT_SELECTION * selectionPassAt1) -
            (WEIGHT_COST_DELTA * normalizedCostDelta) -
            (WEIGHT_BLOAT_PENALTY * complexityBloatPenalty)
    }
}
