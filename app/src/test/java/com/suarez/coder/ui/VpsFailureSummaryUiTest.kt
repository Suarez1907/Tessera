package com.suarez.coder.ui

import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.wheel.WheelRing
import com.suarez.coder.wheel.WheelTelemetrySnapshot
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Priority 11c: VPS `job_summary` SSE `failureSummary` ayrıştırma (mevcut + eski/eksik payload),
 * SSE tekrar okuması (`fetchJobFailureSummary`), sunum yardımcıları ve `reduceVpsWheelEvent`
 * durum geçişleri birim testleri.
 */
class VpsFailureSummaryUiTest {
    private fun fullJobSummaryPayload(
        status: String = "error",
        category: String = "verify_failed",
        paragraph: String =
            "İş 'error' ile bitti: doğrulama komutu başarısız (`./gradlew test` çıkış kodu 1). " +
                "Çalışma 'feat/p11c' dalına kaydedildi. Süre 2 dakika, maliyet $0.14. " +
                "Öneri: Başarısız komutun çıktısındaki hatayı düzelterek WIP dalından kaldığı yerden sürdür.",
        nextStep: String = "Başarısız komutun çıktısındaki hatayı düzelterek WIP dalından kaldığı yerden sürdür.",
        resumable: Boolean = true,
    ): JSONObject =
        JSONObject()
            .put("status", status)
            .put("message", "İş özeti · $status · 2 dosya")
            .put("lastError", "verify failed")
            .put("durationMs", 120_000L)
            .put("costUsd", 0.14)
            .put(
                "failureSummary",
                JSONObject()
                    .put("category", category)
                    .put("paragraph", paragraph)
                    .put("nextStep", nextStep)
                    .put("resumable", resumable),
            )

    @Test
    fun parseFailureSummaryReadsFullJobSummaryPayload() {
        val parsed = PersistentVpsRunnerClient.parseFailureSummary(fullJobSummaryPayload())
        assertNotNull(parsed)
        assertEquals("verify_failed", parsed!!.category)
        assertTrue(parsed.paragraph.startsWith("İş 'error' ile bitti:"))
        assertEquals(
            "Başarısız komutun çıktısındaki hatayı düzelterek WIP dalından kaldığı yerden sürdür.",
            parsed.nextStep,
        )
        assertTrue(parsed.resumable)
        assertTrue(parsed.hasContent)
    }

    @Test
    fun parseFailureSummaryReadsNonResumableAuthCategory() {
        val payload =
            fullJobSummaryPayload(
                status = "hard_stop",
                category = "auth",
                paragraph = "İş 'hard_stop' ile bitti: kimlik doğrulama/izin hatası.",
                nextStep = "Modelin API anahtarını veya GitHub iznini düzelt, sonra aynı görevi yeniden başlat.",
                resumable = false,
            )
        val parsed = PersistentVpsRunnerClient.parseFailureSummary(payload)!!
        assertEquals("auth", parsed.category)
        assertFalse(parsed.resumable)
        assertEquals("Kimlik doğrulama / izin", parsed.toVpsFailureSummary().categoryLabelTr())
    }

    @Test
    fun parseFailureSummaryHandlesPartialPayloadWithoutCategoryOrResumable() {
        val partial =
            JSONObject()
                .put(
                    "failureSummary",
                    JSONObject()
                        .put("paragraph", "  İş zaman aşımına uğradı.  ")
                        .put("nextStep", "  Görevi daraltıp tekrar dene.  "),
                )
        val parsed = PersistentVpsRunnerClient.parseFailureSummary(partial)!!
        assertEquals("İş zaman aşımına uğradı.", parsed.paragraph)
        assertEquals("Görevi daraltıp tekrar dene.", parsed.nextStep)
        assertEquals("", parsed.category)
        assertTrue(parsed.resumable)
        assertNull(parsed.toVpsFailureSummary().categoryLabelTr())
    }

    @Test
    fun parseFailureSummaryFailsSoftOnLegacyOrMalformedPayloads() {
        assertNull(PersistentVpsRunnerClient.parseFailureSummary(null))
        assertNull(PersistentVpsRunnerClient.parseFailureSummary(JSONObject()))
        assertNull(
            PersistentVpsRunnerClient.parseFailureSummary(
                JSONObject().put("status", "completed").put("message", "İş özeti · completed · 1 dosya"),
            ),
        )
        assertNull(
            PersistentVpsRunnerClient.parseFailureSummary(
                JSONObject().put("failureSummary", JSONObject.NULL),
            ),
        )
        assertNull(
            PersistentVpsRunnerClient.parseFailureSummary(
                JSONObject().put("failureSummary", "plain-string-not-object"),
            ),
        )
        assertNull(
            PersistentVpsRunnerClient.parseFailureSummary(
                JSONObject().put(
                    "failureSummary",
                    JSONObject()
                        .put("paragraph", "   ")
                        .put("nextStep", JSONObject.NULL)
                        .put("category", "unknown"),
                ),
            ),
        )
    }

