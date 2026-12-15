package com.suarez.coder.vps

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P6 paylaşılan iş raporu modelleri (`:core`): tolerant deserialize, durum sınıflandırması,
 * cacheHitPct/duration hesapları ve zarf parse'ı.
 */
class VpsJobReportModelsTest {
    @Test
    fun status_classification_covers_terminal_and_live_states() {
        assertEquals(VpsJobStatus.COMPLETED, VpsJobStatus.from("completed"))
        assertEquals(VpsJobStatus.COMPLETED, VpsJobStatus.from("DONE"))
        assertEquals(VpsJobStatus.CANCELLED, VpsJobStatus.from("canceled"))
        assertEquals(VpsJobStatus.FAILED, VpsJobStatus.from("error"))
        assertEquals(VpsJobStatus.FAILED, VpsJobStatus.from("interrupted"))
        assertEquals(VpsJobStatus.RUNNING, VpsJobStatus.from("running"))
        assertEquals(VpsJobStatus.PAUSED, VpsJobStatus.from("paused"))
        assertEquals(VpsJobStatus.QUEUED, VpsJobStatus.from("queued"))
        assertEquals(VpsJobStatus.UNKNOWN, VpsJobStatus.from("weird"))
        // terminal bayrağı true ama durum bilinmiyor → FAILED sayılır (terminal).
        assertEquals(VpsJobStatus.FAILED, VpsJobStatus.from("weird", terminalFlag = true))
        assertTrue(VpsJobStatus.COMPLETED.isTerminal)
        assertTrue(VpsJobStatus.CANCELLED.isTerminal)
        assertTrue(VpsJobStatus.FAILED.isTerminal)
        assertTrue(!VpsJobStatus.RUNNING.isTerminal)
    }

    @Test
    fun detail_parses_rich_payload_with_metrics_and_events() {
        val json =
            JSONObject()
                .put("jobId", "job-1")
                .put("repo", "Suarez1907/coder")
                .put("baseBranch", "main")
                .put("newBranch", "feat/x")
                .put("status", "completed")
                .put("terminal", true)
                .put("createdAtMs", 1_000L)
                .put("startedAtMs", 2_000L)
                .put("finishedAtMs", 62_000L)
                .put("summary", "Özet")
                .put("whatWasDone", "Ne yapıldı: X")
                .put("changedFiles", JSONArray().put("a.kt").put("b.kt"))
                .put("prNumber", 7)
                .put("prUrl", "https://github.com/Suarez1907/coder/pull/7")
                .put("ciStatus", "success")
                .put("localTest", "BUILD SUCCESSFUL")
                .put("costUsd", 0.42)
                .put("model", "test-model")
                .put("turns", 7)
                .put("inputTokens", 1_000L)
                .put("outputTokens", 200L)
                .put("cachedTokens", 370L)
                .put("cacheHitPct", 37)
                .put("rateLimits429", 1)
                .put("errorsCount", 2)
                .put(
                    "events",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("id", 1L)
                                .put("type", "step")
                                .put("message", "Adım 1")
                                .put("tsMs", 10L),
                        ).put(
                            JSONObject()
                                .put("id", 2L)
                                .put("type", "completed")
                                .put("message", "bitti")
                                .put("tsMs", 20L),
                        ),
                )
        val detail = VpsJobDetail.fromJson(json)
        requireNotNull(detail)
        assertEquals("job-1", detail.jobId)
        assertEquals(VpsJobStatus.COMPLETED, detail.status)
        assertTrue(detail.isTerminal)
        assertEquals("Ne yapıldı: X", detail.humanSummary)
        assertEquals(listOf("a.kt", "b.kt"), detail.changedFiles)
        assertEquals("https://github.com/Suarez1907/coder/pull/7", detail.prUrl)
        assertEquals(7, detail.prNumber)
        assertEquals(0.42, detail.metrics.costUsd, 1e-9)
        assertEquals(7, detail.metrics.turns)
        assertEquals(37, detail.metrics.cacheHitPct)
        assertEquals(1_000L, detail.metrics.inputTokens)
        assertEquals(200L, detail.metrics.outputTokens)
        assertEquals(370L, detail.metrics.cachedTokens)
        assertEquals(1, detail.metrics.rateLimits429)
        assertEquals(2, detail.metrics.errorsCount)
        assertEquals(2, detail.events.size)
        assertEquals("Adım 1", detail.events.first().message)
    }

    @Test
    fun tolerant_defaults_for_missing_fields_and_computed_fallbacks() {
        val minimal = VpsJobDetail.fromJson(JSONObject().put("jobId", "job-min"))
        requireNotNull(minimal)
        assertEquals("", minimal.repo)
        assertEquals(VpsJobStatus.UNKNOWN, minimal.status)
        assertEquals(0.0, minimal.metrics.costUsd, 1e-9)
        assertEquals(0, minimal.metrics.turns)
        assertTrue(minimal.events.isEmpty())
        // humanSummary durum tabanlı cümleye düşer.
        assertTrue(minimal.humanSummary.isNotBlank())

        // cacheHitPct verilmezse token'lardan hesaplanır; duration started/finished'ten.
        val computed =
            VpsJobDetail.fromJson(
                JSONObject()
                    .put("jobId", "j2")
                    .put("status", "completed")
                    .put("startedAtMs", 10_000L)
                    .put("finishedAtMs", 70_000L)
                    .put("inputTokens", 800L)
                    .put("cachedTokens", 200L),
            )
        requireNotNull(computed)
        assertEquals(25, computed.metrics.cacheHitPct)
        assertEquals(60_000L, computed.durationMs)

        // prUrl "null" string'i boş sayılır; jobId yoksa null.
        val nullPr = VpsJobDetail.fromJson(JSONObject().put("jobId", "j3").put("prUrl", "null"))
        assertEquals("", nullPr!!.prUrl)
        assertNull(VpsJobDetail.fromJson(JSONObject().put("repo", "x")))
    }

    @Test
    fun envelope_parsing_matches_runner_response_shape() {
        val envelope =
            JSONObject()
                .put("ok", true)
                .put("job", JSONObject().put("jobId", "job-e").put("status", "cancelled").put("terminal", true))
        val detail = VpsJobDetail.fromEnvelope(envelope)
        requireNotNull(detail)
        assertEquals(VpsJobStatus.CANCELLED, detail.status)
        assertNull(VpsJobDetail.fromEnvelope(JSONObject().put("ok", true)))
    }
}
