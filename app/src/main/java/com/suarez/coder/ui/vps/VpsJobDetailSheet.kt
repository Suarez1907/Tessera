@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui.vps

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.report.CleanResultReport
import com.suarez.coder.report.ReportStatus
import com.suarez.coder.report.ResultSummaryFormatter
import com.suarez.coder.ui.Mono
import com.suarez.coder.ui.coder
import com.suarez.coder.ui.components.DisclosureSection
import com.suarez.coder.ui.components.ResultSummaryCard
import com.suarez.coder.vps.VpsJobDetail
import com.suarez.coder.vps.VpsJobStatus

/**
 * P6 iş detayı & raporu: terminal işlerde temiz ResultSummaryCard ("Ne yapıldı", değişen
 * dosyalar, tıklanabilir PR, test/CI sonucu) + "Maliyet & Performans" bölümü + varsayılan
 * KAPALI "Detaylar" (kayıtlı olay günlüğü + ham jobId). RUNNING işlerde canlı SSE faz
 * ilerlemesi, değişen dosyalar, canlı sayaçlar ve Duraklat/Sürdür/İptal kontrolleri.
 */

/** Detay payload'ından temiz sonuç raporu üretir (saf fonksiyon; birim testle doğrulanır). */
internal fun vpsDetailReport(detail: VpsJobDetail): CleanResultReport {
    val status =
        when (detail.status) {
            VpsJobStatus.COMPLETED -> ReportStatus.SUCCESS
            VpsJobStatus.FAILED -> ReportStatus.FAILED
            VpsJobStatus.CANCELLED -> ReportStatus.EMPTY
            else -> ReportStatus.RUNNING
        }
    val rawDetails =
        buildString {
            appendLine("jobId: ${detail.jobId}")
            appendLine("Durum: ${detail.rawStatus.ifBlank { "bilinmiyor" }}")
            if (detail.promptPreview.isNotBlank()) appendLine("Prompt: ${detail.promptPreview}")
            detail.events.takeLast(80).forEach { evt ->
                appendLine("[${evt.type}] ${evt.message}")
            }
        }.trim()
    return ResultSummaryFormatter.fromRun(
        whatHappened = detail.humanSummary,
        changedFiles = detail.changedFiles,
        status = status,
        prUrl = detail.prUrl.takeIf { it.isNotBlank() },
        testVerdict = detail.localTest.takeIf { it.isNotBlank() },
        ciVerdict = detail.ciStatus.takeIf { it.isNotBlank() },
        rawDetails = rawDetails,
    )
}

@Composable
fun VpsJobDetailPane(
    detail: VpsJobDetail?,
    fallback: PersistentVpsRunnerClient.JobSummary?,
    loading: Boolean,
    notice: String,
    liveStatus: String,
    liveLine: String,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onControl: (PersistentVpsRunnerClient.JobControlAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isRunning =
        when {
            detail != null -> !detail.isTerminal
            fallback != null -> !fallback.isTerminalState
            else -> false
        }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text("← Liste") }
            Text(
                (detail?.repo ?: fallback?.repo)?.ifBlank { "VPS İşi" } ?: "VPS İşi",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onRetry) { Text("Yenile") }
        }
        if (loading && detail == null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Text("Rapor yükleniyor…", style = Mono.micro, color = coder.muted)
            }
        }
        if (notice.isNotBlank()) {
            Text(notice, style = Mono.micro, color = coder.muted, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        if (detail == null && fallback != null) {
            // Eski koşucu: detay endpoint'i yok; dialog tarafı temiz rapor kartını gösterir.
            return@Column
        }
        if (detail == null) return@Column

        if (isRunning) {
            RunningJobPane(detail = detail, liveStatus = liveStatus, liveLine = liveLine, onControl = onControl)
        } else {
            TerminalJobPane(detail = detail)
        }
    }
}

