package com.suarez.coder.ui.vps

import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.report.ReportStatus
import com.suarez.coder.vps.VpsJobDetail
import com.suarez.coder.vps.VpsJobEvent
import com.suarez.coder.vps.VpsJobMetrics
import com.suarez.coder.vps.VpsJobStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P6 UI sözleşmesi: terminal iş kartları ASLA "Canlı akışa bağlanmak için dokun" demez,
 * her zaman "Raporu görmek için dokun" der; maliyet/performans rozetleri ve filtre çipleri
 * saf fonksiyonlarla doğrulanır; detay raporu maliyet metriklerini ve olay günlüğünü taşır.
 */
class JobCardLabelsTest {
    @Test
    fun terminal_jobs_never_show_live_stream_hint() {
        listOf("completed", "done", "cancelled", "canceled", "error", "failed", "interrupted", "hard_stop").forEach { raw ->
            val hint = JobCardLabels.tapHint(raw, terminalFlag = true)
            assertEquals(JobCardLabels.HINT_OPEN_REPORT, hint)
            assertEquals("Raporu görmek için dokun", hint)
            assertFalse(hint.contains("Canlı akışa bağlanmak için dokun"))
        }
        // terminal bayrağı olmasa bile durum metni terminal ise rapor ipucu verilir.
        assertEquals(JobCardLabels.HINT_OPEN_REPORT, JobCardLabels.tapHint("completed", terminalFlag = false))
        assertEquals(JobCardLabels.HINT_OPEN_REPORT, JobCardLabels.tapHint(VpsJobStatus.CANCELLED))
        assertEquals(JobCardLabels.HINT_OPEN_REPORT, JobCardLabels.tapHint(VpsJobStatus.FAILED))
    }

    @Test
    fun live_jobs_show_live_stream_hint() {
        listOf("running", "queued", "paused").forEach { raw ->
            assertEquals(JobCardLabels.HINT_ATTACH_LIVE, JobCardLabels.tapHint(raw, terminalFlag = false))
        }
    }

    @Test
    fun card_badges_are_compact_cost_and_performance() {
        val badges = JobCardLabels.cardBadges(durationMs = 750_000L, costUsd = 0.42, cacheHitPct = 37, model = "anthropic/claude-sonnet")
        assertEquals(listOf("12 dk", "$0.42", "cache %37", "claude-sonnet"), badges)
        // Veri yoksa rozet yok.
        assertTrue(JobCardLabels.cardBadges(0L, 0.0, 0, "").isEmpty())
        assertEquals("45 sn", JobCardLabels.formatDuration(45_000L))
        assertEquals("1 sa 5 dk", JobCardLabels.formatDuration(3_900_000L))
        assertEquals("$12.3", JobCardLabels.formatCost(12.34))
    }

    @Test
    fun filter_chips_partition_jobs_by_status() {
        assertTrue(vpsJobFilterMatches(VpsJobStatus.RUNNING, VpsJobFilter.ALL))
        assertTrue(vpsJobFilterMatches(VpsJobStatus.QUEUED, VpsJobFilter.RUNNING))
        assertFalse(vpsJobFilterMatches(VpsJobStatus.COMPLETED, VpsJobFilter.RUNNING))
        assertTrue(vpsJobFilterMatches(VpsJobStatus.COMPLETED, VpsJobFilter.COMPLETED))
        assertFalse(vpsJobFilterMatches(VpsJobStatus.FAILED, VpsJobFilter.COMPLETED))
        assertTrue(vpsJobFilterMatches(VpsJobStatus.CANCELLED, VpsJobFilter.CANCELLED_FAILED))
        assertTrue(vpsJobFilterMatches(VpsJobStatus.FAILED, VpsJobFilter.CANCELLED_FAILED))
        assertEquals(listOf("Tümü", "Çalışan", "Tamamlanan", "İptal/Hata"), VpsJobFilter.entries.map { it.label })
    }

