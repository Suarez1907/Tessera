package com.suarez.coder.memory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MemoryConsolidatorTest {

    @Test
    fun `sleep consolidation clusters 3+ repeated lessons, marks superseded, and transfers UNIVERSAL principles across repos`() = runBlocking {
        val dir = Files.createTempDirectory("mem-cons").toFile()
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
                    ("proguard" in low || "r8" in low || "reflection" in low) && i == 0 -> 1.0f
                    ("godot" in low || "gdscript" in low) && i == 1 -> 1.0f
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
        val embMgr = OnDeviceEmbeddingManager(embDir, runtime = runtime, availableMemoryMbProvider = { 512L })
        val mm = MultimodalSemanticMemory(File(dir, "mm.json"), embMgr)
        val hybrid = HybridMemoryStore(File(dir, "hybrid"))
        val consolidator = MemoryConsolidator(File(dir, "cons_stats.json"))

        // 3 repeated lessons in repo A about Kotlin/Android R8 ProGuard reflection rules
        mm.upsertText(
            id = "l1",
            repoKey = "Suarez1907/coder",
            modality = MultimodalSemanticMemory.Modality.LESSON,
            title = "ProGuard Reflection Kuralı 1",
            summary = "Android Kotlin R8 derlemesinde Reflection sınıflarını proguard-rules.pro içinde keep et",
            relatedFiles = listOf("app/proguard-rules.pro"),
        )
        mm.upsertText(
            id = "l2",
            repoKey = "Suarez1907/coder",
            modality = MultimodalSemanticMemory.Modality.LESSON,
            title = "ProGuard Reflection Kuralı 2",
            summary = "Kotlin LiteRT Reflection sınıfları R8 shrink sırasında silinmemeli",
            relatedFiles = listOf("app/proguard-rules.pro"),
        )
        mm.upsertText(
            id = "l3",
            repoKey = "Suarez1907/coder",
            modality = MultimodalSemanticMemory.Modality.PLAYBOOK,
            title = "R8 ProGuard Playbook",
            summary = "Android release APK derlemesinde R8 reflection sınıflarını koru",
            relatedFiles = listOf("app/proguard-rules.pro"),
        )
        // Single unrelated lesson should NOT be superseded
        mm.upsertText(
            id = "l-single",
            repoKey = "Suarez1907/coder",
            modality = MultimodalSemanticMemory.Modality.LESSON,
            title = "Godot sahne notu",
            summary = "Godot GDScript sahne ağacında preload kullan",
            relatedFiles = listOf("scenes/main.gd"),
        )

        val report = consolidator.consolidateSleepCycle(mm, hybrid, embMgr)
        assertTrue(report.usedVectorClustering)
        assertEquals(1, report.clustersFound)
        assertEquals(3, report.supersededCount)
        assertEquals(1, report.principlesCreated.size)
        val principle = report.principlesCreated.first()
        assertEquals(MultimodalSemanticMemory.MemoryScope.UNIVERSAL, principle.scope)
        assertTrue(principle.confidence >= 0.85)

        // Old 3 items are kept on disk with superseded = true (versioned memory, zero deletion)
        val allWithSuperseded = mm.allItems(repoKey = null, includeSuperseded = true, includeUniversal = true)
        assertEquals(3, allWithSuperseded.count { it.superseded })
        assertTrue(allWithSuperseded.filter { it.id in setOf("l1", "l2", "l3") }.all { it.superseded })

        // Cross-repo transfer: a brand-new repo B automatically recalls the UNIVERSAL principle in Turn-0
        val (recalledInRepoB, _) = MemoryInjector.recallMultimodal(
            store = hybrid,
            multimodal = mm,
            repoKey = "Suarez1907/another-android-app",
            task = "Release APK ProGuard R8 reflection hatası",
        )
        assertTrue(recalledInRepoB.any { it.contains("UNIVERSAL") && it.contains("Prensip") })
        assertFalse(recalledInRepoB.any { it.contains("Godot sahne notu") })
    }

    @Test
    fun `consolidation falls back cleanly to BM25 token clustering when embedding model is absent`() = runBlocking {
        val dir = Files.createTempDirectory("mem-cons-bm25").toFile()
        val mm = MultimodalSemanticMemory(File(dir, "mm.json"), embeddingManager = null)
        val consolidator = MemoryConsolidator(File(dir, "cons_stats.json"), similarityThreshold = 0.60)

        repeat(3) { idx ->
            mm.upsertText(
                id = "bm-$idx",
                repoKey = "Suarez1907/python-bot",
                modality = MultimodalSemanticMemory.Modality.LESSON,
                title = "FastAPI asyncio timeout kuralı",
                summary = "Python FastAPI endpointlerinde httpx timeout ve asyncio cancellation koru",
                relatedFiles = listOf("server.py"),
            )
        }

        val report = consolidator.consolidateSleepCycle(mm, null, null)
        assertFalse(report.usedVectorClustering)
        assertEquals(1, report.clustersFound)
        assertEquals(3, report.supersededCount)
        assertEquals(MultimodalSemanticMemory.MemoryScope.UNIVERSAL, report.principlesCreated.first().scope)
    }
}
