package com.suarez.coder.evolution

import com.suarez.coder.execution.HotSandboxBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Katı Pareto Kapısı (`ParetoEvolutionGate`).
 *
 * Her `evo/...` mutasyon adayını izole worktree içinde `GoldenEvalSuite` senaryolarına karşı çalıştırıp
 * 3 metriği ölçer:
 *  1. `passAt1Rate`
 *  2. `avgCostToGreenUsd`
 *  3. `avgTurnsToGreen`
 *
 * Katı Pareto Kuralı: Bir mutasyon yalnızca `passAt1Rate` düşmeden (veya artarak) toplam skorunu
 * iyileştiriyorsa `WINNER` ("Kazanan Aday") olarak işaretlenir; gerileme yapan her aday otomatik
 * reddedilir ve izole çalışma ağacı temizlenir.
 *
 * Kırmızı çizgi: `allowAutoMerge` her zaman `false` kalır; kazanan adaylar yalnızca taslak PR olur.
 */
class ParetoEvolutionGate(
    private val historyFile: File? = null,
    private val worktreeDriver: WorktreeDriver = NoOpWorktreeDriver,
) {
    enum class Verdict(val label: String) {
        WINNER("Kazanan Aday"),
        REJECTED("Reddedildi"),
    }

    data class EvalMetrics(
        val passAt1Rate: Double,
        val avgCostToGreenUsd: Double,
        val avgTurnsToGreen: Double,
        val passedCount: Int = 0,
        val totalCount: Int = 0,
    ) {
        val compositeScore: Double
            get() = (passAt1Rate * 100.0) - (avgCostToGreenUsd * 15.0) - (avgTurnsToGreen * 2.5)

        fun toJson(): JSONObject = JSONObject()
            .put("passAt1Rate", passAt1Rate)
            .put("avgCostToGreenUsd", avgCostToGreenUsd)
            .put("avgTurnsToGreen", avgTurnsToGreen)
            .put("passedCount", passedCount)
            .put("totalCount", totalCount)
            .put("compositeScore", compositeScore)

        companion object {
            fun fromJson(o: JSONObject): EvalMetrics = EvalMetrics(
                passAt1Rate = o.optDouble("passAt1Rate", 0.0).coerceIn(0.0, 1.0),
                avgCostToGreenUsd = o.optDouble("avgCostToGreenUsd", 0.0).coerceAtLeast(0.0),
                avgTurnsToGreen = o.optDouble("avgTurnsToGreen", 1.0).coerceAtLeast(0.0),
                passedCount = o.optInt("passedCount", 0),
                totalCount = o.optInt("totalCount", 0),
            )
        }
    }

    data class CandidateEvaluation(
        val candidateId: String,
        val branchName: String,
        val title: String,
        val baseline: EvalMetrics,
        val candidate: EvalMetrics,
        val verdict: Verdict,
        val reason: String,
        val worktreeId: String,
        val worktreeCleaned: Boolean,
        val evaluatedAt: Long = System.currentTimeMillis(),
        val prNumber: Int? = null,
        val prUrl: String? = null,
        val diffSummary: String = "",
        val status: String = "PENDING_USER", // PENDING_USER | APPROVED | REJECTED
        val selectionPassAt1Pct: Int? = null,
        val heldOutPassAt1Pct: Int? = null,
        val netScoreBefore: Double? = null,
        val netScoreAfter: Double? = null,
        val complexityBloatPenalty: Double? = null,
    ) {
        /** Kırmızı çizgi: asla otomatik merge yapılmaz. */
        val allowAutoMerge: Boolean = false

        val passAt1BeforePct: Int get() = (baseline.passAt1Rate * 100.0).toInt().coerceIn(0, 100)
        val passAt1AfterPct: Int get() = (candidate.passAt1Rate * 100.0).toInt().coerceIn(0, 100)

        val costDeltaPct: Double
            get() = if (baseline.avgCostToGreenUsd > 1e-9) {
                ((candidate.avgCostToGreenUsd - baseline.avgCostToGreenUsd) / baseline.avgCostToGreenUsd) * 100.0
            } else 0.0

        val turnsDelta: Double
            get() = candidate.avgTurnsToGreen - baseline.avgTurnsToGreen

        fun formatSelectionVsHeldOut(): String =
            if (selectionPassAt1Pct != null && heldOutPassAt1Pct != null) {
                val netStr = if (netScoreBefore != null && netScoreAfter != null) {
                    String.format(Locale.US, " · Net: %.3f → %.3f", netScoreBefore, netScoreAfter)
                } else ""
                "Selection: %$selectionPassAt1Pct | Held-Out: %$heldOutPassAt1Pct$netStr"
            } else ""

        fun formatEvidenceLine(index: Int): String {
            val pctInt = kotlin.math.round(costDeltaPct).toInt()
            val costStr = if (pctInt >= 0) "+%$pctInt" else "-%${kotlin.math.abs(pctInt)}"
            val turnsStr = String.format(Locale.US, "%+.1f", turnsDelta)
            val heldSuffix = formatSelectionVsHeldOut().takeIf { it.isNotBlank() }?.let { " | $it" } ?: ""
            return "Evrim Adayı #$index — Pass@1: %$passAt1BeforePct → %$passAt1AfterPct | Maliyet: $costStr | Tur: $turnsStr$heldSuffix"
        }

        fun toJson(): JSONObject = JSONObject()
            .put("candidateId", candidateId)
            .put("branchName", branchName)
            .put("title", title)
            .put("baseline", baseline.toJson())
            .put("candidate", candidate.toJson())
            .put("verdict", verdict.name)
            .put("reason", reason)
            .put("worktreeId", worktreeId)
            .put("worktreeCleaned", worktreeCleaned)
            .put("evaluatedAt", evaluatedAt)
            .put("prNumber", prNumber ?: JSONObject.NULL)
            .put("prUrl", prUrl ?: JSONObject.NULL)
            .put("diffSummary", diffSummary)
            .put("status", status)
            .put("allowAutoMerge", false)
            .apply {
                if (selectionPassAt1Pct != null) put("selectionPassAt1Pct", selectionPassAt1Pct)
                if (heldOutPassAt1Pct != null) put("heldOutPassAt1Pct", heldOutPassAt1Pct)
                if (netScoreBefore != null) put("netScoreBefore", netScoreBefore)
                if (netScoreAfter != null) put("netScoreAfter", netScoreAfter)
                if (complexityBloatPenalty != null) put("complexityBloatPenalty", complexityBloatPenalty)
            }

        companion object {
            fun fromJson(o: JSONObject): CandidateEvaluation? {
                val id = o.optString("candidateId").trim()
                if (id.isBlank()) return null
                return CandidateEvaluation(
                    candidateId = id,
                    branchName = o.optString("branchName"),
                    title = o.optString("title"),
                    baseline = o.optJSONObject("baseline")?.let { EvalMetrics.fromJson(it) }
                        ?: EvalMetrics(0.0, 0.0, 1.0),
                    candidate = o.optJSONObject("candidate")?.let { EvalMetrics.fromJson(it) }
                        ?: EvalMetrics(0.0, 0.0, 1.0),
                    verdict = runCatching { Verdict.valueOf(o.optString("verdict")) }.getOrDefault(Verdict.REJECTED),
                    reason = o.optString("reason"),
                    worktreeId = o.optString("worktreeId"),
                    worktreeCleaned = o.optBoolean("worktreeCleaned", true),
                    evaluatedAt = o.optLong("evaluatedAt", 0L),
                    prNumber = if (o.isNull("prNumber") || !o.has("prNumber")) null else o.optInt("prNumber"),
                    prUrl = o.optNullableString("prUrl"),
                    diffSummary = o.optString("diffSummary"),
                    status = o.optString("status", "PENDING_USER"),
                    selectionPassAt1Pct = if (o.has("selectionPassAt1Pct") && !o.isNull("selectionPassAt1Pct")) o.optInt("selectionPassAt1Pct") else null,
                    heldOutPassAt1Pct = if (o.has("heldOutPassAt1Pct") && !o.isNull("heldOutPassAt1Pct")) o.optInt("heldOutPassAt1Pct") else null,
                    netScoreBefore = if (o.has("netScoreBefore") && !o.isNull("netScoreBefore")) o.optDouble("netScoreBefore") else null,
                    netScoreAfter = if (o.has("netScoreAfter") && !o.isNull("netScoreAfter")) o.optDouble("netScoreAfter") else null,
                    complexityBloatPenalty = if (o.has("complexityBloatPenalty") && !o.isNull("complexityBloatPenalty")) o.optDouble("complexityBloatPenalty") else null,
                )
            }
        }
    }

    interface WorktreeDriver {
        suspend fun create(repo: String, branch: String, worktreeId: String): Boolean
        suspend fun cleanup(worktreeId: String): Boolean
    }

    object NoOpWorktreeDriver : WorktreeDriver {
        override suspend fun create(repo: String, branch: String, worktreeId: String): Boolean = true
        override suspend fun cleanup(worktreeId: String): Boolean = true
    }

    class SandboxWorktreeDriver(private val sandbox: HotSandboxBackend) : WorktreeDriver {
        override suspend fun create(repo: String, branch: String, worktreeId: String): Boolean =
            sandbox.createWorktree(repo, branch, worktreeId)?.ok == true

        override suspend fun cleanup(worktreeId: String): Boolean =
            sandbox.removeWorktree(worktreeId)
    }

    suspend fun evaluateCandidate(
        candidateId: String,
        repo: String,
        branchName: String,
        title: String,
        suite: GoldenEvalSuite,
        baselineMetrics: EvalMetrics? = null,
        diffSummary: String = "",
        touchedPaths: List<String> = emptyList(),
        diffText: String = "",
        requireWhitelist: Boolean = true,
        runInWorktree: suspend (worktreeId: String, scenario: GoldenEvalSuite.GoldenScenario) -> GoldenEvalSuite.ScenarioOutcome,
    ): CandidateEvaluation = withContext(Dispatchers.IO) {
        val safeBranch = if (branchName.startsWith(EvolutionGuard.BRANCH_PREFIX)) branchName
        else EvolutionGuard.BRANCH_PREFIX + branchName.trimStart('/')
        val worktreeId = "evo-wt-${candidateId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(24)}-${System.currentTimeMillis() % 10000}"

        if (touchedPaths.isNotEmpty() || diffText.isNotBlank()) {
            ImmutableCoreGuard.enforceOrRollback(
                touchedPaths = touchedPaths,
                diffOrPlanText = diffText,
                branchName = safeBranch,
                requireWhitelist = requireWhitelist,
            ) {
                worktreeDriver.cleanup(worktreeId)
            }
        }

        val baseline = baselineMetrics ?: suite.evaluate { sc ->
            GoldenEvalSuite.ScenarioOutcome(
                scenarioId = sc.id,
                passed = sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE,
                costUsd = sc.baselineCostUsd,
                turns = sc.baselineTurns,
            )
        }

        var cleaned = false
        var candidate = baseline
        try {
            worktreeDriver.create(repo, safeBranch, worktreeId)
            candidate = suite.evaluate { sc -> runInWorktree(worktreeId, sc) }
        } finally {
            cleaned = runCatching { worktreeDriver.cleanup(worktreeId) }.getOrDefault(true)
        }

        val (verdict, reason) = judge(baseline, candidate)
        val result = CandidateEvaluation(
            candidateId = candidateId,
            branchName = safeBranch,
            title = title,
            baseline = baseline,
            candidate = candidate,
            verdict = verdict,
            reason = reason,
            worktreeId = worktreeId,
            worktreeCleaned = cleaned,
            diffSummary = diffSummary,
            status = if (verdict == Verdict.WINNER) "PENDING_USER" else "REJECTED",
        )
        recordBlocking(result)
        result
    }

    @Synchronized
    fun historyBlocking(): List<CandidateEvaluation> {
        val f = historyFile ?: return emptyList()
        if (!f.isFile || f.length() == 0L) return emptyList()
        val arr = runCatching { JSONArray(f.readText()) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { CandidateEvaluation.fromJson(it) }?.let { add(it) }
            }
        }
    }

    private fun matchesCandidateId(storedId: String, candidateIdOrProposalId: String): Boolean {
        val clean = candidateIdOrProposalId.trim()
        if (clean.isEmpty()) return false
        val stripped = clean.removePrefix("v1:").removePrefix("v2:")
        return storedId == clean || storedId == stripped
    }

    @Synchronized
    fun pendingWinnerCandidates(): List<CandidateEvaluation> =
        historyBlocking().filter { it.verdict == Verdict.WINNER && it.status == "PENDING_USER" }

    @Synchronized
    fun updateCandidateStatus(candidateId: String, newStatus: String) {
        val f = historyFile ?: return
        val next = historyBlocking().map {
            if (matchesCandidateId(it.candidateId, candidateId)) it.copy(status = newStatus) else it
        }
        saveHistory(f, next)
    }

    @Synchronized
    fun markPrOpened(candidateId: String, prNumber: Int, prUrl: String): CandidateEvaluation? {
        val f = historyFile ?: return null
        var updated: CandidateEvaluation? = null
        val next = historyBlocking().map {
            if (matchesCandidateId(it.candidateId, candidateId)) {
                it.copy(status = "APPROVED", prNumber = prNumber, prUrl = prUrl).also { u -> updated = u }
            } else it
        }
        if (updated != null) saveHistory(f, next)
        return updated
    }

    @Synchronized
    private fun recordBlocking(eval: CandidateEvaluation) {
        val f = historyFile ?: return
        val next = (historyBlocking().filterNot { it.candidateId == eval.candidateId } + eval).takeLast(50)
        saveHistory(f, next)
    }

    private fun saveHistory(f: File, items: List<CandidateEvaluation>) {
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
        const val ALLOW_AUTO_MERGE = false

        /**
         * Katı Pareto Kuralı:
         * - `passAt1Rate` düşerse (en küçük gerilemede dahi) kesinlikle `REJECTED`.
         * - `passAt1Rate` korunup/artıp toplam skor (`compositeScore`) iyileşiyorsa `WINNER`.
         */
        fun judge(baseline: EvalMetrics, candidate: EvalMetrics): Pair<Verdict, String> {
            if (candidate.passAt1Rate + 1e-9 < baseline.passAt1Rate) {
                return Verdict.REJECTED to String.format(
                    Locale.US,
                    "Pass@1 geriledi (%.1f%% → %.1f%%); aday reddedildi.",
                    baseline.passAt1Rate * 100.0,
                    candidate.passAt1Rate * 100.0,
                )
            }
            if (candidate.compositeScore <= baseline.compositeScore + 1e-6) {
                return Verdict.REJECTED to String.format(
                    Locale.US,
                    "Pareto skoru iyileşmedi (%.2f → %.2f); aday reddedildi.",
                    baseline.compositeScore,
                    candidate.compositeScore,
                )
            }
            return Verdict.WINNER to String.format(
                Locale.US,
                "Kazanan Aday: Pass@1 %.1f%% → %.1f%%, Pareto %.2f → %.2f",
                baseline.passAt1Rate * 100.0,
                candidate.passAt1Rate * 100.0,
                baseline.compositeScore,
                candidate.compositeScore,
            )
        }
    }
}
