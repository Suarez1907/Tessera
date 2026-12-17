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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.report.CleanResultReport
import com.suarez.coder.report.ReportStatus
import com.suarez.coder.report.ResultSummaryFormatter
import com.suarez.coder.ui.agentroom.AgentRoomScreen
import com.suarez.coder.ui.components.DisclosureSection
import com.suarez.coder.ui.components.ResultSummaryCard
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraTone
import com.suarez.coder.ui.vps.JobCardLabels
import com.suarez.coder.ui.vps.VpsFailureSummaryCallout
import com.suarez.coder.ui.vps.VpsJobDetailPane
import com.suarez.coder.ui.vps.VpsJobFilter
import com.suarez.coder.ui.vps.vpsJobFilterMatches
import com.suarez.coder.vps.VpsJobStatus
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
    var agentRoomVisible by remember { mutableStateOf(false) }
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = { dialogVisible = true },
                    enabled = vpsConfigured,
                ) {
                    Text("İşleri Görüntüle")
                }
                FilledTonalButton(
                    onClick = { agentRoomVisible = true },
                    enabled = vpsConfigured,
                ) {
                    Text("Ajan Odası")
                }
            }
        }
    }
    if (dialogVisible) {
        VpsJobsDialog(
            vm = vm,
            onDismiss = { dialogVisible = false },
        )
    }
    if (agentRoomVisible) {
        Dialog(
            onDismissRequest = { agentRoomVisible = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            AgentRoomScreen(
                baseUrl = vm.settings.sandboxUrl,
                token = vm.settings.sandboxToken,
                onClose = { agentRoomVisible = false },
            )
        }
    }
}

/**
 * İş listesi dialog'u (P6): kalıcı TAM iş geçmişi (3'lük cap yok), hızlı durum filtre çipleri,
 * kompakt maliyet/performans rozetleri. Herhangi bir işe dokunmak (RUNNING / COMPLETED /
 * CANCELLED / FAILED) adanmış detay & rapor görünümünü açar; RUNNING işlerde canlı SSE akışı
 * + pause/resume/cancel bu görünümde bağlanır.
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
            TextButton(onClick = { if (ctl.selectedJobId != null) ctl.openJob(ctl.selectedJobId!!) else ctl.refresh() }) {
                Text("Yenile")
            }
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
        title = { Text(if (ctl.selectedJobId != null) "İş Raporu" else "VPS İşleri") },
        text = {
            val selectedId = ctl.selectedJobId
            if (selectedId != null) {
                val fallback = ctl.jobs.firstOrNull { it.jobId == selectedId }
                val selectedFailure = ctl.failureSummaryFor(selectedId, fallback)
                if (ctl.detail == null && !ctl.detailLoading && fallback != null && fallback.isTerminalState) {
                    // Eski koşucu (detay endpoint'i yok): temiz rapor kartı doğrudan dialog'da.
                    val fallbackStatus = VpsJobStatus.from(fallback.status, fallback.isTerminalState)
                    val canResumeFallback =
                        fallbackStatus == VpsJobStatus.FAILED ||
                            fallbackStatus == VpsJobStatus.CANCELLED ||
                            fallback.status.lowercase(Locale.US) in setOf("error", "failed", "cancelled", "canceled")
                    Column(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TextButton(onClick = { ctl.closeDetail() }) { Text("← Liste") }
                        val report = remember(fallback) { vpsJobCleanReport(fallback) }
                        ResultSummaryCard(
                            report = report,
                            title = fallback.repo.ifBlank { "VPS İşi" },
                        )
                        if (selectedFailure != null && selectedFailure.hasContent) {
                            VpsFailureSummaryCallout(
                                summary = selectedFailure,
                                onResume =
                                    if (canResumeFallback) {
                                        { ctl.resumeJob(selectedId) }
                                    } else {
                                        null
                                    },
                            )
                        }
                    }
                } else {
                    VpsJobDetailPane(
                        detail = ctl.detail,
                        fallback = fallback,
                        loading = ctl.detailLoading,
                        notice = ctl.detailNotice,
                        liveStatus = ctl.attachedStatus,
                        liveLine = ctl.attachedLive,
                        onBack = { ctl.closeDetail() },
                        onRetry = { ctl.openJob(selectedId) },
                        onControl = { action -> ctl.control(selectedId, action) },
                        modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                        failureSummary = selectedFailure,
                    )
                }
            } else {
                VpsJobsListPane(ctl = ctl)
            }
        },
    )
}

/** Filtre çipleri + TAM iş listesi (newest-first; sunucudan gelen tüm kalıcı geçmiş). */
@Composable
private fun VpsJobsListPane(ctl: VpsJobsController) {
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
        if (ctl.jobs.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                VpsJobFilter.entries.forEach { f ->
                    VpsFilterChip(label = f.label, selected = ctl.filter == f, onClick = { ctl.filter = f })
                }
            }
        }
        val visible =
            ctl.jobs.filter { job ->
                vpsJobFilterMatches(VpsJobStatus.from(job.status, job.isTerminalState), ctl.filter)
            }
        visible.forEach { job ->
            VpsJobRow(
                job = job,
                failureSummary = ctl.failureSummaryFor(job.jobId, job),
                onOpen = { ctl.openJob(job.jobId) },
                onResume = { ctl.resumeJob(job.jobId) },
            )
        }
    }
}

