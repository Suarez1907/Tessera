package com.suarez.coder.evolution

import com.suarez.coder.bots.ResearchReport
import com.suarez.coder.mesh.DeterministicTrajectoryRecorder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AdversarialEvalGeneratorTest {

    @Test
    fun `escalates L1 to L2 to L3 with read-only synthetic scenarios only when passAt1 exceeds 90 percent`() = runBlocking {
        val dir = Files.createTempDirectory("adv-gen").toFile()
        val suite = GoldenEvalSuite(File(dir, "golden.json"))
        val now = System.currentTimeMillis()

        val trajectories = listOf(
            DeterministicTrajectoryRecorder.TrajectoryEntry(
                taskId = "t-high-cost",
                repo = "Suarez1907/coder",
                modelChain = listOf("anthropic/claude-opus-5-5"),
                riskScore = 72,
                microConsultUsed = true,
                costBreakerTripped = false,
                firstPassGreen = true,
                costUsd = 0.42,
                turnsToGreen = 6,
                errorSignature = "multi_file_contract_mismatch",
            ),
        )
        val reports = listOf(
            ResearchReport(
                title = "Kotlin 2.1 Compose compiler deprecation & R8 trap",
                query = "kotlin compose compiler trap",
                summary = "Yeni Compose compiler API değişikliğinde deprecated modifier uyarısı",
                findingsMarkdown = "API migration trap in Compose 1.7",
                sourceUrls = listOf("https://developer.android.com/jetpack/compose"),
                confidence = "YÜKSEK",
                createdAt = now - 3 * 86_400_000L, // within last 30 days
            ),
            ResearchReport(
                title = "Old API note from 90 days ago",
                query = "old",
                summary = "Old compiler issue",
                findingsMarkdown = "deprecated",
                sourceUrls = listOf("https://example.com"),
                createdAt = now - 90 * 86_400_000L, // outside 30-day window
            ),
        )

        // Below 90% -> does not trigger
        val noTrigger = AdversarialEvalGenerator.escalateIfPlateaued(
            suite = suite,
            passAt1Rate = 0.85,
            trajectories = trajectories,
            researchReports = reports,
            nowMs = now,
        )
        assertFalse(noTrigger.triggered)
        assertEquals(GoldenEvalSuite.DifficultyLevel.L1, suite.currentDifficultyLevel())

        // Above 90% -> L1 -> L2
        val l2Res = AdversarialEvalGenerator.escalateIfPlateaued(
            suite = suite,
            passAt1Rate = 0.94,
            trajectories = trajectories,
            researchReports = reports,
            nowMs = now,
        )
        assertTrue(l2Res.triggered)
        assertFalse(l2Res.allowAutoMerge)
        assertEquals(GoldenEvalSuite.DifficultyLevel.L1, l2Res.previousDifficulty)
        assertEquals(GoldenEvalSuite.DifficultyLevel.L2, l2Res.targetDifficulty)
        assertTrue(l2Res.generatedScenarios.size >= 2)
        assertTrue(l2Res.generatedScenarios.all { it.readOnly && it.synthetic && it.difficulty == GoldenEvalSuite.DifficultyLevel.L2 })
        assertTrue(l2Res.generatedScenarios.none { it.anonymizedSummary.contains("Suarez1907/coder") })
        assertTrue(l2Res.generatedScenarios.none { it.id.contains("90-days") })
        assertEquals(GoldenEvalSuite.DifficultyLevel.L2, suite.currentDifficultyLevel())

        // Above 90% again -> L2 -> L3
        val l3Res = AdversarialEvalGenerator.escalateIfPlateaued(
            suite = suite,
            passAt1Rate = 0.96,
            trajectories = trajectories,
            researchReports = reports,
            nowMs = now,
        )
        assertTrue(l3Res.triggered)
        assertEquals(GoldenEvalSuite.DifficultyLevel.L3, l3Res.targetDifficulty)
        assertEquals(GoldenEvalSuite.DifficultyLevel.L3, suite.currentDifficultyLevel())
    }
}
