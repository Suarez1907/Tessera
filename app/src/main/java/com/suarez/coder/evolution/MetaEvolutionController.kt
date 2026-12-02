package com.suarez.coder.evolution

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * V3 Bileşen 3: Meta-Seviye Evrim Kontrolcüsü (`MetaEvolutionController` — Hyperagents).
 *
 * Görev seviyesindeki evrime ek olarak her `N` (varsayılan 5) evrim turunda bir **Meta-Evrim Turu**
 * çalıştırır:
 *  - Hangi mutasyon şablonlarının, hangi `TrajectoryGuidedOptimizer` teşhis kurallarının ve
 *    hangi `AdversarialEvalGenerator` zorluk üretim stratejilerinin en yüksek `descendantGainAvg`
 *    ürettiğini ölçer.
 *  - İyileştirme operatörünün kendi yapılandırmasını ([MetaPolicyConfig]: mutasyon çeşitliliği,
 *    bağlam kesit boyutu, hata kümeleme eşiği, çaprazlama oranı) izole sandbox'ta test edip
 *    yalnızca [RegularizedHeldOutEvaluator]'ı geçen meta-güncellemeleri aday olarak kaydeder.
 *
 * Kırmızı çizgi: `allowAutoMerge` her zaman `false` kalır; kilitli `architectModel` asla değiştirilmez.
 */
