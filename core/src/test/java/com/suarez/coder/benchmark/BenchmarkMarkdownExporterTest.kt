package com.suarez.coder.benchmark

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * Deterministik export: sabit alan/satır sırası, sabit locale, tek son newline, sıralı defter,
 * `N/A` delta gösterimi ve art arda iki export'un bayt bayt aynı olması.
 */
class BenchmarkMarkdownExporterTest {
    private fun record(
        jobId: String,
        timestampIso: String = "2026-01-01T00:00:00Z",
        elapsedMs: Long = 1_000L,
        totalSteps: Int = 10,
        inputTokens: Long = 1_000L,
        outputTokens: Long = 500L,
        actualCostUsd: Double = 0.5,
        executionMode: BenchmarkExecutionMode = BenchmarkExecutionMode.FULL_STACK_DAG_NPU,
        outcome: BenchmarkOutcome = BenchmarkOutcome.PR_OPENED,
    ) = SessionBenchmarkRecord(
        jobId = jobId,
        timestampIso = timestampIso,
        repo = "Suarez1907/Tessera",
        branch = "feat/benchmark",
        executionMode = executionMode,
        npuEnabled = true,
        dagEnabled = true,
        architectEnabled = true,
        primaryModel = "gemini-4-carbon",
        elapsedMs = elapsedMs,
        totalSteps = totalSteps,
        firstGreenTestTurn = 2,
        inputTokens = inputTokens,
        cachedInputTokens = inputTokens / 2,
        outputTokens = outputTokens,
        kvCacheHitPct = 50.0,
        rtkBytesSaved = 2_048L,
        dedupHits = 3,
        actualCostUsd = actualCostUsd,
        uncachedBaselineUsd = 1.0,
        costSavingsPct = 50.0,
        prUrl = "https://github.com/Suarez1907/Tessera/pull/7",
        outcome = outcome,
    )

    @Test
    fun single_run_summary_contains_all_key_metrics() {
        val md = BenchmarkMarkdownExporter.renderSingle(record("job-a"))
        assertTrue(md.startsWith("# Session Benchmark — job-a\n"))
        assertTrue(md.contains("| Metric | Value |"))
        assertTrue(md.contains("| Execution mode | FULL_STACK_DAG_NPU |"))
        assertTrue(md.contains("| Elapsed (ms) | 1000 |"))
        assertTrue(md.contains("| KV cache hit (%) | 50.00 |"))
        assertTrue(md.contains("| Actual cost (USD) | 0.500000 |"))
        assertTrue(md.contains("| RTK bytes saved | 2048 |"))
        assertTrue(md.contains("| Dedup hits | 3 |"))
        assertTrue(md.contains("| Outcome | PR_OPENED |"))
    }

    @Test
    fun missing_optional_values_render_as_not_available() {
        val md =
            BenchmarkMarkdownExporter.renderSingle(
                record("job-a").copy(firstGreenTestTurn = null, prUrl = null, primaryModel = ""),
            )
        assertTrue(md.contains("| First green test turn | N/A |"))
        assertTrue(md.contains("| PR | N/A |"))
        assertTrue(md.contains("| Primary model | N/A |"))
    }

    @Test
    fun comparison_table_shows_signed_deltas() {
        val a = record("job-a", elapsedMs = 1_000L, totalSteps = 10, inputTokens = 1_000L, outputTokens = 500L, actualCostUsd = 0.5)
        val b = record("job-b", elapsedMs = 800L, totalSteps = 8, inputTokens = 1_200L, outputTokens = 400L, actualCostUsd = 0.4)
        val md = BenchmarkMarkdownExporter.renderComparison(a, b)
        assertTrue(md.contains("| Metric | A | B | Δ % |"))
        assertTrue(md.contains("| Elapsed (ms) | 1000 | 800 | -20.00% |"))
        assertTrue(md.contains("| Steps | 10 | 8 | -20.00% |"))
        assertTrue(md.contains("| Input tokens | 1000 | 1200 | +20.00% |"))
        assertTrue(md.contains("| Output tokens | 500 | 400 | -20.00% |"))
        assertTrue(md.contains("| Cost (USD) | 0.500000 | 0.400000 | -20.00% |"))
    }

