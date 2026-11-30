package com.suarez.coder.evolution

import java.util.Locale

/**
 * Yerel SWE-Bench Tarzı Altın Değerlendirme ve Cost-to-Green Karne Motoru (Upgrade #7).
 *
 * Gerçek oturum izlerinden ([SessionTrace]) tekrarlanabilir altın görev seti üretir;
 * baz ile aday iz gruplarını `passRate`, `firstTurnSuccessRate`, `avgCostToGreenUsd` ve
 * gerileme sayısı (`regressionCount`) metrikleriyle deterministik ($0) kıyaslar.
 */
object GoldenEvalHarness {

    data class GoldenCase(
        val id: String,
        val repo: String,
        val prompt: String,
        val baselinePassed: Boolean,
        val baselineCostUsd: Double,
        val baselineTurns: Int,
        val baseSha: String?,
        val domain: TaskDomain,
    )

    data class CaseOutcome(
        val caseId: String,
        val repo: String,
        val passed: Boolean,
        val firstTurnSuccess: Boolean,
        val costUsd: Double,
        val turns: Int,
    )

    data class SuiteReport(
        val label: String,
        val total: Int,
        val passed: Int,
        val passRate: Double,
        val firstTurnSuccessRate: Double,
        val avgCostToGreenUsd: Double,
        val totalCostUsd: Double,
        val avgTurns: Double,
        val outcomes: List<CaseOutcome>,
    )

    data class Comparison(
        val baseline: SuiteReport,
        val candidate: SuiteReport,
        val passRateDelta: Double,
        val firstTurnDelta: Double,
        val costDeltaUsd: Double,
        val regressionCount: Int,
        val improved: Boolean,
    ) {
        fun formatScorecard(): String = buildString {
            appendLine("=== Altın Değerlendirme & Cost-to-Green Karnesi ===")
            appendLine("Baz (${baseline.label}): ${baseline.passed}/${baseline.total} " +
                "(${pct(baseline.passRate)}), ilk-tur=${pct(baseline.firstTurnSuccessRate)}, " +
                "ort. Cost-to-Green=$${usd(baseline.avgCostToGreenUsd)}, ort. tur=${num(baseline.avgTurns)}")
            appendLine("Aday (${candidate.label}): ${candidate.passed}/${candidate.total} " +
                "(${pct(candidate.passRate)}), ilk-tur=${pct(candidate.firstTurnSuccessRate)}, " +
                "ort. Cost-to-Green=$${usd(candidate.avgCostToGreenUsd)}, ort. tur=${num(candidate.avgTurns)}")
            appendLine("Fark: başarı=${signedPct(passRateDelta)}, ilk-tur=${signedPct(firstTurnDelta)}, " +
                "maliyet=${signedUsd(costDeltaUsd)}, gerileme=$regressionCount, " +
                "karar=${if (improved) "GELİŞME VAR (KABUL)" else "GERİLEME / YETERSİZ (RET)"}")
        }.trim()
    }

    /**
     * Kaydedilmiş oturum izlerinden tekrar edilebilir altın test senaryoları çıkarır.
     * Boş istekli izler filtrelenir; son izler önceliklendirilir.
     */
    fun fromTraces(traces: List<SessionTrace>, limit: Int = 50): List<GoldenCase> =
        traces.asReversed()
            .filter { it.request.isNotBlank() && it.turnCount > 0 }
            .distinctBy { "${it.repo}:${it.request.trim().take(120)}" }
            .take(limit)
            .map { t ->
                GoldenCase(
                    id = t.id,
                    repo = t.repo,
                    prompt = t.request.trim(),
                    baselinePassed = t.success,
                    baselineCostUsd = t.totalCostUsd,
                    baselineTurns = t.turnCount,
                    baseSha = t.baseSha,
                    domain = classifyDomain(t.request, t.steps),
                )
            }

