@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui.vps

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.report.CleanResultReport
import com.suarez.coder.report.ReportStatus
import com.suarez.coder.report.ResultSummaryFormatter
import com.suarez.coder.ui.Mono
import com.suarez.coder.ui.Plain
import com.suarez.coder.ui.VpsFailureSummary
import com.suarez.coder.ui.coder
import com.suarez.coder.ui.components.DisclosureSection
import com.suarez.coder.ui.components.ResultSummaryCard
import com.suarez.coder.ui.toVpsFailureSummary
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
    failureSummary: VpsFailureSummary? = null,
    liveDigest: List<String> = emptyList(),
) {
    val isRunning =
        when {
            detail != null -> !detail.isTerminal
            fallback != null -> !fallback.isTerminalState
            else -> false
        }
    val resolvedFailureSummary =
        (failureSummary ?: fallback?.failureSummary?.toVpsFailureSummary())?.takeIf { it.hasContent }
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
                (detail?.repo ?: fallback?.repo)?.ifBlank { "Sunucu işi" } ?: "Sunucu işi",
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
                Text("Rapor yükleniyor…", style = Plain.micro, color = coder.muted)
            }
        }
        if (notice.isNotBlank()) {
            Text(notice, style = Plain.micro, color = coder.muted, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        if (detail == null && fallback != null) {
            // Eski koşucu: detay endpoint'i yok; dialog tarafı temiz rapor kartını gösterir.
            return@Column
        }
        if (detail == null) return@Column

        if (isRunning) {
            RunningJobPane(
                detail = detail,
                liveStatus = liveStatus,
                liveLine = liveLine,
                liveDigest = liveDigest,
                onControl = onControl,
            )
        } else {
            TerminalJobPane(
                detail = detail,
                fallbackLastError = fallback?.lastError.orEmpty(),
                failureSummary = resolvedFailureSummary,
                onControl = onControl,
            )
        }
    }
}

/**
 * Yapılandırılmış Türkçe başarısızlık özeti kartı (`failureSummary`):
 * tek paragraf tanı, isteğe bağlı kategori rozeti, vurgulanmış "Sonraki Adım" önerisi ve
 * (uygunsa) tek dokunuşla "Devam Et" düğmesi.
 */
@Composable
fun VpsFailureSummaryCallout(
    summary: VpsFailureSummary,
    modifier: Modifier = Modifier,
    onResume: (() -> Unit)? = null,
) {
    val accent = MaterialTheme.colorScheme.error
    val categoryLabel = summary.categoryLabelTr()
    val diagnosis = summary.diagnosisBody()
    val nextStep = summary.nextStep.trim()
    Surface(
        modifier = modifier.fillMaxWidth().testTag("vps_failure_summary_callout"),
        shape = RoundedCornerShape(14.dp),
        color = accent.copy(alpha = 0.08f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.30f)),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = "Hata Özeti",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = accent,
                    modifier = Modifier.weight(1f),
                )
                if (!categoryLabel.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = accent.copy(alpha = 0.14f),
                        border = BorderStroke(0.6.dp, accent.copy(alpha = 0.35f)),
                    ) {
                        Text(
                            text = categoryLabel,
                            style = Plain.micro,
                            color = accent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }
            }
            if (diagnosis.isNotBlank()) {
                Text(
                    text = diagnosis,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    lineHeight = 18.sp,
                )
            }
            if (nextStep.isNotBlank()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                    border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "SONRAKİ ADIM",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.6.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = nextStep,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            lineHeight = 18.sp,
                        )
                    }
                }
            }
            if (onResume != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilledTonalButton(onClick = onResume) {
                        Text("Devam Et")
                    }
                }
            }
        }
    }
}

@Composable
private fun TerminalJobPane(
    detail: VpsJobDetail,
    fallbackLastError: String,
    failureSummary: VpsFailureSummary?,
    onControl: (PersistentVpsRunnerClient.JobControlAction) -> Unit,
) {
    val report = androidx.compose.runtime.remember(detail) { vpsDetailReport(detail) }
    ResultSummaryCard(
        report = report,
        title = detail.repo.ifBlank { "Sunucu işi" },
    )
    val st = detail.status.name.lowercase(java.util.Locale.US)
    val canResume = detail.isTerminal && (st == "failed" || st == "error" || st == "cancelled" || st == "canceled")
    if (failureSummary != null && failureSummary.hasContent) {
        VpsFailureSummaryCallout(
            summary = failureSummary,
            onResume = if (canResume) ({ onControl(PersistentVpsRunnerClient.JobControlAction.RESUME) }) else null,
        )
    } else {
        if (fallbackLastError.isNotBlank()) {
            VpsErrorBlock(rawError = fallbackLastError, stateKey = detail.jobId)
        }
        if (canResume) {
            TextButton(onClick = { onControl(PersistentVpsRunnerClient.JobControlAction.RESUME) }) {
                Text("Devam Et")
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
            Text("Kayıtlı olay yok.", style = Plain.micro, color = coder.muted)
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
    liveDigest: List<String>,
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
        style = Plain.micro,
        color = coder.muted,
        maxLines = 6,
        overflow = TextOverflow.Ellipsis,
    )
    if (liveDigest.isNotEmpty()) {
        Text(
            "Yerel özet",
            style = Plain.micro,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        liveDigest.forEach { line ->
            Text(line, style = Plain.micro, color = coder.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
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
        Text("Metrik henüz yok.", style = Plain.micro, color = coder.muted)
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            lines.forEach { (label, value) ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(label, style = Plain.micro, color = coder.muted, modifier = Modifier.weight(1f))
                    Text(
                        value,
                        style = Plain.micro,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
