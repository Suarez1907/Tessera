package com.suarez.coder.context

import com.suarez.coder.memory.EmbeddingRole
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import com.suarez.coder.wheel.NpuImpactTelemetry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Retriever + brief builder aynı turda tek ön-getirme hit'i yazar; embedding sayacı artar. */
class NpuImpactTelemetryHooksTest {

    @Test
    fun turnZeroRetrievalAndBriefShareOnePrefetchHit() = runBlocking {
        val tel = NpuImpactTelemetry()
        val retriever = HybridCodeRetriever(
            indexFile = null,
            embedderOverride = { _: String, _: EmbeddingRole, _: String? -> FloatArray(8) { 1f } },
            signatureOverride = { OnDeviceEmbeddingManager.IndexSignature("embeddinggemma-2-test", 8) },
        )
        retriever.impactTelemetry = tel
        retriever.indexFilesIncremental(
            repoKey = "local/probe",
            files = listOf(
                HybridCodeRetriever.CodeFile(
                    path = "app/src/net/Http.kt",
                    content = "package net\nobject Http {\n    fun retryHttp() = 1\n}\n",
                ),
            ),
        )
        assertEquals(0L, tel.snapshot().npuPreFetchHits)
        assertTrue(tel.snapshot().totalNpuEmbeddings > 0L)

        tel.beginRun()
        val indexed = tel.snapshot().totalNpuEmbeddings
        val hints = NpuSemanticBriefBuilder(
            retriever = retriever,
            impactTelemetry = tel,
        ).build("local/probe", "Http retry")
        assertTrue(hints != null && hints.topFiles.isNotEmpty())
        assertEquals(1L, tel.snapshot().npuPreFetchHits)
        assertTrue(tel.snapshot().totalNpuEmbeddings > indexed)
        assertTrue(tel.snapshot().npuLatencySamples >= 1L)
        assertTrue(tel.snapshot().avgNpuLatencyMs > 0.0)

        val seal = tel.endRun(kvCachePercent = null)
        assertTrue(seal.freshlySealed)
        val files = seal.run?.prefetchedFiles ?: 0
        assertTrue(files > 0)
        assertEquals(files.toLong() * NpuImpactTelemetry.TOKENS_PER_PREFETCHED_FILE, seal.run?.zeroTurnTokens)
        assertEquals(files.toLong() / NpuImpactTelemetry.FILES_PER_CLOUD_SEARCH_TURN, seal.run?.cloudTurnsSaved)
        assertTrue(seal.run?.badgeLine?.startsWith("NPU: $files dosya ön-getirildi") == true)

        tel.beginRun()
        tel.noteToolCall("github_search_code")
        val searched = tel.endRun()
        assertEquals(0L, searched.run?.cloudTurnsSaved ?: -1L)
        assertEquals(0.0, NpuImpactTelemetry.average(tel.snapshot().avgNpuLatencyMs, 0L), 0.0)
    }
}