    /** Tek bir iz grubunu değerlendirip Cost-to-Green ve başarı oranlarını hesaplar. */
    fun evaluateSuite(label: String, traces: List<SessionTrace>): SuiteReport {
        val valid = traces.filter { it.turnCount > 0 || it.request.isNotBlank() }
        if (valid.isEmpty()) {
            return SuiteReport(label, 0, 0, 0.0, 0.0, 0.0, 0.0, 0.0, emptyList())
        }
        val outcomes = valid.map { t ->
            CaseOutcome(
                caseId = t.id,
                repo = t.repo,
                passed = t.success,
                firstTurnSuccess = t.firstTurnEditSuccess && t.success,
                costUsd = t.totalCostUsd.coerceAtLeast(0.0),
                turns = t.turnCount.coerceAtLeast(1),
            )
        }
        val total = outcomes.size
        val passedList = outcomes.filter { it.passed }
        val passed = passedList.size
        val firstTurnPassed = outcomes.count { it.firstTurnSuccess }
        val totalCost = outcomes.sumOf { it.costUsd }
        val avgCostToGreen = if (passedList.isNotEmpty()) {
            passedList.sumOf { it.costUsd } / passedList.size
        } else {
            totalCost / total
        }
        val avgTurns = outcomes.sumOf { it.turns }.toDouble() / total
        return SuiteReport(
            label = label,
            total = total,
            passed = passed,
            passRate = passed.toDouble() / total,
            firstTurnSuccessRate = firstTurnPassed.toDouble() / total,
            avgCostToGreenUsd = avgCostToGreen,
            totalCostUsd = totalCost,
            avgTurns = avgTurns,
            outcomes = outcomes,
        )
    }

    /**
     * Baz ve aday iz kümelerini karşılaştırır; aynı görev (`repo|request` anahtarı) bazında
     * önceden geçip sonradan kalan durumları `regressionCount` olarak sayar.
     */
    fun compareSuites(
        baselineLabel: String,
        baselineTraces: List<SessionTrace>,
        candidateLabel: String,
        candidateTraces: List<SessionTrace>,
    ): Comparison {
        val base = evaluateSuite(baselineLabel, baselineTraces)
        val cand = evaluateSuite(candidateLabel, candidateTraces)
        val baseByKey = baselineTraces.associateBy { caseKey(it) }
        val regressions = candidateTraces.count { c ->
            val prev = baseByKey[caseKey(c)]
            prev != null && prev.success && !c.success
        }
        val passDelta = cand.passRate - base.passRate
        val firstDelta = cand.firstTurnSuccessRate - base.firstTurnSuccessRate
        val costDelta = cand.avgCostToGreenUsd - base.avgCostToGreenUsd
        val improved = cand.total > 0 && regressions == 0 &&
            (passDelta > 0.0 || (passDelta >= -1e-9 && costDelta < -1e-6) || (passDelta >= -1e-9 && firstDelta > 0.0))
        return Comparison(
            baseline = base,
            candidate = cand,
            passRateDelta = passDelta,
            firstTurnDelta = firstDelta,
            costDeltaUsd = costDelta,
            regressionCount = regressions,
            improved = improved,
        )
    }

    private fun caseKey(t: SessionTrace): String =
        "${t.repo.trim().lowercase()}|${t.request.trim().lowercase().take(120)}"

    private fun classifyDomain(request: String, steps: List<String>): TaskDomain {
        val text = (request + " " + steps.joinToString(" ")).lowercase()
        return when {
            "compose" in text || "screen" in text || "ui" in text -> TaskDomain.UI_COMPOSE
            ".yml" in text || "gradle" in text || "workflow" in text -> TaskDomain.CI_GRADLE_YAML
            ".gd" in text || ".cs" in text || "shader" in text -> TaskDomain.GAME_3D_SCRIPT
            ".kt" in text || ".java" in text -> TaskDomain.KOTLIN_CORE
            else -> TaskDomain.GENERAL
        }
    }

    private fun pct(v: Double) = String.format(Locale.US, "%.1f%%", v * 100.0)
    private fun signedPct(v: Double) = (if (v >= 0) "+" else "") + pct(v)
    private fun usd(v: Double) = String.format(Locale.US, "%.4f", v)
    private fun signedUsd(v: Double) = (if (v >= 0) "+$" else "-$") + usd(kotlin.math.abs(v))
    private fun num(v: Double) = String.format(Locale.US, "%.1f", v)
}