    @Test
    fun zero_baseline_delta_renders_not_available_and_zero_zero_renders_zero() {
        val zero = record("job-zero", elapsedMs = 0L, actualCostUsd = 0.0)
        val nonZero = record("job-nonzero", elapsedMs = 100L, actualCostUsd = 0.25)
        val md = BenchmarkMarkdownExporter.renderComparison(zero, nonZero)
        assertTrue(md.contains("| Elapsed (ms) | 0 | 100 | N/A |"))
        assertTrue(md.contains("| Cost (USD) | 0.000000 | 0.250000 | N/A |"))
        val flat = BenchmarkMarkdownExporter.renderComparison(zero, zero.copy(jobId = "job-zero2"))
        assertTrue(flat.contains("| Elapsed (ms) | 0 | 0 | 0.00% |"))
        assertFalse(flat.contains("Infinity"))
        assertFalse(flat.contains("NaN"))
    }

    @Test
    fun delta_formatting_is_stable_at_two_decimals() {
        assertEquals("N/A", BenchmarkMarkdownExporter.formatDeltaPct(null))
        assertEquals("+33.33%", BenchmarkMarkdownExporter.formatDeltaPct(100.0 / 3.0))
        assertEquals("-33.33%", BenchmarkMarkdownExporter.formatDeltaPct(-100.0 / 3.0))
        assertEquals("0.00%", BenchmarkMarkdownExporter.formatDeltaPct(0.0))
        assertEquals("0.00%", BenchmarkMarkdownExporter.formatDeltaPct(0.0001))
    }

    @Test
    fun ledger_is_sorted_by_timestamp_desc_then_job_id_asc() {
        val records =
            listOf(
                record("job-old", timestampIso = "2026-01-01T00:00:00Z"),
                record("job-z", timestampIso = "2026-01-02T00:00:00Z"),
                record("job-new", timestampIso = "2026-01-03T00:00:00Z"),
                record("job-c", timestampIso = "2026-01-02T00:00:00Z"),
            )
        val ordered = BenchmarkMarkdownExporter.sortRecords(records)
        assertEquals(listOf("job-new", "job-c", "job-z", "job-old"), ordered.map { it.jobId })

        val md = BenchmarkMarkdownExporter.renderLedger(records)
        val positions = listOf("job-new", "job-c", "job-z", "job-old").map { md.indexOf("| $it |") }
        assertTrue("Defter sırası bozuk: $positions", positions == positions.sorted())
        assertTrue(positions.all { it >= 0 })
    }

    @Test
    fun empty_ledger_is_deterministic_and_valid_markdown() {
        val md = BenchmarkMarkdownExporter.renderLedger(emptyList())
        assertTrue(md.contains("| Job | Timestamp (ISO) |"))
        assertTrue(md.contains("_No benchmark runs recorded._"))
        assertEquals(md, BenchmarkMarkdownExporter.renderLedger(emptyList()))
    }

    @Test
    fun repeated_exports_are_byte_identical() {
        val a = record("job-a")
        val b = record("job-b", timestampIso = "2026-01-02T00:00:00Z")
        val ledger = listOf(b, a)
        assertEquals(BenchmarkMarkdownExporter.renderSingle(a), BenchmarkMarkdownExporter.renderSingle(a))
        assertEquals(
            BenchmarkMarkdownExporter.renderComparison(a, b),
            BenchmarkMarkdownExporter.renderComparison(a, b),
        )
        assertEquals(BenchmarkMarkdownExporter.renderLedger(ledger), BenchmarkMarkdownExporter.renderLedger(ledger))
        assertEquals(BenchmarkMarkdownExporter.toJson(a), BenchmarkMarkdownExporter.toJson(a))
        assertEquals(BenchmarkMarkdownExporter.toJson(ledger), BenchmarkMarkdownExporter.toJson(ledger))
        // Girdi sırası çıktıyı etkilemez.
        assertEquals(BenchmarkMarkdownExporter.toJson(ledger), BenchmarkMarkdownExporter.toJson(ledger.reversed()))
        assertEquals(BenchmarkMarkdownExporter.renderLedger(ledger), BenchmarkMarkdownExporter.renderLedger(ledger.reversed()))
    }

