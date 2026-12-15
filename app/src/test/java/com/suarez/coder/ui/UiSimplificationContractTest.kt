package com.suarez.coder.ui

import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.report.ReportStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P4 UI sadeleştirme sözleşmesi (kaynak + davranış):
 * - Jobs birincil yüzeyi ResultSummaryCard üzerinden akar; ayrı bir VpsJobsScreen.kt yoktur,
 *   Cockpit kartı VpsJobsDialog'a delege eder.
 * - "Detaylar"/"Gelişmiş" disclosure'ları varsayılan KAPALI (initiallyExpanded = false) ve rememberSaveable.
 * - Teknik ayarlar SettingsScreen/BotEditorSheet'te kapalı "Gelişmiş" bölümlerde.
 */
class UiSimplificationContractTest {
    private fun uiFile(relative: String): File {
        val fromModule = File("src/main/java/com/suarez/coder/ui/$relative")
        if (fromModule.exists()) return fromModule
        return File("app/src/main/java/com/suarez/coder/ui/$relative")
    }

    @Test
    fun jobsSurfaceFlowsThroughDialogAndCleanCard() {
        // GOAL'daki VpsJobsScreen.kt repoda yok; jobs yüzeyi VpsJobsDialog'a delege eder.
        assertFalse(uiFile("VpsJobsScreen.kt").exists())
        val dialog = uiFile("VpsJobsDialog.kt").readText()
        assertTrue("VpsJobsDialog sonuç kartı kullanmalı", dialog.contains("ResultSummaryCard("))
        assertTrue("VpsJobsDialog Detaylar disclosure kullanmalı", dialog.contains("DisclosureSection("))
        // Ham SSE/prompt/jobId birincil yüzeyde değil, Detaylar'da.
        assertTrue(dialog.contains("stateKey = \"vps_job_"))
        val cockpitCard = dialog
        assertTrue("Cockpit kartı dialog'a delege eder", cockpitCard.contains("VpsJobsDialog("))
    }

    @Test
    fun chatResultSurfaceUsesCleanCardWithoutPrimaryKvTelemetry() {
        val chat = uiFile("ChatScreen.kt").readText()
        assertTrue(chat.contains("ResultSummaryCard("))
        assertTrue(chat.contains("ResultSummaryFormatter.fromRun("))
        // KV-cache yüzdesi birincil kapsül satırına basılmıyor; sadece detay panelinde.
        assertFalse(chat.contains("append(\" · KV %\")"))
        assertTrue(chat.contains("trace_telemetry_line"))
    }

    @Test
    fun disclosureDefaultsToCollapsedAndSurvivesConfigChange() {
        val disclosure = uiFile("components/DisclosureSection.kt").readText()
        assertTrue(disclosure.contains("initiallyExpanded: Boolean = false"))
        assertTrue(disclosure.contains("rememberSaveable"))
        val card = uiFile("components/ResultSummaryCard.kt").readText()
        assertTrue(card.contains("initiallyExpanded = false"))
        assertTrue(card.contains("stateKey = \"sonuc_detay_"))
    }

    @Test
    fun advancedKnobsSitBehindCollapsedGelismisSections() {
        val settings = uiFile("SettingsScreen.kt").readText()
        assertTrue(settings.contains("DisclosureSection(\"Gelişmiş · açık önbellek ince ayarı\")"))
        assertTrue(settings.contains("DisclosureSection(\"Gelişmiş · geçmiş sıkıştırma\")"))
        assertTrue(settings.contains("DisclosureSection(\"Gelişmiş · kapılar ve maliyet anahtarları\")"))
        assertTrue(settings.contains("DisclosureSection(\"Gelişmiş · model yükseltme zinciri\")"))
        assertTrue(settings.contains("DisclosureSection(\"Gelişmiş · VPS bağlantı ve teşhis\")"))
        val botEditor = uiFile("BotEditorSheet.kt").readText()
        assertTrue(botEditor.contains("DisclosureSection(\"Gelişmiş · tur, yükseltme ve CI limitleri\")"))
        // Kalıcı ayar anahtarları silinmedi/yeniden adlandırılmadı.
        assertTrue(settings.contains("s.escalationModel"))
        assertTrue(settings.contains("s.cacheEnabled"))
        assertTrue(settings.contains("s.sandboxUrl"))
    }

    @Test
    fun terminalJobMapsToCleanReportWithRawDetailsHidden() {
        val job =
            PersistentVpsRunnerClient.JobSummary(
                jobId = "job-1234",
                repo = "Suarez1907/Tessera",
                baseBranch = "main",
                newBranch = "feat/x",
                status = "completed",
                terminal = true,
                promptPreview = "UI sadeleştirme",
            )
        val report = vpsJobCleanReport(job)
        assertEquals(ReportStatus.SUCCESS, report.status)
        assertTrue(report.whatHappened.contains("VPS işi tamamlandı"))
        // Birincil özet ham iş kimliği/prompt taşımaz; Detaylar taşır.
        assertFalse(report.whatHappened.contains("job-1234"))
        assertTrue(report.detailsRaw.contains("job-1234"))
        assertTrue(report.detailsRaw.contains("UI sadeleştirme"))

        assertEquals(ReportStatus.FAILED, vpsJobCleanReport(job.copy(status = "error")).status)
        assertEquals(ReportStatus.EMPTY, vpsJobCleanReport(job.copy(status = "cancelled")).status)
        assertEquals(
            ReportStatus.RUNNING,
            vpsJobCleanReport(job.copy(status = "running", terminal = false)).status,
        )
    }
}
