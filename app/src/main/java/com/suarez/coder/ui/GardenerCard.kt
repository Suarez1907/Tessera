@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Eco
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.PauseCircleOutline
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.execution.PersistentVpsRunnerClient.GardenerReportSnapshot
import com.suarez.coder.execution.PersistentVpsRunnerClient.GardenerRunResult
import com.suarez.coder.execution.PersistentVpsRunnerClient.GardenerStatusSnapshot
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraTone

/** Gardener modları: (wire değeri, Türkçe etiket). */
val GARDENER_MODE_OPTIONS: List<Pair<String, String>> =
    listOf(
        "FULL_OVERNIGHT" to "Tam Tarama",
        "RED_TEAM_ONLY" to "Red-Team",
        "REPO_HYGIENE_ONLY" to "Hijyen",
    )

/** Durum rozeti etiketi: Hazır / Çalışıyor / Duraklatıldı (VPS yoksa ayrı uyarı). */
fun gardenerStatusLabel(
    status: GardenerStatusSnapshot?,
    vpsConfigured: Boolean,
): String =
    when {
        !vpsConfigured -> "VPS Bağlı Değil"
        status?.paused == true -> "Duraklatıldı"
        status?.running == true -> "Çalışıyor"
        else -> "Hazır"
    }

/**
 * 200/409/422/502 sonuçlarını kısa, sırsız Türkçe bildirime çevirir.
 * [secrets] verilirse sunucu metnindeki kimlik bilgileri de maskelenir.
 */
fun gardenerRunNotice(
    result: GardenerRunResult,
    secrets: List<String> = emptyList(),
): String {
    val safeError =
        result.error
            ?.let { PersistentVpsRunnerClient.redactGardenerSecrets(it, secrets) }
            ?.takeIf { it.isNotBlank() }
    return when (result.status) {
        "COMPLETED" -> {
            val report = result.report
            if (report != null) {
                "Tarama tamamlandı: ${report.newFindingCount} yeni bulgu · ${report.scannedFiles} dosya tarandı."
            } else {
                "Tarama tamamlandı."
            }
        }

        "PAUSED" -> {
            safeError?.let { "Gardener duraklatıldı: $it" } ?: "Gardener duraklatıldı. Önce devam ettirin."
        }

        "ALREADY_RUNNING" -> {
            "Gardener zaten çalışıyor${result.currentRunId.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""}."
        }

        "INVALID" -> {
            safeError?.let { "Geçersiz istek: $it" } ?: "Geçersiz gardener isteği."
        }

        else -> {
            safeError ?: "Gardener taraması başarısız."
        }
    }
}

/** ViewModel'e bağlı kart; açılışta ve ayar değişiminde arka planda durum/rapor yeniler. */
@Composable
fun RepoGardenerCard(
    vm: ChatViewModel,
    modifier: Modifier = Modifier,
) {
    val settingsTick = vm.settingsVersion
    val vpsConfigured = vm.isVpsConfiguredForAutopilot()
    LaunchedEffect(settingsTick, vpsConfigured) {
        if (vpsConfigured) vm.refreshGardener()
    }
    RepoGardenerCard(
        status = vm.gardenerStatus,
        reports = vm.gardenerReports,
        busy = vm.gardenerBusy,
        notice = vm.gardenerNotice,
        selectedMode = vm.gardenerMode,
        vpsConfigured = vpsConfigured,
        onModeSelected = { vm.gardenerMode = it },
        onRun = { vm.runGardenerNow() },
        onPause = { vm.pauseGardenerNow() },
        onResume = { vm.resumeGardenerNow() },
        onRefresh = { vm.refreshGardener() },
        modifier = modifier,
    )
}

