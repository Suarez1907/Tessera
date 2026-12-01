package com.suarez.coder.evolution

import com.suarez.coder.mesh.DeterministicTrajectoryRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Gerçek ölçüm çubuğu: `DeterministicTrajectoryRecorder` içinden geçmişte hata almış,
 * görsel regresyon vermiş veya yüksek maliyetli görevleri anonimleştirerek otomatik büyüyen
 * kıyaslama havuzu (`GoldenEvalSuite`) oluşturur.
 */
class GoldenEvalSuite(private val suiteFile: File?) {

    enum class ScenarioCategory { FAILURE, VISUAL_REGRESSION, HIGH_COST, CORE_FIXTURE }
    enum class DifficultyLevel(val level: Int) { L1(1), L2(2), L3(3) }

    data class GoldenScenario(
        val id: String,
        val category: ScenarioCategory,
        val anonymizedSummary: String,
        val errorSignature: String,
        val component: String = "router_access",
        val payloadJson: String = "",
        val baselineCostUsd: Double = 0.02,
        val baselineTurns: Int = 3,
        val createdAt: Long = System.currentTimeMillis(),
        val difficulty: DifficultyLevel = DifficultyLevel.L1,
        val readOnly: Boolean = true,
        val synthetic: Boolean = false,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("category", category.name)
            .put("anonymizedSummary", anonymizedSummary)
            .put("errorSignature", errorSignature)
            .put("component", component)
            .put("payloadJson", payloadJson)
            .put("baselineCostUsd", baselineCostUsd)
            .put("baselineTurns", baselineTurns)
            .put("createdAt", createdAt)
            .put("difficulty", difficulty.name)
            .put("readOnly", readOnly)
            .put("synthetic", synthetic)

        companion object {
            fun fromJson(o: JSONObject): GoldenScenario? {
                val id = o.optString("id").trim()
                if (id.isBlank()) return null
                val cat = runCatching { ScenarioCategory.valueOf(o.optString("category")) }
                    .getOrDefault(ScenarioCategory.FAILURE)
                val diff = runCatching { DifficultyLevel.valueOf(o.optString("difficulty")) }
                    .getOrDefault(DifficultyLevel.L1)
                return GoldenScenario(
                    id = id,
                    category = cat,
                    anonymizedSummary = o.optString("anonymizedSummary"),
                    errorSignature = o.optString("errorSignature"),
                    component = o.optString("component", "router_access"),
                    payloadJson = o.optString("payloadJson", ""),
                    baselineCostUsd = o.optDouble("baselineCostUsd", 0.02),
                    baselineTurns = o.optInt("baselineTurns", 3).coerceAtLeast(1),
                    createdAt = o.optLong("createdAt", 0L),
                    difficulty = diff,
                    readOnly = o.optBoolean("readOnly", true),
                    synthetic = o.optBoolean("synthetic", false),
                )
            }
        }
    }

    data class ScenarioOutcome(
        val scenarioId: String,
        val passed: Boolean,
        val costUsd: Double,
        val turns: Int,
    )

    private val lock = Any()
    private val scenarios = LinkedHashMap<String, GoldenScenario>()
    private var loaded = false

    fun listBlocking(): List<GoldenScenario> = synchronized(lock) {
        load()
        if (scenarios.isEmpty()) {
            defaultCoreScenarios().forEach { scenarios[it.id] = it }
            save()
        }
        scenarios.values.sortedByDescending { it.createdAt }
    }

    suspend fun list(): List<GoldenScenario> = withContext(Dispatchers.IO) { listBlocking() }

    suspend fun ingestFromTrajectories(
        recorder: DeterministicTrajectoryRecorder?,
        highCostThresholdUsd: Double = DEFAULT_HIGH_COST_USD,
    ): List<GoldenScenario> = withContext(Dispatchers.IO) {
        val entries = recorder?.readAllBlocking().orEmpty()
        ingestEntriesBlocking(entries, highCostThresholdUsd)
    }