    @Test
    fun output_uses_lf_and_single_trailing_newline() {
        val outputs =
            listOf(
                BenchmarkMarkdownExporter.renderSingle(record("job-a")),
                BenchmarkMarkdownExporter.renderComparison(record("job-a"), record("job-b")),
                BenchmarkMarkdownExporter.renderLedger(listOf(record("job-a"))),
            )
        for (md in outputs) {
            assertFalse("CR bulunmamalı", md.contains("\r"))
            assertTrue("Tek son newline olmalı", md.endsWith("\n"))
            assertFalse("Çift son newline olmamalı", md.endsWith("\n\n"))
            assertTrue(md.lines().filter { it.isNotBlank() }.none { it.endsWith(" ") })
        }
    }

    @Test
    fun rendering_is_locale_independent() {
        val previous = Locale.getDefault()
        try {
            val a = record("job-a", actualCostUsd = 0.125)
            val b = record("job-b", actualCostUsd = 0.5)
            Locale.setDefault(Locale.US)
            val us = BenchmarkMarkdownExporter.renderComparison(a, b) + BenchmarkMarkdownExporter.renderSingle(a)
            Locale.setDefault(Locale("tr", "TR"))
            val tr = BenchmarkMarkdownExporter.renderComparison(a, b) + BenchmarkMarkdownExporter.renderSingle(a)
            Locale.setDefault(Locale.GERMANY)
            val de = BenchmarkMarkdownExporter.renderComparison(a, b) + BenchmarkMarkdownExporter.renderSingle(a)
            assertEquals(us, tr)
            assertEquals(us, de)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun json_export_has_fixed_alphabetical_field_order_and_round_trips() {
        val original = record("job-a")
        val json = BenchmarkMarkdownExporter.toJson(original)
        val keys = Regex("\"([a-zA-Z]+)\":").findAll(json).map { it.groupValues[1] }.toList()
        assertEquals(keys.sorted(), keys)
        assertEquals(23, keys.size)
        // Alan sırası sabitlenmiştir: exporter değişse bile tel biçimi kaymaz.
        assertEquals(
            listOf(
                "actualCostUsd",
                "architectEnabled",
                "branch",
                "cachedInputTokens",
                "costSavingsPct",
                "dagEnabled",
                "dedupHits",
                "elapsedMs",
                "executionMode",
                "firstGreenTestTurn",
                "inputTokens",
                "jobId",
                "kvCacheHitPct",
                "npuEnabled",
                "outcome",
                "outputTokens",
                "prUrl",
                "primaryModel",
                "repo",
                "rtkBytesSaved",
                "timestampIso",
                "totalSteps",
                "uncachedBaselineUsd",
            ),
            keys,
        )
        val parsed = SessionBenchmarkRecord.fromJson(JSONObject(json))
        assertEquals(original, parsed)
    }

    @Test
    fun json_array_export_is_sorted_and_parseable() {
        val records =
            listOf(
                record("job-old", timestampIso = "2026-01-01T00:00:00Z"),
                record("job-new", timestampIso = "2026-01-03T00:00:00Z"),
            )
        val arr = JSONArray(BenchmarkMarkdownExporter.toJson(records))
        assertEquals(2, arr.length())
        assertEquals("job-new", arr.getJSONObject(0).getString("jobId"))
        assertEquals("job-old", arr.getJSONObject(1).getString("jobId"))
        assertEquals("[]", BenchmarkMarkdownExporter.toJson(emptyList()))
    }

    @Test
    fun json_numbers_are_lossless_and_non_finite_safe() {
        val r = record("job-a", actualCostUsd = 0.000001).copy(kvCacheHitPct = 100.0 / 3.0)
        val json = JSONObject(BenchmarkMarkdownExporter.toJson(r))
        assertEquals(0.000001, json.getDouble("actualCostUsd"), 0.0)
        assertEquals(100.0 / 3.0, json.getDouble("kvCacheHitPct"), 0.0)
        val broken = JSONObject(BenchmarkMarkdownExporter.toJson(r.copy(actualCostUsd = Double.NaN)))
        assertEquals(0.0, broken.getDouble("actualCostUsd"), 0.0)
    }

    @Test
    fun markdown_cells_escape_pipes_and_newlines() {
        val md = BenchmarkMarkdownExporter.renderSingle(record("job-a").copy(repo = "a|b", branch = "feat/x\ny"))
        assertTrue(md.contains("| Repo | a\\|b |"))
        assertTrue(md.contains("| Branch | feat/x y |"))
        assertFalse(md.contains("\ny |"))
    }
}