/**
 * Gece Red-Team & Repo Bahçıvanı kartı (state-hoisted; test edilebilir).
 * Yalnızca Draft PR üretir: `allowAutoMerge=false`, `blockMain=true` her zaman gösterilir.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RepoGardenerCard(
    status: GardenerStatusSnapshot?,
    reports: List<GardenerReportSnapshot>,
    busy: Boolean,
    notice: String,
    selectedMode: String,
    vpsConfigured: Boolean,
    onModeSelected: (String) -> Unit,
    onRun: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val clipboard = LocalClipboardManager.current
    var briefExpanded by remember { mutableStateOf(false) }
    var fullBriefVisible by remember { mutableStateOf(false) }
    val paused = status?.paused == true
    val running = status?.running == true
    val latest = reports.firstOrNull()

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
                    icon = Icons.Outlined.Eco,
                    tone = TesseraTone.COCKPIT,
                    boxSize = 32.dp,
                    iconSize = 17.dp,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        "Gece Red-Team & Repo Bahçıvanı",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "Yalnızca Draft PR · blockMain=true",
                        style = Plain.micro,
                        color = TesseraSpatialPalette.CockpitFg,
                        maxLines = 1,
                    )
                }
                GardenerPill(label = gardenerStatusLabel(status, vpsConfigured))
                IconButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onRefresh()
                    },
                    enabled = vpsConfigured && !busy,
                    modifier = Modifier.pressScale(hapticOnPress = false),
                ) {
                    Icon(
                        Icons.Outlined.Refresh,
                        contentDescription = "Yenile",
                        tint = TesseraSpatialPalette.CockpitFg,
                    )
                }
            }

            if (busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            if (!vpsConfigured) {
                Text(
                    "VPS bağlı değil. Ayarlar'dan sandbox adresini yapılandırın.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            status?.pauseReason?.takeIf { it.isNotBlank() }?.let { reason ->
                Text(
                    "Duraklatma nedeni: $reason",
                    style = Plain.micro,
                    color = coder.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (status != null && (status.totalRuns > 0 || status.recentReportsCount > 0)) {
                Text(
                    "Toplam koşu: ${status.totalRuns} · Kayıtlı rapor: ${status.recentReportsCount}",
                    style = Plain.micro,
                    color = coder.muted,
                    maxLines = 1,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GARDENER_MODE_OPTIONS.forEach { (mode, label) ->
                    GardenerModeChip(
                        label = label,
                        selected = selectedMode == mode,
                        enabled = vpsConfigured && !busy && !running && !paused,
                        onClick = { onModeSelected(mode) },
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                FilledTonalButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onRun()
                    },
                    enabled = vpsConfigured && !busy && !running && !paused,
                ) {
                    Text(if (busy) "Taranıyor…" else "Taramayı Başlat")
                }
                FilledTonalButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        if (paused) onResume() else onPause()
                    },
                    enabled = vpsConfigured && !busy && status != null,
                ) {
                    Icon(
                        if (paused) Icons.Outlined.PlayCircleOutline else Icons.Outlined.PauseCircleOutline,
                        contentDescription = null,
                    )
                    Text(if (paused) "Devam Et" else "Duraklat")
                }
            }

            if (notice.isNotBlank()) {
                Text(
                    notice,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            if (latest != null) {
                TextButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        briefExpanded = !briefExpanded
                    },
                ) {
                    Icon(
                        if (briefExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        contentDescription = if (briefExpanded) "Sabah raporunu gizle" else "Sabah raporunu aç",
                    )
                    Text(stringResource(R.string.ui_sabah_raporu))
                }
                if (briefExpanded) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        TextButton(onClick = { fullBriefVisible = true }) {
                            Text(stringResource(R.string.ui_tam_raporu_gor))
                        }
                        TextButton(
                            onClick = { clipboard.setText(AnnotatedString(latest.morningBriefMarkdown)) },
                        ) {
                            Text(stringResource(R.string.ui_kopyala))
                        }
                    }
                    Text(
                        latest.summary.ifBlank { "Özet yok." },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "${latest.newFindingCount} yeni bulgu · ${latest.scannedFiles} dosya · allowAutoMerge=false · blockMain=true",
                        style = Plain.micro,
                        color = coder.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    latest.findings.take(5).forEach { finding ->
                        Text(
                            "• [${finding.severity}] ${finding.title} — ${finding.filePath}" +
                                if (finding.line > 0) ":${finding.line}" else "",
                            style = Plain.micro,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    latest.morningBriefMarkdown.takeIf { it.isNotBlank() }?.let { brief ->
                        Text(
                            brief,
                            style = Plain.micro,
                            color = coder.muted,
                            maxLines = 12,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }

    if (fullBriefVisible && latest != null) {
        AlertDialog(
            onDismissRequest = { fullBriefVisible = false },
            title = { Text(stringResource(R.string.ui_sabah_raporu)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        "${latest.findings.size} bulgu · ${latest.scannedFiles} dosya tarandı",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(
                        latest.morningBriefMarkdown,
                        style = Plain.micro,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { fullBriefVisible = false }) {
                    Text(stringResource(R.string.ui_kapat))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { clipboard.setText(AnnotatedString(latest.morningBriefMarkdown)) },
                ) {
                    Text(stringResource(R.string.ui_kopyala))
                }
            },
        )
    }
}

@Composable
private fun GardenerPill(label: String) {
    val color =
        when (label) {
            "Çalışıyor" -> TesseraSpatialPalette.CockpitFg
            "Duraklatıldı" -> TesseraSpatialPalette.WarningAmber
            "Hazır" -> TesseraSpatialPalette.SuccessEmerald
            else -> coder.muted
        }
    Surface(
        shape =
            androidx.compose.foundation.shape
                .RoundedCornerShape(50),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(0.6.dp, color.copy(alpha = 0.45f)),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = color,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun GardenerModeChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val color = if (selected) TesseraSpatialPalette.CockpitFg else coder.muted
    Surface(
        shape =
            androidx.compose.foundation.shape
                .RoundedCornerShape(50),
        color = color.copy(alpha = if (selected) 0.18f else 0.08f),
        border = BorderStroke(0.6.dp, color.copy(alpha = 0.45f)),
        modifier =
            Modifier.clickable(enabled = enabled) {
                onClick()
            },
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = if (enabled) color else color.copy(alpha = 0.5f),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            maxLines = 1,
        )
    }
}
