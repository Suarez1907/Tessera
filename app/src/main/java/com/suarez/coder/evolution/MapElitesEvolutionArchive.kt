package com.suarez.coder.evolution

import com.suarez.coder.mesh.ConfidenceGatedRouter
import com.suarez.coder.mesh.SmartToolOutputCompressor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * 3. MAP-Elites Çeşitlilik Arşivi ve Çaprazlama Evrimi (`MapElitesEvolutionArchive`).
 *
 * Tekil en-iyi aday yerine 2 boyutlu **MAP-Elites Izgarası** (4 x 3 = 12 niş hücresi):
 *  - Eksen 1 ([TaskType]): `UI_VISION`, `BUGFIX`, `REFACTOR`, `ARCHITECTURE`
 *  - Eksen 2 ([CostSpeedProfile]): `ULTRA_CHEAP`, `BALANCED`, `HIGH_PRECISION`
 *
 * Her hücre kendi şampiyon harness yapılandırmasını (ek repo kuralları, risk eşikleri,
 * sıkıştırma oranları, araç sırası) ve `ParetoEvolutionGate` skorunu tutar.
 * Gece Evrim turu farklı hücrelerdeki iki şampiyonun güçlü parametrelerini çaprazlayıp
 * izole `evo/...` worktree'sinde test eder; yalnızca hedef hücrenin rekorunu kırarsa arşive yazar.
 *
 * Kırmızı çizgi: kilitli `architectModel` asla değiştirilmez ve `allowAutoMerge` her zaman `false` kalır.
 */
