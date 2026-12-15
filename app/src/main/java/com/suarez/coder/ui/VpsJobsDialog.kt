@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.report.CleanResultReport
import com.suarez.coder.report.ReportStatus
import com.suarez.coder.report.ResultSummaryFormatter
import com.suarez.coder.ui.components.DisclosureSection
import com.suarez.coder.ui.components.ResultSummaryCard
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraTone
import java.util.Locale

/**
 * "VPS İşleri" giriş kartı (Cockpit): VPS koşucusundaki aktif + son işleri açar.
 * Telefon dışında (örn. MCP ile) başlatılan işler de bu listede görünür.
 */
@Composable
fun VpsJobsCard(
    vm: ChatViewModel,
    modifier: Modifier = Modifier,
) {
    val vpsConfigured = vm.isVpsConfiguredForAutopilot()
    var dialogVisible by remember { mutableStateOf(false) }
    val activeCount = vm.vpsJobs.jobs.count { !it.isTerminalState }

    TesseraSurfaceCard(modifier = modifier) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TesseraDuotoneIcon(
                    icon = Icons.Outlined.Dns,
                    tone = TesseraTone.COCKPIT,
                    boxSize = 32.dp,
                    iconSize = 17.dp,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        "VPS İşleri",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "MCP dahil dışarıdan başlatılan işler · canlı SSE + duraklat/sürdür/iptal",
                        style = Mono.micro,
                        color = TesseraSpatialPalette.CockpitFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (activeCount > 0) {
                    VpsJobStatusPill(label = "$activeCount aktif", active = true)
                }
            }
            if (!vpsConfigured) {
                Text(
                    "VPS bağlı değil. Ayarlar'dan sandbox adresini yapılandırın.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FilledTonalButton(
                onClick = { dialogVisible = true },
                enabled = vpsConfigured,
            ) {
                Text("İşleri Görüntüle")
            }
        }
    }
    if (dialogVisible) {
        VpsJobsDialog(
            vm = vm,
            onDismiss = { dialogVisible = false },
        )
    }
}

/**
 * İş listesi dialog'u: her satır bir iş özeti (`GET /v2/jobs`); satıra dokunmak canlı
 * `/v2/jobs/{jobId}/events` akışına bağlar ve pause/resume/cancel düğmelerini açar.
 */
