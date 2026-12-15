package com.suarez.coder.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResultSummaryFormatterTest {
    private val sha = "f".repeat(64)

    // Sahte sır örneği kaynakta tek parça literal olarak geçmez (secret-scanner yanlış pozitif önlemi).
    private val fakeGhp = "ghp" + "_" + "AbCdEf123456".repeat(3)

    private val deliveryCard =
        """
        Teslimat tamamlandı
        PR: https://github.com/Suarez1907/Tessera/pull/205
        Dal: feat/ui-simplification-and-clean-reports
        Commit: $sha
        GitHub CI: SUCCESS
        Test: PASSED (12 test)
        Dosyalar: app/src/main/java/com/suarez/coder/ui/ChatScreen.kt | 42 ++--
        core/src/main/java/com/suarez/coder/report/TelemetryScrubber.kt | 88 +++++
        2 files changed, 100 insertions(+), 30 deletions(-)
        Güvenlik: gitleaks temiz
        NPU tasarrufu: yok
        Not: UI sadeleştirme tamamlandı.
        KV-cache %91 · prefix sha256: $sha
        stickyRoute=https://34.12.5.6.sslip.io/runner
        data: {"kind":"cache"}
        Authorization: Bearer $fakeGhp
        """.trimIndent()

    @Test
    fun primarySummaryIsCleanHumanTurkish() {
        val report = ResultSummaryFormatter.fromDeliveryCard(deliveryCard)
        val what = report.whatHappened
        assertTrue(what.contains("Görev tamamlandı"))
        assertTrue(what.contains("PR açıldı"))
        // Birincil yüzey telemetri gürültüsü içermez.
        assertFalse(what.contains("KV"))
        assertFalse(what.contains(sha))
        assertFalse(what.contains("stickyRoute"))
        assertFalse(what.contains("data:"))
        assertFalse(what.contains("ghp_"))
    }

    @Test
    fun changedFilesAndPrAreSurfaced() {
        val report = ResultSummaryFormatter.fromDeliveryCard(deliveryCard)
        assertEquals(ReportStatus.SUCCESS, report.status)
        assertEquals(2, report.changedFiles.size)
        assertTrue(report.changedFiles.any { it.endsWith("ChatScreen.kt") })
        assertTrue(report.changedFiles.any { it.endsWith("TelemetryScrubber.kt") })
        assertEquals(2, report.fileCount)
        assertEquals(205, report.prNumber)
        assertEquals("https://github.com/Suarez1907/Tessera/pull/205", report.prUrl)
        assertEquals("SUCCESS", report.ciVerdict)
        assertTrue(report.testVerdict!!.startsWith("PASSED"))
    }

    @Test
    fun telemetryIsPreservedInsideDetailsPayloadButSecretsMasked() {
        val report = ResultSummaryFormatter.fromDeliveryCard(deliveryCard)
        // Detaylar yükü ham telemetriyi korur.
        assertTrue(report.detailsRaw.contains("KV-cache %91"))
        assertTrue(report.detailsRaw.contains(sha))
        assertTrue(report.detailsRaw.contains("stickyRoute"))
        assertTrue(report.detailsRaw.contains("data:"))
        // Sırlar Detaylar içinde bile maskeli.
        assertFalse(report.detailsRaw.contains(fakeGhp))
        assertTrue(report.detailsRaw.contains(TelemetryScrubber.MASK))
        assertTrue(report.redacted)
    }

    @Test
    fun emptyDeliveryCardMapsToEmptyStatus() {
        val card =
            """
            Teslimat yok — değişiklik yapılmadı, PR açılmadı
            PR: yok
            Dal: yok
            Commit: yok
            GitHub CI: SKIPPED
            Test: yok
            Dosyalar: yok
            Güvenlik: yok
            """.trimIndent()
        val report = ResultSummaryFormatter.fromDeliveryCard(card)
        assertEquals(ReportStatus.EMPTY, report.status)
        assertNull(report.prUrl)
        assertEquals(0, report.fileCount)
        assertTrue(report.whatHappened.contains("değişikliği yapılmadı"))
    }

    @Test
    fun failingChecksDowngradeStatus() {
        val partial = deliveryCard.replace("GitHub CI: SUCCESS", "GitHub CI: FAILURE") + "\nKırmızı kontroller: core/test"
        val reportPartial = ResultSummaryFormatter.fromDeliveryCard(partial)
        assertEquals(ReportStatus.PARTIAL, reportPartial.status)
        assertTrue(reportPartial.whatHappened.contains("kısmen"))

        val noPr =
            """
            Teslimat tamamlandı
            PR: yok
            Dal: feat/x
            Commit: yok
            GitHub CI: FAILURE
            Test: FAILED
            Dosyalar: yok
            """.trimIndent()
        assertEquals(ReportStatus.FAILED, ResultSummaryFormatter.fromDeliveryCard(noPr).status)
    }

    @Test
    fun fromRunScrubsPrimaryFieldsButKeepsDetails() {
        val raw =
            """
            step 1: patch_file {"path":"Foo.kt"}
            KV-cache %77
            prefix sha256: $sha
            Derleme yeşil, testler geçti.
            """.trimIndent()
        val report =
            ResultSummaryFormatter.fromRun(
                whatHappened = "Foo.kt düzeltildi. KV-cache %77 · stickyRoute=host",
                changedFiles = listOf("app/Foo.kt"),
                status = ReportStatus.SUCCESS,
                prUrl = "https://github.com/o/r/pull/7",
                testVerdict = "PASSED",
                ciVerdict = "SUCCESS",
                rawDetails = raw,
            )
        assertFalse(report.whatHappened.contains("KV-cache"))
        assertFalse(report.whatHappened.contains("stickyRoute"))
        assertTrue(report.whatHappened.contains("Foo.kt düzeltildi"))
        assertEquals(7, report.prNumber)
        assertTrue(report.detailsRaw.contains("KV-cache %77"))
        assertTrue(report.detailsRaw.contains(sha))
        // Ham adım dökümü Detaylar'da korunur (birincil özetten atılmıştı).
        assertTrue(report.detailsRaw.contains("step 1: patch_file"))
        assertFalse(report.whatHappened.contains("patch_file"))
    }

    @Test
    fun fromRunFallsBackToGeneratedSummaryWhenWhatIsOnlyNoise() {
        val report =
            ResultSummaryFormatter.fromRun(
                whatHappened = "KV-cache %87\nstickyRoute=host",
                changedFiles = listOf("a.kt", "b.kt"),
                status = ReportStatus.SUCCESS,
                prUrl = null,
            )
        assertTrue(report.whatHappened.contains("Görev tamamlandı"))
        assertTrue(report.whatHappened.contains("2 dosya güncellendi"))
    }

    @Test
    fun renderPlainTrHasThreeCleanSections() {
        val report = ResultSummaryFormatter.fromDeliveryCard(deliveryCard)
        val plain = report.renderPlainTr()
        assertTrue(plain.contains("Ne yapıldı:"))
        assertTrue(plain.contains("Değişen dosyalar: 2"))
        assertTrue(plain.contains("Sonuç: Tamamlandı · PR #205 · Test: PASSED"))
        assertFalse(plain.contains(sha))
        assertFalse(plain.contains("KV-cache"))
    }

    @Test
    fun primaryTextCarriesNoPercentHttpOrJsonBrace() {
        val report = ResultSummaryFormatter.fromDeliveryCard(deliveryCard)
        val primaries = listOf(report.whatHappened, report.renderPlainTr(), report.changedFiles.joinToString("\n"))
        for (t in primaries) {
            assertFalse(t.contains("%"))
            assertFalse(t.contains("http"))
            assertFalse(t.contains("{"))
            assertFalse(t.contains(sha))
        }
    }

    @Test
    fun detailsPayloadIsVerbatimWhenNoSecrets() {
        val report =
            ResultSummaryFormatter.fromRun(
                whatHappened = "Derleme yeşil.",
                rawDetails = "KV-cache %77\nhttps://host/log\n{\"step\":2}",
            )
        assertEquals("KV-cache %77\nhttps://host/log\n{\"step\":2}", report.detailsRaw)
        assertFalse(report.redacted)
    }

    @Test
    fun prLinkWithoutNumberRendersSchemelessInPlainText() {
        val report =
            ResultSummaryFormatter.fromRun(
                whatHappened = "İş bitti.",
                prUrl = "https://github.com/o/r/pulls", // PR no içermeyen bağ
            )
        val plain = report.renderPlainTr()
        assertFalse(plain.contains("http"))
        assertTrue(plain.contains("PR: github.com/o/r/pulls"))
    }

    @Test
    fun parseDiffStatFilesHandlesBinAndSummaryLines() {
        val stat =
            """
            app/build.gradle.kts | 4 +-
            docs/logo.png | Bin 0 -> 1234 bytes
            2 files changed, 4 insertions(+)
            """.trimIndent()
        val files = ResultSummaryFormatter.parseDiffStatFiles(stat)
        assertEquals(listOf("app/build.gradle.kts", "docs/logo.png"), files)
    }
}
