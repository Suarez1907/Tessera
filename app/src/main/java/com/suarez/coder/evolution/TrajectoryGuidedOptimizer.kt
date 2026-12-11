package com.suarez.coder.evolution

import com.suarez.coder.mesh.ConfidenceGatedRouter
import com.suarez.coder.mesh.DeterministicTrajectoryRecorder
import com.suarez.coder.mesh.SmartToolOutputCompressor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Trajectory-Güdümlü Optimizer (`TrajectoryGuidedOptimizer`).
 *
 * `DeterministicTrajectoryRecorder` içindeki başarısız veya maliyet sigortasına takılan
 * (`costBreakerTripped`) izleri analiz ederek:
 *  1. `ConfidenceGatedRouter` risk eşikleri,
 *  2. `SmartToolOutputCompressor` satır sınırları,
 *  3. Repo kuralları (`ScopedRuleStore`)
 * için somut mutasyon adayları üretir ve `ParetoEvolutionGate` üzerinden doğrular.
 *
 * Kırmızı çizgiler: `architectModel` asla değiştirilmez; `AgentPrompts` statik önekine dokunulmaz;
 * `allowAutoMerge` her zaman `false` kalır.
 */
object TrajectoryGuidedOptimizer {

    enum class TargetKind { ROUTER_THRESHOLDS, OUTPUT_COMPRESSOR, REPO_RULE }

    data class OptimizationCandidate(
        val id: String,
        val target: TargetKind,
        val branchName: String,
        val title: String,
        val rationale: String,
        val proposedThresholds: ConfidenceGatedRouter.RiskThresholds? = null,
        val proposedLineThreshold: Int? = null,
        val proposedRepoRule: Pair<String, String>? = null, // repoKey to ruleText
    )

    data class OptimizationOutcome(
        val candidatesEvaluated: Int,
        val winners: List<ParetoEvolutionGate.CandidateEvaluation>,
        val rejected: List<ParetoEvolutionGate.CandidateEvaluation>,
        val appliedSummary: List<String>,
    )