@Composable
private fun VpsFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.clickable { onClick() },
        shape = RoundedCornerShape(50),
        color =
            if (selected) {
                TesseraSpatialPalette.CockpitFg.copy(alpha = 0.18f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
            },
        border = BorderStroke(1.dp, TesseraSpatialPalette.CockpitFg.copy(alpha = if (selected) 0.5f else 0.2f)),
    ) {
        Text(
            label,
            style = Mono.micro,
            color = TesseraSpatialPalette.CockpitFg,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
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

/**
 * Liste kartı (P6): her durum için tek tip tıklanabilir kart. Terminal işlerde canlı akış
 * ipucu ASLA gösterilmez → "Raporu görmek için dokun". Ham `job-...` kimliği
 * ve prompt önizlemesi yalnızca katlanabilir "Detaylar" bölümünde; maliyet/performans rozetleri
 * (süre, $cost, cache %) doğrudan kartta.
 */
@Composable
private fun VpsJobRow(
    job: PersistentVpsRunnerClient.JobSummary,
    failureSummary: VpsFailureSummary?,
    onOpen: () -> Unit,
    onResume: () -> Unit,
) {
    val status = VpsJobStatus.from(job.status, job.isTerminalState)
    val badges =
        remember(job) {
            JobCardLabels.cardBadges(
                durationMs = job.durationMs,
                costUsd = job.costUsd,
                cacheHitPct = job.cacheHitPct,
                model = job.model,
            )
        }
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable { onOpen() },
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)),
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
                VpsJobStatusPill(label = job.status.ifBlank { "?" }, active = !job.isTerminalState)
            }
            if (badges.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    badges.forEach { badge ->
                        Text(
                            badge,
                            style = Mono.micro,
                            color = TesseraSpatialPalette.CockpitFg,
                            maxLines = 1,
                        )
                    }
                }
            }
            Text(
                formatJobAge(job.createdAtMs).ifBlank { "" },
                style = Mono.micro,
                color = coder.muted,
                maxLines = 1,
            )
            // KIRMIZI KURAL: terminal iş kartında canlı akış ipucu gösterilemez; ipucu
            // JobCardLabels.tapHint'ten gelir (terminal → "Raporu görmek için dokun").
            val isFailureOrCancelled =
                status == VpsJobStatus.FAILED ||
                    status == VpsJobStatus.CANCELLED ||
                    job.status.lowercase(Locale.US) in setOf("error", "failed", "cancelled", "canceled")
            if (isFailureOrCancelled && failureSummary != null && failureSummary.hasContent) {
                VpsFailureSummaryCompactPreview(summary = failureSummary)
            } else if (job.lastError.isNotBlank() && isFailureOrCancelled) {
                Text(
                    job.lastError,
                    style = Mono.micro,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (job.isTerminalState && isFailureOrCancelled) {
                TextButton(onClick = onResume) {
                    Text("Devam Et")
                }
            }
            Text(
                JobCardLabels.tapHint(status),
                style = Mono.micro,
                color = coder.muted,
                maxLines = 1,
            )
            // Ham iş kimliği ve prompt önizlemesi birincil yüzeyde gösterilmez.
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
            }
        }
    }
}

/** Liste satırı için kompakt Türkçe başarısızlık önizlemesi (`failureSummary`). */
@Composable
private fun VpsFailureSummaryCompactPreview(summary: VpsFailureSummary) {
    val accent = MaterialTheme.colorScheme.error
    val categoryLabel = summary.categoryLabelTr()
    val preview = summary.compactPreview()
    val nextStep = summary.nextStep.trim()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = accent.copy(alpha = 0.08f),
        border = BorderStroke(0.6.dp, accent.copy(alpha = 0.25f)),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (!categoryLabel.isNullOrBlank()) {
                Text(
                    categoryLabel,
                    style = Mono.micro,
                    fontWeight = FontWeight.SemiBold,
                    color = accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (preview.isNotBlank()) {
                Text(
                    preview,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (nextStep.isNotBlank()) {
                Text(
                    "Sonraki adım: $nextStep",
                    style = Mono.micro,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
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