    @Test
    fun jobEventJobSummaryExposesFailureSummaryAndDoesNotPrematurelyTerminateStream() {
        val json = fullJobSummaryPayload(status = "hard_stop")
        val evt =
            PersistentVpsRunnerClient.JobEvent(
                id = "42",
                type = "job_summary",
                data = json.toString(),
                json = json,
            )
        assertTrue(evt.isJobSummary)
        assertFalse(
            "job_summary advisory event must not terminate streamEvents before the real terminal event",
            evt.isTerminal,
        )
        val summary = evt.failureSummary
        assertNotNull(summary)
        assertEquals("verify_failed", summary!!.category)
        assertTrue(summary.nextStep.contains("WIP dalından"))

        // Explicit terminal=true is still respected if a runner sets it.
        val terminalSummaryJson = fullJobSummaryPayload(status = "error").put("terminal", true)
        val terminalEvt =
            PersistentVpsRunnerClient.JobEvent(
                id = "43",
                type = "job_summary",
                data = terminalSummaryJson.toString(),
                json = terminalSummaryJson,
            )
        assertTrue(terminalEvt.isTerminal)
    }

    @Test
    fun jobSummaryAndTelemetryParseOptionalFailureSummaryFailSoft() {
        val withSummary =
            PersistentVpsRunnerClient.JobSummary.fromJson(
                JSONObject()
                    .put("jobId", "job-fail-1")
                    .put("status", "error")
                    .put("terminal", true)
                    .put(
                        "failureSummary",
                        JSONObject()
                            .put("category", "rate_limit")
                            .put("paragraph", "429 limiti nedeniyle durdu.")
                            .put("nextStep", "Biraz bekleyip sürdür."),
                    ),
            )!!
        assertNotNull(withSummary.failureSummary)
        assertEquals("rate_limit", withSummary.failureSummary!!.category)

        val legacyJob =
            PersistentVpsRunnerClient.JobSummary.fromJson(
                JSONObject()
                    .put("jobId", "job-legacy")
                    .put("status", "error")
                    .put("terminal", true)
                    .put("lastError", "raw err"),
            )!!
        assertNull(legacyJob.failureSummary)
        assertEquals("raw err", legacyJob.lastError)

        val snap = PersistentVpsRunnerClient.parseTelemetry(fullJobSummaryPayload())
        assertNotNull(snap)
        assertNotNull(snap!!.failureSummary)
        assertEquals("verify_failed", snap.failureSummary!!.category)
    }

    @Test
    fun fetchJobFailureSummaryReadsPersistedJobSummarySseAndFailsSoftOn404() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val http =
                    OkHttpClient
                        .Builder()
                        .connectTimeout(2, TimeUnit.SECONDS)
                        .readTimeout(2, TimeUnit.SECONDS)
                        .build()
                val client =
                    PersistentVpsRunnerClient(
                        baseUrl = server.url("/").toString().trimEnd('/'),
                        token = "tok",
                        http = http,
                    )