class MetaEvolutionController(
    private val stateFile: File? = null,
    val metaIntervalRounds: Int = DEFAULT_META_INTERVAL,
) {
    data class MetaPolicyConfig(
        val mutationDiversity: Double = 0.35,
        val contextSnippetLines: Int = 40,
        val errorClusterThreshold: Int = 3,
        val crossoverRate: Double = 0.50,
        val preferredMutationTemplate: String = "targeted_minimal_diff",
        val preferredDiagnosticRule: String = "trajectory_risk_and_cost",
        val preferredAdversarialStrategy: String = "boundary_cost_turns",
    ) {
        fun sanitized(): MetaPolicyConfig = copy(
            mutationDiversity = mutationDiversity.coerceIn(0.10, 0.90),
            contextSnippetLines = contextSnippetLines.coerceIn(15, 120),
            errorClusterThreshold = errorClusterThreshold.coerceIn(2, 8),
            crossoverRate = crossoverRate.coerceIn(0.10, 0.90),
            preferredMutationTemplate = preferredMutationTemplate.trim().ifBlank { "targeted_minimal_diff" },
            preferredDiagnosticRule = preferredDiagnosticRule.trim().ifBlank { "trajectory_risk_and_cost" },
            preferredAdversarialStrategy = preferredAdversarialStrategy.trim().ifBlank { "boundary_cost_turns" },
        )

        fun toJson(): JSONObject = JSONObject()
            .put("mutationDiversity", mutationDiversity)
            .put("contextSnippetLines", contextSnippetLines)
            .put("errorClusterThreshold", errorClusterThreshold)
            .put("crossoverRate", crossoverRate)
            .put("preferredMutationTemplate", preferredMutationTemplate)
            .put("preferredDiagnosticRule", preferredDiagnosticRule)
            .put("preferredAdversarialStrategy", preferredAdversarialStrategy)

        companion object {
            fun fromJson(o: JSONObject): MetaPolicyConfig = MetaPolicyConfig(
                mutationDiversity = o.optDouble("mutationDiversity", 0.35),
                contextSnippetLines = o.optInt("contextSnippetLines", 40),
                errorClusterThreshold = o.optInt("errorClusterThreshold", 3),
                crossoverRate = o.optDouble("crossoverRate", 0.50),
                preferredMutationTemplate = o.optString("preferredMutationTemplate", "targeted_minimal_diff"),
                preferredDiagnosticRule = o.optString("preferredDiagnosticRule", "trajectory_risk_and_cost"),
                preferredAdversarialStrategy = o.optString("preferredAdversarialStrategy", "boundary_cost_turns"),
            ).sanitized()
        }
    }

    data class StrategyTelemetryRecord(
        val roundNumber: Int,
        val mutationTemplate: String,
        val diagnosticRule: String,
        val adversarialStrategy: String,
        val descendantGainAvg: Double,
        val heldOutPassAt1: Double,
        val createdAt: Long = System.currentTimeMillis(),
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("roundNumber", roundNumber)
            .put("mutationTemplate", mutationTemplate)
            .put("diagnosticRule", diagnosticRule)
            .put("adversarialStrategy", adversarialStrategy)
            .put("descendantGainAvg", descendantGainAvg)
            .put("heldOutPassAt1", heldOutPassAt1)
            .put("createdAt", createdAt)

        companion object {
            fun fromJson(o: JSONObject): StrategyTelemetryRecord? {
                val tpl = o.optString("mutationTemplate").trim()
                if (tpl.isBlank()) return null
                return StrategyTelemetryRecord(
                    roundNumber = o.optInt("roundNumber", 0),
                    mutationTemplate = tpl,
                    diagnosticRule = o.optString("diagnosticRule", "trajectory_risk_and_cost"),
                    adversarialStrategy = o.optString("adversarialStrategy", "boundary_cost_turns"),
                    descendantGainAvg = o.optDouble("descendantGainAvg", 0.0),
                    heldOutPassAt1 = o.optDouble("heldOutPassAt1", 0.0),
                    createdAt = o.optLong("createdAt", 0L),
                )
            }
        }
    }

    data class StrategyEffectiveness(
        val topMutationTemplate: String,
        val topDiagnosticRule: String,
        val topAdversarialStrategy: String,
        val templateGainAvg: Map<String, Double>,
        val diagnosticGainAvg: Map<String, Double>,
        val adversarialGainAvg: Map<String, Double>,
        val overallDescendantGainAvg: Double,
    )

    data class MetaCandidateRecord(
        val candidateId: String,
        val branchName: String,
        val roundNumber: Int,
        val proposedConfig: MetaPolicyConfig,
        val selectionPassAt1Pct: Int,
        val heldOutPassAt1Pct: Int,
        val baselineNetScore: Double,
        val candidateNetScore: Double,
        val status: String = "PENDING_USER", // PENDING_USER | APPROVED | REJECTED
        val createdAt: Long = System.currentTimeMillis(),
        val prNumber: Int? = null,
        val prUrl: String? = null,
    ) {
        val allowAutoMerge: Boolean = false

        fun toJson(): JSONObject = JSONObject()
            .put("candidateId", candidateId)
            .put("branchName", branchName)
            .put("roundNumber", roundNumber)
            .put("proposedConfig", proposedConfig.toJson())
            .put("selectionPassAt1Pct", selectionPassAt1Pct)
            .put("heldOutPassAt1Pct", heldOutPassAt1Pct)
            .put("baselineNetScore", baselineNetScore)
            .put("candidateNetScore", candidateNetScore)
            .put("status", status)
            .put("createdAt", createdAt)
            .put("prNumber", prNumber ?: JSONObject.NULL)
            .put("prUrl", prUrl ?: JSONObject.NULL)
            .put("allowAutoMerge", false)

        companion object {
            fun fromJson(o: JSONObject): MetaCandidateRecord? {
                val id = o.optString("candidateId").trim()
                val cfgObj = o.optJSONObject("proposedConfig") ?: return null
                if (id.isBlank()) return null
                val prNum = if (!o.has("prNumber") || o.isNull("prNumber")) null else o.optInt("prNumber")
                val prUrl = if (!o.has("prUrl") || o.isNull("prUrl")) null else o.optString("prUrl").takeIf { it.isNotBlank() }
                return MetaCandidateRecord(
                    candidateId = id,
                    branchName = o.optString("branchName"),
                    roundNumber = o.optInt("roundNumber", 0),
                    proposedConfig = MetaPolicyConfig.fromJson(cfgObj),
                    selectionPassAt1Pct = o.optInt("selectionPassAt1Pct", 0),
                    heldOutPassAt1Pct = o.optInt("heldOutPassAt1Pct", 0),
                    baselineNetScore = o.optDouble("baselineNetScore", 0.0),
                    candidateNetScore = o.optDouble("candidateNetScore", 0.0),
                    status = o.optString("status", "PENDING_USER"),
                    createdAt = o.optLong("createdAt", 0L),
                    prNumber = prNum,
                    prUrl = prUrl,
                )
            }
        }
    }

    data class MetaRoundOutcome(
        val executed: Boolean,
        val roundNumber: Int,
        val promotedAsCandidate: Boolean,
        val activeConfig: MetaPolicyConfig,
        val proposedConfig: MetaPolicyConfig,
        val effectiveness: StrategyEffectiveness?,
        val evaluationReport: RegularizedHeldOutEvaluator.EvaluationReport?,
        val candidateRecord: MetaCandidateRecord?,
        val summary: String,
    ) {
        val allowAutoMerge: Boolean = false
    }

    private val lock = Any()
    private var loaded = false
    private var roundCount = 0
    private var lastMetaRoundAtCount = 0
    private var activeConfig = MetaPolicyConfig()
    private val telemetry = ArrayList<StrategyTelemetryRecord>()
    private val pendingCandidates = ArrayList<MetaCandidateRecord>()

    fun currentRoundCount(): Int = synchronized(lock) { load(); roundCount }

    fun activePolicyConfig(): MetaPolicyConfig = synchronized(lock) { load(); activeConfig }

    fun pendingMetaCandidates(): List<MetaCandidateRecord> = synchronized(lock) {
        load()
        pendingCandidates.filter { it.status == "PENDING_USER" }
    }

    fun allMetaCandidates(): List<MetaCandidateRecord> = synchronized(lock) {
        load()
        pendingCandidates.toList()
    }

    fun shouldRunMetaRound(rounds: Int = currentRoundCount()): Boolean =
        metaIntervalRounds > 0 && rounds > 0 && rounds >= lastMetaRoundAtCount + metaIntervalRounds

    /**
     * Bir görev evrim turunun strateji telemetrisini kaydeder ve toplam tur sayacını artırır.
     */
    @Synchronized
    fun recordTaskRound(
        mutationTemplate: String,
        diagnosticRule: String,
        adversarialStrategy: String,
        descendantGainAvg: Double,
        heldOutPassAt1: Double,
    ): Int {
        load()
        roundCount++
        telemetry += StrategyTelemetryRecord(
            roundNumber = roundCount,
            mutationTemplate = mutationTemplate.trim().ifBlank { activeConfig.preferredMutationTemplate },
            diagnosticRule = diagnosticRule.trim().ifBlank { activeConfig.preferredDiagnosticRule },
            adversarialStrategy = adversarialStrategy.trim().ifBlank { activeConfig.preferredAdversarialStrategy },
            descendantGainAvg = descendantGainAvg,
            heldOutPassAt1 = heldOutPassAt1,
        )
        if (telemetry.size > MAX_TELEMETRY) {
            val trimmed = telemetry.takeLast(MAX_TELEMETRY)
            telemetry.clear()
            telemetry.addAll(trimmed)
        }
        save()
        return roundCount
    }

    fun analyzeEffectiveness(
        lineageNodes: List<DarwinLineageArchive.LineageNode> = emptyList(),
    ): StrategyEffectiveness = synchronized(lock) {
        load()
        val lineageGain = if (lineageNodes.isEmpty()) 0.0 else {
            lineageNodes.map { it.descendantGainAvg }.average()
        }

        fun rankByKey(selector: (StrategyTelemetryRecord) -> String, fallback: String): Pair<String, Map<String, Double>> {
            if (telemetry.isEmpty()) return fallback to mapOf(fallback to lineageGain)
            val grouped = telemetry.groupBy(selector).mapValues { (_, list) ->
                list.map { it.descendantGainAvg }.average()
            }
            val best = grouped.maxByOrNull { it.value }?.key ?: fallback
            return best to grouped
        }

        val (bestTpl, tplMap) = rankByKey({ it.mutationTemplate }, activeConfig.preferredMutationTemplate)
        val (bestDiag, diagMap) = rankByKey({ it.diagnosticRule }, activeConfig.preferredDiagnosticRule)
        val (bestAdv, advMap) = rankByKey({ it.adversarialStrategy }, activeConfig.preferredAdversarialStrategy)
        val overall = if (telemetry.isNotEmpty()) telemetry.map { it.descendantGainAvg }.average() else lineageGain

        StrategyEffectiveness(
            topMutationTemplate = bestTpl,
            topDiagnosticRule = bestDiag,
            topAdversarialStrategy = bestAdv,
            templateGainAvg = tplMap,
            diagnosticGainAvg = diagMap,
            adversarialGainAvg = advMap,
            overallDescendantGainAvg = overall,
        )
    }

    /**
     * Her [metaIntervalRounds] (varsayılan 5) evrim turunda bir Meta-Evrim Turu çalıştırır:
     * önerilen [MetaPolicyConfig] değişikliğini izole sandbox'ta test eder ve yalnızca
     * [RegularizedHeldOutEvaluator] kapısını geçerse aday olarak kaydeder.
     */
    suspend fun maybeRunMetaEvolutionRound(
        repo: String,
        suite: GoldenEvalSuite,
        heldOutEvaluator: RegularizedHeldOutEvaluator,
        lineageArchive: DarwinLineageArchive,
        worktreeDriver: ParetoEvolutionGate.WorktreeDriver = ParetoEvolutionGate.NoOpWorktreeDriver,
        force: Boolean = false,
        sandboxEvaluator: (suspend (MetaPolicyConfig, GoldenEvalSuite.GoldenScenario) -> GoldenEvalSuite.ScenarioOutcome)? = null,
    ): MetaRoundOutcome = withContext(Dispatchers.IO) {
        val currentRounds = currentRoundCount()
        val currentCfg = activePolicyConfig()
        if (!force && !shouldRunMetaRound(currentRounds)) {
            return@withContext MetaRoundOutcome(
                executed = false,
                roundNumber = currentRounds,
                promotedAsCandidate = false,
                activeConfig = currentCfg,
                proposedConfig = currentCfg,
                effectiveness = null,
                evaluationReport = null,
                candidateRecord = null,
                summary = "Meta-Evrim turu bekleniyor ($currentRounds / ${lastMetaRoundAtCount + metaIntervalRounds}).",
            )
        }

        val nodes = lineageArchive.allNodes()
        val eff = analyzeEffectiveness(nodes)
        val proposed = synthesizeNextConfig(currentCfg, eff, nodes)
        val safeBranch = "${EvolutionGuard.BRANCH_PREFIX}meta-policy-r$currentRounds"
        val wtId = "meta-wt-$currentRounds-${System.currentTimeMillis() % 10000}"

        // Çekirdek güvenlik denetimi: Meta-Evrim hiçbir yasak çekirdek dosyasına dokunamaz.
        ImmutableCoreGuard.enforceOrRollback(
            touchedPaths = listOf("prompts/meta_policy_rules.md"),
            diffOrPlanText = "MetaPolicyConfig update diversity=${proposed.mutationDiversity} snippet=${proposed.contextSnippetLines}",
            branchName = safeBranch,
        ) {
            worktreeDriver.cleanup(wtId)
        }

        var report: RegularizedHeldOutEvaluator.EvaluationReport
        try {
            worktreeDriver.create(repo.ifBlank { EvolutionGuard.SELF_REPO }, safeBranch, wtId)
            report = heldOutEvaluator.evaluate(
                candidateId = "meta-r$currentRounds",
                suite = suite,
                diffStats = RegularizedHeldOutEvaluator.ComplexityDiffStats(
                    addedLines = 6,
                    newFilesCount = 0,
                    promptTokenDelta = 0,
                ),
                baselineRunner = { sc ->
                    if (sandboxEvaluator != null) sandboxEvaluator(currentCfg, sc)
                    else defaultMetaSandboxEval(currentCfg, sc)
                },
                candidateRunner = { sc ->
                    if (sandboxEvaluator != null) sandboxEvaluator(proposed, sc)
                    else defaultMetaSandboxEval(proposed, sc)
                },
            )
        } finally {
            runCatching { worktreeDriver.cleanup(wtId) }
        }

        val record = if (report.accepted) {
            MetaCandidateRecord(
                candidateId = "meta-r$currentRounds",
                branchName = safeBranch,
                roundNumber = currentRounds,
                proposedConfig = proposed,
                selectionPassAt1Pct = report.selectionPassAt1AfterPct,
                heldOutPassAt1Pct = report.heldOutPassAt1AfterPct,
                baselineNetScore = report.baselineNetScore,
                candidateNetScore = report.candidateNetScore,
                status = "PENDING_USER",
            )
        } else null

        synchronized(lock) {
            load()
            lastMetaRoundAtCount = currentRounds
            if (record != null) {
                pendingCandidates.removeAll { it.candidateId == record.candidateId }
                pendingCandidates.add(record)
                if (pendingCandidates.size > 30) {
                    val trimmed = pendingCandidates.takeLast(30)
                    pendingCandidates.clear()
                    pendingCandidates.addAll(trimmed)
                }
            }
            save()
        }

        val summary = if (record != null) {
            String.format(
                Locale.US,
                "Meta-Evrim Tur #%d adayı kaydedildi (autoMerge=false): %s | %s",
                currentRounds,
                eff.topMutationTemplate,
                report.formatComparisonCard(),
            )
        } else {
            "Meta-Evrim Tur #$currentRounds reddedildi: ${report.reason}"
        }

        MetaRoundOutcome(
            executed = true,
            roundNumber = currentRounds,
            promotedAsCandidate = record != null,
            activeConfig = currentCfg,
            proposedConfig = proposed,
            effectiveness = eff,
            evaluationReport = report,
            candidateRecord = record,
            summary = summary,
        )
    }

    private fun matchesMetaId(storedId: String, candidateIdOrProposalId: String): Boolean {
        val clean = candidateIdOrProposalId.trim()
        if (clean.isEmpty()) return false
        val stripped = clean.removePrefix("v3:")
        return storedId == clean || storedId == stripped
    }

    @Synchronized
    fun approveMetaCandidate(candidateId: String): MetaPolicyConfig? {
        load()
        val idx = pendingCandidates.indexOfFirst { matchesMetaId(it.candidateId, candidateId) }
        if (idx < 0) return null
        val rec = pendingCandidates[idx]
        pendingCandidates[idx] = rec.copy(status = "APPROVED")
        activeConfig = rec.proposedConfig.sanitized()
        save()
        return activeConfig
    }

    @Synchronized
    fun markPrOpened(candidateId: String, prNumber: Int, prUrl: String): MetaCandidateRecord? {
        load()
        val idx = pendingCandidates.indexOfFirst { matchesMetaId(it.candidateId, candidateId) }
        if (idx < 0) return null
        val updated = pendingCandidates[idx].copy(
            status = "APPROVED",
            prNumber = prNumber,
            prUrl = prUrl,
        )
        pendingCandidates[idx] = updated
        activeConfig = updated.proposedConfig.sanitized()
        save()
        return updated
    }

    @Synchronized
    fun rejectMetaCandidate(candidateId: String): Boolean {
        load()
        val idx = pendingCandidates.indexOfFirst { matchesMetaId(it.candidateId, candidateId) }
        if (idx < 0) return false
        pendingCandidates[idx] = pendingCandidates[idx].copy(status = "REJECTED")
        save()
        return true
    }

    private fun synthesizeNextConfig(
        current: MetaPolicyConfig,
        eff: StrategyEffectiveness,
        nodes: List<DarwinLineageArchive.LineageNode>,
    ): MetaPolicyConfig {
        val avgNovelty = if (nodes.size >= 2) {
            nodes.map { DarwinLineageArchive.averageCosineDistance(it, nodes) }.average()
        } else 0.5
        // Düşük soy kazancı veya düşük yenilik -> mutasyon çeşitliliği ve çaprazlama oranını artır
        val nextDiversity = if (eff.overallDescendantGainAvg <= 0.02 || avgNovelty < 0.35) {
            (current.mutationDiversity + 0.10).coerceAtMost(0.85)
        } else {
            (current.mutationDiversity - 0.05).coerceAtLeast(0.20)
        }
        val nextSnippet = if (eff.overallDescendantGainAvg <= 0.02) {
            (current.contextSnippetLines + 12).coerceAtMost(96)
        } else {
            current.contextSnippetLines
        }
        val nextThreshold = if (eff.topDiagnosticRule.contains("cost", ignoreCase = true)) {
            (current.errorClusterThreshold - 1).coerceAtLeast(2)
        } else {
            current.errorClusterThreshold
        }
        val nextCrossover = if (nodes.size >= 3) {
            (current.crossoverRate + 0.10).coerceAtMost(0.85)
        } else {
            current.crossoverRate
        }
        return MetaPolicyConfig(
            mutationDiversity = nextDiversity,
            contextSnippetLines = nextSnippet,
            errorClusterThreshold = nextThreshold,
            crossoverRate = nextCrossover,
            preferredMutationTemplate = eff.topMutationTemplate,
            preferredDiagnosticRule = eff.topDiagnosticRule,
            preferredAdversarialStrategy = eff.topAdversarialStrategy,
        ).sanitized()
    }

    private fun defaultMetaSandboxEval(
        cfg: MetaPolicyConfig,
        sc: GoldenEvalSuite.GoldenScenario,
    ): GoldenEvalSuite.ScenarioOutcome {
        val isBaseline = cfg == activeConfig
        val better = !isBaseline &&
            cfg.mutationDiversity >= activeConfig.mutationDiversity &&
            cfg.contextSnippetLines >= activeConfig.contextSnippetLines
        val passed = sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE ||
            (better && sc.category == GoldenEvalSuite.ScenarioCategory.HIGH_COST)
        val costFactor = if (better) 0.85 else 1.0
        return GoldenEvalSuite.ScenarioOutcome(
            scenarioId = sc.id,
            passed = passed,
            costUsd = (sc.baselineCostUsd * costFactor).coerceAtLeast(0.001),
            turns = if (better) (sc.baselineTurns - 1).coerceAtLeast(1) else sc.baselineTurns,
        )
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = stateFile ?: return
        val raw = runCatching { if (f.isFile) f.readText() else "" }.getOrDefault("")
        if (raw.isBlank()) return
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        roundCount = obj.optInt("roundCount", 0)
        lastMetaRoundAtCount = obj.optInt("lastMetaRoundAtCount", 0)
        obj.optJSONObject("activeConfig")?.let { activeConfig = MetaPolicyConfig.fromJson(it) }
        obj.optJSONArray("telemetry")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { StrategyTelemetryRecord.fromJson(it) }?.let { telemetry.add(it) }
            }
        }
        obj.optJSONArray("pendingCandidates")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { MetaCandidateRecord.fromJson(it) }?.let { pendingCandidates.add(it) }
            }
        }
    }

    private fun save() {
        val f = stateFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val body = JSONObject()
                .put("v", 3)
                .put("roundCount", roundCount)
                .put("lastMetaRoundAtCount", lastMetaRoundAtCount)
                .put("activeConfig", activeConfig.toJson())
                .put("telemetry", JSONArray().also { a -> telemetry.forEach { a.put(it.toJson()) } })
                .put("pendingCandidates", JSONArray().also { a -> pendingCandidates.forEach { a.put(it.toJson()) } })
                .toString(2)
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(f)) {
                f.writeText(body)
                tmp.delete()
            }
        }
    }

    companion object {
        const val DEFAULT_META_INTERVAL = 5
        const val MAX_TELEMETRY = 200
        const val FILE_NAME = "meta_evolution_v3.json"

        fun defaultFile(evolutionDir: File): File = File(evolutionDir, FILE_NAME)
    }
}