    @Test
    fun detail_report_carries_summary_files_pr_and_metrics() {
        val detail =
            VpsJobDetail(
                jobId = "job-1",
                repo = "Suarez1907/coder",
                rawStatus = "completed",
                terminalFlag = true,
                startedAtMs = 1_000L,
                finishedAtMs = 61_000L,
                whatWasDone = "Ne yapıldı: P6 testi",
                changedFiles = listOf("a.kt", "b.kt"),
                prNumber = 7,
                prUrl = "https://github.com/Suarez1907/coder/pull/7",
                ciStatus = "success",
                localTest = "BUILD SUCCESSFUL",
                metrics =
                    VpsJobMetrics(
                        costUsd = 0.42,
                        model = "test-model",
                        turns = 7,
                        inputTokens = 1_000L,
                        outputTokens = 200L,
                        cachedTokens = 370L,
                        cacheHitPct = 37,
                        rateLimits429 = 1,
                        errorsCount = 2,
                        durationMs = 60_000L,
                    ),
                events = listOf(VpsJobEvent(1L, "completed", "bitti", 10L)),
            )
        val report = vpsDetailReport(detail)
        assertEquals(ReportStatus.SUCCESS, report.status)
        assertTrue(report.whatHappened.contains("P6 testi"))
        assertEquals(listOf("a.kt", "b.kt"), report.changedFiles)
        assertEquals("https://github.com/Suarez1907/coder/pull/7", report.prUrl)
        // Olay günlüğü ve jobId "Detaylar" ham yükünde.
        assertTrue(report.detailsRaw.contains("jobId: job-1"))
        assertTrue(report.detailsRaw.contains("[completed] bitti"))

        val lines = JobCardLabels.metricsLines(detail)
        val map = lines.toMap()
        assertEquals("$0.42", map["Maliyet"])
        assertEquals("1 dk", map["Süre"])
        assertEquals("7", map["Tur"])
        assertEquals("%37", map["KV-cache"])
        assertEquals("1", map["429 limiti"])
        assertEquals("2", map["Hata"])

        // İptal edilen iş → EMPTY raporu ama aynı maliyet bölümü.
        val cancelled = vpsDetailReport(detail.copy(rawStatus = "cancelled"))
        assertEquals(ReportStatus.EMPTY, cancelled.status)
    }

    @Test
    fun job_summary_model_exposes_badge_metrics() {
        val summary =
            PersistentVpsRunnerClient.JobSummary.fromJson(
                org.json
                    .JSONObject()
                    .put("jobId", "job-9")
                    .put("status", "completed")
                    .put("terminal", true)
                    .put("startedAtMs", 1_000L)
                    .put("finishedAtMs", 61_000L)
                    .put("costUsd", 0.42)
                    .put("cacheHitPct", 37)
                    .put("model", "m"),
            )
        requireNotNull(summary)
        assertEquals(60_000L, summary.durationMs)
        assertTrue(summary.isTerminalState)
        // "interrupted" da terminal sayılır (P6 restart işareti).
        val interrupted =
            PersistentVpsRunnerClient.JobSummary.fromJson(
                org.json
                    .JSONObject()
                    .put("jobId", "j")
                    .put("status", "interrupted"),
            )
        assertTrue(interrupted!!.isTerminalState)
        assertEquals(JobCardLabels.HINT_OPEN_REPORT, JobCardLabels.tapHint(interrupted.status, interrupted.terminal))
    }

    @Test
    fun dialog_source_never_hardcodes_live_hint_and_opens_report_for_all_jobs() {
        val dialog =
            File("src/main/java/com/suarez/coder/ui/VpsJobsDialog.kt").let {
                if (it.exists()) it else File("app/src/main/java/com/suarez/coder/ui/VpsJobsDialog.kt")
            }
        val text = dialog.readText()
        assertFalse(
            "Terminal iş kartı 'Canlı akışa bağlanmak için dokun' diyemez",
            text.contains("Canlı akışa bağlanmak için dokun"),
        )
        assertTrue("Kart ipucu JobCardLabels.tapHint'ten gelmeli", text.contains("JobCardLabels.tapHint"))
        assertTrue("Her işe dokunma detay görünümünü açmalı", text.contains("ctl.openJob(job.jobId)"))
        assertTrue("Filtre çipleri olmalı", text.contains("VpsJobFilter.entries"))
        assertTrue(
            "Tam liste: limit=0 ile yenileme",
            File("src/main/java/com/suarez/coder/ui/VpsJobsController.kt")
                .let {
                    if (it.exists()) it else File("app/src/main/java/com/suarez/coder/ui/VpsJobsController.kt")
                }.readText()
                .contains("listJobs(limit = 0)"),
        )
    }
}
