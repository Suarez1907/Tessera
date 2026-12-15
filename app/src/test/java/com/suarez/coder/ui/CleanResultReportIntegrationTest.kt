package com.suarez.coder.ui

import com.suarez.coder.bots.VpsDeliveryReport
import com.suarez.coder.report.ReportStatus
import com.suarez.coder.report.ResultSummaryFormatter
import com.suarez.coder.report.TelemetryScrubber
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P4 UI sadeleştirme sözleşmesi: VPS teslimat kartı metni (ham telemetri dahil)
 * :core ResultSummaryFormatter'dan geçtiğinde birincil özet KV-cache/SHA-256/
 * stickyRoute/SSE gürültüsü içermez; gürültü yalnızca katlanık "Detaylar"
 * yükünde (sırlar maskeli) korunur.
 */
class CleanResultReportIntegrationTest {
    private val sha = "b".repeat(64)

    // Sahte sır örneği kaynakta tek parça literal olarak geçmez (secret-scanner yanlış pozitif önlemi).
    private val fakeGhp = "ghp" + "_" + "AbCdEf123456".repeat(3)

    private fun deliveryJson(): JSONObject =
        JSONObject()
            .put("prUrl", "https://github.com/Suarez1907/Tessera/pull/210")
            .put("branch", "feat/ui-simplification-and-clean-reports")
            .put("headSha", sha)
            .put("ciStatus", "SUCCESS")
            .put("localTest", "PASSED (8 test)")
            .put(
                "diffStat",
                "app/src/main/java/com/suarez/coder/ui/ChatScreen.kt | 30 ++--\n" +
                    "core/src/main/java/com/suarez/coder/report/TelemetryScrubber.kt | 120 ++++\n" +
                    "2 files changed, 150 insertions(+)",
            ).put("securityGate", "gitleaks temiz")
            .put("stopNote", "UI sadeleştirme tamamlandı")
            .put("telemetry", "KV-cache %93 · prefix sha256: $sha\nstickyRoute=https://34.1.2.3.sslip.io\ndata: {\"kind\":\"cache\"}")

    @Test
    fun primarySummaryIsCleanAndHumanReadable() {
        val card = VpsDeliveryReport.render(deliveryJson())
        // Ham kart telemetri gürültüsü içerir.
        assertTrue(card.contains("KV-cache %93"))
        assertTrue(card.contains(sha))

        val report = ResultSummaryFormatter.fromDeliveryCard(card)
        assertEquals(ReportStatus.SUCCESS, report.status)
        assertEquals(210, report.prNumber)
        assertEquals(2, report.changedFiles.size)
        assertEquals("SUCCESS", report.ciVerdict)
        assertTrue(report.testVerdict!!.startsWith("PASSED"))
        assertTrue(report.whatHappened.contains("Görev tamamlandı"))
        assertTrue(report.whatHappened.contains("UI sadeleştirme tamamlandı"))

        // Birincil yüzey + düz metin render gürültüsüz olmalı.
        val plain = report.renderPlainTr()
        for (primary in listOf(report.whatHappened, plain)) {
            assertFalse(primary.contains("KV-cache"))
            assertFalse(primary.contains(sha))
            assertFalse(primary.contains("stickyRoute"))
            assertFalse(primary.contains("data:"))
        }
        assertTrue(plain.contains("Ne yapıldı:"))
        assertTrue(plain.contains("Değişen dosyalar: 2"))
        assertTrue(plain.contains("Sonuç: Tamamlandı · PR #210"))
    }

    @Test
    fun detailsPayloadKeepsTelemetryButMasksSecrets() {
        val json = deliveryJson().put("telemetry", "KV-cache %93\nAuthorization: Bearer $fakeGhp")
        val card = VpsDeliveryReport.render(json)
        val report = ResultSummaryFormatter.fromDeliveryCard(card)

        // Detaylar yükü telemetriyi korur (katlanık bölümde gösterilir).
        assertTrue(report.detailsRaw.contains("KV-cache %93"))
        assertTrue(report.detailsRaw.contains(sha))
        // Sırlar Detaylar içinde bile maskeli.
        assertFalse(report.detailsRaw.contains(fakeGhp))
        assertTrue(report.detailsRaw.contains(TelemetryScrubber.MASK))
        assertTrue(report.redacted)
    }

    @Test
    fun emptyDeliveryProducesEmptyStatusReport() {
        val json =
            JSONObject()
                .put("prUrl", "")
                .put("branch", "")
                .put("headSha", "")
                .put("ciStatus", "")
                .put("localTest", "")
                .put("diffStat", "")
        val card = VpsDeliveryReport.render(json)
        assertTrue(VpsDeliveryReport.isEmptyDelivery(card))
        val report = ResultSummaryFormatter.fromDeliveryCard(card)
        assertEquals(ReportStatus.EMPTY, report.status)
        assertEquals(0, report.fileCount)
        assertTrue(report.whatHappened.contains("PR açılmadı"))
    }
}