                val summaryJson = fullJobSummaryPayload(status = "hard_stop", category = "timeout")
                val sseBody =
                    buildString {
                        append("id: 1\nevent: status\ndata: {\"message\":\"Başladı\"}\n\n")
                        append("id: 2\nevent: job_summary\ndata: $summaryJson\n\n")
                        append("id: 3\nevent: hard_stop\ndata: {\"status\":\"hard_stop\",\"terminal\":true}\n\n")
                    }
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody(sseBody),
                )
                val fetched = client.fetchJobFailureSummary("job-timeout-1")
                assertNotNull(fetched)
                assertEquals("timeout", fetched!!.category)
                assertTrue(fetched.paragraph.contains("doğrulama komutu başarısız"))

                server.enqueue(MockResponse().setResponseCode(404).setBody("""{"ok":false}"""))
                assertNull(client.fetchJobFailureSummary("job-missing"))

                val legacySse =
                    "id: 1\nevent: error\ndata: {\"status\":\"error\",\"terminal\":true,\"message\":\"boom\"}\n\n"
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody(legacySse),
                )
                assertNull(client.fetchJobFailureSummary("job-legacy-sse"))
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun vpsFailureSummaryPresentationHelpersFormatCleanly() {
        val next = "Başarısız komutun çıktısındaki hatayı düzelterek WIP dalından kaldığı yerden sürdür."
        val withSuffix =
            VpsFailureSummary(
                paragraph = "İş 'error' ile bitti: doğrulama komutu başarısız. Süre 2 dakika. Öneri: $next",
                nextStep = next,
                category = "verify_failed",
                resumable = true,
            )
        assertEquals("İş 'error' ile bitti: doğrulama komutu başarısız. Süre 2 dakika.", withSuffix.diagnosisBody())
        assertEquals("Doğrulama başarısız", withSuffix.categoryLabelTr())
        assertTrue(withSuffix.compactPreview(30).length <= 30)
        assertTrue(withSuffix.compactPreview(30).endsWith("…"))

        val distinctParagraph =
            VpsFailureSummary(
                paragraph = "Sunucu zaman aşımına uğradı.",
                nextStep = "Görevi daraltıp tekrar dene.",
                category = "timeout",
            )
        assertEquals("Sunucu zaman aşımına uğradı.", distinctParagraph.diagnosisBody())
        assertEquals("Zaman aşımı", distinctParagraph.categoryLabelTr())

        val allCategories =
            mapOf(
                "cancelled" to "İptal edildi",
                "auth" to "Kimlik doğrulama / izin",
                "quota" to "Kota / kredi bitti",
                "context_limit" to "Bağlam sınırı",
                "rate_limit" to "İstek sınırı (429)",
                "timeout" to "Zaman aşımı",
                "loop_breaker" to "Döngü kesici",
                "verify_failed" to "Doğrulama başarısız",
                "unknown" to "Bilinmeyen hata",
            )
        allCategories.forEach { (wire, expectedLabel) ->
            assertEquals(expectedLabel, VpsFailureSummary(category = wire).categoryLabelTr())
        }
        assertNull(VpsFailureSummary(category = "custom_unknown_code").categoryLabelTr())
    }

    @Test
    fun reduceVpsWheelEventStoresAndPreservesFailureSummaryAcrossTransitions() {
        val initial =
            WheelTelemetrySnapshot(
                activePrefixHash = "abc123",
                prefixCacheReuseRate = 0.75,
                parallelWorkerCount = 2,
                activeRing = WheelRing.OUTER_PARALLEL_WORKERS,
            )
        val summary =
            VpsFailureSummary(
                paragraph = "İş 'error' ile bitti: sağlayıcı istek sınırı (429).",
                nextStep = "Eşzamanlı işleri azalt, sonra WIP dalından kaldığı yerden sürdür.",
                category = "rate_limit",
                resumable = true,
            )

        // 1) job_summary with failureSummary updates failureSummary without clobbering wheel telemetry.
        val afterSummary =
            reduceVpsWheelEvent(
                current = initial,
                cacheInputTokens = 1_000L,
                cacheHitTokens = 750L,
                kind = "job_summary",
                delta = VpsWheelDelta(failureSummary = summary),
            )
        assertTrue(afterSummary.fromVps)
        assertFalse(afterSummary.failureChord)
        assertEquals(initial, afterSummary.state)
        assertEquals(1_000L, afterSummary.cacheInputTokens)
        assertEquals(750L, afterSummary.cacheHitTokens)
        assertEquals(summary, afterSummary.failureSummary)

        // 2) Subsequent wheel events preserve the previously captured failureSummary.
        val afterChord =
            reduceVpsWheelEvent(
                current = afterSummary.state,
                cacheInputTokens = afterSummary.cacheInputTokens,
                cacheHitTokens = afterSummary.cacheHitTokens,
                kind = "failure_chord",
                delta = VpsWheelDelta(),
                previousFailureSummary = afterSummary.failureSummary,
            )
        assertTrue(afterChord.failureChord)
        assertEquals(WheelRing.INNER_STRATEGY, afterChord.state.activeRing)
        assertEquals(summary, afterChord.failureSummary)

        // 3) Legacy/completed job_summary without failureSummary is fail-soft and keeps previous state.
        val afterLegacy =
            reduceVpsWheelEvent(
                current = afterChord.state,
                cacheInputTokens = afterChord.cacheInputTokens,
                cacheHitTokens = afterChord.cacheHitTokens,
                kind = "job_summary",
                delta = VpsWheelDelta(failureSummary = null),
                previousFailureSummary = afterChord.failureSummary,
            )
        assertFalse(afterLegacy.fromVps)
        assertEquals(afterChord.state, afterLegacy.state)
        assertEquals(summary, afterLegacy.failureSummary)

        // 4) Blank failureSummary on fresh state stays null (fail-soft).
        val afterBlank =
            reduceVpsWheelEvent(
                current = WheelTelemetrySnapshot(),
                cacheInputTokens = 0L,
                cacheHitTokens = 0L,
                kind = "job_summary",
                delta = VpsWheelDelta(failureSummary = VpsFailureSummary(paragraph = "  ", nextStep = "")),
            )
        assertFalse(afterBlank.fromVps)
        assertNull(afterBlank.failureSummary)
    }
}
