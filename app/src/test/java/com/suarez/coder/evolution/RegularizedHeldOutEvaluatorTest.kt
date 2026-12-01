package com.suarez.coder.evolution

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RegularizedHeldOutEvaluatorTest {

    private fun buildSuite(count: Int = 20): GoldenEvalSuite {
        val dir = Files.createTempDirectory("rrsi-suite").toFile()
        val suite = GoldenEvalSuite(File(dir, "golden.json"))
        for (i in 1..count) {
            suite.addScenario(
                GoldenEvalSuite.GoldenScenario(
                    id = "sc-$i",
                    category = if (i <= count / 2) GoldenEvalSuite.ScenarioCategory.CORE_FIXTURE else GoldenEvalSuite.ScenarioCategory.FAILURE,
                    anonymizedSummary = "Senaryo $i özeti",
                    errorSignature = "err-$i",
                    baselineCostUsd = 0.02,
                    baselineTurns = 2,
                    createdAt = i.toLong(),
                ),
            )
        }
        return suite
    }

    @Test
    fun `splits GoldenEvalSuite deterministically around 70-30 and never leaks held-out into prompt context`() {
        val suite = buildSuite(20)
        val evaluator = RegularizedHeldOutEvaluator()

        val s1 = evaluator.split(suite.listBlocking())
        val s2 = evaluator.split(suite.listBlocking())
        assertEquals(s1.selectionSet.map { it.id }, s2.selectionSet.map { it.id })
        assertEquals(s1.heldOutSet.map { it.id }, s2.heldOutSet.map { it.id })
        assertTrue(s1.selectionSet.isNotEmpty() && s1.heldOutSet.isNotEmpty())
        assertTrue(s1.heldOutRatio in 0.15..0.45)

        val promptScenarios = evaluator.selectionScenariosForPrompt(suite)
        val heldOutIds = s1.heldOutSet.map { it.id }.toSet()
        assertTrue(promptScenarios.none { it.id in heldOutIds })

        val promptText = evaluator.formatPromptContextFromSelectionOnly(suite, maxItems = 50)
        for (hid in heldOutIds) {
            assertFalse("Held-out ID $hid must never appear in prompt context", promptText.contains("[$hid]"))
        }
    }

    @Test
    fun `rejects overfitting candidate when selection improves but heldOut drops`() = runBlocking {
        val suite = buildSuite(10)
        val evaluator = RegularizedHeldOutEvaluator()
        val split = evaluator.split(suite.listBlocking())
        val heldIds = split.heldOutSet.map { it.id }.toSet()

        val report = evaluator.evaluate(
            candidateId = "overfit-cand",
            suite = suite,
            diffStats = RegularizedHeldOutEvaluator.ComplexityDiffStats(addedLines = 10, newFilesCount = 0, promptTokenDelta = 0),
        ) { sc ->
            // Overfits selectionSet to 100%, fails heldOutSet!
            val passed = sc.id !in heldIds
            GoldenEvalSuite.ScenarioOutcome(sc.id, passed = passed, costUsd = 0.015, turns = 2)
        }

        assertFalse(report.accepted)
        assertFalse(report.allowAutoMerge)
        assertTrue(report.reason.contains("Held-Out"))
    }

    @Test
    fun `rejects bloated candidate via complexityBloatPenalty and accepts genuine generalizing improvement`() {
        val evaluator = RegularizedHeldOutEvaluator()
        val baseSel = ParetoEvolutionGate.EvalMetrics(0.70, 0.02, 2.0, 7, 10)
        val baseHeld = ParetoEvolutionGate.EvalMetrics(0.70, 0.02, 2.0, 7, 10)

        // Exact formula check
        val net = RegularizedHeldOutEvaluator.computeNetScore(
            heldOutPassAt1 = 0.80,
            selectionPassAt1 = 0.90,
            normalizedCostDelta = 0.10,
            complexityBloatPenalty = 0.50,
        )
        assertEquals(0.60 * 0.80 + 0.40 * 0.90 - 0.15 * 0.10 - 0.10 * 0.50, net, 1e-9)

        // Massive bloat + higher cost outweighs tiny selection bump when held-out stays flat
        val bloated = evaluator.judgeMetrics(
            candidateId = "bloated",
            selectionBaseline = baseSel,
            selectionCandidate = ParetoEvolutionGate.EvalMetrics(0.72, 0.04, 3.0, 7, 10),
            heldOutBaseline = baseHeld,
            heldOutCandidate = ParetoEvolutionGate.EvalMetrics(0.70, 0.04, 3.0, 7, 10),
            diffStats = RegularizedHeldOutEvaluator.ComplexityDiffStats(
                addedLines = 400,
                newFilesCount = 4,
                promptTokenDelta = 600,
            ),
        )
        assertFalse(bloated.accepted)
        assertTrue(bloated.complexityBloatPenalty >= 0.99)

        // Genuine generalizing improvement with low bloat is accepted
        val winner = evaluator.judgeMetrics(
            candidateId = "clean-win",
            selectionBaseline = baseSel,
            selectionCandidate = ParetoEvolutionGate.EvalMetrics(0.85, 0.015, 1.8, 8, 10),
            heldOutBaseline = baseHeld,
            heldOutCandidate = ParetoEvolutionGate.EvalMetrics(0.85, 0.015, 1.8, 8, 10),
            diffStats = RegularizedHeldOutEvaluator.ComplexityDiffStats(addedLines = 8, newFilesCount = 0, promptTokenDelta = 0),
        )
        assertTrue(winner.accepted)
        assertFalse(winner.allowAutoMerge)
        assertTrue(winner.candidateNetScore > winner.baselineNetScore)
    }
}
