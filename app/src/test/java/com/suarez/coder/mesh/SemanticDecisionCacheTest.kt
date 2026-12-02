package com.suarez.coder.mesh

import com.suarez.coder.memory.OnDeviceEmbeddingManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SemanticDecisionCacheTest {

    @After
    fun tearDown() {
        ConfidenceGatedRouter.resetThresholds()
    }

    @Test
    fun `npu kNN matches past successful trajectory above 0_88, injects handoff evidence, and integrates ConfidenceGatedRouter`() = runBlocking {
        val dir = Files.createTempDirectory("sdc-npu").toFile()
        val embDir = File(dir, "models").apply { mkdirs() }
        File(embDir, OnDeviceEmbeddingManager.ModuleKind.TEXT_CODE.fileName).writeBytes(byteArrayOf(1, 2, 3))

        val runtime = object : OnDeviceEmbeddingManager.LiteRtEmbeddingRuntime {
            override fun isEngineAvailable() = true
            override fun runTextEmbedding(
                modelFile: File,
                accelerator: OnDeviceEmbeddingManager.Accelerator,
                text: String,
                targetDim: Int,
            ): FloatArray = FloatArray(targetDim) { i ->
                val low = text.lowercase()
                when {
                    ("compose" in low || "status bar" in low || "cockpit" in low) && i == 0 -> 1.0f
                    ("compose" in low || "status bar" in low || "cockpit" in low) && i == 1 -> 0.1f
                    "database" in low && i == 2 -> 1.0f
                    else -> 0.0f
                }
            }

            override fun runImageEmbedding(
                modelFile: File,
                accelerator: OnDeviceEmbeddingManager.Accelerator,
                imageBytes: ByteArray,
                targetDim: Int,
            ): FloatArray? = null
        }

        val embMgr = OnDeviceEmbeddingManager(
            modelsDir = embDir,
            runtime = runtime,
            availableMemoryMbProvider = { 512L },
        )
        val cache = SemanticDecisionCache(File(dir, "sdc.json"), embMgr)
        val recorder = DeterministicTrajectoryRecorder(File(dir, "traj.jsonl"))
        recorder.record(
            DeterministicTrajectoryRecorder.TrajectoryEntry(
                taskId = "traj-ui-1",
                repo = "Suarez1907/coder",
                modelChain = listOf("qwen/qwen-3-coder:free"),
                riskScore = 45,
                microConsultUsed = true,
                costBreakerTripped = false,
                firstPassGreen = true,
                costUsd = 0.012,
                goalSummary = "Fix Compose status bar overlap on Cockpit screen",
                targetFiles = listOf("app/src/main/java/com/suarez/coder/ui/CockpitScreen.kt"),
                skillsUsed = listOf("sapphire-ui-check"),
                failedHypotheses = listOf("Adding fixed 24dp top padding broke landscape"),
            ),
        )
        assertEquals(1, cache.syncFromTrajectories(recorder))

        // Similar query (>= 0.88) hits on NPU at $0 cost
        val hit = cache.lookup("Resolve Compose status bar overlap in Cockpit", repo = "Suarez1907/coder")
        assertNotNull(hit)
        assertTrue(hit!!.similarity >= 0.88)
        assertEquals("NNAPI", hit.backendUsed)
        assertTrue(hit.targetFiles.contains("app/src/main/java/com/suarez/coder/ui/CockpitScreen.kt"))
        assertTrue(hit.recommendedSkills.contains("sapphire-ui-check"))
        assertTrue(hit.failedHypotheses.any { it.contains("24dp") })
        assertEquals(ConfidenceGatedRouter.Lane.MICRO_CONSULT, hit.recommendedMinLane)

        // Inject into Turn-0 HandoffPacket
        val packet = cache.injectIntoHandoff(
            HandoffPacket(taskId = "t-new", goalSummary = "Fix Cockpit status bar"),
            hit,
        )
        assertTrue(packet.targetFiles.any { it.path.endsWith("CockpitScreen.kt") })
        assertTrue(packet.recommendedSkills.contains("sapphire-ui-check"))
        assertTrue(packet.failedHypotheses.any { it.contains("24dp") })
        assertEquals(ConfidenceGatedRouter.Lane.MICRO_CONSULT.name, packet.recommendedEffortLane)
        assertTrue(packet.toCompactPrompt().contains("Önerilen Skiller"))

        // Integrate with ConfidenceGatedRouter
        val risk = ConfidenceGatedRouter.assess(
            goalText = "Fix Cockpit status bar",
            targetPaths = emptyList(),
            cachedDecision = hit,
        )
        assertEquals(ConfidenceGatedRouter.Lane.MICRO_CONSULT, risk.lane)
        assertTrue(risk.reasons.any { it.contains("0-token NPU önbellek") })

        // Unrelated query misses below 0.88
        val miss = cache.lookup("Migrate PostgreSQL database schema", repo = "Suarez1907/coder")
        assertNull(miss)

        val stats = cache.stats()
        assertEquals(2, stats.totalLookups)
        assertEquals(1, stats.cacheHits)
        assertEquals(50, stats.hitRatePercent)
    }

    @Test
    fun `clean BM25 fallback works without embedding model`() = runBlocking {
        val dir = Files.createTempDirectory("sdc-bm25").toFile()
        val cache = SemanticDecisionCache(File(dir, "sdc.json"), embeddingManager = null)
        cache.recordDecision(
            id = "d-1",
            repo = "Suarez1907/coder",
            kind = SemanticDecisionCache.RequestKind.COMPILE_ERROR,
            queryText = "Unresolved reference liquidGlass in SettingsScreen.kt",
            targetFiles = listOf("app/src/main/java/com/suarez/coder/ui/SettingsScreen.kt"),
            skills = listOf("compose-imports"),
            failedHypotheses = listOf("Do not use graphicsLayer renderEffect"),
            recommendedLane = ConfidenceGatedRouter.Lane.FAST_CHEAP,
        )

        val hit = cache.lookup("Unresolved reference liquidGlass in SettingsScreen.kt", repo = "Suarez1907/coder")
        assertNotNull(hit)
        assertEquals("BM25_FALLBACK", hit!!.backendUsed)
        assertTrue(hit.targetFiles.any { it.endsWith("SettingsScreen.kt") })
    }
}
