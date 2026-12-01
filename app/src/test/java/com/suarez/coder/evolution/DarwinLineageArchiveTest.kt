package com.suarez.coder.evolution

import com.suarez.coder.memory.OnDeviceEmbeddingManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DarwinLineageArchiveTest {

    @Test
    fun `stores nodes on IO, propagates descendantGainAvg, and selects parent by weighted potential`() = runBlocking {
        val dir = Files.createTempDirectory("darwin-lineage").toFile()
        val file = File(dir, DarwinLineageArchive.FILE_NAME)

        val vecA = FloatArray(OnDeviceEmbeddingManager.MATRYOSHKA_DIMS) { if (it == 0) 1f else 0f }
        val vecB = FloatArray(OnDeviceEmbeddingManager.MATRYOSHKA_DIMS) { if (it == 1) 1f else 0f }
        val vecC = FloatArray(OnDeviceEmbeddingManager.MATRYOSHKA_DIMS) { if (it == 2) 1f else 0f }

        val archive = DarwinLineageArchive(archiveFile = file)
        // Node A: slightly lower heldOutScore (0.72), but has strong descendant gain (+0.18) and orthogonal novelty
        val nodeA = archive.recordWinner(
            nodeId = "node-a",
            parentId = null,
            branchName = "evo/lineage-a",
            diffSummary = "HistoryPruner tail checkpoint tuning",
            selectionScore = 0.75,
            heldOutScore = 0.72,
            costToGreen = 0.015,
            explicitEmbedding256 = vecA,
        )
        // Node B: higher immediate heldOutScore (0.76), zero descendant gain
        archive.recordWinner(
            nodeId = "node-b",
            parentId = null,
            branchName = "evo/lineage-b",
            diffSummary = "Router threshold shift",
            selectionScore = 0.78,
            heldOutScore = 0.76,
            costToGreen = 0.020,
            explicitEmbedding256 = vecB,
        )
        // Child of Node A jumps heldOutScore to 0.90 -> Node A descendantGainAvg = +0.18
        archive.recordWinner(
            nodeId = "node-a-child",
            parentId = nodeA.nodeId,
            branchName = "evo/lineage-a-child",
            diffSummary = "ToolResultPruner selective trimming",
            selectionScore = 0.88,
            heldOutScore = 0.90,
            costToGreen = 0.011,
            explicitEmbedding256 = vecC,
        )

        val reloaded = DarwinLineageArchive(archiveFile = file)
        val nodes = reloaded.allNodes()
        assertEquals(3, nodes.size)

        val updatedA = nodes.first { it.nodeId == "node-a" }
        assertEquals(0.18, updatedA.descendantGainAvg, 1e-4)
        assertEquals(1, updatedA.descendantCount)
        assertEquals(256, updatedA.noveltyEmbedding256.size)

        val expectedWeightA = DarwinLineageArchive.computeParentWeight(
            heldOutScore = 0.72,
            descendantGainAvg = 0.18,
            embeddingNoveltyDistance = DarwinLineageArchive.averageCosineDistance(updatedA, nodes),
        )
        val selected = reloaded.selectParent()
        assertNotNull(selected)
        // node-a-child has 0.45*0.90 + 0 + 0.20*1.0 = 0.605 vs node-a 0.45*0.72 + 0.35*0.18 + 0.20*1.0 = 0.587
        // Both beat node-b (0.45*0.76 + 0 + 0.20*1.0 = 0.542) showing weighted potential works!
        assertTrue(selected!!.node.nodeId != "node-b")
        assertTrue(expectedWeightA > 0.58)
    }

    @Test
    fun `uses EmbeddingGemma 2 NPU embeddings when runtime is available`() = runBlocking {
        val dir = Files.createTempDirectory("darwin-npu").toFile()
        val mgrDir = File(dir, "models")
        val fakeRuntime = object : OnDeviceEmbeddingManager.LiteRtEmbeddingRuntime {
            override fun isEngineAvailable() = true
            override fun runTextEmbedding(
                modelFile: File,
                accelerator: OnDeviceEmbeddingManager.Accelerator,
                text: String,
                targetDim: Int,
            ): FloatArray? = if (accelerator == OnDeviceEmbeddingManager.Accelerator.NPU) {
                FloatArray(targetDim) { idx -> if (idx == 7) 1f else 0f }
            } else null

            override fun runImageEmbedding(
                modelFile: File,
                accelerator: OnDeviceEmbeddingManager.Accelerator,
                imageBytes: ByteArray,
                targetDim: Int,
            ): FloatArray? = null
        }
        val mgr = OnDeviceEmbeddingManager(
            modelsDir = mgrDir,
            runtime = fakeRuntime,
            availableMemoryMbProvider = { 1024L },
        )
        mgr.modelFile(OnDeviceEmbeddingManager.ModuleKind.TEXT_CODE).apply {
            parentFile?.mkdirs()
            writeText("fake-litert")
        }
        mgr.refreshState()

        val archive = DarwinLineageArchive(File(dir, "lineage.json"), mgr)
        val node = archive.recordWinner(
            nodeId = "npu-node",
            parentId = null,
            branchName = "evo/npu-test",
            diffSummary = "NPU embedding test",
            selectionScore = 0.85,
            heldOutScore = 0.82,
            costToGreen = 0.01,
        )
        assertEquals(256, node.noveltyEmbedding256.size)
        assertEquals(1f, node.noveltyEmbedding256[7], 1e-4f)
    }
}
