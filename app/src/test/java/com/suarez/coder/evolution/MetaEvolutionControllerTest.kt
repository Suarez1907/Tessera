package com.suarez.coder.evolution

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MetaEvolutionControllerTest {

    @Test
    fun `runs meta-evolution every N rounds, ranks strategies by descendantGainAvg, and gates via RegularizedHeldOutEvaluator`() = runBlocking {
        val dir = Files.createTempDirectory("meta-evo").toFile()
        val stateFile = File(dir, MetaEvolutionController.FILE_NAME)
        val controller = MetaEvolutionController(stateFile, metaIntervalRounds = 5)
        val suite = GoldenEvalSuite(File(dir, "golden.json"))
        val evaluator = RegularizedHeldOutEvaluator()
        val lineage = DarwinLineageArchive(File(dir, "lineage.json"))

        // Rounds 1..4 should not trigger meta-evolution
        for (i in 1..4) {
            val tpl = if (i % 2 == 0) "minimal_ast_patch" else "broad_rewrite"
            val gain = if (tpl == "minimal_ast_patch") 0.14 else 0.02
            controller.recordTaskRound(
                mutationTemplate = tpl,
                diagnosticRule = "trajectory_risk_and_cost",
                adversarialStrategy = "boundary_cost_turns",
                descendantGainAvg = gain,
                heldOutPassAt1 = 0.80,
            )
            assertFalse(controller.shouldRunMetaRound())
        }
        val skipped = controller.maybeRunMetaEvolutionRound(
            repo = "Suarez1907/coder",
            suite = suite,
            heldOutEvaluator = evaluator,
            lineageArchive = lineage,
        )
        assertFalse(skipped.executed)

        // Round 5 triggers meta-evolution
        controller.recordTaskRound(
            mutationTemplate = "minimal_ast_patch",
            diagnosticRule = "cost_breaker_compaction",
            adversarialStrategy = "research_trap_l2",
            descendantGainAvg = 0.18,
            heldOutPassAt1 = 0.85,
        )
        assertTrue(controller.shouldRunMetaRound())

        val eff = controller.analyzeEffectiveness()
        assertEquals("minimal_ast_patch", eff.topMutationTemplate)

        var worktreeCleaned = false
        val driver = object : ParetoEvolutionGate.WorktreeDriver {
            override suspend fun create(repo: String, branch: String, worktreeId: String) = true
            override suspend fun cleanup(worktreeId: String): Boolean {
                worktreeCleaned = true
                return true
            }
        }

        // Passing meta-update is recorded as candidate with allowAutoMerge=false
        val outcome = controller.maybeRunMetaEvolutionRound(
            repo = "Suarez1907/coder",
            suite = suite,
            heldOutEvaluator = evaluator,
            lineageArchive = lineage,
            worktreeDriver = driver,
        ) { cfg, sc ->
            val improved = cfg.preferredMutationTemplate == "minimal_ast_patch"
            GoldenEvalSuite.ScenarioOutcome(
                scenarioId = sc.id,
                passed = sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE || improved,
                costUsd = sc.baselineCostUsd * if (improved) 0.80 else 1.0,
                turns = sc.baselineTurns,
            )
        }
        assertTrue(outcome.executed)
        assertTrue(outcome.promotedAsCandidate)
        assertTrue(worktreeCleaned)
        assertFalse(outcome.allowAutoMerge)
        assertNotNull(outcome.candidateRecord)
        assertFalse(outcome.candidateRecord!!.allowAutoMerge)
        assertEquals(1, controller.pendingMetaCandidates().size)
    }

    @Test
    fun `rejects meta-policy update that fails RegularizedHeldOutEvaluator`() = runBlocking {
        val dir = Files.createTempDirectory("meta-evo-reject").toFile()
        val controller = MetaEvolutionController(File(dir, "meta.json"), metaIntervalRounds = 5)
        val suite = GoldenEvalSuite(File(dir, "golden.json"))
        val evaluator = RegularizedHeldOutEvaluator()
        val lineage = DarwinLineageArchive(File(dir, "lineage.json"))

        repeat(5) {
            controller.recordTaskRound("tpl", "diag", "adv", 0.01, 0.70)
        }
        val outcome = controller.maybeRunMetaEvolutionRound(
            repo = "Suarez1907/coder",
            suite = suite,
            heldOutEvaluator = evaluator,
            lineageArchive = lineage,
        ) { cfg, sc ->
            val isBaseline = cfg == controller.activePolicyConfig()
            // Candidate regresses!
            GoldenEvalSuite.ScenarioOutcome(
                scenarioId = sc.id,
                passed = isBaseline && sc.category == GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE,
                costUsd = sc.baselineCostUsd * 1.3,
                turns = sc.baselineTurns + 1,
            )
        }
        assertTrue(outcome.executed)
        assertFalse(outcome.promotedAsCandidate)
        assertNull(outcome.candidateRecord)
        assertTrue(controller.pendingMetaCandidates().isEmpty())
    }
}
