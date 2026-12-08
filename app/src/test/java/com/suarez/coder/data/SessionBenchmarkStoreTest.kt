package com.suarez.coder.data

import com.suarez.coder.benchmark.BenchmarkExecutionMode
import com.suarez.coder.benchmark.BenchmarkOutcome
import com.suarez.coder.benchmark.SessionBenchmarkRecord
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Yerel benchmark defteri: kalıcılık, 50 kayıt sınırı, jobId tekilleştirme, deterministik sıra,
 * bozuk dosya dayanıklılığı.
 */
class SessionBenchmarkStoreTest {
    private lateinit var dir: File
    private lateinit var file: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("benchmark-store").toFile()
        file = File(dir, "benchmarks/session-benchmarks.json")
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun record(
        jobId: String,
        timestampIso: String = "2026-01-01T00:00:00Z",
        elapsedMs: Long = 1_000L,
    ) = SessionBenchmarkRecord(
        jobId = jobId,
        timestampIso = timestampIso,
        repo = "Suarez1907/Tessera",
        branch = "feat/benchmark",
        executionMode = BenchmarkExecutionMode.FULL_STACK_DAG_NPU,
        npuEnabled = true,
        dagEnabled = true,
        primaryModel = "gemini-4-carbon",
        elapsedMs = elapsedMs,
        totalSteps = 5,
        firstGreenTestTurn = 2,
        inputTokens = 1_000L,
        cachedInputTokens = 800L,
        outputTokens = 200L,
        kvCacheHitPct = 80.0,
        rtkBytesSaved = 1_024L,
        dedupHits = 2,
        actualCostUsd = 0.01,
        uncachedBaselineUsd = 0.05,
        costSavingsPct = 80.0,
        prUrl = "https://github.com/Suarez1907/Tessera/pull/1",
        outcome = BenchmarkOutcome.PR_OPENED,
    )

    @Test
    fun appendedRecordSurvivesReload() {
        val store = SessionBenchmarkStore(file)
        val original = record("job-a")
        store.append(original)
        assertTrue(file.exists())
        val reloaded = SessionBenchmarkStore(file).load()
        assertEquals(listOf(original), reloaded)
    }

    @Test
    fun storeIsCappedToLastFiftyRuns() {
        val store = SessionBenchmarkStore(file)
        for (i in 1..60) {
            store.append(record("job-%02d".format(i), timestampIso = "2026-01-%02dT00:00:00Z".format(i)))
        }
        val loaded = SessionBenchmarkStore(file).load()
        assertEquals(SessionBenchmarkStore.MAX_RUNS, loaded.size)
        assertEquals(50, loaded.size)
        // En yeni 50 korunur: job-60 … job-11; en eski 10 düşer.
        assertEquals("job-60", loaded.first().jobId)
        assertEquals("job-11", loaded.last().jobId)
        assertTrue(loaded.none { it.jobId == "job-01" })
    }

    @Test
    fun sameJobIdIsUpdatedNotDuplicated() {
        val store = SessionBenchmarkStore(file)
        store.append(record("job-a", elapsedMs = 1_000L))
        store.append(record("job-a", elapsedMs = 2_000L))
        val loaded = store.load()
        assertEquals(1, loaded.size)
        assertEquals(2_000L, loaded.single().elapsedMs)
    }

    @Test
    fun orderingIsTimestampDescThenJobIdAsc() {
        val store = SessionBenchmarkStore(file)
        store.append(record("job-z", timestampIso = "2026-01-02T00:00:00Z"))
        store.append(record("job-c", timestampIso = "2026-01-02T00:00:00Z"))
        store.append(record("job-old", timestampIso = "2026-01-01T00:00:00Z"))
        store.append(record("job-new", timestampIso = "2026-01-03T00:00:00Z"))
        assertEquals(
            listOf("job-new", "job-c", "job-z", "job-old"),
            store.load().map { it.jobId },
        )
    }

    @Test
    fun blankJobIdIsIgnored() {
        val store = SessionBenchmarkStore(file)
        store.append(record(""))
        assertEquals(emptyList<SessionBenchmarkRecord>(), store.load())
    }

    @Test
    fun corruptOrMissingFileDegradesToEmptyLedger() {
        assertEquals(emptyList<SessionBenchmarkRecord>(), SessionBenchmarkStore(file).load())
        file.parentFile?.mkdirs()
        file.writeText("{not json")
        assertEquals(emptyList<SessionBenchmarkRecord>(), SessionBenchmarkStore(file).load())
        file.writeText("""{"runs":[{"jobId":"job-ok"},{"broken":true}]}""")
        val loaded = SessionBenchmarkStore(file).load()
        assertEquals(listOf("job-ok"), loaded.map { it.jobId })
    }

    @Test
    fun clearEmptiesTheLedger() {
        val store = SessionBenchmarkStore(file)
        store.append(record("job-a"))
        store.clear()
        assertEquals(emptyList<SessionBenchmarkRecord>(), store.load())
    }

    @Test
    fun customCapIsRespected() {
        val store = SessionBenchmarkStore(file, cap = 3)
        for (i in 1..5) {
            store.append(record("job-$i", timestampIso = "2026-01-0${i}T00:00:00Z"))
        }
        assertEquals(listOf("job-5", "job-4", "job-3"), store.load().map { it.jobId })
    }
}
