package com.suarez.coder.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.suarez.coder.evolution.GoldenEvalSuite
import com.suarez.coder.evolution.MapElitesEvolutionArchive
import com.suarez.coder.evolution.ParetoEvolutionGate
import com.suarez.coder.memory.MemoryConsolidator
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import com.suarez.coder.mesh.SemanticDecisionCache
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class EvolutionVelocityCardTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `snapshot collects metrics accurately and EvolutionVelocityCard renders all V2 telemetry fields`() {
        val evals = listOf(
            ParetoEvolutionGate.CandidateEvaluation(
                candidateId = "cand-1",
                branchName = "evo/test-1",
                title = "V2 Test",
                baseline = ParetoEvolutionGate.EvalMetrics(0.75, 0.040, 3.5),
                candidate = ParetoEvolutionGate.EvalMetrics(0.92, 0.020, 2.0),
                verdict = ParetoEvolutionGate.Verdict.WINNER,
                reason = "İyileşti",
                worktreeId = "wt-1",
                worktreeCleaned = true,
            ),
        )
        val snapshot = EvolutionVelocitySnapshot.collect(
            paretoEvals = evals,
            cacheStats = SemanticDecisionCache.CacheStats(
                totalLookups = 10,
                cacheHits = 6,
                totalLatencyMs = 80L,
                indexedEntries = 12,
                savedTokensEstimate = 8_400L,
            ),
            consolidationStats = MemoryConsolidator.ConsolidationStats(
                activePrinciples = 5,
                supersededItems = 14,
                universalPrinciples = 3,
                repoLocalPrinciples = 2,
            ),
            mapOccupancy = MapElitesEvolutionArchive.OccupancyStats(
                filledCells = 6,
                totalCells = 12,
                bestScore = 91.5,
            ),
            embeddingState = OnDeviceEmbeddingManager.ManagerState(
                textModule = OnDeviceEmbeddingManager.ModuleState(
                    OnDeviceEmbeddingManager.ModuleKind.TEXT_CODE,
                    OnDeviceEmbeddingManager.DownloadStatus.READY,
                    100L,
                    100L,
                    OnDeviceEmbeddingManager.Accelerator.NPU,
                ),
                visionModule = OnDeviceEmbeddingManager.ModuleState(
                    OnDeviceEmbeddingManager.ModuleKind.VISION,
                    OnDeviceEmbeddingManager.DownloadStatus.READY,
                    100L,
                    100L,
                    OnDeviceEmbeddingManager.Accelerator.NPU,
                ),
                activeAccelerator = OnDeviceEmbeddingManager.Accelerator.NPU,
            ),
            goldenSuite = null,
            visualFramesCount = 4,
        )

        assertEquals(17, snapshot.passAt1DeltaPct)
        assertEquals(-50, snapshot.costDeltaPct)
        assertEquals(60, snapshot.cacheHitRatePct)
        assertEquals(50, snapshot.mapElitesOccupancyPct)
        assertEquals(GoldenEvalSuite.DifficultyLevel.L1, snapshot.goldenDifficulty)

        compose.setContent {
            CoderTheme("dark") {
                EvolutionVelocityCard(snapshot = snapshot)
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Öz-Gelişim Hızı").assertIsDisplayed()
        compose.onNodeWithText("NPU (MediaTek NeuroPilot)").assertIsDisplayed()
        compose.onNodeWithText("%75 → %92 (+%17)").assertIsDisplayed()
        compose.onNodeWithText("%60 (6/10)").assertIsDisplayed()
        compose.onNodeWithText("6/12 (%50)").assertIsDisplayed()
        compose.onNode(hasText("5 aktif / 14 superseded", substring = true)).assertIsDisplayed()
        compose.onNode(hasText("0.0400 → \$0.0200 (-%50)", substring = true)).assertIsDisplayed()
    }
}