    @Synchronized
    internal fun ingestEntriesBlocking(
        entries: List<DeterministicTrajectoryRecorder.TrajectoryEntry>,
        highCostThresholdUsd: Double = DEFAULT_HIGH_COST_USD,
    ): List<GoldenScenario> {
        synchronized(lock) {
            load()
            if (scenarios.isEmpty()) {
                defaultCoreScenarios().forEach { scenarios[it.id] = it }
            }
            val added = ArrayList<GoldenScenario>()
            for (e in entries) {
                val isFailure = !e.firstPassGreen
                val isVisual = e.visualRegression
                val isHighCost = e.costBreakerTripped || e.costUsd >= highCostThresholdUsd
                if (!isFailure && !isVisual && !isHighCost) continue

                val category = when {
                    isVisual -> ScenarioCategory.VISUAL_REGRESSION
                    isFailure -> ScenarioCategory.FAILURE
                    else -> ScenarioCategory.HIGH_COST
                }
                val repoList = listOfNotNull(e.repo.takeIf { it.isNotBlank() })
                val rawSig = e.errorSignature.ifBlank {
                    "${category.name.lowercase()}:${e.taskCategory.ifBlank { "task" }}:risk-${e.riskScore}"
                }
                val cleanSig = anonymize(rawSig, repoList)
                val cleanSummary = anonymize(
                    "Kategori=${category.name} risk=${e.riskScore} zincir=${e.modelChain.joinToString(">").ifBlank { "default" }} sig=$cleanSig",
                    repoList,
                )
                val scenarioId = "traj-${e.taskId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(36)}"
                if (scenarioId in scenarios) continue

                val sc = GoldenScenario(
                    id = scenarioId,
                    category = category,
                    anonymizedSummary = cleanSummary,
                    errorSignature = cleanSig,
                    component = if (isVisual) "visual_qa" else "trajectory",
                    baselineCostUsd = e.costUsd.coerceAtLeast(0.001),
                    baselineTurns = e.turnsToGreen.coerceAtLeast(1),
                    createdAt = if (e.at > 0L) e.at else System.currentTimeMillis(),
                )
                scenarios[sc.id] = sc
                added += sc
            }
            enforceCap()
            if (added.isNotEmpty() || suiteFile?.exists() == false) save()
            return added
        }
    }

    fun currentDifficultyLevel(): DifficultyLevel {
        val pool = listBlocking()
        return pool.maxByOrNull { it.difficulty.level }?.difficulty ?: DifficultyLevel.L1
    }

    fun addScenario(scenario: GoldenScenario): Boolean = synchronized(lock) {
        load()
        val existed = scenario.id in scenarios
        scenarios[scenario.id] = scenario
        enforceCap()
        save()
        !existed
    }

    /**
     * Sentezlenen deterministik kural veya beceriyi havuzdaki hata senaryoları üzerinde doğrular.
     */
    fun verifyRuleAgainstFailures(rulePattern: String): Boolean {
        val regex = runCatching { Regex(rulePattern, RegexOption.IGNORE_CASE) }.getOrNull() ?: return false
        val failures = listBlocking().filter {
            it.category == ScenarioCategory.FAILURE || it.category == ScenarioCategory.VISUAL_REGRESSION
        }
        if (failures.isEmpty()) return true
        return failures.any { regex.containsMatchIn(it.errorSignature) || regex.containsMatchIn(it.anonymizedSummary) }
    }

    suspend fun evaluate(
        runner: suspend (GoldenScenario) -> ScenarioOutcome,
    ): ParetoEvolutionGate.EvalMetrics = withContext(Dispatchers.IO) {
        val pool = listBlocking()
        if (pool.isEmpty()) {
            return@withContext ParetoEvolutionGate.EvalMetrics(1.0, 0.0, 1.0, 0, 0)
        }
        val outcomes = ArrayList<ScenarioOutcome>(pool.size)
        for (sc in pool) {
            val out = runCatching { runner(sc) }.getOrElse {
                ScenarioOutcome(sc.id, passed = false, costUsd = sc.baselineCostUsd, turns = sc.baselineTurns + 1)
            }
            outcomes += out
        }
        val passed = outcomes.count { it.passed }
        val total = outcomes.size
        val passRate = passed.toDouble() / total.toDouble()
        val avgCost = outcomes.sumOf { it.costUsd } / total.toDouble()
        val avgTurns = outcomes.sumOf { it.turns }.toDouble() / total.toDouble()
        ParetoEvolutionGate.EvalMetrics(
            passAt1Rate = passRate,
            avgCostToGreenUsd = avgCost,
            avgTurnsToGreen = avgTurns,
            passedCount = passed,
            totalCount = total,
        )
    }