@Composable
fun VpsJobsDialog(
    vm: ChatViewModel,
    onDismiss: () -> Unit,
) {
    val ctl = vm.vpsJobs
    LaunchedEffect(Unit) { ctl.refresh() }
    AlertDialog(
        onDismissRequest = {
            ctl.detach()
            onDismiss()
        },
        confirmButton = {
            TextButton(onClick = { ctl.refresh() }) { Text("Yenile") }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    ctl.detach()
                    onDismiss()
                },
            ) {
                Text("Kapat")
            }
        },
        title = { Text("VPS İşleri") },
        text = {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 480.dp)
                        .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (ctl.loading) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text("Yükleniyor…", style = Mono.micro, color = coder.muted)
                    }
                }
                if (ctl.unsupported) {
                    Text(
                        "Bu koşucu sürümü iş listesini desteklemiyor. VPS runner'ı güncelleyin; mevcut iş akışları etkilenmez.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (!ctl.loading && ctl.jobs.isEmpty()) {
                    Text(
                        "Henüz iş yok. POST /v2/jobs veya MCP ile başlatılan işler burada görünür.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ctl.notice
                    .takeIf { it.isNotBlank() }
                    ?.let {
                        Text(it, style = Mono.micro, color = coder.muted, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                ctl.jobs.forEach { job ->
                    VpsJobRow(
                        job = job,
                        attached = ctl.attachedJobId == job.jobId,
                        liveStatus = ctl.attachedStatus,
                        liveLine = ctl.attachedLive,
                        onToggleAttach = { ctl.attach(job.jobId) },
                        onControl = { action -> ctl.control(job.jobId, action) },
                    )
                }
            }
        },
    )
}

/**
 * Terminal durumdaki iş için temiz sonuç raporu: birincil yüzeyde ResultSummaryCard,
 * ham telemetri (jobId, prompt önizleme, durum) yalnızca "Detaylar" yükünde.
 */
internal fun vpsJobCleanReport(job: PersistentVpsRunnerClient.JobSummary): CleanResultReport {
    val statusLower = job.status.lowercase(Locale.US)
    val status =
        when {
            statusLower in setOf("completed", "done") -> ReportStatus.SUCCESS
            statusLower in setOf("error", "failed") -> ReportStatus.FAILED
            statusLower in setOf("cancelled", "canceled") -> ReportStatus.EMPTY
            job.isTerminalState -> ReportStatus.SUCCESS
            else -> ReportStatus.RUNNING
        }
    val repoLabel = job.repo.ifBlank { "VPS işi" }
    val branchPhrase =
        if (job.baseBranch.isNotBlank() && job.newBranch.isNotBlank()) " (${job.baseBranch} → ${job.newBranch})" else ""
    val what =
        when (status) {
            ReportStatus.SUCCESS -> "VPS işi tamamlandı: $repoLabel$branchPhrase üzerinde çalışıldı."
            ReportStatus.FAILED -> "VPS işi başarısız oldu: $repoLabel$branchPhrase."
            ReportStatus.EMPTY -> "VPS işi iptal edildi; değişiklik teslim edilmedi: $repoLabel$branchPhrase."
            ReportStatus.RUNNING -> "VPS işi çalışıyor: $repoLabel$branchPhrase."
            ReportStatus.PARTIAL -> "VPS işi kısmen tamamlandı: $repoLabel$branchPhrase."
        }
    val details =
        buildString {
            appendLine("jobId: ${job.jobId}")
            appendLine("Durum: ${job.status.ifBlank { "bilinmiyor" }}")
            if (job.promptPreview.isNotBlank()) appendLine("Prompt: ${job.promptPreview}")
        }.trim()
    return ResultSummaryFormatter.fromRun(
        whatHappened = what,
        status = status,
        rawDetails = details,
    )
}

@Composable
private fun VpsJobRow(
    job: PersistentVpsRunnerClient.JobSummary,
    attached: Boolean,
    liveStatus: String,
    liveLine: String,
    onToggleAttach: () -> Unit,
    onControl: (PersistentVpsRunnerClient.JobControlAction) -> Unit,
) {
    if (job.isTerminalState) {
        // Bitmiş işin sonuç yüzeyi temiz rapor kartıdır; ham telemetri kartın "Detaylar" bölümünde kalır.
        val report = remember(job) { vpsJobCleanReport(job) }
        ResultSummaryCard(
            report = report,
            title = job.repo.ifBlank { "VPS İşi" },
        )
        return
    }
    val status = if (attached && liveStatus.isNotBlank()) liveStatus else job.status
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable { onToggleAttach() },
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (attached) 0.55f else 0.3f),
        border =
            BorderStroke(
                1.dp,
                if (attached) TesseraSpatialPalette.CockpitFg.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.2f),
            ),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        job.repo.ifBlank { "VPS İşi" },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "${job.baseBranch} → ${job.newBranch}",
                        style = Mono.micro,
                        color = coder.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                VpsJobStatusPill(label = status.ifBlank { "?" }, active = true)
            }
            Text(
                formatJobAge(job.createdAtMs).ifBlank { "Çalışıyor…" },
                style = Mono.micro,
                color = coder.muted,
                maxLines = 1,
            )
            // Ham iş kimliği, prompt önizlemesi ve SSE akışı birincil yüzeyde gösterilmez.
            DisclosureSection(
                title = "Detaylar",
                stateKey = "vps_job_${job.jobId}",
            ) {
                Text(
                    "İş kimliği: ${job.jobId}",
                    style = Mono.micro,
                    color = coder.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (job.promptPreview.isNotBlank()) {
                    Text(
                        job.promptPreview,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (attached) {
                    Text(
                        liveLine.ifBlank { "Canlı akış bekleniyor…" },
                        style = Mono.micro,
                        color = TesseraSpatialPalette.CockpitFg,
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (attached) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { onControl(PersistentVpsRunnerClient.JobControlAction.PAUSE) }) {
                        Text("Duraklat")
                    }
                    TextButton(onClick = { onControl(PersistentVpsRunnerClient.JobControlAction.RESUME) }) {
                        Text("Sürdür")
                    }
                    TextButton(onClick = { onControl(PersistentVpsRunnerClient.JobControlAction.CANCEL) }) {
                        Text("İptal")
                    }
                }
            } else {
                Text(
                    "Canlı akışa bağlanmak için dokun",
                    style = Mono.micro,
                    color = coder.muted,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun VpsJobStatusPill(
    label: String,
    active: Boolean,
) {
    Surface(
        shape = RoundedCornerShape(50),
        color =
            if (active) {
                TesseraSpatialPalette.CockpitFg.copy(alpha = 0.18f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
        border = BorderStroke(1.dp, TesseraSpatialPalette.CockpitFg.copy(alpha = if (active) 0.5f else 0.25f)),
    ) {
        Text(
            label.uppercase(Locale.US),
            style = Mono.micro,
            color = TesseraSpatialPalette.CockpitFg,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

/** Kısa göreli yaş metni ("12 dk önce"); 0 → boş. */
private fun formatJobAge(createdAtMs: Long): String {
    if (createdAtMs <= 0L) return ""
    val diff = (System.currentTimeMillis() - createdAtMs).coerceAtLeast(0L)
    return when {
        diff < 60_000L -> "${diff / 1_000L} sn önce"
        diff < 3_600_000L -> "${diff / 60_000L} dk önce"
        diff < 86_400_000L -> "${diff / 3_600_000L} sa önce"
        else -> "${diff / 86_400_000L} gün önce"
    }
}
