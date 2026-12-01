package com.suarez.coder.evolution

import com.suarez.coder.bots.ResearchReport
import com.suarez.coder.mesh.DeterministicTrajectoryRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 4. Otomatik Zorluk Artırıcı (`AdversarialEvalGenerator` — Curriculum Learning).
 *
 * `GoldenEvalSuite` üzerindeki `passAt1Rate` `%90` üzerine çıktığında gelişimin platoya girmesini
 * önlemek için:
 *  - En yüksek tur/maliyetli sınır vakalardan ve `ResearcherBot`'un son 30 günde bulduğu
 *    yeni API/derleyici tuzaklarından otomatik olarak bir kademe daha zor yeni doğrulama
 *    senaryoları üretir.
 *  - Üretilen senaryolar salt-okunur sentetik test senaryosudur (`readOnly = true`, `synthetic = true`);
 *    hiçbir zaman ana repoya otomatik merge edilmez (`allowAutoMerge = false`).
 *  - `GoldenEvalSuite` zorluk seviyesini (`L1 → L2 → L3`) kademeli yükseltir.
 */
object AdversarialEvalGenerator {

    const val PLATEAU_PASS_RATE_THRESHOLD = 0.90
    const val RESEARCH_LOOKBACK_MS = 30L * 86_400_000L
    const val MAX_GENERATED_PER_RUN = 3

    data class GenerationResult(
        val triggered: Boolean,
        val observedPassRate: Double,
        val previousDifficulty: GoldenEvalSuite.DifficultyLevel,
        val targetDifficulty: GoldenEvalSuite.DifficultyLevel,
        val generatedScenarios: List<GoldenEvalSuite.GoldenScenario>,
        val reason: String,
    ) {
        val allowAutoMerge: Boolean = false
    }

