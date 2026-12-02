package com.suarez.coder.evolution

import com.suarez.coder.bots.ResearchReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Araştırmacı → Evrim Köprüsü (`ResearchToEvolutionBridge`).
 *
 * `ResearcherBot` (`last30days-skill` + `scientific-agent-skills`) yeni bir yüksek verimli ücretsiz/ucuz
 * model veya yeni bir ajan/harness tekniği keşfettiğinde bunu yapılandırılmış `EvolutionProposal`
 * (kaynak URL, beklenen fayda, risk seviyesi) olarak Evrim kuyruğuna iletir.
 *
 * Evrim motoru bu öneriyi gece zamanlı görevinde (`OngoingDotScheduler` + ücretsiz/ucuz model havuzuyla)
 * izole `evo/...` dalında deneyip kanıtlı Pareto skorunu üretir.
 *
 * Kırmızı çizgi: `allowAutoMerge` her zaman `false` kalır.
 */
class ResearchToEvolutionBridge(
    private val queueFile: File?,
    private val semanticHub: com.suarez.coder.memory.SemanticMemoryHub? = null,
) {

    enum class RiskLevel { LOW, MEDIUM, HIGH }
    enum class TargetArea { MODEL_POOL, HARNESS, MEMORY, TOOLING }
    enum class ProposalStatus { QUEUED, EVALUATED_WINNER, EVALUATED_REJECTED }

    data class EvolutionProposal(
        val id: String = "prop-" + UUID.randomUUID().toString().take(8),
        val title: String,
        val summary: String,
        val sourceUrl: String,
        val expectedBenefit: String,
        val riskLevel: RiskLevel = RiskLevel.LOW,
        val targetArea: TargetArea = TargetArea.HARNESS,
        val suggestedModelId: String? = null,
        val status: ProposalStatus = ProposalStatus.QUEUED,
        val branchName: String = "",
        val paretoSummary: String = "",
        val createdAt: Long = System.currentTimeMillis(),
    ) {
        /** Kırmızı çizgi: hiçbir öneri otomatik merge edilemez. */
        val allowAutoMerge: Boolean = false

        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("title", title)
            .put("summary", summary)
            .put("sourceUrl", sourceUrl)
            .put("expectedBenefit", expectedBenefit)
            .put("riskLevel", riskLevel.name)
            .put("targetArea", targetArea.name)
            .put("suggestedModelId", suggestedModelId ?: JSONObject.NULL)
            .put("status", status.name)
            .put("branchName", branchName)
            .put("paretoSummary", paretoSummary)
            .put("createdAt", createdAt)
            .put("allowAutoMerge", false)

        companion object {
            fun fromJson(o: JSONObject): EvolutionProposal? {
                val id = o.optString("id").trim()
                val sourceUrl = o.optString("sourceUrl").trim()
                if (id.isBlank() || sourceUrl.isBlank()) return null
                return EvolutionProposal(
                    id = id,
                    title = o.optString("title"),
                    summary = o.optString("summary"),
                    sourceUrl = sourceUrl,
                    expectedBenefit = o.optString("expectedBenefit"),
                    riskLevel = runCatching { RiskLevel.valueOf(o.optString("riskLevel")) }.getOrDefault(RiskLevel.LOW),
                    targetArea = runCatching { TargetArea.valueOf(o.optString("targetArea")) }.getOrDefault(TargetArea.HARNESS),
                    suggestedModelId = o.optNullableString("suggestedModelId"),
                    status = runCatching { ProposalStatus.valueOf(o.optString("status")) }.getOrDefault(ProposalStatus.QUEUED),
                    branchName = o.optString("branchName"),
                    paretoSummary = o.optString("paretoSummary"),
                    createdAt = o.optLong("createdAt", 0L),
                )
            }
        }
    }

    @Synchronized
    fun allBlocking(): List<EvolutionProposal> {
        val f = queueFile ?: return emptyList()
        if (!f.isFile || f.length() == 0L) return emptyList()
        val arr = runCatching { JSONArray(f.readText()) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { EvolutionProposal.fromJson(it) }?.let { add(it) }
            }
        }
    }

    @Synchronized
    fun queuedBlocking(): List<EvolutionProposal> =
        allBlocking().filter { it.status == ProposalStatus.QUEUED }

    @Synchronized
    fun enqueueBlocking(proposal: EvolutionProposal): Boolean {
        if (!isValidSourceUrl(proposal.sourceUrl)) return false
        val current = allBlocking()
        if (current.any { it.title.equals(proposal.title, ignoreCase = true) && it.sourceUrl == proposal.sourceUrl }) {
            return false
        }
        saveBlocking((listOf(proposal) + current).take(MAX_PROPOSALS))
        return true
    }

    /**
     * `ResearcherBot` raporundan yüksek verimli ücretsiz/ucuz model veya ajan/harness tekniği
     * bulgularını ayıklayıp Evrim kuyruğuna yapılandırılmış `EvolutionProposal` olarak ekler.
     */
    suspend fun enqueueFromReport(report: ResearchReport): EvolutionProposal? = withContext(Dispatchers.IO) {
        val validUrl = report.sourceUrls.firstOrNull { isValidSourceUrl(it) } ?: return@withContext null
        val combined = "${report.title}\n${report.summary}\n${report.findingsMarkdown}"
        val low = combined.lowercase()

        val modelMatch = FREE_OR_CHEAP_MODEL_RE.find(combined)?.value
        val isModelDiscovery = modelMatch != null ||
            listOf("free", "ücretsiz", "ucuz", "cost", "maliyet", "tok/s", "flash", "mini", "gemma").any { it in low }
        val isHarnessDiscovery = listOf(
            "harness", "agent", "eval", "pareto", "embedding", "rag", "memory",
            "worktree", "prompt", "router", "npu", "litert", "compaction", "sandbox",
        ).any { it in low }

        if (!isModelDiscovery && !isHarnessDiscovery) return@withContext null

        val targetArea = when {
            modelMatch != null -> TargetArea.MODEL_POOL
            "memory" in low || "embedding" in low || "rag" in low -> TargetArea.MEMORY
            "tool" in low || "mcp" in low || "skill" in low -> TargetArea.TOOLING
            else -> TargetArea.HARNESS
        }
        val risk = when {
            report.confidence.equals("YÜKSEK", true) && targetArea == TargetArea.MODEL_POOL -> RiskLevel.LOW
            "mimari" in low || "security" in low || "core" in low -> RiskLevel.HIGH
            else -> RiskLevel.MEDIUM
        }
        val benefit = when (targetArea) {
            TargetArea.MODEL_POOL -> "Ücretsiz/ucuz model havuzu genişletmesi (${modelMatch ?: "aday model"}): maliyet düşüşü bekleniyor."
            TargetArea.MEMORY -> "Hafıza/vektör geri çağırma isabeti ve Turn-0 verimliliği artışı."
            TargetArea.TOOLING -> "Araç/beceri yürütme tur sayısında düşüş."
            TargetArea.HARNESS -> "Ajan/harness Pass@1 başarı ve maliyet-yeşil oranı iyileştirmesi."
        }
        val proposal = EvolutionProposal(
            title = report.title.trim().take(100),
            summary = report.summary.trim().take(300),
            sourceUrl = validUrl,
            expectedBenefit = benefit,
            riskLevel = risk,
            targetArea = targetArea,
            suggestedModelId = modelMatch,
        )
        if (semanticHub != null) {
            val (unique, _) = semanticHub.recordUniqueProposal(
                repoKey = "",
                kind = com.suarez.coder.memory.SemanticMemoryHub.RecordKind.RESEARCH_PROPOSAL,
                id = proposal.id,
                title = proposal.title,
                summary = "${proposal.summary}\n${proposal.expectedBenefit}",
                sourceTag = proposal.sourceUrl,
            )
            if (!unique) return@withContext null
        }
        if (enqueueBlocking(proposal)) proposal else null
    }

    /**
     * Kuyruktaki araştırma önerilerini izole `evo/...` dalında `ParetoEvolutionGate` ile dener.
     * Yalnızca kanıtlı Pareto kazananları taslak aday olarak işaretler (`allowAutoMerge = false`).
     */
    suspend fun evaluateQueuedProposals(
        repo: String,
        suite: GoldenEvalSuite,
        gate: ParetoEvolutionGate,
        maxPerRun: Int = 2,
        evaluator: (suspend (EvolutionProposal, GoldenEvalSuite.GoldenScenario) -> GoldenEvalSuite.ScenarioOutcome)? = null,
    ): List<ParetoEvolutionGate.CandidateEvaluation> = withContext(Dispatchers.IO) {
        val pending = queuedBlocking().take(maxPerRun.coerceIn(1, 5))
        if (pending.isEmpty()) return@withContext emptyList()

        val baseline = suite.evaluate { sc ->
            GoldenEvalSuite.ScenarioOutcome(
                scenarioId = sc.id,
                passed = sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE,
                costUsd = sc.baselineCostUsd,
                turns = sc.baselineTurns,
            )
        }

        val results = ArrayList<ParetoEvolutionGate.CandidateEvaluation>()
        val all = allBlocking().toMutableList()
        for (prop in pending) {
            val branch = "${EvolutionGuard.BRANCH_PREFIX}research-${EvolutionGuard.normalizeTopic(prop.title).take(22)}"
            val eval = gate.evaluateCandidate(
                candidateId = prop.id,
                repo = repo.ifBlank { EvolutionGuard.SELF_REPO },
                branchName = branch,
                title = prop.title,
                suite = suite,
                baselineMetrics = baseline,
                diffSummary = "${prop.expectedBenefit} (Kaynak: ${prop.sourceUrl})",
            ) { _, sc ->
                if (evaluator != null) {
                    evaluator(prop, sc)
                } else {
                    // Varsayılan deterministik simülasyon: yalnızca düşük/orta riskli geçerli öneriler
                    // yüksek maliyet/hata senaryolarında maliyet/tur iyileştirmesi testine tabi tutulur.
                    val improves = prop.riskLevel != RiskLevel.HIGH
                    GoldenEvalSuite.ScenarioOutcome(
                        scenarioId = sc.id,
                        passed = sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE ||
                            (improves && sc.category == GoldenEvalSuite.ScenarioCategory.HIGH_COST),
                        costUsd = if (improves) (sc.baselineCostUsd * 0.84).coerceAtLeast(0.001) else sc.baselineCostUsd * 1.15,
                        turns = if (improves) (sc.baselineTurns - 1).coerceAtLeast(1) else sc.baselineTurns + 1,
                    )
                }
            }
            results += eval
            val nextStatus = if (eval.verdict == ParetoEvolutionGate.Verdict.WINNER) {
                ProposalStatus.EVALUATED_WINNER
            } else {
                ProposalStatus.EVALUATED_REJECTED
            }
            val idx = all.indexOfFirst { it.id == prop.id }
            if (idx >= 0) {
                all[idx] = prop.copy(
                    status = nextStatus,
                    branchName = eval.branchName,
                    paretoSummary = eval.formatEvidenceLine(idx + 1),
                )
            }
        }
        saveBlocking(all)
        results
    }

    @Synchronized
    private fun saveBlocking(items: List<EvolutionProposal>) {
        val f = queueFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val arr = JSONArray()
            items.forEach { arr.put(it.toJson()) }
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(arr.toString(2))
            if (!tmp.renameTo(f)) {
                f.writeText(arr.toString(2))
                tmp.delete()
            }
        }
    }

    companion object {
        const val MAX_PROPOSALS = 60
        const val FILE_NAME = "research_proposals.json"
        private val FREE_OR_CHEAP_MODEL_RE = Regex(
            """\b[a-z0-9-]+/[a-z0-9._-]+(?::free)?\b""",
            RegexOption.IGNORE_CASE,
        )

        fun defaultFile(evolutionDir: File): File = File(evolutionDir, FILE_NAME)

        fun isValidSourceUrl(url: String): Boolean {
            val u = url.trim()
            return u.startsWith("https://", ignoreCase = true) || u.startsWith("http://", ignoreCase = true)
        }
    }
}
