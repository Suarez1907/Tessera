package com.suarez.coder.ui

import com.suarez.coder.execution.PersistentVpsRunnerClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Android rapor kartı modeli: VPS `completed` yükündeki `whatWasDone`,
 * `modelBreakdown` ve `elapsedMs` alanlarının kart özetine/süre çipine yansıması.
 */
class VpsDeliveryReportCardTest {
    private fun completedJson(): JSONObject {
        val breakdown =
            JSONArray()
                .put(
                    JSONObject()
                        .put("role", "architect")
                        .put("model", "Kimi-K3.1-Pro")
                        .put("calls", 3)
                        .put("inputTokens", 42_100L)
                        .put("cachedTokens", 27_300L)
                        .put("outputTokens", 3_400L)
                        .put("cachePct", 64)
                        .put("estimatedUsd", 0.12),
                ).put(
                    JSONObject()
                        .put("role", "implementer")
                        .put("model", "muse-ember-1.1")
                        .put("calls", 69)
                        .put("inputTokens", 1_580_000L)
                        .put("cachedTokens", 1_232_400L)
                        .put("outputTokens", 59_500L)
                        .put("cachePct", 78)
                        .put("estimatedUsd", 1.52),
                )
        return JSONObject()
            .put("summary", "## Ne Yapıldı\nRapor kartı güncellendi.")
            .put("whatWasDone", "## Ne Yapıldı\nRapor kartı güncellendi ve testler eklendi.")
            .put("modelBreakdown", breakdown)
            .put("elapsedMs", 2_198_000L)
            .put("durationMs", 2_198_000L)
            .put("inputTokens", 1_622_100L)
            .put("outputTokens", 62_900L)
            .put("cachedTokens", 1_259_700L)
            .put("estimatedUsd", 1.64)
            .put("model", "muse-ember-1.1")
    }

    @Test
    fun parseTelemetryReadsWhatWasDoneModelBreakdownAndElapsed() {
        val snap = PersistentVpsRunnerClient.parseTelemetry(completedJson())!!
        assertTrue(snap.whatWasDone.contains("Rapor kartı güncellendi"))
        assertEquals(2, snap.modelBreakdown.size)
        assertEquals("architect", snap.modelBreakdown[0].role)
        assertEquals("Kimi-K3.1-Pro", snap.modelBreakdown[0].model)
        assertEquals(3, snap.modelBreakdown[0].calls)
        assertEquals(64, snap.modelBreakdown[0].cachePct)
        assertEquals(2_198_000L, snap.elapsedMs)
        assertEquals(2_198_000L, snap.effectiveElapsedMs)
        assertEquals("36dk 38sn", PersistentVpsRunnerClient.formatElapsedTurkish(snap.effectiveElapsedMs))
    }

    @Test
    fun deliveryReportUsesRealSummaryInsteadOfGenericPlaceholder() {
        val snap = PersistentVpsRunnerClient.parseTelemetry(completedJson())!!
        val report =
            VpsDeliveryReport(
                whatWasDone = snap.whatWasDone,
                modelBreakdown =
                    snap.modelBreakdown.map { e ->
                        VpsModelUsageLine(
                            e.role,
                            e.model,
                            e.calls,
                            e.inputTokens,
                            e.cachedTokens,
                            e.outputTokens,
                            e.cachePct,
                            e.estimatedUsd,
                        )
                    },
                elapsedMs = snap.effectiveElapsedMs,
            )
        assertTrue(report.summaryText.contains("Rapor kartı güncellendi"))
        assertFalse(report.summaryText.contains("Asistanın bu turdaki işlem ve etki özeti."))
        assertEquals("36dk 38sn", report.durationLabel)
        val findings = report.findingLines()
        assertEquals(2, findings.size)
        assertTrue(findings[0].contains("Mimar · Kimi-K3.1-Pro: 3 çağrı"))
        assertTrue(findings[0].contains("(önbellek %64)"))
        assertTrue(findings[1].contains("Uygulayıcı · muse-ember-1.1: 69 çağrı"))
        assertTrue(findings[1].contains("$1.52"))
    }

    @Test
    fun olderPayloadWithoutNewFieldsFallsBackCleanly() {
        val legacy =
            JSONObject()
                .put("durationMs", 2_000L)
                .put("inputTokens", 1_000L)
                .put("outputTokens", 100L)
                .put("estimatedUsd", 0.01)
        val snap = PersistentVpsRunnerClient.parseTelemetry(legacy)!!
        assertEquals("", snap.whatWasDone)
        assertTrue(snap.modelBreakdown.isEmpty())
        assertEquals(0L, snap.elapsedMs)
        // effectiveElapsedMs eski durationMs'e düşer.
        assertEquals(2_000L, snap.effectiveElapsedMs)

        val report = VpsDeliveryReport(whatWasDone = snap.whatWasDone, elapsedMs = snap.effectiveElapsedMs)
        assertEquals("Asistanın bu turdaki işlem ve etki özeti.", report.summaryText)
        assertEquals("2sn", report.durationLabel)
        assertTrue(report.findingLines().isEmpty())
    }

    @Test
    fun emptyReportHasNoDurationLabel() {
        val report = VpsDeliveryReport()
        assertNull(report.durationLabel)
        assertEquals("Asistanın bu turdaki işlem ve etki özeti.", report.summaryText)
    }

    @Test
    fun parseModelBreakdownSkipsMalformedEntriesAndComputesCachePct() {
        val arr =
            JSONArray()
                .put(
                    JSONObject()
                        .put(
                            "role",
                            "planner",
                        ).put("model", "m1")
                        .put("calls", 2)
                        .put("inputTokens", 1_000L)
                        .put("cachedTokens", 500L),
                ).put(JSONObject().put("role", "").put("model", ""))
                .put("not-an-object")
        val parsed = PersistentVpsRunnerClient.parseModelBreakdown(arr)
        assertEquals(1, parsed.size)
        assertEquals(50, parsed[0].cachePct)
    }
}