    suspend fun escalateIfPlateaued(
        suite: GoldenEvalSuite,
        passAt1Rate: Double,
        trajectories: List<DeterministicTrajectoryRecorder.TrajectoryEntry> = emptyList(),
        researchReports: List<ResearchReport> = emptyList(),
        nowMs: Long = System.currentTimeMillis(),
        maxPerRun: Int = MAX_GENERATED_PER_RUN,
    ): GenerationResult = withContext(Dispatchers.IO) {
        val prevDiff = suite.currentDifficultyLevel()
        if (passAt1Rate <= PLATEAU_PASS_RATE_THRESHOLD) {
            return@withContext GenerationResult(
                triggered = false,
                observedPassRate = passAt1Rate,
                previousDifficulty = prevDiff,
                targetDifficulty = prevDiff,
                generatedScenarios = emptyList(),
                reason = "Pass@1 (${(passAt1Rate * 100).toInt()}%) henüz %90 eşiğini geçmedi.",
            )
        }

        val targetDiff = nextDifficulty(prevDiff)
        val existingIds = suite.listBlocking().map { it.id }.toSet()
        val generated = ArrayList<GoldenEvalSuite.GoldenScenario>()
        val cutoffMs = nowMs - RESEARCH_LOOKBACK_MS

        // 1. En yüksek tur / maliyetli sınır vakalardan daha zor senaryolar türet
        val boundaryTraj = trajectories
            .sortedByDescending { (it.turnsToGreen * 10.0) + (it.costUsd * 100.0) }
            .take(4)

        for (t in boundaryTraj) {
            if (generated.size >= maxPerRun) break
            val id = "adv-${targetDiff.name.lowercase()}-traj-${t.taskId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(24)}"
            if (id in existingIds || generated.any { it.id == id }) continue
            val repoList = listOfNotNull(t.repo.takeIf { it.isNotBlank() })
            val rawSig = t.errorSignature.ifBlank { "boundary_cost_turns:${t.turnsToGreen}t" }
            val cleanSig = anonymize(rawSig, repoList)
            val cleanSummary = anonymize(
                "[Sentetik ${targetDiff.name} Sınır Vaka] ${t.turnsToGreen} tur / \$${t.costUsd} maliyetli görevde çoklu dosya + kilitli mimar kısıtı altında ilk-geçiş testi ($cleanSig)",
                repoList,
            )
            val sc = GoldenEvalSuite.GoldenScenario(
                id = id,
                category = GoldenEvalSuite.ScenarioCategory.HIGH_COST,
                anonymizedSummary = cleanSummary,
                errorSignature = "adversarial:${targetDiff.name.lowercase()}:$cleanSig",
                component = "curriculum_boundary",
                baselineCostUsd = (t.costUsd * 1.15).coerceAtLeast(0.03),
                baselineTurns = (t.turnsToGreen + 1).coerceAtLeast(3),
                createdAt = nowMs,
                difficulty = targetDiff,
                readOnly = true,
                synthetic = true,
            )
            if (suite.addScenario(sc)) generated += sc
        }

        // Eğer yörünge azsa havuzdaki en zor mevcut senaryodan 1 kademe üst sentetik varyant üret
        if (generated.isEmpty()) {
            val hardestPool = suite.listBlocking()
                .sortedByDescending { (it.baselineTurns * 10.0) + (it.baselineCostUsd * 100.0) }
                .firstOrNull()
            if (hardestPool != null) {
                val id = "adv-${targetDiff.name.lowercase()}-pool-${hardestPool.id.take(24)}"
                if (id !in existingIds) {
                    val sc = GoldenEvalSuite.GoldenScenario(
                        id = id,
                        category = GoldenEvalSuite.ScenarioCategory.FAILURE,
                        anonymizedSummary = "[Sentetik ${targetDiff.name} Zorluk Artışı] ${hardestPool.anonymizedSummary.take(180)} + çoklu regresyon baskısı",
                        errorSignature = "adversarial:${targetDiff.name.lowercase()}:${hardestPool.errorSignature.take(80)}",
                        component = "curriculum_escalation",
                        baselineCostUsd = (hardestPool.baselineCostUsd * 1.2).coerceAtLeast(0.03),
                        baselineTurns = (hardestPool.baselineTurns + 1).coerceAtLeast(3),
                        createdAt = nowMs,
                        difficulty = targetDiff,
                        readOnly = true,
                        synthetic = true,
                    )
                    if (suite.addScenario(sc)) generated += sc
                }
            }
        }

        // 2. ResearcherBot'un son 30 günde bulduğu yeni API / derleyici tuzaklarından sentetik senaryo üret
        val recentTraps = researchReports
            .filter { it.createdAt >= cutoffMs || it.createdAt == 0L }
            .filter { r ->
                val blob = "${r.title} ${r.summary} ${r.findingsMarkdown}".lowercase()
                TRAP_KEYWORDS.any { it in blob }
            }
            .sortedByDescending { it.createdAt }

        for (rep in recentTraps) {
            if (generated.size >= maxPerRun) break
            val slug = EvolutionGuard.normalizeTopic(rep.title).take(24).ifBlank { rep.id.take(16) }
            val id = "adv-${targetDiff.name.lowercase()}-trap-$slug"
            if (id in existingIds || generated.any { it.id == id }) continue
            val cleanSummary = anonymize(
                "[Sentetik ${targetDiff.name} API/Derleyici Tuzağı] ${rep.title.take(110)}: ${rep.summary.take(140)}",
                emptyList(),
            )
            val sc = GoldenEvalSuite.GoldenScenario(
                id = id,
                category = GoldenEvalSuite.ScenarioCategory.FAILURE,
                anonymizedSummary = cleanSummary,
                errorSignature = "adversarial:research_trap:${slug}",
                component = "research_trap",
                baselineCostUsd = 0.04 * targetDiff.level,
                baselineTurns = 2 + targetDiff.level,
                createdAt = nowMs,
                difficulty = targetDiff,
                readOnly = true,
                synthetic = true,
            )
            if (suite.addScenario(sc)) generated += sc
        }

        GenerationResult(
            triggered = true,
            observedPassRate = passAt1Rate,
            previousDifficulty = prevDiff,
            targetDifficulty = targetDiff,
            generatedScenarios = generated,
            reason = if (generated.isNotEmpty()) {
                "Pass@1 > %90 platosu aşıldı (${prevDiff.name} → ${targetDiff.name}): ${generated.size} salt-okunur sentetik senaryo eklendi."
            } else {
                "Pass@1 > %90 tespit edildi (${prevDiff.name} → ${targetDiff.name}), yeni benzersiz vaka bekleniyor."
            },
        )
    }

    fun nextDifficulty(current: GoldenEvalSuite.DifficultyLevel): GoldenEvalSuite.DifficultyLevel = when (current) {
        GoldenEvalSuite.DifficultyLevel.L1 -> GoldenEvalSuite.DifficultyLevel.L2
        GoldenEvalSuite.DifficultyLevel.L2 -> GoldenEvalSuite.DifficultyLevel.L3
        GoldenEvalSuite.DifficultyLevel.L3 -> GoldenEvalSuite.DifficultyLevel.L3
    }

    private fun anonymize(raw: String, repoNames: List<String>): String {
        val res = PrivacyFilter.apply(raw, repoNames)
        return (res.text ?: raw).take(300)
    }

    private val TRAP_KEYWORDS = listOf(
        "deprecated", "breaking", "compile", "derleyici", "compiler", "api", "kotlin",
        "compose", "agp", "gradle", "r8", "proguard", "litert", "trap", "tuzak", "migration",
    )
}
