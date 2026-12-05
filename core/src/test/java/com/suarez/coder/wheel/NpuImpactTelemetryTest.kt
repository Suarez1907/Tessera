package com.suarez.coder.wheel

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.llm.Usage
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class NpuImpactTelemetryTest {

    @Test
    fun averagesStayZeroWhenThereAreNoSamples() {
        val tel = NpuImpactTelemetry()
        val fresh = tel.snapshot()
        assertEquals(0.0, fresh.avgNpuLatencyMs, 0.0)
        assertEquals(0.0, fresh.avgKvCachePercent, 0.0)
        assertEquals(0L, fresh.npuLatencySamples)
        assertEquals(0L, fresh.kvCacheSamples)
        assertEquals(0.0, NpuImpactTelemetry.average(100.0, 0L), 0.0)
        assertEquals(0.0, NpuImpactTelemetry.average(Double.NaN, 4L), 0.0)
        assertEquals(0.0, NpuImpactTelemetry.average(Double.POSITIVE_INFINITY, 2L), 0.0)
        assertEquals(5.0, NpuImpactTelemetry.average(10.0, 2L), 0.0)

        assertEquals(0L, NpuImpactTelemetry.estimateCloudSearchTurnsSaved(0, 0))
        assertEquals(0L, NpuImpactTelemetry.estimateCloudSearchTurnsSaved(8, 0, filesPerTurn = 0))
        assertEquals(0L, NpuImpactTelemetry.estimateCloudSearchTurnsSaved(8, 1, filesPerTurn = 0))
        assertEquals(0L, NpuImpactTelemetry.estimateZeroTurnTokens(0, 0))

        tel.endRun(kvCachePercent = null)
        tel.endRun(kvCachePercent = -1)
        tel.endRun(kvCachePercent = 101)
        val after = tel.snapshot()
        assertEquals(0.0, after.avgNpuLatencyMs, 0.0)
        assertEquals(0.0, after.avgKvCachePercent, 0.0)
        assertEquals(0L, after.kvCacheSamples)
        assertEquals("0", NpuImpactTelemetry.formatAvg(0.0))
        assertEquals("0", NpuImpactTelemetry.formatAvg(Double.NaN))
        assertEquals("0", NpuImpactTelemetry.formatPercent(0.0))
    }

    @Test
    fun accumulationCreditsPrefetchOnceAndSuppressesTurnsWhenCloudSearchRuns() {
        val tel = NpuImpactTelemetry()
        tel.beginRun()
        tel.recordTurn0PreFetch(fileCount = 6, lineRangeCount = 6, latencyMs = 440L)
        tel.recordTurn0PreFetch(fileCount = 4, lineRangeCount = 1, latencyMs = 12L)
        tel.recordOperationLatency(440L)
        tel.noteToolCall("read_file")
        val open = tel.liveSnapshot()
        assertEquals(1L, open.npuPreFetchHits)
        assertEquals(1L, open.liveCloudSearchTurnsSaved)
        assertEquals(18_000L, open.liveInputTokensSaved)
        assertEquals(
            "NPU: 6 dosya ön-getirildi · 440 ms · ~18K token tasarruf",
            open.openRun?.badgeLine,
        )

        val first = tel.endRun(kvCachePercent = 80)
        assertTrue(first.freshlySealed)
        assertEquals(1L, tel.snapshot().estimatedCloudSearchTurnsSaved)
        assertEquals(18_000L, tel.snapshot().estimatedInputTokensSaved)
        assertEquals(440.0, tel.snapshot().avgNpuLatencyMs, 0.0)
        assertEquals(80.0, tel.snapshot().avgKvCachePercent, 0.0)

        val again = tel.endRun(kvCachePercent = 80)
        assertFalse(again.freshlySealed)
        assertEquals(1L, tel.snapshot().estimatedCloudSearchTurnsSaved)
        assertEquals(1L, tel.snapshot().kvCacheSamples)

        tel.beginRun()
        tel.recordTurn0PreFetch(fileCount = 8, lineRangeCount = 3, latencyMs = 90L)
        tel.recordOperationLatency(20L)
        tel.noteToolCall("rg_search")
        tel.noteToolCall("list_files")
        tel.recordL2Paging(savedChars = 400)
        tel.recordFailureChordEpisodicHit()
        val second = tel.endRun(kvCachePercent = 20)
        assertTrue(second.freshlySealed)
        assertEquals(0L, second.run?.cloudTurnsSaved)
        assertEquals(0L, second.run?.zeroTurnTokens)
        assertEquals(100L, second.run?.l2Tokens)

        val snap = tel.snapshot()
        assertEquals(2L, snap.npuPreFetchHits)
        assertEquals(1L, snap.estimatedCloudSearchTurnsSaved)
        assertEquals(18_100L, snap.estimatedInputTokensSaved)
        assertEquals(1L, snap.failureChordEpisodicHits)
        assertEquals(2L, snap.npuLatencySamples)
        assertEquals(230.0, snap.avgNpuLatencyMs, 0.0)
        assertEquals(2L, snap.kvCacheSamples)
        assertEquals(50.0, snap.avgKvCachePercent, 0.0)
        assertEquals(18_100L, snap.liveInputTokensSaved)
    }

    @Test
    fun persistenceRoundTripsCumulativeMetricsAndIgnoresCorruptOrInconsistentJson() {
        val dir = Files.createTempDirectory("npu-impact").toFile()
        val file = java.io.File(dir, "npu_impact_telemetry.json")
        val tel = NpuImpactTelemetry(file)
        tel.beginRun()
        tel.recordTurn0PreFetch(fileCount = 6, lineRangeCount = 2, paths = listOf("app/A.kt"), latencyMs = 440L)
        tel.recordOperationLatency(20L)
        tel.recordOperationLatency(40L)
        tel.recordEmbeddings(3)
        tel.recordL2Paging(8)
        tel.endRun(kvCachePercent = 40)
        tel.save()

        val restored = NpuImpactTelemetry(file)
        val snap = restored.snapshot()
        assertEquals(1L, snap.npuPreFetchHits)
        assertEquals(1L, snap.estimatedCloudSearchTurnsSaved)
        assertEquals(18_002L, snap.estimatedInputTokensSaved)
        assertEquals(30.0, snap.avgNpuLatencyMs, 0.0)
        assertEquals(2L, snap.npuLatencySamples)
        assertEquals(40.0, snap.avgKvCachePercent, 0.0)
        assertEquals(3L, snap.totalNpuEmbeddings)
        assertEquals(6, snap.lastRun?.prefetchedFiles)
        assertEquals(
            "NPU: 6 dosya ön-getirildi · 440 ms · ~18K token tasarruf",
            snap.lastRun?.badgeLine,
        )
        assertTrue(file.readText().contains("\"npuPreFetchHits\":1"))

        file.writeText("{not-json")
        val broken = NpuImpactTelemetry(file)
        assertEquals(0L, broken.snapshot().npuPreFetchHits)
        assertEquals(0.0, broken.snapshot().avgNpuLatencyMs, 0.0)

        file.writeText(
            """{"v":1,"totalNpuLatencyMs":100,"npuLatencySamples":0,"avgNpuLatencyMs":99,"totalKvCachePercent":50,"kvCacheSamples":0}""",
        )
        val inconsistent = NpuImpactTelemetry(file)
        assertEquals(0.0, inconsistent.snapshot().avgNpuLatencyMs, 0.0)
        assertEquals(0.0, inconsistent.snapshot().avgKvCachePercent, 0.0)
        assertEquals(0L, inconsistent.snapshot().npuLatencySamples)
        assertNull(inconsistent.snapshot().lastRun)
    }

    @Test
    fun kvCachePercentIgnoresCacheBookkeepingRowsAndZeroInput() {
        assertNull(
            NpuImpactTelemetry.kvCachePercent(
                listOf(ChatMessage.UsageRecord("m", "cache", Usage(input = 10, cached = 10))),
            ),
        )
        assertEquals(
            25,
            NpuImpactTelemetry.kvCachePercent(
                listOf(
                    ChatMessage.UsageRecord("m", "agent", Usage(input = 80, cached = 20)),
                    ChatMessage.UsageRecord("m", "decision", Usage(input = 1_000, cached = 1_000)),
                ),
            ),
        )
        assertNull(NpuImpactTelemetry.parseBadgeNotice("NPU: düz metin"))
        val line = "NPU: 6 dosya ön-getirildi · 440 ms · ~18K token tasarruf"
        assertEquals(line, NpuImpactTelemetry.parseBadgeNotice(NpuImpactTelemetry.badgeNotice(line)))
    }

    @Test
    fun l2PagingSavingsAreRecordedWithoutAnOpenRun() {
        val tel = NpuImpactTelemetry()
        val mmu = NpuVirtualMemoryMmu(impactTelemetry = tel)
        val history = ArrayList<ChatMessage>()
        repeat(4) { turn ->
            history += ChatMessage.User("tur $turn")
            history += ChatMessage.Assistant(
                text = "",
                toolCalls = listOf(ToolCall("c$turn", "github_read_file", JSONObject().put("path", "A.kt"))),
            )
            history += ChatMessage.ToolResult("c$turn", "github_read_file", "x".repeat(2_000))
        }
        val report = mmu.evictEligibleToL2(history)
        assertTrue(report.pagedCount >= 1)
        assertTrue(report.savedChars > 0)
        assertEquals((report.savedChars / 4).toLong(), tel.snapshot().estimatedInputTokensSaved)
        assertEquals(0.0, tel.snapshot().avgNpuLatencyMs, 0.0)
    }

    @Test
    fun episodicVectorMatchIncrementsOnceAndOrthogonalVectorsDoNot() = runBlocking {
        val matched = NpuImpactTelemetry()
        val bus = SemanticWheelBus(
            embedderOverride = { _, _, _ -> floatArrayOf(1f, 0f, 0f) },
        )
        bus.impactTelemetry = matched
        bus.publishToHub(
            node = WheelNode.WORKER,
            kind = SemanticWheelBus.HubArtifactKind.PATCH,
            title = "FooTest fix",
            content = "compile error fixed in FooTest",
            files = listOf("A.kt"),
        )
        val res = bus.routeVerifierFailure(
            findings = listOf("FooTest FAILED"),
            affectedFiles = listOf("A.kt"),
            fullErrorOrStacktrace = "e: FooTest.kt:12 Unresolved reference",
        )
        assertTrue(res is SemanticWheelBus.VerifierFailureResolution.LocalBackEdge)
        assertEquals(1L, matched.snapshot().failureChordEpisodicHits)
        assertTrue(matched.snapshot().totalNpuEmbeddings >= 1L)
        assertTrue(matched.snapshot().npuLatencySamples >= 1L)
        assertTrue(matched.snapshot().avgNpuLatencyMs >= 0.0)

        var call = 0
        val miss = NpuImpactTelemetry()
        val other = SemanticWheelBus(
            embedderOverride = { _, _, _ ->
                call += 1
                if (call == 1) floatArrayOf(1f, 0f, 0f) else floatArrayOf(0f, 1f, 0f)
            },
        )
        other.impactTelemetry = miss
        other.publishToHub(
            node = WheelNode.WORKER,
            kind = SemanticWheelBus.HubArtifactKind.ERROR,
            title = "eski hata",
            content = "önceki derleme hatası",
            files = listOf("B.kt"),
        )
        other.routeVerifierFailure(
            findings = listOf("başka hata"),
            affectedFiles = listOf("B.kt"),
            fullErrorOrStacktrace = "e: unresolved",
        )
        assertEquals(0L, miss.snapshot().failureChordEpisodicHits)
        assertNotNull(miss.snapshot())
    }
}