class MapElitesEvolutionArchive(
    private val archiveFile: File? = null,
) {
    enum class TaskType { UI_VISION, BUGFIX, REFACTOR, ARCHITECTURE }
    enum class CostSpeedProfile { ULTRA_CHEAP, BALANCED, HIGH_PRECISION }

    data class CellKey(
        val taskType: TaskType,
        val profile: CostSpeedProfile,
    ) {
        fun id(): String = "${taskType.name}|${profile.name}"
        fun slug(): String = "${taskType.name.lowercase()}-${profile.name.lowercase()}".replace('_', '-')

        companion object {
            fun fromId(raw: String): CellKey? {
                val parts = raw.split('|')
                if (parts.size != 2) return null
                val t = runCatching { TaskType.valueOf(parts[0]) }.getOrNull() ?: return null
                val p = runCatching { CostSpeedProfile.valueOf(parts[1]) }.getOrNull() ?: return null
                return CellKey(t, p)
            }
        }
    }

    data class HarnessConfig(
        val extraRepoRules: List<String> = emptyList(),
        val riskThresholds: ConfidenceGatedRouter.RiskThresholds = ConfidenceGatedRouter.RiskThresholds(),
        val compressionRatio: Double = 0.65,
        val compressionLineThreshold: Int = SmartToolOutputCompressor.LINE_THRESHOLD,
        val toolOrder: List<String> = DEFAULT_TOOL_ORDER,
    ) {
        fun sanitized(): HarnessConfig = copy(
            extraRepoRules = extraRepoRules.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(6),
            riskThresholds = riskThresholds.clamped(),
            compressionRatio = compressionRatio.coerceIn(0.35, 0.95),
            compressionLineThreshold = compressionLineThreshold.coerceIn(
                SmartToolOutputCompressor.MIN_LINE_THRESHOLD,
                SmartToolOutputCompressor.MAX_LINE_THRESHOLD,
            ),
            toolOrder = toolOrder.map { it.trim() }.filter { it.isNotBlank() }.distinct().ifEmpty { DEFAULT_TOOL_ORDER },
        )

        fun toJson(): JSONObject = JSONObject()
            .put("extraRepoRules", JSONArray(extraRepoRules))
            .put("fastCheapMax", riskThresholds.fastCheapMax)
            .put("microConsultMax", riskThresholds.microConsultMax)
            .put("compressionRatio", compressionRatio)
            .put("compressionLineThreshold", compressionLineThreshold)
            .put("toolOrder", JSONArray(toolOrder))

        companion object {
            val DEFAULT_TOOL_ORDER = listOf("github_search_code", "github_read_file", "replace_lines", "quick_check")

            fun fromJson(o: JSONObject): HarnessConfig {
                fun strList(k: String): List<String> {
                    val a = o.optJSONArray(k) ?: return emptyList()
                    return (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } }
                }
                return HarnessConfig(
                    extraRepoRules = strList("extraRepoRules"),
                    riskThresholds = ConfidenceGatedRouter.RiskThresholds(
                        fastCheapMax = o.optInt("fastCheapMax", ConfidenceGatedRouter.DEFAULT_FAST_CHEAP_MAX),
                        microConsultMax = o.optInt("microConsultMax", ConfidenceGatedRouter.DEFAULT_MICRO_CONSULT_MAX),
                    ).clamped(),
                    compressionRatio = o.optDouble("compressionRatio", 0.65),
                    compressionLineThreshold = o.optInt("compressionLineThreshold", SmartToolOutputCompressor.LINE_THRESHOLD),
                    toolOrder = strList("toolOrder").ifEmpty { DEFAULT_TOOL_ORDER },
                ).sanitized()
            }
        }
    }

    data class CellChampion(
        val cell: CellKey,
        val candidateId: String,
        val branchName: String,
        val config: HarnessConfig,
        val metrics: ParetoEvolutionGate.EvalMetrics,
        val updatedAt: Long = System.currentTimeMillis(),
    ) {
        val allowAutoMerge: Boolean = false
        val score: Double get() = metrics.compositeScore

        fun toJson(): JSONObject = JSONObject()
            .put("cell", cell.id())
            .put("candidateId", candidateId)
            .put("branchName", branchName)
            .put("config", config.toJson())
            .put("metrics", metrics.toJson())
            .put("updatedAt", updatedAt)
            .put("allowAutoMerge", false)

        companion object {
            fun fromJson(o: JSONObject): CellChampion? {
                val key = CellKey.fromId(o.optString("cell")) ?: return null
                val cfg = o.optJSONObject("config")?.let { HarnessConfig.fromJson(it) } ?: HarnessConfig()
                val metrics = o.optJSONObject("metrics")?.let { ParetoEvolutionGate.EvalMetrics.fromJson(it) }
                    ?: return null
                return CellChampion(
                    cell = key,
                    candidateId = o.optString("candidateId", "champ-${key.slug()}"),
                    branchName = o.optString("branchName", "${EvolutionGuard.BRANCH_PREFIX}map-${key.slug()}"),
                    config = cfg,
                    metrics = metrics,
                    updatedAt = o.optLong("updatedAt", 0L),
                )
            }
        }
    }

    data class OccupancyStats(
        val filledCells: Int,
        val totalCells: Int = TOTAL_CELLS,
        val bestScore: Double = 0.0,
    ) {
        val occupancyRate: Double get() = filledCells.toDouble() / totalCells.toDouble()
        val occupancyPercent: Int get() = ((occupancyRate * 100.0).toInt()).coerceIn(0, 100)
    }

    data class CrossoverOutcome(
        val attempted: Boolean,
        val promoted: Boolean,
        val targetCell: CellKey?,
        val parentCells: Pair<CellKey, CellKey>?,
        val evaluation: ParetoEvolutionGate.CandidateEvaluation?,
        val summary: String,
    ) {
        val allowAutoMerge: Boolean = false
    }

    private val lock = Any()
    private val grid = LinkedHashMap<CellKey, CellChampion>()
    private var loaded = false

    fun championFor(key: CellKey): CellChampion? = synchronized(lock) {
        load()
        grid[key]
    }

    fun allChampions(): Map<CellKey, CellChampion> = synchronized(lock) {
        load()
        LinkedHashMap(grid)
    }

    fun occupancyStats(): OccupancyStats = synchronized(lock) {
        load()
        OccupancyStats(
            filledCells = grid.size,
            totalCells = TOTAL_CELLS,
            bestScore = grid.values.maxOfOrNull { it.score } ?: 0.0,
        )
    }

    /**
     * Yalnızca hedef hücre boşsa veya aday `passAt1Rate` düşürmeden hedef hücrenin `ParetoEvolutionGate`
     * bileşik skorunu (`compositeScore`) kırarsa arşive yazar.
     */
    @Synchronized
    fun tryPromote(champion: CellChampion): Boolean {
        load()
        val existing = grid[champion.cell]
        val safeBranch = if (champion.branchName.startsWith(EvolutionGuard.BRANCH_PREFIX)) {
            champion.branchName
        } else {
            EvolutionGuard.BRANCH_PREFIX + champion.branchName.trimStart('/')
        }
        val cleanChamp = champion.copy(
            branchName = safeBranch,
            config = champion.config.sanitized(),
        )
        if (existing == null) {
            grid[cleanChamp.cell] = cleanChamp
            save()
            return true
        }
        val nonRegressive = cleanChamp.metrics.passAt1Rate + 1e-6 >= existing.metrics.passAt1Rate
        val beatsScore = cleanChamp.metrics.compositeScore > existing.metrics.compositeScore + 1e-4
        if (nonRegressive && beatsScore) {
            grid[cleanChamp.cell] = cleanChamp
            save()
            return true
        }
        return false
    }

    /**
     * İki farklı hücre şampiyonunun güçlü parametrelerini çaprazlar:
     * - Yüksek `passAt1Rate` ebeveyninden kurallar & risk eşikleri,
     * - Düşük maliyetli / hızlı ebeveyninden sıkıştırma oranı & araç sırası,
     * - Hedef profile göre hafif deterministik ayarlama.
     */
    fun crossover(
        parentA: CellChampion,
        parentB: CellChampion,
        targetCell: CellKey = parentA.cell,
    ): HarnessConfig {
        val accuracyLeader = if (parentA.metrics.passAt1Rate >= parentB.metrics.passAt1Rate) parentA else parentB
        val costLeader = if (parentA.metrics.avgCostToGreenUsd <= parentB.metrics.avgCostToGreenUsd) parentA else parentB

        val mergedRules = (accuracyLeader.config.extraRepoRules + costLeader.config.extraRepoRules)
            .distinct()
            .take(6)

        val blendedFast = ((accuracyLeader.config.riskThresholds.fastCheapMax + costLeader.config.riskThresholds.fastCheapMax) / 2)
            .let { base ->
                when (targetCell.profile) {
                    CostSpeedProfile.ULTRA_CHEAP -> base + 4
                    CostSpeedProfile.BALANCED -> base
                    CostSpeedProfile.HIGH_PRECISION -> base - 6
                }
            }
        val blendedMicro = ((accuracyLeader.config.riskThresholds.microConsultMax + costLeader.config.riskThresholds.microConsultMax) / 2)
            .let { base ->
                when (targetCell.profile) {
                    CostSpeedProfile.ULTRA_CHEAP -> base + 4
                    CostSpeedProfile.BALANCED -> base
                    CostSpeedProfile.HIGH_PRECISION -> base - 5
                }
            }
        val blendedCompression = ((accuracyLeader.config.compressionRatio + costLeader.config.compressionRatio) / 2.0)
            .let { base ->
                when (targetCell.profile) {
                    CostSpeedProfile.ULTRA_CHEAP -> base - 0.08
                    CostSpeedProfile.BALANCED -> base
                    CostSpeedProfile.HIGH_PRECISION -> base + 0.08
                }
            }
        val blendedLineThreshold = ((accuracyLeader.config.compressionLineThreshold + costLeader.config.compressionLineThreshold) / 2)
            .let { base ->
                when (targetCell.profile) {
                    CostSpeedProfile.ULTRA_CHEAP -> base - 20
                    CostSpeedProfile.BALANCED -> base
                    CostSpeedProfile.HIGH_PRECISION -> base + 20
                }
            }

        return HarnessConfig(
            extraRepoRules = mergedRules,
            riskThresholds = ConfidenceGatedRouter.RiskThresholds(blendedFast, blendedMicro).clamped(),
            compressionRatio = blendedCompression,
            compressionLineThreshold = blendedLineThreshold,
            toolOrder = costLeader.config.toolOrder,
        ).sanitized()
    }

    /**
     * Gece Evrim turu: farklı hücrelerdeki iki şampiyonun güçlü parametrelerini çaprazlayıp
     * izole `evo/...` worktree'sinde test eder; yalnızca hedef hücrenin rekorunu kırarsa arşive yazar.
     */
    suspend fun runNightlyCrossover(
        repo: String,
        suite: GoldenEvalSuite,
        gate: ParetoEvolutionGate,
        targetCellOverride: CellKey? = null,
        evaluator: (suspend (HarnessConfig, CellKey, GoldenEvalSuite.GoldenScenario) -> GoldenEvalSuite.ScenarioOutcome)? = null,
    ): CrossoverOutcome = withContext(Dispatchers.IO) {
        ensureSeededDefaults(suite)
        val populated = allChampions().values.sortedByDescending { it.score }
        if (populated.size < 2) {
            return@withContext CrossoverOutcome(
                attempted = false,
                promoted = false,
                targetCell = null,
                parentCells = null,
                evaluation = null,
                summary = "Çaprazlama için en az 2 dolu hücre gerekli.",
            )
        }
        val parentA = populated[0]
        val parentB = populated[1]
        val targetCell = targetCellOverride ?: nextTargetCell(populated.map { it.cell }.toSet(), parentA.cell)
        val childConfig = crossover(parentA, parentB, targetCell)
        val existingRecord = championFor(targetCell)

        val baseline = existingRecord?.metrics ?: suite.evaluate { sc ->
            GoldenEvalSuite.ScenarioOutcome(
                scenarioId = sc.id,
                passed = sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE,
                costUsd = sc.baselineCostUsd,
                turns = sc.baselineTurns,
            )
        }

        val branch = "${EvolutionGuard.BRANCH_PREFIX}map-xover-${targetCell.slug()}-${System.currentTimeMillis() % 10000}"
        val candId = "mapx-${targetCell.slug()}-${System.currentTimeMillis() % 100000}"
        val eval = gate.evaluateCandidate(
            candidateId = candId,
            repo = repo.ifBlank { EvolutionGuard.SELF_REPO },
            branchName = branch,
            title = "MAP-Elites Çaprazlama (${parentA.cell.slug()} × ${parentB.cell.slug()} → ${targetCell.slug()})",
            suite = suite,
            baselineMetrics = baseline,
            diffSummary = "Kurallar=${childConfig.extraRepoRules.size}, fastCheap<=${childConfig.riskThresholds.fastCheapMax}, sıkıştırma=${"%.2f".format(Locale.US, childConfig.compressionRatio)}",
        ) { _, sc ->
            if (evaluator != null) {
                evaluator(childConfig, targetCell, sc)
            } else {
                defaultCrossoverSimulation(childConfig, targetCell, sc)
            }
        }

        val promoted = if (eval.verdict == ParetoEvolutionGate.Verdict.WINNER) {
            tryPromote(
                CellChampion(
                    cell = targetCell,
                    candidateId = candId,
                    branchName = eval.branchName,
                    config = childConfig,
                    metrics = eval.candidate,
                ),
            )
        } else false

        val summary = if (promoted) {
            "MAP-Elites [${targetCell.id()}]: yeni rekor (${"%.1f".format(Locale.US, eval.candidate.compositeScore)} > ${"%.1f".format(Locale.US, baseline.compositeScore)}, taslak autoMerge=false)."
        } else {
            "MAP-Elites [${targetCell.id()}]: hedef hücre rekoru kırılamadı (${eval.verdict.label})."
        }

        CrossoverOutcome(
            attempted = true,
            promoted = promoted,
            targetCell = targetCell,
            parentCells = parentA.cell to parentB.cell,
            evaluation = eval,
            summary = summary,
        )
    }

    private fun ensureSeededDefaults(suite: GoldenEvalSuite) {
        val current = allChampions()
        if (current.size >= 2) return
        val scenarios = suite.listBlocking()
        val corePassRate = if (scenarios.isEmpty()) 0.75 else {
            (scenarios.count { it.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE }.toDouble() / scenarios.size.toDouble())
                .coerceIn(0.4, 0.95)
        }
        if (CellKey(TaskType.BUGFIX, CostSpeedProfile.ULTRA_CHEAP) !in current) {
            tryPromote(
                CellChampion(
                    cell = CellKey(TaskType.BUGFIX, CostSpeedProfile.ULTRA_CHEAP),
                    candidateId = "seed-bugfix-cheap",
                    branchName = "${EvolutionGuard.BRANCH_PREFIX}seed-bugfix-cheap",
                    config = HarnessConfig(
                        extraRepoRules = listOf("Önce QuickCheck ile tekil dosya doğrula"),
                        riskThresholds = ConfidenceGatedRouter.RiskThresholds(38, 72),
                        compressionRatio = 0.55,
                        compressionLineThreshold = 140,
                    ),
                    metrics = ParetoEvolutionGate.EvalMetrics(corePassRate, 0.015, 2.2, 1, scenarios.size.coerceAtLeast(1)),
                ),
            )
        }
        if (CellKey(TaskType.ARCHITECTURE, CostSpeedProfile.HIGH_PRECISION) !in current) {
            tryPromote(
                CellChampion(
                    cell = CellKey(TaskType.ARCHITECTURE, CostSpeedProfile.HIGH_PRECISION),
                    candidateId = "seed-arch-precision",
                    branchName = "${EvolutionGuard.BRANCH_PREFIX}seed-arch-precision",
                    config = HarnessConfig(
                        extraRepoRules = listOf("Değişiklik öncesi 1-hop çağrı grafiğini doğrula"),
                        riskThresholds = ConfidenceGatedRouter.RiskThresholds(28, 62),
                        compressionRatio = 0.78,
                        compressionLineThreshold = 200,
                    ),
                    metrics = ParetoEvolutionGate.EvalMetrics((corePassRate + 0.1).coerceAtMost(0.95), 0.045, 2.8, 2, scenarios.size.coerceAtLeast(2)),
                ),
            )
        }
    }

    private fun nextTargetCell(populated: Set<CellKey>, fallback: CellKey): CellKey {
        for (t in TaskType.entries) {
            for (p in CostSpeedProfile.entries) {
                val key = CellKey(t, p)
                if (key !in populated) return key
            }
        }
        return fallback
    }

    private fun defaultCrossoverSimulation(
        cfg: HarnessConfig,
        targetCell: CellKey,
        sc: GoldenEvalSuite.GoldenScenario,
    ): GoldenEvalSuite.ScenarioOutcome {
        val costFactor = cfg.compressionRatio.coerceIn(0.4, 0.9)
        val improvesPass = cfg.extraRepoRules.isNotEmpty() &&
            (sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE ||
                (targetCell.profile != CostSpeedProfile.ULTRA_CHEAP && sc.category == GoldenEvalSuite.ScenarioCategory.HIGH_COST))
        return GoldenEvalSuite.ScenarioOutcome(
            scenarioId = sc.id,
            passed = improvesPass || sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE,
            costUsd = (sc.baselineCostUsd * costFactor).coerceAtLeast(0.001),
            turns = (sc.baselineTurns - 1).coerceAtLeast(1),
        )
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = archiveFile ?: return
        val raw = runCatching { if (f.isFile) f.readText() else "" }.getOrDefault("")
        if (raw.isBlank()) return
        val arr = runCatching { JSONObject(raw).optJSONArray("champions") }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val champ = arr.optJSONObject(i)?.let { CellChampion.fromJson(it) } ?: continue
            grid[champ.cell] = champ
        }
    }

    private fun save() {
        val f = archiveFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val arr = JSONArray()
            grid.values.forEach { arr.put(it.toJson()) }
            val body = JSONObject().put("v", 2).put("champions", arr).toString(2)
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(f)) {
                f.writeText(body)
                tmp.delete()
            }
        }
    }

    companion object {
        const val TOTAL_CELLS = 4 * 3
        const val FILE_NAME = "map_elites_archive_v2.json"

        fun defaultFile(evolutionDir: File): File = File(evolutionDir, FILE_NAME)
    }
}
