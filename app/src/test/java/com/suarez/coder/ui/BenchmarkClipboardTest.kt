package com.suarez.coder.ui

import com.suarez.coder.benchmark.BenchmarkOutcome
import com.suarez.coder.benchmark.SessionBenchmarkRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Markdown Kopyala" pano metni: seçim durumuna göre doğru tablo, deterministik çıktı,
 * 2 elemanlı seçim kuralı.
 */
class BenchmarkClipboardTest {
    private fun record(
        jobId: String,
        timestampIso: String = "2026-01-01T00:00:00Z",
        elapsedMs: Long = 1_000L,
        actualCostUsd: Double = 0.5,
    ) = SessionBenchmarkRecord(
        jobId = jobId,
        timestampIso = timestampIso,
        repo = "Suarez1907/Tessera",
        branch = "feat/benchmark",
        primaryModel = "gemini-4-carbon",
        elapsedMs = elapsedMs,
        totalSteps = 10,
        inputTokens = 1_000L,
        cachedInputTokens = 500L,
        outputTokens = 500L,
        kvCacheHitPct = 50.0,
        actualCostUsd = actualCostUsd,
        uncachedBaselineUsd = 1.0,
        costSavingsPct = 50.0,
        outcome = BenchmarkOutcome.PR_OPENED,
    )

    private val runs =
        listOf(
            record("job-a"),
            record("job-b", timestampIso = "2026-01-02T00:00:00Z", elapsedMs = 800L, actualCostUsd = 0.4),
        )

    @Test
    fun noSelectionCopiesTheWholeLedger() {
        val md = BenchmarkClipboard.markdownFor(runs, emptyList())
        assertTrue(md.startsWith("# Session Benchmarks"))
        assertTrue(md.contains("| job-b |"))
        assertTrue(md.contains("| job-a |"))
    }

    @Test
    fun singleSelectionCopiesSingleRunSummary() {
        val md = BenchmarkClipboard.markdownFor(runs, listOf("job-a"))
        assertTrue(md.startsWith("# Session Benchmark — job-a"))
        assertFalse(md.contains("| Metric | A | B |"))
    }

    @Test
    fun twoSelectionsCopySideBySideComparisonInSelectionOrder() {
        val md = BenchmarkClipboard.markdownFor(runs, listOf("job-a", "job-b"))
        assertTrue(md.contains("| Metric | A | B | Δ % |"))
        assertTrue(md.contains("| Elapsed (ms) | 1000 | 800 | -20.00% |"))
        assertTrue(md.contains("| Cost (USD) | 0.500000 | 0.400000 | -20.00% |"))
        // Seçim sırası tersine çevrilince A/B yer değiştirir.
        val reversed = BenchmarkClipboard.markdownFor(runs, listOf("job-b", "job-a"))
        assertTrue(reversed.contains("| Elapsed (ms) | 800 | 1000 | +25.00% |"))
    }

    @Test
    fun unknownJobIdsFallBackToLedger() {
        val md = BenchmarkClipboard.markdownFor(runs, listOf("job-yok"))
        assertTrue(md.startsWith("# Session Benchmarks"))
    }

    @Test
    fun clipboardTextIsDeterministic() {
        val first = BenchmarkClipboard.markdownFor(runs, listOf("job-a", "job-b"))
        val second = BenchmarkClipboard.markdownFor(runs, listOf("job-a", "job-b"))
        assertEquals(first, second)
        assertTrue(first.endsWith("\n"))
        assertFalse(first.contains("\r"))
    }

    @Test
    fun selectionTogglesAndKeepsAtMostTwo() {
        assertEquals(listOf("a"), BenchmarkClipboard.toggleSelection(emptyList(), "a"))
        assertEquals(listOf("a", "b"), BenchmarkClipboard.toggleSelection(listOf("a"), "b"))
        // Üçüncü seçim en eskisini düşürür.
        assertEquals(listOf("b", "c"), BenchmarkClipboard.toggleSelection(listOf("a", "b"), "c"))
        // Seçili olana tekrar dokunmak seçimi kaldırır.
        assertEquals(listOf("b"), BenchmarkClipboard.toggleSelection(listOf("a", "b"), "a"))
        assertEquals(emptyList<String>(), BenchmarkClipboard.toggleSelection(listOf("a"), "a"))
        assertEquals(listOf("a"), BenchmarkClipboard.toggleSelection(listOf("a"), ""))
    }
}
