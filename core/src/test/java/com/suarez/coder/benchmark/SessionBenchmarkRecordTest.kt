package com.suarez.coder.benchmark

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tel sözleşmesi: JSON tur dönüşü, varsayılanlar, bozuk payload dayanıklılığı ve türetilmiş yüzdeler.
 */
class SessionBenchmarkRecordTest {
    private fun full() =
        SessionBenchmarkRecord(
            jobId = "job-360d7dc1bbdb",
            timestampIso = "2026-01-02T03:04:05Z",
            repo = "Suarez1907/Tessera",
            branch = "feat/vps-360d7dc1bbdb",
            executionMode = BenchmarkExecutionMode.FULL_STACK_DAG_NPU,
            npuEnabled = true,
            dagEnabled = true,
            architectEnabled = true,
            primaryModel = "gemini-4-carbon",
            elapsedMs = 123_456L,
            totalSteps = 42,
            firstGreenTestTurn = 3,
            inputTokens = 100_000L,
            cachedInputTokens = 80_000L,
            outputTokens = 12_000L,
            kvCacheHitPct = 80.0,
            rtkBytesSaved = 4_096L,
            dedupHits = 7,
            actualCostUsd = 0.123456,
            uncachedBaselineUsd = 0.5,
            costSavingsPct = 75.3088,
            prUrl = "https://github.com/Suarez1907/Tessera/pull/1",
            outcome = BenchmarkOutcome.PR_OPENED,
        )

    @Test
    fun json_round_trip_preserves_every_field() {
        val original = full()
        val restored = SessionBenchmarkRecord.fromJson(JSONObject(original.toJson().toString()))
        assertEquals(original, restored)
    }

    @Test
    fun null_fields_survive_round_trip() {
        val original = full().copy(firstGreenTestTurn = null, prUrl = null)
        val json = original.toJson()
        assertTrue(json.isNull("firstGreenTestTurn"))
        assertTrue(json.isNull("prUrl"))
        val restored = SessionBenchmarkRecord.fromJson(JSONObject(json.toString()))
        assertNull(restored.firstGreenTestTurn)
        assertNull(restored.prUrl)
        assertEquals(original, restored)
    }

    @Test
    fun empty_payload_falls_back_to_defaults() {
        val parsed = SessionBenchmarkRecord.fromJson(JSONObject())
        assertEquals(SessionBenchmarkRecord(), parsed)
        assertEquals(BenchmarkExecutionMode.SINGLE_MODEL, parsed.executionMode)
        assertEquals(BenchmarkOutcome.FAILED, parsed.outcome)
    }

    @Test
    fun unknown_enum_names_degrade_safely() {
        assertEquals(BenchmarkExecutionMode.SINGLE_MODEL, BenchmarkExecutionMode.from("weird-mode"))
        assertEquals(BenchmarkExecutionMode.COUNCIL, BenchmarkExecutionMode.from(" council "))
        assertEquals(BenchmarkOutcome.HARD_STOP, BenchmarkOutcome.from("hard_stop"))
        assertEquals(BenchmarkOutcome.FAILED, BenchmarkOutcome.from(null))
    }

    @Test
    fun broken_json_is_ignored_not_thrown() {
        assertNull(SessionBenchmarkRecord.parse(null))
        assertNull(SessionBenchmarkRecord.parse(""))
        assertNull(SessionBenchmarkRecord.parse("not json"))
        assertNull(SessionBenchmarkRecord.parse("{broken"))
        assertEquals("job-x", SessionBenchmarkRecord.parse("""{"jobId":"job-x"}""")?.jobId)
    }

    @Test
    fun negative_counters_are_clamped_on_parse() {
        val parsed =
            SessionBenchmarkRecord.fromJson(
                JSONObject()
                    .put("elapsedMs", -5L)
                    .put("totalSteps", -2)
                    .put("inputTokens", -1L)
                    .put("rtkBytesSaved", -9L)
                    .put("dedupHits", -3),
            )
        assertEquals(0L, parsed.elapsedMs)
        assertEquals(0, parsed.totalSteps)
        assertEquals(0L, parsed.inputTokens)
        assertEquals(0L, parsed.rtkBytesSaved)
        assertEquals(0, parsed.dedupHits)
    }

    @Test
    fun kv_cache_hit_percent_is_guarded_and_clamped() {
        assertEquals(0.0, SessionBenchmarkRecord.kvCacheHitPct(0L, 0L), 0.0)
        assertEquals(0.0, SessionBenchmarkRecord.kvCacheHitPct(-10L, 5L), 0.0)
        assertEquals(25.0, SessionBenchmarkRecord.kvCacheHitPct(1_000L, 250L), 1e-9)
        assertEquals(100.0, SessionBenchmarkRecord.kvCacheHitPct(100L, 500L), 1e-9)
    }

    @Test
    fun cost_savings_percent_is_guarded() {
        assertEquals(75.0, SessionBenchmarkRecord.costSavingsPct(0.25, 1.0), 1e-9)
        assertEquals(0.0, SessionBenchmarkRecord.costSavingsPct(0.0, 0.0), 0.0)
        assertEquals(0.0, SessionBenchmarkRecord.costSavingsPct(0.5, -1.0), 0.0)
        assertEquals(100.0, SessionBenchmarkRecord.costSavingsPct(0.0, 2.0), 1e-9)
        assertTrue("Maliyet artışı negatif tasarruf olarak korunmalı", SessionBenchmarkRecord.costSavingsPct(2.0, 1.0) < 0.0)
        assertEquals(100.0, SessionBenchmarkRecord.costSavingsPct(Double.NaN, 1.0), 1e-9)
    }

    @Test
    fun wire_json_never_contains_non_finite_numbers() {
        val json = full().copy(kvCacheHitPct = Double.NaN, actualCostUsd = Double.POSITIVE_INFINITY).toJson()
        assertEquals(0.0, json.getDouble("kvCacheHitPct"), 0.0)
        assertEquals(0.0, json.getDouble("actualCostUsd"), 0.0)
        assertFalse(json.toString().contains("NaN"))
    }
}
