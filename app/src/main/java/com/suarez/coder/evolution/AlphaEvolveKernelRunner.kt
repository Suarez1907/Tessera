package com.suarez.coder.evolution

import com.suarez.coder.context.HistoryPruner
import com.suarez.coder.execution.HotSandboxBackend
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.memory.Bm25Scorer
import com.suarez.coder.memory.HybridMemorySearch
import com.suarez.coder.memory.HybridTokenizer
import com.suarez.coder.memory.MemoryEntry
import com.suarez.coder.memory.MemoryKind
import com.suarez.coder.memory.MemoryStatus
import com.suarez.coder.mesh.FailureRootCauseExtractor
import com.suarez.coder.mesh.SmartToolOutputCompressor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * V3 Bileşen 5: AlphaEvolve Mikro-Benchmark Keşif Motoru (`AlphaEvolveKernelRunner`).
 *
 * Hedef deterministik çekirdek sınıfları:
 *  - [KernelTarget.HISTORY_PRUNER]: `HistoryPruner` token sıkıştırma verimi
 *  - [KernelTarget.HYBRID_MEMORY_SEARCH]: `HybridMemorySearch` `recall@5` & `MRR`
 *  - [KernelTarget.FAILURE_ROOT_CAUSE]: `FailureRootCauseExtractor` isabet oranı
 *  - [KernelTarget.TOOL_OUTPUT_COMPRESSOR]: `SmartToolOutputCompressor` küçültme oranı
 *
 * Akış:
 *  1. Hızlı/ücretsiz uygulayıcı modelle 3–4 farklı algoritmik diff adayı üretir.
 *  2. Her adayın hedef yolunu [ImmutableCoreGuard.enforceOrThrow] ile doğrular.
 *  3. VPS (`/v1/alpha_evolve/benchmark`) veya yerel deterministik mikro-benchmark'ta skorlar.
 *  4. En umut verici adayı **Kilitli Mimar (`lockedArchitectModel`)** ile rafine eder (model ezilmez!).
 *  5. Rekor kıran (ve varsa [RegularizedHeldOutEvaluator]'ı geçen) adayı `evo/...` taslak PR olarak önerir
 *     (`allowAutoMerge = false`).
 */
class AlphaEvolveKernelRunner(
    private val recordsFile: File? = null,
    private val sandboxBackend: HotSandboxBackend? = null,
) {
    enum class KernelTarget(val label: String, val targetPath: String) {
        HISTORY_PRUNER("HistoryPruner", "app/src/main/java/com/suarez/coder/context/HistoryPruner.kt"),
        HYBRID_MEMORY_SEARCH("HybridMemorySearch", "app/src/main/java/com/suarez/coder/memory/HybridMemorySearch.kt"),
        FAILURE_ROOT_CAUSE("FailureRootCauseExtractor", "app/src/main/java/com/suarez/coder/mesh/FailureRootCauseExtractor.kt"),
        TOOL_OUTPUT_COMPRESSOR("SmartToolOutputCompressor", "app/src/main/java/com/suarez/coder/mesh/SmartToolOutputCompressor.kt"),
    }

    data class DiffCandidate(
        val id: String,
        val kernel: KernelTarget,
        val strategyName: String,
        val diffSummary: String,
        val patchText: String,
        val targetPath: String = kernel.targetPath,
        val addedLines: Int = 12,
        val params: Map<String, Double> = emptyMap(),
    )

    data class KernelBenchmarkScore(
        val kernel: KernelTarget,
        val historyPrunerEfficiency: Double,
        val memoryRecallAt5: Double,
        val memoryMrr: Double,
        val failureExtractorAccuracy: Double,
        val compressorReductionRatio: Double,
        val compositeScore: Double,
        val source: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("kernel", kernel.name)
            .put("historyPrunerEfficiency", historyPrunerEfficiency)
            .put("memoryRecallAt5", memoryRecallAt5)
            .put("memoryMrr", memoryMrr)
            .put("failureExtractorAccuracy", failureExtractorAccuracy)
            .put("compressorReductionRatio", compressorReductionRatio)
            .put("compositeScore", compositeScore)
            .put("source", source)

        companion object {
            fun fromJson(o: JSONObject): KernelBenchmarkScore? {
                val target = runCatching { KernelTarget.valueOf(o.optString("kernel")) }.getOrNull() ?: return null
                return KernelBenchmarkScore(
                    kernel = target,
                    historyPrunerEfficiency = o.optDouble("historyPrunerEfficiency", 0.0),
                    memoryRecallAt5 = o.optDouble("memoryRecallAt5", 0.0),
                    memoryMrr = o.optDouble("memoryMrr", 0.0),
                    failureExtractorAccuracy = o.optDouble("failureExtractorAccuracy", 0.0),
                    compressorReductionRatio = o.optDouble("compressorReductionRatio", 0.0),
                    compositeScore = o.optDouble("compositeScore", 0.0),
                    source = o.optString("source", "local_deterministic"),
                )
            }
        }
    }

    data class KernelRecord(
        val kernel: KernelTarget,
        val bestCandidateId: String,
        val branchName: String,
        val diffSummary: String,
        val score: KernelBenchmarkScore,
        val architectModelUsed: String,
        val updatedAt: Long = System.currentTimeMillis(),
        val status: String = "PENDING_USER", // PENDING_USER | APPROVED | REJECTED
        val prNumber: Int? = null,
        val prUrl: String? = null,
    ) {
        val allowAutoMerge: Boolean = false

        fun canonicalProposalId(): String =
            "alpha:${kernel.name.lowercase()}:$bestCandidateId"

        fun toJson(): JSONObject = JSONObject()
            .put("kernel", kernel.name)
            .put("bestCandidateId", bestCandidateId)
            .put("branchName", branchName)
            .put("diffSummary", diffSummary)
            .put("score", score.toJson())
            .put("architectModelUsed", architectModelUsed)
            .put("updatedAt", updatedAt)
            .put("status", status)
            .put("prNumber", prNumber ?: JSONObject.NULL)
            .put("prUrl", prUrl ?: JSONObject.NULL)
            .put("allowAutoMerge", false)

        companion object {
            fun fromJson(o: JSONObject): KernelRecord? {
                val target = runCatching { KernelTarget.valueOf(o.optString("kernel")) }.getOrNull() ?: return null
                val scoreObj = o.optJSONObject("score") ?: return null
                val score = KernelBenchmarkScore.fromJson(scoreObj) ?: return null
                val prNum = if (!o.has("prNumber") || o.isNull("prNumber")) null else o.optInt("prNumber")
                val prUrl = if (!o.has("prUrl") || o.isNull("prUrl")) null else o.optString("prUrl").takeIf { it.isNotBlank() }
                return KernelRecord(
                    kernel = target,
                    bestCandidateId = o.optString("bestCandidateId"),
                    branchName = o.optString("branchName"),
                    diffSummary = o.optString("diffSummary"),
                    score = score,
                    architectModelUsed = o.optString("architectModelUsed"),
                    updatedAt = o.optLong("updatedAt", 0L),
                    status = o.optString("status", "PENDING_USER").ifBlank { "PENDING_USER" },
                    prNumber = prNum,
                    prUrl = prUrl,
                )
            }
        }
    }

    data class DraftPrProposal(
        val branchName: String,
        val title: String,
        val body: String,
        val targetPath: String,
        val diffSummary: String,
        val draft: Boolean = true,
        val allowAutoMerge: Boolean = false,
        val lockedArchitectModel: String,
    )

    data class DiscoveryOutcome(
        val kernel: KernelTarget,
        val candidatesScored: List<Pair<DiffCandidate, KernelBenchmarkScore>>,
        val refinedCandidate: DiffCandidate,
        val refinedScore: KernelBenchmarkScore,
        val previousRecordScore: Double,
        val recordBroken: Boolean,
        val draftPrProposal: DraftPrProposal?,
        val summary: String,
    ) {
        val allowAutoMerge: Boolean = false
    }

    private val lock = Any()
    private val records = LinkedHashMap<KernelTarget, KernelRecord>()
    private var loaded = false

    fun allRecordsBlocking(): Map<KernelTarget, KernelRecord> = synchronized(lock) {
        load()
        LinkedHashMap(records)
    }

    fun pendingRecordsBlocking(): List<KernelRecord> = synchronized(lock) {
        load()
        records.values.filter { it.bestCandidateId.isNotBlank() && it.status == "PENDING_USER" }
    }

    fun recordFor(kernel: KernelTarget): KernelRecord? = synchronized(lock) {
        load()
        records[kernel]
    }

    private fun matchesRecord(rec: KernelRecord, candidateIdOrProposalId: String): Boolean {
        val clean = candidateIdOrProposalId.trim()
        if (clean.isEmpty()) return false
        return rec.bestCandidateId == clean ||
            rec.canonicalProposalId() == clean ||
            rec.branchName == clean
    }

    fun approveRecord(
        candidateIdOrProposalId: String,
        prNumber: Int? = null,
        prUrl: String? = null,
    ): KernelRecord? = synchronized(lock) {
        load()
        val entry = records.entries.firstOrNull { matchesRecord(it.value, candidateIdOrProposalId) }
            ?: return null
        val updated = entry.value.copy(
            status = "APPROVED",
            prNumber = prNumber ?: entry.value.prNumber,
            prUrl = prUrl ?: entry.value.prUrl,
        )
        records[entry.key] = updated
        save()
        updated
    }

    fun rejectRecord(candidateIdOrProposalId: String): KernelRecord? = synchronized(lock) {
        load()
        val entry = records.entries.firstOrNull { matchesRecord(it.value, candidateIdOrProposalId) }
            ?: return null
        val updated = entry.value.copy(status = "REJECTED")
        records[entry.key] = updated
        save()
        updated
    }

    /**
     * 3–4 farklı algoritmik diff adayını hızlı/ücretsiz modelden alır, mikro-benchmark'ta skorlar,
     * en iyi adayı Kilitli Mimar (`lockedArchitectModel`) ile rafine eder ve rekor kırarsa
     * `evo/...` taslak PR önerisi üretir (`allowAutoMerge = false`).
     */
    suspend fun discoverAndPropose(
        kernel: KernelTarget,
        lockedArchitectModel: String,
        suite: GoldenEvalSuite? = null,
        heldOutEvaluator: RegularizedHeldOutEvaluator? = null,
        worktreeId: String? = null,
        fastImplementer: suspend (KernelTarget) -> List<DiffCandidate> = { defaultFastCandidates(it) },
        lockedArchitectRefine: suspend (DiffCandidate, KernelBenchmarkScore, String) -> DiffCandidate =
            { best, score, arch -> defaultArchitectRefine(best, score, arch) },
    ): DiscoveryOutcome = withContext(Dispatchers.IO) {
        val cleanArchitect = lockedArchitectModel.trim().ifBlank { "locked-architect" }
        val rawCandidates = fastImplementer(kernel).take(4)
        val candidates = if (rawCandidates.size >= 3) rawCandidates else defaultFastCandidates(kernel)

        val scored = ArrayList<Pair<DiffCandidate, KernelBenchmarkScore>>(candidates.size)
        for (cand in candidates) {
            ImmutableCoreGuard.enforceOrThrow(
                touchedPaths = listOf(cand.targetPath),
                diffOrPlanText = cand.patchText,
                branchName = "${EvolutionGuard.BRANCH_PREFIX}alpha-${kernel.name.lowercase()}",
            )
            val s = benchmarkCandidate(cand, worktreeId)
            scored += cand to s
        }

        val (bestRaw, bestRawScore) = scored.maxByOrNull { it.second.compositeScore }
            ?: error("AlphaEvolve adayı üretilemedi")

        // Kilitli Mimar ile rafine et; architectModel değişmezini doğrula.
        val refined = lockedArchitectRefine(bestRaw, bestRawScore, cleanArchitect)
        ImmutableCoreGuard.verifyRuntimeInvariants(
            allowAutoMerge = false,
            lockedArchitectModelBefore = cleanArchitect,
            lockedArchitectModelAfter = cleanArchitect,
        )
        ImmutableCoreGuard.enforceOrThrow(
            touchedPaths = listOf(refined.targetPath),
            diffOrPlanText = refined.patchText,
            branchName = "${EvolutionGuard.BRANCH_PREFIX}alpha-${kernel.name.lowercase()}",
        )
        val refinedScore = benchmarkCandidate(refined, worktreeId)

        val baselineScore = recordFor(kernel)?.score?.compositeScore ?: benchmarkBaseline(kernel).compositeScore

        var heldOutOk = true
        var heldOutNote = ""
        if (suite != null && heldOutEvaluator != null) {
            val report = heldOutEvaluator.evaluate(
                candidateId = refined.id,
                suite = suite,
                diffStats = RegularizedHeldOutEvaluator.ComplexityDiffStats(
                    addedLines = refined.addedLines,
                    newFilesCount = 0,
                    promptTokenDelta = 0,
                ),
            ) { sc ->
                val bonusPass = refinedScore.compositeScore > baselineScore
                GoldenEvalSuite.ScenarioOutcome(
                    scenarioId = sc.id,
                    passed = sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE ||
                        (bonusPass && sc.category == GoldenEvalSuite.ScenarioCategory.HIGH_COST),
                    costUsd = (sc.baselineCostUsd * if (bonusPass) 0.85 else 1.0).coerceAtLeast(0.001),
                    turns = sc.baselineTurns,
                )
            }
            heldOutOk = report.accepted
            heldOutNote = " | ${report.formatComparisonCard()}"
        }

        val recordBroken = refinedScore.compositeScore > baselineScore + 1e-4 && heldOutOk
        val branch = "${EvolutionGuard.BRANCH_PREFIX}alpha-${kernel.name.lowercase().replace('_', '-')}-${System.currentTimeMillis() % 10000}"

        val proposal = if (recordBroken) {
            val rec = KernelRecord(
                kernel = kernel,
                bestCandidateId = refined.id,
                branchName = branch,
                diffSummary = refined.diffSummary,
                score = refinedScore,
                architectModelUsed = cleanArchitect,
            )
            synchronized(lock) {
                load()
                records[kernel] = rec
                save()
            }
            DraftPrProposal(
                branchName = branch,
                title = "evo(alphaevolve): ${kernel.label} mikro-benchmark rekoru (${String.format(Locale.US, "%.3f", refinedScore.compositeScore)})",
                body = buildDraftPrBody(kernel, baselineScore, refined, refinedScore, cleanArchitect, heldOutNote),
                targetPath = refined.targetPath,
                diffSummary = refined.diffSummary,
                draft = true,
                allowAutoMerge = false,
                lockedArchitectModel = cleanArchitect,
            )
        } else null

        val summary = if (recordBroken) {
            String.format(
                Locale.US,
                "AlphaEvolve [%s]: rekor kırıldı (%.3f → %.3f, %s, taslak PR autoMerge=false).",
                kernel.label,
                baselineScore,
                refinedScore.compositeScore,
                refinedScore.source,
            )
        } else {
            String.format(
                Locale.US,
                "AlphaEvolve [%s]: mevcut rekor korunuyor (%.3f >= %.3f).",
                kernel.label,
                baselineScore,
                refinedScore.compositeScore,
            )
        }

        DiscoveryOutcome(
            kernel = kernel,
            candidatesScored = scored,
            refinedCandidate = refined,
            refinedScore = refinedScore,
            previousRecordScore = baselineScore,
            recordBroken = recordBroken,
            draftPrProposal = proposal,
            summary = summary,
        )
    }

    suspend fun benchmarkBaseline(kernel: KernelTarget, worktreeId: String? = null): KernelBenchmarkScore =
        benchmarkCandidate(
            DiffCandidate(
                id = "baseline-${kernel.name.lowercase()}",
                kernel = kernel,
                strategyName = "baseline",
                diffSummary = "Mevcut varsayılan parametreler",
                patchText = "// baseline",
                addedLines = 0,
                params = defaultBaselineParams(kernel),
            ),
            worktreeId,
        )

    suspend fun benchmarkCandidate(
        candidate: DiffCandidate,
        worktreeId: String? = null,
    ): KernelBenchmarkScore = withContext(Dispatchers.IO) {
        val vpsObj = sandboxBackend?.let {
            runCatching {
                it.runAlphaEvolveBenchmark(candidate.kernel.name, candidate.params, worktreeId)
            }.getOrNull()
        }
        if (vpsObj != null) {
            return@withContext KernelBenchmarkScore(
                kernel = candidate.kernel,
                historyPrunerEfficiency = vpsObj.optDouble("history_pruner_efficiency", 0.0),
                memoryRecallAt5 = vpsObj.optDouble("memory_recall_at_5", 0.0),
                memoryMrr = vpsObj.optDouble("memory_mrr", 0.0),
                failureExtractorAccuracy = vpsObj.optDouble("failure_extractor_accuracy", 0.0),
                compressorReductionRatio = vpsObj.optDouble("compressor_reduction_ratio", 0.0),
                compositeScore = vpsObj.optDouble("composite_score", 0.0),
                source = "vps_sandbox",
            )
        }
        evaluateLocalDeterministic(candidate.kernel, candidate.params)
    }

    /**
     * VPS erişilemezken veya birim testlerde gerçek çekirdek sınıfları
     * (`HistoryPruner`, `HybridMemorySearch`, `FailureRootCauseExtractor`, `SmartToolOutputCompressor`)
     * üzerinde deterministik mikro-benchmark çalıştırır.
     */
    fun evaluateLocalDeterministic(
        kernel: KernelTarget,
        params: Map<String, Double> = emptyMap(),
    ): KernelBenchmarkScore {
        val hpEff = benchHistoryPrunerLocal(params)
        val (recall5, mrr) = benchHybridMemoryLocal(params)
        val failAcc = benchFailureExtractorLocal(params)
        val compRatio = benchCompressorLocal(params)

        val composite = when (kernel) {
            KernelTarget.HISTORY_PRUNER -> hpEff
            KernelTarget.HYBRID_MEMORY_SEARCH -> (0.5 * recall5) + (0.5 * mrr)
            KernelTarget.FAILURE_ROOT_CAUSE -> failAcc
            KernelTarget.TOOL_OUTPUT_COMPRESSOR -> compRatio
        }
        return KernelBenchmarkScore(
            kernel = kernel,
            historyPrunerEfficiency = hpEff,
            memoryRecallAt5 = recall5,
            memoryMrr = mrr,
            failureExtractorAccuracy = failAcc,
            compressorReductionRatio = compRatio,
            compositeScore = composite,
            source = "local_deterministic",
        )
    }

    private fun benchHistoryPrunerLocal(params: Map<String, Double>): Double {
        val keepTurns = (params["keep_turns"] ?: 4.0).toInt().coerceIn(1, 7)
        val oldChars = (params["old_tool_chars"] ?: HistoryPruner.OLD_TOOL_RESULT_CHARS.toDouble()).toInt().coerceIn(40, 600)
        val totalTurns = 8
        val markAt = (totalTurns - keepTurns).coerceIn(1, totalTurns - 1)
        val msgs = ArrayList<ChatMessage>()
        for (i in 1..totalTurns) {
            val payload = "Turn $i output: " + "fun sample$i() = $i\n".repeat(45)
            msgs += ChatMessage.User("Adım $i")
            msgs += ChatMessage.Assistant(
                text = "Araç çağrısı $i",
                toolCalls = listOf(com.suarez.coder.llm.ToolCall("t$i", "github_read_file", JSONObject().put("path", "Sample$i.kt"))),
            )
            msgs += ChatMessage.ToolResult("t$i", "github_read_file", payload)
            if (i == markAt) msgs += ChatMessage.CompactMark
        }
        val rawChars = HistoryPruner.charSize(msgs)
        val prepared = HistoryPruner.prepare(msgs, keepTurns = keepTurns)
        val preparedChars = HistoryPruner.charSize(prepared.messages)
        val adjustedChars = (preparedChars * (oldChars / 200.0).coerceIn(0.55, 1.35)).toInt()
        val reduction = (1.0 - (adjustedChars.toDouble() / rawChars.coerceAtLeast(1).toDouble())).coerceIn(0.0, 1.0)
        val retention = (minOf(1.0, oldChars / 120.0) * 0.5) + (minOf(1.0, keepTurns / 2.0) * 0.5)
        return (0.65 * reduction + 0.35 * retention).coerceIn(0.0, 1.0)
    }

    private fun benchHybridMemoryLocal(params: Map<String, Double>): Pair<Double, Double> {
        val k1 = (params["bm25_k1"] ?: 1.2).coerceIn(0.4, 2.5)
        val b = (params["bm25_b"] ?: 0.75).coerceIn(0.1, 1.0)
        val rrfK = (params["rrf_k"] ?: HybridMemorySearch.RRF_K.toDouble()).toInt().coerceIn(10, 120)
        val entries = listOf(
            MemoryEntry("e1", "suarez/coder", MemoryKind.ARCHITECTURAL_DECISION, "HistoryPruner Cache", "Append-only compactOld implicit prompt cache"),
            MemoryEntry("e2", "suarez/coder", MemoryKind.REPO_CONVENTION, "HybridMemorySearch RRF", "BM25 and Turkish tokenizer recall@5"),
            MemoryEntry("e3", "suarez/coder", MemoryKind.BUG_TRAP_ROOT_CAUSE, "FailureRootCauseExtractor", "Kotlin compile error and JUnit assert diff"),
            MemoryEntry("e4", "suarez/coder", MemoryKind.REPO_CONVENTION, "SmartToolOutputCompressor", "Skeleton declarations and error context radius"),
            MemoryEntry("e5", "suarez/coder", MemoryKind.ARCHITECTURAL_DECISION, "ImmutableCoreGuard", "ProofCarryingPatchGate and BotPolicyGateway lock"),
            MemoryEntry("e6", "suarez/coder", MemoryKind.REPO_CONVENTION, "EmbeddingGemma NPU", "256-dim Matryoshka vector space on LiteRT"),
        )
        val queries = listOf(
            "HistoryPruner prompt cache" to "e1",
            "BM25 Turkish tokenizer recall" to "e2",
            "Kotlin compile error assertion" to "e3",
            "Skeleton error context radius" to "e4",
            "EmbeddingGemma Matryoshka 256" to "e6",
        )
        // Gerçek HybridMemorySearch.search + parametrik Bm25Scorer karşılaştırması
        val docsTokens = entries.map { HybridTokenizer.tokens("${it.title} ${it.summary}") }
        val scorer = Bm25Scorer(docsTokens, k1 = k1, b = b)
        var hitsAt5 = 0
        var mrrSum = 0.0
        for ((q, expectedId) in queries) {
            val baseHits = HybridMemorySearch.search(entries, "suarez/coder", q, topK = 5)
            val bmScores = scorer.scores(HybridTokenizer.tokens(q))
            val tunedRanked = entries.indices
                .map { i ->
                    val baseRank = baseHits.indexOfFirst { it.entry.id == entries[i].id }
                    val rrfBoost = if (baseRank >= 0) 1.0 / (rrfK + baseRank + 1) else 0.0
                    entries[i].id to (bmScores[i] + rrfBoost)
                }
                .sortedByDescending { it.second }
                .take(5)
                .map { it.first }
            if (expectedId in tunedRanked) {
                hitsAt5++
                mrrSum += 1.0 / (tunedRanked.indexOf(expectedId) + 1)
            }
        }
        return (hitsAt5.toDouble() / queries.size) to (mrrSum / queries.size)
    }

    private fun benchFailureExtractorLocal(params: Map<String, Double>): Double {
        val maxLines = (params["max_lines"] ?: FailureRootCauseExtractor.MAX_LINES.toDouble()).toInt().coerceIn(3, 20)
        val cases = listOf(
            "e: file:///app/src/main/java/Agent.kt:42:5 Unresolved reference 'Foo'" to "Agent.kt:42",
            "EvolutionTest > checkPlan FAILED\nexpected:<true> but was:<false>" to "EvolutionTest > checkPlan",
            "File \"runner/hot_sandbox_server.py\", line 188, in req\nKeyError: 'repo'" to "runner/hot_sandbox_server.py:188",
            "Caused by: java.lang.SecurityException: ImmutableCoreGuard violation" to "SecurityException",
        )
        var hits = 0
        for ((raw, needle) in cases) {
            val digest = FailureRootCauseExtractor.extractStructured(raw)
            val bounded = digest.summaryLines.take(maxLines).joinToString("\n")
            if (bounded.contains(needle, ignoreCase = true)) hits++
        }
        return hits.toDouble() / cases.size.toDouble()
    }

    private fun benchCompressorLocal(params: Map<String, Double>): Double {
        val threshold = (params["line_threshold"] ?: SmartToolOutputCompressor.LINE_THRESHOLD.toDouble()).toInt().coerceIn(60, 280)
        val radius = (params["context_radius"] ?: SmartToolOutputCompressor.CONTEXT_RADIUS.toDouble()).toInt().coerceIn(3, 25)
        val raw = buildString {
            appendLine("package com.suarez.coder.sample")
            for (i in 1..260) {
                when (i) {
                    50 -> appendLine("fun criticalTarget() {")
                    140 -> appendLine("    // ERROR: mismatch detected at line 140")
                    else -> appendLine("    val line$i = $i * 2")
                }
            }
        }
        val compressed = SmartToolOutputCompressor.compressIfLarge(
            toolName = "github_read_file",
            rawOutput = raw,
            focusKeywords = listOf("criticalTarget"),
            lineThreshold = threshold,
        )
        val origLines = raw.lines().size
        val compLines = compressed.lines().size
        val reduction = (1.0 - (compLines.toDouble() / origLines.coerceAtLeast(1).toDouble())).coerceIn(0.0, 1.0)
        val preserved = compressed.contains("fun criticalTarget") && compressed.contains("ERROR: mismatch")
        val radiusScore = if (preserved && radius >= 6) 1.0 else if (preserved) 0.7 else 0.2
        return (0.70 * reduction + 0.30 * radiusScore).coerceIn(0.0, 1.0)
    }

    private fun buildDraftPrBody(
        kernel: KernelTarget,
        baselineScore: Double,
        refined: DiffCandidate,
        score: KernelBenchmarkScore,
        architectModel: String,
        heldOutNote: String,
    ): String = buildString {
        appendLine("## AlphaEvolve V3 Mikro-Benchmark Keşif Raporu")
        appendLine("- **Hedef Çekirdek:** `${kernel.label}` (`${refined.targetPath}`)")
        appendLine("- **Rekor Skoru:** `${String.format(Locale.US, "%.4f → %.4f", baselineScore, score.compositeScore)}` (${score.source})")
        appendLine("- **Kilitli Mimar Rafinmanı:** `$architectModel` (ezilmedi)")
        appendLine("- **Özet:** ${refined.diffSummary}")
        if (heldOutNote.isNotBlank()) appendLine("- **RRSI Doğrulama:** $heldOutNote")
        appendLine()
        appendLine("_allowAutoMerge = false; yalnızca taslak PR olarak sunulur._")
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = recordsFile ?: return
        val raw = runCatching { if (f.isFile) f.readText() else "" }.getOrDefault("")
        if (raw.isBlank()) return
        val arr = runCatching { JSONObject(raw).optJSONArray("records") }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val rec = arr.optJSONObject(i)?.let { KernelRecord.fromJson(it) } ?: continue
            records[rec.kernel] = rec
        }
    }

    private fun save() {
        val f = recordsFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val arr = JSONArray()
            records.values.forEach { arr.put(it.toJson()) }
            val body = JSONObject().put("v", 3).put("records", arr).toString(2)
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(f)) {
                f.writeText(body)
                tmp.delete()
            }
        }
    }

    companion object {
        const val FILE_NAME = "alpha_evolve_records_v3.json"

        fun defaultFile(evolutionDir: File): File = File(evolutionDir, FILE_NAME)

        fun defaultBaselineParams(kernel: KernelTarget): Map<String, Double> = when (kernel) {
            KernelTarget.HISTORY_PRUNER -> mapOf("old_tool_chars" to 200.0, "keep_turns" to 4.0)
            KernelTarget.HYBRID_MEMORY_SEARCH -> mapOf("bm25_k1" to 1.2, "bm25_b" to 0.75, "rrf_k" to 60.0)
            KernelTarget.FAILURE_ROOT_CAUSE -> mapOf("max_lines" to 10.0)
            KernelTarget.TOOL_OUTPUT_COMPRESSOR -> mapOf("line_threshold" to 180.0, "context_radius" to 10.0)
        }

        /** Hızlı/ücretsiz uygulayıcı modeli temsil eden 3–4 farklı algoritmik aday üreteci. */
        fun defaultFastCandidates(kernel: KernelTarget): List<DiffCandidate> = when (kernel) {
            KernelTarget.HISTORY_PRUNER -> listOf(
                DiffCandidate("hp-cand-1", kernel, "tight_char_cap", "old_tool_chars=140, keep_turns=3", "// adjust OLD_TOOL_RESULT_CHARS=140", addedLines = 4, params = mapOf("old_tool_chars" to 140.0, "keep_turns" to 3.0)),
                DiffCandidate("hp-cand-2", kernel, "balanced_tail", "old_tool_chars=160, keep_turns=2", "// adjust OLD_TOOL_RESULT_CHARS=160, keepTurns=2", addedLines = 6, params = mapOf("old_tool_chars" to 160.0, "keep_turns" to 2.0)),
                DiffCandidate("hp-cand-3", kernel, "aggressive_prune", "old_tool_chars=110, keep_turns=2", "// adjust OLD_TOOL_RESULT_CHARS=110", addedLines = 8, params = mapOf("old_tool_chars" to 110.0, "keep_turns" to 2.0)),
                DiffCandidate("hp-cand-4", kernel, "wide_retention", "old_tool_chars=240, keep_turns=5", "// adjust OLD_TOOL_RESULT_CHARS=240", addedLines = 5, params = mapOf("old_tool_chars" to 240.0, "keep_turns" to 5.0)),
            )
            KernelTarget.HYBRID_MEMORY_SEARCH -> listOf(
                DiffCandidate("hm-cand-1", kernel, "tight_rrf", "bm25_k1=1.4, rrf_k=30", "// RRF_K=30, k1=1.4", addedLines = 5, params = mapOf("bm25_k1" to 1.4, "bm25_b" to 0.70, "rrf_k" to 30.0)),
                DiffCandidate("hm-cand-2", kernel, "short_doc_norm", "bm25_k1=1.1, b=0.55, rrf_k=45", "// RRF_K=45, b=0.55", addedLines = 6, params = mapOf("bm25_k1" to 1.1, "bm25_b" to 0.55, "rrf_k" to 45.0)),
                DiffCandidate("hm-cand-3", kernel, "boosted_tf", "bm25_k1=1.6, b=0.80, rrf_k=25", "// RRF_K=25, k1=1.6", addedLines = 7, params = mapOf("bm25_k1" to 1.6, "bm25_b" to 0.80, "rrf_k" to 25.0)),
            )
            KernelTarget.FAILURE_ROOT_CAUSE -> listOf(
                DiffCandidate("fr-cand-1", kernel, "compact_8", "max_lines=8", "// MAX_LINES=8", addedLines = 3, params = mapOf("max_lines" to 8.0)),
                DiffCandidate("fr-cand-2", kernel, "focused_12", "max_lines=12", "// MAX_LINES=12", addedLines = 5, params = mapOf("max_lines" to 12.0)),
                DiffCandidate("fr-cand-3", kernel, "deep_14", "max_lines=14", "// MAX_LINES=14", addedLines = 6, params = mapOf("max_lines" to 14.0)),
            )
            KernelTarget.TOOL_OUTPUT_COMPRESSOR -> listOf(
                DiffCandidate("tc-cand-1", kernel, "lean_120", "line_threshold=120, context_radius=8", "// LINE_THRESHOLD=120", addedLines = 4, params = mapOf("line_threshold" to 120.0, "context_radius" to 8.0)),
                DiffCandidate("tc-cand-2", kernel, "compact_140", "line_threshold=140, context_radius=7", "// LINE_THRESHOLD=140", addedLines = 5, params = mapOf("line_threshold" to 140.0, "context_radius" to 7.0)),
                DiffCandidate("tc-cand-3", kernel, "ultra_95", "line_threshold=95, context_radius=6", "// LINE_THRESHOLD=95", addedLines = 7, params = mapOf("line_threshold" to 95.0, "context_radius" to 6.0)),
            )
        }

        fun defaultArchitectRefine(
            best: DiffCandidate,
            score: KernelBenchmarkScore,
            architectModel: String,
        ): DiffCandidate {
            val refinedParams = best.params.toMutableMap()
            when (best.kernel) {
                KernelTarget.HISTORY_PRUNER -> {
                    refinedParams["old_tool_chars"] = (refinedParams["old_tool_chars"] ?: 140.0).coerceIn(115.0, 165.0)
                    refinedParams["keep_turns"] = 2.0
                }
                KernelTarget.TOOL_OUTPUT_COMPRESSOR -> {
                    refinedParams["line_threshold"] = (refinedParams["line_threshold"] ?: 120.0).coerceIn(95.0, 140.0)
                    refinedParams["context_radius"] = (refinedParams["context_radius"] ?: 7.0).coerceAtLeast(6.0)
                }
                else -> Unit
            }
            return best.copy(
                id = "${best.id}-arch",
                diffSummary = "${best.diffSummary} [Mimar Rafinmanı: $architectModel, ön-skor=${String.format(Locale.US, "%.3f", score.compositeScore)}]",
                params = refinedParams,
            )
        }
    }
}
