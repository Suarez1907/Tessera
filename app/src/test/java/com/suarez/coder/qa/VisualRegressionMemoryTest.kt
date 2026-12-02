package com.suarez.coder.qa

import com.suarez.coder.memory.MultimodalSemanticMemory
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class VisualRegressionMemoryTest {

    @Test
    fun `npu golden frame passes similar UI changes at zero cloud calls and triggers cloud critic only when drift exceeds threshold`() = runBlocking {
        val dir = Files.createTempDirectory("vrm-test").toFile()
        val embDir = File(dir, "models").apply { mkdirs() }
        File(embDir, OnDeviceEmbeddingManager.ModuleKind.VISION.fileName).writeBytes(byteArrayOf(1, 2, 3))

        val runtime = object : OnDeviceEmbeddingManager.LiteRtEmbeddingRuntime {
            override fun isEngineAvailable() = true
            override fun runTextEmbedding(
                modelFile: File,
                accelerator: OnDeviceEmbeddingManager.Accelerator,
                text: String,
                targetDim: Int,
            ): FloatArray? = null

            override fun runImageEmbedding(
                modelFile: File,
                accelerator: OnDeviceEmbeddingManager.Accelerator,
                imageBytes: ByteArray,
                targetDim: Int,
            ): FloatArray = FloatArray(targetDim) { i ->
                // Byte[0] == 10 (golden) or 11 (minor change) -> almost identical vector; 99 -> drifted layout
                when (imageBytes.firstOrNull()?.toInt()) {
                    10 -> if (i == 0) 1.0f else 0.0f
                    11 -> if (i == 0) 0.99f else if (i == 1) 0.14f else 0.0f
                    else -> if (i == 2) 1.0f else 0.0f
                }
            }
        }
        val embMgr = OnDeviceEmbeddingManager(embDir, runtime = runtime, availableMemoryMbProvider = { 512L })
        val mm = MultimodalSemanticMemory(File(dir, "mm.json"), embMgr)
        val vrm = VisualRegressionMemory(File(dir, "golden_frames.json"), mm, embMgr, defaultDriftThreshold = 0.18)

        // Save approved Golden Frame from passing UI PR
        val goldenBytes = ByteArray(64) { 10 }
        val saved = vrm.saveGoldenFrame(
            repoKey = "Suarez1907/coder",
            screenTag = "CockpitScreen.png",
            imageBytes = goldenBytes,
            relatedFiles = listOf("app/src/main/java/com/suarez/coder/ui/CockpitScreen.kt"),
            approvedPrNumber = 47,
        )
        assertEquals("cockpitscreen", saved.screenTag)
        assertEquals(47, saved.approvedPrNumber)

        var cloudCriticCalls = 0
        val cloudCritic: suspend (VisualQaGate.Probe, VisualRegressionMemory.GoldenFrame?, Double) -> VisualQaGate.Result = { _, _, _ ->
            cloudCriticCalls++
            VisualQaGate.Result(VisualQaGate.VISUAL_DEFECT, listOf("Cloud LLM detected overlapping text"))
        }

        // 1. Minor expected tweak (distance <= 0.18) -> PASS on NPU, cloud LLM NOT called ($0 cost)
        val nearMatchBytes = ByteArray(64) { 11 }
        val passOutcome = VisualQaGate.evaluateWithRegressionMemory(
            regressionMemory = vrm,
            repoKey = "Suarez1907/coder",
            probe = VisualQaGate.Probe("CockpitScreen.png", nearMatchBytes),
            relatedFiles = listOf("app/src/main/java/com/suarez/coder/ui/CockpitScreen.kt"),
            cloudCritic = cloudCritic,
        )
        assertTrue(passOutcome.result.passed)
        assertFalse(passOutcome.triggeredCloudCritic)
        assertEquals(0, cloudCriticCalls)
        assertTrue(passOutcome.distance <= 0.18)
        assertEquals("NPU_VISION_NNAPI", passOutcome.backendUsed)

        // 2. Unexpected large visual drift (distance > 0.18) -> triggers cloud Vision LLM critic
        val driftedBytes = ByteArray(64) { 99 }
        val driftOutcome = VisualQaGate.evaluateWithRegressionMemory(
            regressionMemory = vrm,
            repoKey = "Suarez1907/coder",
            probe = VisualQaGate.Probe("CockpitScreen.png", driftedBytes),
            relatedFiles = listOf("app/src/main/java/com/suarez/coder/ui/CockpitScreen.kt"),
            cloudCritic = cloudCritic,
        )
        assertFalse(driftOutcome.result.passed)
        assertTrue(driftOutcome.triggeredCloudCritic)
        assertEquals(1, cloudCriticCalls)
        assertTrue(driftOutcome.distance > 0.18)
    }

    @Test
    fun `falls back cleanly to deterministic byte fingerprint when Vision model is absent`() = runBlocking {
        val dir = Files.createTempDirectory("vrm-fallback").toFile()
        val vrm = VisualRegressionMemory(File(dir, "golden_frames.json"), multimodalMemory = null, embeddingManager = null)
        val goldenBytes = ByteArray(128) { (it % 250 + 1).toByte() }
        vrm.saveGoldenFrame("Suarez1907/coder", "SettingsScreen", goldenBytes)

        var cloudCalls = 0
        val sameOutcome = vrm.evaluateUiChange(
            repoKey = "Suarez1907/coder",
            probe = VisualQaGate.Probe("SettingsScreen.png", goldenBytes),
        ) { _, _, _ ->
            cloudCalls++
            VisualQaGate.Result(VisualQaGate.VISUAL_DEFECT, listOf("should not run"))
        }
        assertTrue(sameOutcome.result.passed)
        assertEquals("FINGERPRINT_FALLBACK", sameOutcome.backendUsed)
        assertEquals(0, cloudCalls)
    }
}