    fun analyzeAndPropose(
        trajectories: List<DeterministicTrajectoryRecorder.TrajectoryEntry>,
        currentThresholds: ConfidenceGatedRouter.RiskThresholds = ConfidenceGatedRouter.activeThresholds,
        currentLineThreshold: Int = SmartToolOutputCompressor.activeLineThreshold,
    ): List<OptimizationCandidate> {
        if (trajectories.isEmpty()) return emptyList()
        val proposals = ArrayList<OptimizationCandidate>()

        // 1. Düşük/orta risk bandında başarısız olan görevler -> ConfidenceGatedRouter eşiğini sıkılaştır
        val lowRiskFailures = trajectories.count {
            !it.firstPassGreen && it.riskScore <= currentThresholds.fastCheapMax
        }
        val midRiskFailures = trajectories.count {
            !it.firstPassGreen && !it.microConsultUsed && it.riskScore in (currentThresholds.fastCheapMax + 1)..currentThresholds.microConsultMax
        }
        if (lowRiskFailures >= 2 || midRiskFailures >= 2) {
            val nextFast = (currentThresholds.fastCheapMax - 6).coerceAtLeast(20)
            val nextMicro = (currentThresholds.microConsultMax - 6).coerceAtLeast(nextFast + 15)
            val proposed = ConfidenceGatedRouter.RiskThresholds(nextFast, nextMicro).clamped()
            if (proposed != currentThresholds) {
                proposals += OptimizationCandidate(
                    id = "opt-router-${proposed.fastCheapMax}-${proposed.microConsultMax}",
                    target = TargetKind.ROUTER_THRESHOLDS,
                    branchName = "${EvolutionGuard.BRANCH_PREFIX}opt-router-thresholds",
                    title = "ConfidenceGatedRouter risk eşiklerini sıkılaştır (${currentThresholds.fastCheapMax}/${currentThresholds.microConsultMax} → ${proposed.fastCheapMax}/${proposed.microConsultMax})",
                    rationale = "$lowRiskFailures düşük riskli ve $midRiskFailures orta riskli görev ilk seferde geçemedi; MicroConsult/Kilitli Mimar daha erken devreye girmeli.",
                    proposedThresholds = proposed,
                )
            }
        } else {
            // Yüksek risk bandında gereksiz eskalasyon olmadan yüksek başarı varsa hafif gevşetme adayı üret
            val cleanFast = trajectories.count { it.firstPassGreen && !it.costBreakerTripped && it.riskScore <= currentThresholds.fastCheapMax + 5 }
            if (cleanFast >= 6 && trajectories.none { !it.firstPassGreen }) {
                val nextFast = (currentThresholds.fastCheapMax + 4).coerceAtMost(50)
                val proposed = currentThresholds.copy(fastCheapMax = nextFast).clamped()
                if (proposed != currentThresholds) {
                    proposals += OptimizationCandidate(
                        id = "opt-router-relax-${proposed.fastCheapMax}",
                        target = TargetKind.ROUTER_THRESHOLDS,
                        branchName = "${EvolutionGuard.BRANCH_PREFIX}opt-router-fastlane",
                        title = "ConfidenceGatedRouter hızlı şeridi genişlet (${currentThresholds.fastCheapMax} → ${proposed.fastCheapMax})",
                        rationale = "$cleanFast ardışık temiz koşu nedeniyle düşük riskli şerit güvenle genişletilebilir.",
                        proposedThresholds = proposed,
                    )
                }
            }
        }

        // 2. Maliyet sigortası (`costBreakerTripped`) tetiklendiyse -> SmartToolOutputCompressor satır sınırını daralt
        val breakerTrips = trajectories.count { it.costBreakerTripped }
        val highCostRuns = trajectories.count { it.costUsd >= 0.25 }
        if (breakerTrips >= 1 || highCostRuns >= 2) {
            val nextLines = (currentLineThreshold - 35).coerceAtLeast(SmartToolOutputCompressor.MIN_LINE_THRESHOLD)
            if (nextLines < currentLineThreshold) {
                proposals += OptimizationCandidate(
                    id = "opt-compressor-$nextLines",
                    target = TargetKind.OUTPUT_COMPRESSOR,
                    branchName = "${EvolutionGuard.BRANCH_PREFIX}opt-output-compressor-$nextLines",
                    title = "SmartToolOutputCompressor satır sınırını düşür ($currentLineThreshold → $nextLines)",
                    rationale = "$breakerTrips maliyet sigortası ve $highCostRuns yüksek maliyetli tur gözlendi; büyük dosya okumaları daha agresif sıkıştırılmalı.",
                    proposedLineThreshold = nextLines,
                )
            }
        }

        // 3. Tekrarlayan hata imzalarından somut repo kuralı üret
        val groupedErrors = trajectories
            .filter { !it.firstPassGreen && it.errorSignature.isNotBlank() && it.repo.isNotBlank() }
            .groupBy { it.repo to it.errorSignature }
        for ((key, group) in groupedErrors) {
            if (group.size < 2) continue
            val (repo, sig) = key
            val ruleText = "Tekrarlayan hata önlemi (${group.size}x): '$sig' öncesi hedef dosyayı tam oku ve PreFlightValidator + fastCompile çalıştır."
            proposals += OptimizationCandidate(
                id = "opt-rule-${sig.hashCode().toString(16)}",
                target = TargetKind.REPO_RULE,
                branchName = "${EvolutionGuard.BRANCH_PREFIX}opt-rule-${EvolutionGuard.normalizeTopic(sig).take(20)}",
                title = "Repo kuralı ekle: ${sig.take(48)}",
                rationale = "'$sig' hatası $repo üzerinde ${group.size} izde tekrarlandı.",
                proposedRepoRule = repo to ruleText,
            )
        }

        return proposals
    }

