package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.PauseCircleOutline
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.autopilot.AutopilotFailureClassifier
import com.suarez.coder.autopilot.AutopilotFailureSource
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Self-Healing Autopilot kokpit kartı. VPS autopilot uçlarına bağlanır;
 * Taslak PR açılır, oto-merge asla yapılmaz (`allowAutoMerge=false`, `blockMain=true`).
 * Ağ çağrıları composition dışında, coroutine scope içinde yapılır.
 */
@Composable
fun AutopilotCard(
    vm: ChatViewModel,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val settingsTick = vm.settingsVersion
    val vpsConfigured = vm.isVpsConfiguredForAutopilot()

    var snapshot by remember { mutableStateOf<PersistentVpsRunnerClient.AutopilotStatusSnapshot?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var banner by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    var logText by remember { mutableStateOf("") }

    fun refresh() {
        val client = vm.autopilotClientOrNull() ?: return
        loading = true
        error = ""
        scope.launch {
            try {
                val snap = withContext(Dispatchers.IO) { client.fetchAutopilotStatus() }
                snapshot = snap
            } catch (e: Exception) {
                error = e.message?.takeIf { it.isNotBlank() } ?: "Otopilot durumu alınamadı."
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(settingsTick, vpsConfigured) {
        if (vpsConfigured) refresh()
    }

    val diagnosis =
        remember(logText) {
            if (logText.isBlank()) {
                null
            } else {
                AutopilotFailureClassifier.classify(logText, AutopilotFailureSource.STACKTRACE)
            }
        }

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
                    icon = Icons.Outlined.AutoFixHigh,
                    tone = TesseraTone.COCKPIT,
                    boxSize = 32.dp,
                    iconSize = 17.dp,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        "Otopilot İyileştirici",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "Taslak PR · Oto-Merge Kapalı",
                        style = Mono.micro,
                        color = TesseraSpatialPalette.CockpitFg,
                        maxLines = 1,
                    )
                }
                AutopilotPill(snapshot = snapshot, vpsConfigured = vpsConfigured)
                IconButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        refresh()
                    },
                    enabled = vpsConfigured && !loading,
                    modifier = Modifier.pressScale(hapticOnPress = false),
                ) {
                    Icon(
                        Icons.Outlined.Refresh,
                        contentDescription = "Yenile",
                        tint = TesseraSpatialPalette.CockpitFg,
                    )
                }
            }

            if (loading) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            if (error.isNotBlank()) {
                Text(error, style = MaterialTheme.typography.bodySmall, color = TesseraSpatialPalette.AlertCoral)
            }
            if (banner.isNotBlank()) {
                Text(banner, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
            }
            if (!vpsConfigured) {
                Text(
                    "VPS bağlı değil. Ayarlar'dan sandbox adresini yapılandırın.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            snapshot?.pauseReason?.takeIf { it.isNotBlank() }?.let { reason ->
                Text(
                    "Duraklatma nedeni: $reason",
                    style = Mono.micro,
                    color = coder.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val paused = snapshot?.paused == true
                FilledTonalButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        val client = vm.autopilotClientOrNull() ?: return@FilledTonalButton
                        loading = true
                        error = ""
                        scope.launch {
                            try {
                                val snap =
                                    withContext(Dispatchers.IO) {
                                        if (paused) client.resumeAutopilot() else client.pauseAutopilot("Kokpit kill-switch")
                                    }
                                snapshot = snap
                                banner = if (snap.paused) "Otopilot duraklatıldı." else "Otopilot devam ediyor."
                            } catch (e: Exception) {
                                error = e.message?.takeIf { it.isNotBlank() } ?: "Otopilot durumu değiştirilemedi."
                            } finally {
                                loading = false
                            }
                        }
                    },
                    enabled = vpsConfigured && !loading && snapshot != null,
                ) {
                    Icon(
                        if (paused) Icons.Outlined.PlayCircleOutline else Icons.Outlined.PauseCircleOutline,
                        contentDescription = null,
                    )
                    Text(if (paused) "Devam Et" else "Duraklat")
                }
                TextButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        expanded = !expanded
                    },
                ) {
                    Icon(
                        if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        contentDescription = if (expanded) "Manuel iyileştirmeyi gizle" else "Manuel iyileştirmeyi aç",
                    )
                    Text(stringResource(R.string.ui_manuel_log_stacktrace_iyilestir))
                }
            }

            if (expanded) {
                OutlinedTextField(
                    value = logText,
                    onValueChange = { logText = it },
                    label = { Text(stringResource(R.string.ui_crash_stacktrace_veya_ci_hata_logu)) },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 6,
                )
                if (diagnosis != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        AutopilotChip(diagnosis.category.name, TesseraSpatialPalette.CockpitFg)
                        AutopilotChip(
                            if (diagnosis.healable) "İyileştirilebilir" else "İyileştirilemez",
                            if (diagnosis.healable) TesseraSpatialPalette.SuccessEmerald else TesseraSpatialPalette.AlertCoral,
                        )
                        AutopilotChip("fp:${diagnosis.fingerprint.take(16)}", coder.muted)
                    }
                    Text(
                        diagnosis.summary,
                        style = Mono.micro,
                        color = coder.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                FilledTonalButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        val client = vm.autopilotClientOrNull() ?: return@FilledTonalButton
                        val repo = vm.autopilotRepoNow()
                        if (repo.isBlank()) {
                            banner = "Aktif repo seçili değil."
                            return@FilledTonalButton
                        }
                        loading = true
                        error = ""
                        scope.launch {
                            try {
                                val result =
                                    withContext(Dispatchers.IO) {
                                        client.triggerAutopilotHeal(
                                            vm.buildAutopilotHealRequest(
                                                repo = repo,
                                                baseBranch = vm.autopilotBaseBranch(repo),
                                                log = logText,
                                                source = "STACKTRACE",
                                            ),
                                        )
                                    }
                                banner = autopilotHealBanner(result)
                                if (result is PersistentVpsRunnerClient.AutopilotHealUiResult.Queued) refresh()
                            } catch (e: Exception) {
                                error = e.message?.takeIf { it.isNotBlank() } ?: "İyileştirme başlatılamadı."
                            } finally {
                                loading = false
                            }
                        }
                    },
                    enabled = vpsConfigured && !loading && diagnosis?.healable == true,
                ) {
                    Text(stringResource(R.string.ui_iyilestirme_baslat))
                }
            }

            val entries = snapshot?.entries.orEmpty()
            if (entries.isNotEmpty()) {
                Text(
                    "Son iyileştirmeler",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                entries.takeLast(5).reversed().forEach { entry ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AutopilotChip(entry.fingerprint.take(8), coder.muted)
                        Text(
                            entry.status,
                            style = Mono.micro,
                            color = coder.muted,
                            maxLines = 1,
                        )
                        Text(
                            entry.repo,
                            style = Mono.micro,
                            color = coder.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 202/409/422 sonuçlarını kullanıcıya Türkçe, sırsız bir banner metnine çevirir.
 * [secrets] verilirse sunucu metnindeki kimlik bilgisi sızıntıları da maskelenir.
 */
fun autopilotHealBanner(
    result: PersistentVpsRunnerClient.AutopilotHealUiResult,
    secrets: List<String> = emptyList(),
): String {
    fun safe(text: String): String = secrets.filter { it.isNotBlank() }.fold(text) { acc, secret -> acc.replace(secret, "***") }
    return when (result) {
        is PersistentVpsRunnerClient.AutopilotHealUiResult.Queued -> {
            "İyileştirme kuyruğa alındı: ${result.branch} (job ${result.jobId})"
        }

        is PersistentVpsRunnerClient.AutopilotHealUiResult.Blocked -> {
            when (result.status) {
                "PAUSED" -> "Otopilot duraklatıldı: ${safe(result.message)}"
                "COOLDOWN" -> "Bekleme süresi dolmadı; ${result.retryAfterMs / 1000} sn sonra tekrar deneyin."
                "QUOTA_EXCEEDED" -> "Aktif iyileştirme kotası doldu."
                else -> safe(result.message)
            }
        }

        is PersistentVpsRunnerClient.AutopilotHealUiResult.NotHealable -> {
            "Bu hata otomatik iyileştirilemez (${result.category}): ${safe(result.message)}"
        }

        is PersistentVpsRunnerClient.AutopilotHealUiResult.Failed -> {
            safe(result.message)
        }
    }
}

@Composable
private fun AutopilotPill(
    snapshot: PersistentVpsRunnerClient.AutopilotStatusSnapshot?,
    vpsConfigured: Boolean,
) {
    val (label, color) =
        when {
            !vpsConfigured -> "VPS Bağlı Değil" to coder.muted
            snapshot?.paused == true -> "Duraklatıldı" to TesseraSpatialPalette.WarningAmber
            snapshot != null -> "Aktif" to TesseraSpatialPalette.SuccessEmerald
            else -> "Bilinmiyor" to coder.muted
        }
    AutopilotChip(label, color)
}

@Composable
private fun AutopilotChip(
    label: String,
    color: Color,
) {
    Surface(
        shape = RoundedCornerShape(50),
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