@Composable
private fun TerminalJobPane(detail: VpsJobDetail) {
    val report = androidx.compose.runtime.remember(detail) { vpsDetailReport(detail) }
    ResultSummaryCard(
        report = report,
        title = detail.repo.ifBlank { "VPS İşi" },
    )
    if (detail.lastError.isNotBlank()) {
        Text(
            detail.lastError,
            style = Mono.micro,
            color = MaterialTheme.colorScheme.error,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
        )
    }
    val st = detail.status.name.lowercase(java.util.Locale.US)
    if (detail.isTerminal && (st == "failed" || st == "error" || st == "cancelled" || st == "canceled")) {
        TextButton(onClick = { onControl(PersistentVpsRunnerClient.JobControlAction.RESUME) }) {
            Text("Devam Et")
        }
    }

    if (detail.costUsd > 0 || detail.cacheHitPct > 0) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (detail.costUsd > 0) {
                Text(String.format(java.util.Locale.US, "$%.2f", detail.costUsd), style = Mono.micro, color = coder.muted)
            }
            if (detail.cacheHitPct > 0) {
                Text("%${detail.cacheHitPct} cache", style = Mono.micro, color = coder.muted)
            }
        }
    }
    MetricsSection(detail = detail)
    // Varsayılan KAPALI: kayıtlı olay günlüğü + ham jobId yalnızca "Detaylar" içinde.
    DisclosureSection(
        title = "Detaylar",
        stateKey = "vps_job_detail_${detail.jobId}",
    ) {
        Text(
            "İş kimliği: ${detail.jobId}",
            style = Mono.micro,
            color = coder.muted,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (detail.promptPreview.isNotBlank()) {
            Text(
                detail.promptPreview,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 6,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (detail.events.isEmpty()) {
            Text("Kayıtlı olay yok.", style = Mono.micro, color = coder.muted)
        } else {
            Column(
                modifier =
                    Modifier
                        .heightIn(max = 220.dp)
                        .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                detail.events.forEach { evt ->
                    Text(
                        "[${evt.type}] ${evt.message}",
                        style = Mono.micro,
                        color = coder.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun RunningJobPane(
    detail: VpsJobDetail,
    liveStatus: String,
    liveLine: String,
    onControl: (PersistentVpsRunnerClient.JobControlAction) -> Unit,
) {
    val status = liveStatus.ifBlank { detail.rawStatus }
    Text(
        "Durum: ${status.ifBlank { "?" }} · canlı SSE akışı",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
        liveLine.ifBlank { "Canlı akış bekleniyor…" },
        style = Mono.micro,
        color = coder.muted,
        maxLines = 6,
        overflow = TextOverflow.Ellipsis,
    )
    if (detail.changedFiles.isNotEmpty()) {
        Text(
            "Değişen dosyalar (${detail.changedFiles.size}):",
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
        )
        Column(
            modifier = Modifier.heightIn(max = 140.dp).verticalScroll(rememberScrollState()),
        ) {
            detail.changedFiles.forEach { path ->
                Text(path, style = Mono.micro, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    if (detail.costUsd > 0 || detail.cacheHitPct > 0) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (detail.costUsd > 0) {
                Text(String.format(java.util.Locale.US, "$%.2f", detail.costUsd), style = Mono.micro, color = coder.muted)
            }
            if (detail.cacheHitPct > 0) {
                Text("%${detail.cacheHitPct} cache", style = Mono.micro, color = coder.muted)
            }
        }
    }
    MetricsSection(detail = detail)
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = { onControl(PersistentVpsRunnerClient.JobControlAction.PAUSE) }) { Text("Duraklat") }
        TextButton(onClick = { onControl(PersistentVpsRunnerClient.JobControlAction.RESUME) }) { Text("Sürdür") }
        TextButton(onClick = { onControl(PersistentVpsRunnerClient.JobControlAction.CANCEL) }) { Text("İptal") }
    }
}

/** "Maliyet & Performans" bölümü: $cost, model(ler), süre, turns, KV-cache %, token'lar, 429/hata. */
@Composable
private fun MetricsSection(detail: VpsJobDetail) {
    val lines = androidx.compose.runtime.remember(detail) { JobCardLabels.metricsLines(detail) }
    Text(
        "Maliyet & Performans",
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
    )
    if (lines.isEmpty()) {
        Text("Metrik henüz yok.", style = Mono.micro, color = coder.muted)
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            lines.forEach { (label, value) ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(label, style = Mono.micro, color = coder.muted, modifier = Modifier.weight(1f))
                    Text(
                        value,
                        style = Mono.micro,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
