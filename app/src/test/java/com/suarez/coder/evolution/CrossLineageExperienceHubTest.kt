package com.suarez.coder.evolution

import com.suarez.coder.memory.OnDeviceEmbeddingManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CrossLineageExperienceHubTest {

    @Test
    fun `extracts mechanism cards on positive jumps and cross-pollinates top-2 relevant cards to other branches`() = runBlocking {
        val dir = Files.createTempDirectory("exp-hub").toFile()
        val hub = CrossLineageExperienceHub(File(dir, CrossLineageExperienceHub.FILE_NAME))

        // Zero or negative delta must NOT produce a mechanism card
        assertNull(
            hub.publishIfPositiveJump(
                sourceBranch = "evo/no-gain",
                domain = MapElitesEvolutionArchive.TaskType.BUGFIX,
                gainDelta = 0.0,
                diffSummary = "No improvement",
            ),
        )

        val vecUi = FloatArray(OnDeviceEmbeddingManager.MATRYOSHKA_DIMS) { if (it == 0) 1f else 0f }
        val vecPrune = FloatArray(OnDeviceEmbeddingManager.MATRYOSHKA_DIMS) { if (it == 1) 1f else 0f }
        val vecArch = FloatArray(OnDeviceEmbeddingManager.MATRYOSHKA_DIMS) { if (it == 2) 1f else 0f }

        val c1 = hub.publishIfPositiveJump(
            sourceBranch = "evo/ui-vision-fix",
            sourceNodeId = "n1",
            domain = MapElitesEvolutionArchive.TaskType.UI_VISION,
            gainDelta = 0.12,
            diffSummary = "VisualQaGate contrast & padding regression guard",
            mechanismOverride = "UI layout bounding-box + contrast check before commit",
            explicitEmbedding256 = vecUi,
        )
        val c2 = hub.publishIfPositiveJump(
            sourceBranch = "evo/refactor-prune",
            sourceNodeId = "n2",
            domain = MapElitesEvolutionArchive.TaskType.REFACTOR,
            gainDelta = 0.19,
            diffSummary = "SmartToolOutputCompressor skeleton + error radius preservation",
            mechanismOverride = "Keep function signatures and error context radius intact while pruning body",
            explicitEmbedding256 = vecPrune,
        )
        val c3 = hub.publishIfPositiveJump(
            sourceBranch = "evo/arch-graph",
            sourceNodeId = "n3",
            domain = MapElitesEvolutionArchive.TaskType.ARCHITECTURE,
            gainDelta = 0.15,
            diffSummary = "1-hop RepoDependencyGraph caller verification before signature edit",
            mechanismOverride = "Check 1-hop callers via RepoDependencyGraph before signature refactor",
            explicitEmbedding256 = vecArch,
        )
        assertNotNull(c1)
        assertNotNull(c2)
        assertNotNull(c3)

        // Reload from disk and query from a different branch ("evo/bugfix-new")
        val reloaded = CrossLineageExperienceHub(File(dir, CrossLineageExperienceHub.FILE_NAME))
        assertEquals(3, reloaded.allCardsBlocking().size)

        val top2 = reloaded.queryCrossPollination(
            queryContext = "SmartToolOutputCompressor skeleton error context pruning and RepoDependencyGraph caller check",
            currentBranch = "evo/bugfix-new",
            targetDomain = MapElitesEvolutionArchive.TaskType.BUGFIX,
            limit = 2,
        )
        assertEquals(2, top2.size)
        assertTrue(top2.none { it.sourceBranch == "evo/bugfix-new" })

        val promptBlock = reloaded.formatCrossPollinationContext(top2)
        assertTrue(promptBlock.contains("Çapraz-Polenleme Mekanizma Kartları"))
        assertTrue(promptBlock.contains(top2[0].mechanism.take(20)))
    }
}