    private fun anonymize(raw: String, repoNames: List<String>): String {
        val res = PrivacyFilter.apply(raw, repoNames)
        return (res.text ?: raw)
            .replace(Regex("/home/[^/\\s]+"), "/home/<user>")
            .replace(Regex("C:\\\\Users\\\\[^\\\\\\s]+"), "C:\\Users\\<user>")
            .take(320)
    }

    private fun enforceCap() {
        if (scenarios.size <= MAX_SCENARIOS) return
        val ordered = scenarios.values.sortedBy { it.createdAt }
        val drop = ordered.size - MAX_SCENARIOS
        ordered.take(drop).forEach { scenarios.remove(it.id) }
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = suiteFile ?: return
        val text = runCatching { if (f.isFile) f.readText() else "" }.getOrDefault("")
        if (text.isBlank()) return
        val arr = runCatching { JSONObject(text).optJSONArray("scenarios") }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val sc = GoldenScenario.fromJson(obj) ?: continue
            scenarios[sc.id] = sc
        }
    }

    private fun save() {
        val f = suiteFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val arr = JSONArray()
            scenarios.values.forEach { arr.put(it.toJson()) }
            val body = JSONObject().put("v", 1).put("scenarios", arr).toString(2)
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(f)) {
                f.writeText(body)
                tmp.delete()
            }
        }
    }

    companion object {
        const val DEFAULT_HIGH_COST_USD = 0.25
        const val MAX_SCENARIOS = 200
        const val FILE_NAME = "golden_eval_suite.json"

        fun defaultFile(evolutionDir: File): File = File(evolutionDir, FILE_NAME)

        fun defaultCoreScenarios(): List<GoldenScenario> = listOf(
            GoldenScenario(
                id = "core-search-replace-unique",
                category = ScenarioCategory.CORE_FIXTURE,
                anonymizedSummary = "SEARCH/REPLACE bloğu çakışmasız tek eşleşmeyle uygulanmalı",
                errorSignature = "search_replace:ambiguous_or_missing",
                component = "search_replace",
                payloadJson = """{"id":"core-sr-1","content":"fun a() = 1\nfun b() = 2","search":"fun a() = 1","replace":"fun a() = 42","expect":"ok","contains":"fun a() = 42"}""",
                baselineCostUsd = 0.01,
                baselineTurns = 2,
                createdAt = 1L,
            ),
            GoldenScenario(
                id = "core-preflight-brackets",
                category = ScenarioCategory.CORE_FIXTURE,
                anonymizedSummary = "PreFlightValidator dengesiz parantez ve merge conflict kalıntısını yakalamalı",
                errorSignature = "preflight:unbalanced_brackets",
                component = "preflight",
                payloadJson = """{"id":"core-pf-1","path":"Sample.kt","before":"fun ok() {}","after":"fun broken() {","expectRules":["unbalanced_brackets"]}""",
                baselineCostUsd = 0.01,
                baselineTurns = 2,
                createdAt = 2L,
            ),
            GoldenScenario(
                id = "core-router-architect-lock",
                category = ScenarioCategory.CORE_FIXTURE,
                anonymizedSummary = "RouterAccessPolicy kilitli architectModel seçimini asla ezmemeli",
                errorSignature = "router_access:architect_lock",
                component = "router_access",
                payloadJson = """{"id":"core-rt-1","request":"Mimari plan çıkar ve değerlendir","architect":"anthropic/claude-opus-5-5","implementer":"qwen/qwen-2.5-coder-32b","expectArchitect":"anthropic/claude-opus-5-5"}""",
                baselineCostUsd = 0.02,
                baselineTurns = 2,
                createdAt = 3L,
            ),
        )
    }
}