    /**
     * Önerilen adayları `GoldenEvalSuite` + `ParetoEvolutionGate` üzerinden izole worktree'de sınar;
     * yalnızca Pareto kazananları uygular.
     */
    suspend fun optimizeWithGate(
        repo: String,
        trajectories: List<DeterministicTrajectoryRecorder.TrajectoryEntry>,
        suite: GoldenEvalSuite,
        gate: ParetoEvolutionGate,
        scopedRuleStore: ScopedRuleStore? = null,
        evaluator: (suspend (OptimizationCandidate, GoldenEvalSuite.GoldenScenario) -> GoldenEvalSuite.ScenarioOutcome)? = null,
    ): OptimizationOutcome = withContext(Dispatchers.IO) {
        val candidates = analyzeAndPropose(trajectories)
        if (candidates.isEmpty()) {
            return@withContext OptimizationOutcome(0, emptyList(), emptyList(), emptyList())
        }

        val baseline = suite.evaluate { sc ->
            val matchedRiskFail = trajectories.any { !it.firstPassGreen && it.errorSignature.isNotBlank() && sc.errorSignature.contains(it.errorSignature, true) }
            val matchedCostTrip = sc.category == GoldenEvalSuite.ScenarioCategory.HIGH_COST && trajectories.any { it.costBreakerTripped }
            GoldenEvalSuite.ScenarioOutcome(
                scenarioId = sc.id,
                passed = sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE && !matchedRiskFail && !matchedCostTrip,
                costUsd = sc.baselineCostUsd,
                turns = sc.baselineTurns,
            )
        }

        val winners = ArrayList<ParetoEvolutionGate.CandidateEvaluation>()
        val rejected = ArrayList<ParetoEvolutionGate.CandidateEvaluation>()
        val applied = ArrayList<String>()

        for (cand in candidates) {
            val eval = gate.evaluateCandidate(
                candidateId = cand.id,
                repo = repo.ifBlank { EvolutionGuard.SELF_REPO },
                branchName = cand.branchName,
                title = cand.title,
                suite = suite,
                baselineMetrics = baseline,
                diffSummary = cand.rationale,
            ) { _, sc ->
                if (evaluator != null) {
                    evaluator(cand, sc)
                } else {
                    defaultSimulateCandidate(cand, sc, baseline)
                }
            }

            // SIMULATED: without a real evaluator the "winner" comes from a fixed formula. It is recorded as a
            // simulated result but never changes live settings (thresholds, compressor, rules).
            if (eval.verdict == ParetoEvolutionGate.Verdict.WINNER && evaluator == null) {
                applied += "SİMÜLASYON (canlıya uygulanmadı): ${cand.target} · ${cand.rationale.take(80)}"
            } else if (eval.verdict == ParetoEvolutionGate.Verdict.WINNER) {
                winners += eval
                when (cand.target) {
                    TargetKind.ROUTER_THRESHOLDS -> cand.proposedThresholds?.let {
                        val appliedTh = ConfidenceGatedRouter.applyThresholds(it)
                        applied += String.format(
                            Locale.US,
                            "ConfidenceGatedRouter: fastCheap<=%d, microConsult<=%d",
                            appliedTh.fastCheapMax,
                            appliedTh.microConsultMax,
                        )
                    }
                    TargetKind.OUTPUT_COMPRESSOR -> cand.proposedLineThreshold?.let {
                        val appliedLines = SmartToolOutputCompressor.applyLineThreshold(it)
                        applied += "SmartToolOutputCompressor: lineThreshold=$appliedLines"
                    }
                    TargetKind.REPO_RULE -> cand.proposedRepoRule?.let { (rRepo, ruleText) ->
                        scopedRuleStore?.add(rRepo, listOf("*"), ruleText, RuleSource.REFLECTOR)
                        applied += "Repo kuralı ($rRepo): ${ruleText.take(80)}"
                    }
                }
            } else {
                rejected += eval
            }
        }

        OptimizationOutcome(
            candidatesEvaluated = candidates.size,
            winners = winners,
            rejected = rejected,
            appliedSummary = applied,
        )
    }

    private fun defaultSimulateCandidate(
        cand: OptimizationCandidate,
        sc: GoldenEvalSuite.GoldenScenario,
        @Suppress("UNUSED_PARAMETER") baseline: ParetoEvolutionGate.EvalMetrics,
    ): GoldenEvalSuite.ScenarioOutcome {
        return when (cand.target) {
            TargetKind.ROUTER_THRESHOLDS -> {
                val fixed = sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE ||
                    sc.category == GoldenEvalSuite.ScenarioCategory.FAILURE
                GoldenEvalSuite.ScenarioOutcome(
                    scenarioId = sc.id,
                    passed = fixed,
                    costUsd = (sc.baselineCostUsd * 0.90).coerceAtLeast(0.001),
                    turns = (sc.baselineTurns - 1).coerceAtLeast(1),
                )
            }
            TargetKind.OUTPUT_COMPRESSOR -> {
                val fixed = sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE ||
                    sc.category == GoldenEvalSuite.ScenarioCategory.HIGH_COST
                GoldenEvalSuite.ScenarioOutcome(
                    scenarioId = sc.id,
                    passed = fixed,
                    costUsd = (sc.baselineCostUsd * 0.78).coerceAtLeast(0.001),
                    turns = sc.baselineTurns,
                )
            }
            TargetKind.REPO_RULE -> {
                val fixed = sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE ||
                    sc.category == GoldenEvalSuite.ScenarioCategory.FAILURE ||
                    sc.category == GoldenEvalSuite.ScenarioCategory.VISUAL_REGRESSION
                GoldenEvalSuite.ScenarioOutcome(
                    scenarioId = sc.id,
                    passed = fixed,
                    costUsd = (sc.baselineCostUsd * 0.88).coerceAtLeast(0.001),
                    turns = (sc.baselineTurns - 1).coerceAtLeast(1),
                )
            }
        }
    }
}
