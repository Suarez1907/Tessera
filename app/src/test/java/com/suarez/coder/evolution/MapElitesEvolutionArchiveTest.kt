package com.suarez.coder.evolution

import com.suarez.coder.mesh.ConfidenceGatedRouter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MapElitesEvolutionArchiveTest {

    @Test
    fun `2D MAP-Elites archive promotes only strict cell record breakers and performs nightly evo crossover`() = runBlocking {
        val dir = Files.createTempDirectory("map-elites-v2").toFile()
        val archive = MapElitesEvolutionArchive(File(dir, "archive.json"))
        val suite = GoldenEvalSuite(File(dir, "golden.json"))
        val gate = ParetoEvolutionGate(File(dir, "pareto.json"))

        val cellBugCheap = MapElitesEvolutionArchive.CellKey(
            MapElitesEvolutionArchive.TaskType.BUGFIX,
            MapElitesEvolutionArchive.CostSpeedProfile.ULTRA_CHEAP,
        )
        val cellArchPrec = MapElitesEvolutionArchive.CellKey(
            MapElitesEvolutionArchive.TaskType.ARCHITECTURE,
            MapElitesEvolutionArchive.CostSpeedProfile.HIGH_PRECISION,
        )
        val targetCell = MapElitesEvolutionArchive.CellKey(
            MapElitesEvolutionArchive.TaskType.REFACTOR,
            MapElitesEvolutionArchive.CostSpeedProfile.BALANCED,
        )

        val champA = MapElitesEvolutionArchive.CellChampion(
            cell = cellBugCheap,
            candidateId = "c-a",
            branchName = "evo/bugfix-cheap",
            config = MapElitesEvolutionArchive.HarnessConfig(
                extraRepoRules = listOf("Önce grep ile sembol ara"),
                riskThresholds = ConfidenceGatedRouter.RiskThresholds(38, 74),
                compressionRatio = 0.50,
                compressionLineThreshold = 120,
                toolOrder = listOf("github_search_code", "replace_lines", "quick_check"),
            ),
            metrics = ParetoEvolutionGate.EvalMetrics(0.85, 0.012, 2.0, 4, 5),
        )
        val champB = MapElitesEvolutionArchive.CellChampion(
            cell = cellArchPrec,
            candidateId = "c-b",
            branchName = "evo/arch-prec",
            config = MapElitesEvolutionArchive.HarnessConfig(
                extraRepoRules = listOf("1-hop çağrı grafiği doğrula"),
                riskThresholds = ConfidenceGatedRouter.RiskThresholds(26, 62),
                compressionRatio = 0.80,
                compressionLineThreshold = 210,
            ),
            metrics = ParetoEvolutionGate.EvalMetrics(0.95, 0.045, 2.5, 5, 5),
        )

        assertTrue(archive.tryPromote(champA))
        assertTrue(archive.tryPromote(champB))
        assertEquals(2, archive.occupancyStats().filledCells)
        assertEquals(12, archive.occupancyStats().totalCells)

        // Regression on passAt1Rate is rejected even if cost drops
        val regressed = champB.copy(
            candidateId = "c-reg",
            metrics = ParetoEvolutionGate.EvalMetrics(0.80, 0.001, 1.0, 4, 5),
        )
        assertFalse(archive.tryPromote(regressed))
        assertEquals("c-b", archive.championFor(cellArchPrec)?.candidateId)

        // Seed target cell with baseline record
        assertTrue(
            archive.tryPromote(
                MapElitesEvolutionArchive.CellChampion(
                    cell = targetCell,
                    candidateId = "c-base-target",
                    branchName = "evo/ref-base",
                    config = MapElitesEvolutionArchive.HarnessConfig(),
                    metrics = ParetoEvolutionGate.EvalMetrics(0.75, 0.05, 3.0, 3, 4),
                ),
            ),
        )

        // Crossover combines strong rules from higher-Pass@1 parent & compression/toolOrder from lower-cost parent
        val childCfg = archive.crossover(champA, champB, targetCell)
        assertTrue(childCfg.extraRepoRules.contains("1-hop çağrı grafiği doğrula"))
        assertTrue(childCfg.extraRepoRules.contains("Önce grep ile sembol ara"))
        assertEquals(champA.config.toolOrder, childCfg.toolOrder)

        // Nightly crossover tests in evo/* worktree and writes to targetCell ONLY when it beats targetCell's record
        val winningCrossover = archive.runNightlyCrossover(
            repo = "Suarez1907/coder",
            suite = suite,
            gate = gate,
            targetCellOverride = targetCell,
        ) { _, _, sc ->
            GoldenEvalSuite.ScenarioOutcome(sc.id, passed = true, costUsd = 0.010, turns = 1)
        }
        assertTrue(winningCrossover.attempted)
        assertTrue(winningCrossover.promoted)
        assertFalse(winningCrossover.allowAutoMerge)
        assertNotNull(winningCrossover.evaluation)
        assertTrue(winningCrossover.evaluation!!.branchName.startsWith("evo/"))
        assertEquals(1.0, archive.championFor(targetCell)!!.metrics.passAt1Rate, 0.001)

        // Failed crossover does NOT overwrite targetCell champion
        val championBeforeFail = archive.championFor(targetCell)!!.candidateId
        val losingCrossover = archive.runNightlyCrossover(
            repo = "Suarez1907/coder",
            suite = suite,
            gate = gate,
            targetCellOverride = targetCell,
        ) { _, _, sc ->
            GoldenEvalSuite.ScenarioOutcome(sc.id, passed = false, costUsd = 0.20, turns = 5)
        }
        assertTrue(losingCrossover.attempted)
        assertFalse(losingCrossover.promoted)
        assertEquals(championBeforeFail, archive.championFor(targetCell)!!.candidateId)
    }
}
