package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Refresh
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
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.github.OpenPullRequestWithChecks
import com.suarez.coder.github.PullRequestCiStatus
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraTone

/**
 * Kokpit and Botlar card. The project has no EN/TR string table beyond app_name, so the labels
 * are the product copy: Draft/Ready badges, Turkish CI pills, and a browser link instead of merge.
 * allowAutoMerge stays false. There is no auto-merge button.
 */
@Composable
fun OpenPrCiRadarCard(
    vm: ChatViewModel,
    modifier: Modifier = Modifier,
) {
    val uri = LocalUriHandler.current
    val haptic = LocalHapticFeedback.current
    val settingsTick = vm.settingsVersion
    var expanded by remember { mutableStateOf(true) }
    val pulls = vm.openPrRadar
    val loading = vm.openPrRadarLoading
    val message = vm.openPrRadarMessage

    LaunchedEffect(settingsTick) {
        vm.refreshOpenPullRequestRadar()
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
                    icon = Icons.Outlined.Hub,
                    tone = TesseraTone.COCKPIT,
                    boxSize = 32.dp,
                    iconSize = 17.dp,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        "Açık PR'lar",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (vm.settings.autoMergeOnGreenCi) "Yeşil olan kendiliğinden birleşir" else "Birleştirme kararı senin",
                        style = MaterialTheme.typography.bodySmall,
                        color = coder.muted,
                    )
                }
                IconButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        vm.refreshOpenPullRequestRadar()
                    },
                    modifier = Modifier.pressScale(hapticOnPress = false),
                ) {
                    Icon(
                        Icons.Outlined.Refresh,
                        contentDescription = "Açık PR'ları yenile",
                        tint = TesseraSpatialPalette.CockpitFg,
                    )
                }
                IconButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        expanded = !expanded
                    },
                    modifier = Modifier.pressScale(hapticOnPress = false),
                ) {
                    Icon(
                        if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        contentDescription = if (expanded) "Açık PR'ları gizle" else "Açık PR'ları göster",
                        tint = coder.muted,
                    )
                }
            }

            if (message.isNotBlank()) {
                Text(message, style = MaterialTheme.typography.bodySmall, color = coder.muted)
            }

            if (expanded) {
                if (loading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (pulls.isEmpty() && !loading && message.isBlank()) {
                    Text(
                        "Açık PR yok.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                pulls.forEach { pr ->
                    var healBanner by remember(pr.number, pr.headSha) { mutableStateOf("") }
                    OpenPrRadarRow(
                        pr = pr,
                        onOpen = { runCatching { uri.openUri(pr.htmlUrl) } },
                        onFix = { vm.dispatchKodcuCiFix(pr) },
                        showAutopilotHeal = pr.ciStatus == PullRequestCiStatus.FAILURE && vm.isVpsConfiguredForAutopilot(),
                        onAutopilotHeal = {
                            vm.triggerAutopilotHealForPr(pr) { result -> healBanner = autopilotHealBanner(result) }
                        },
                    )
                    if (healBanner.isNotBlank()) {
                        Text(healBanner, style = MaterialTheme.typography.bodySmall, color = coder.muted)
                    }
                }
            }
        }
    }
}

@Composable
private fun OpenPrRadarRow(
    pr: OpenPullRequestWithChecks,
    onOpen: () -> Unit,
    onFix: () -> Unit,
    showAutopilotHeal: Boolean = false,
    onAutopilotHeal: () -> Unit = {},
) {
    val (pill, pillColor) =
        when (pr.ciStatus) {
            PullRequestCiStatus.SUCCESS -> "Yeşil" to TesseraSpatialPalette.SuccessEmerald
            PullRequestCiStatus.FAILURE -> "Kırmızı" to TesseraSpatialPalette.AlertCoral
            PullRequestCiStatus.PENDING -> "Bekliyor" to TesseraSpatialPalette.WarningAmber
            PullRequestCiStatus.UNKNOWN -> "Bilinmiyor" to coder.muted
        }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            "#${pr.number}  ${pr.title}",
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (pr.headBranch.isNotBlank()) {
            Text(pr.headBranch, style = Mono.tiny, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            RadarChip(if (pr.draft) "Draft" else "Ready", coder.muted)
            RadarChip(pill, pillColor)
        }
        if (pr.failingChecks.isNotEmpty()) {
            Text(
                pr.failingChecks.joinToString(", "),
                style = Plain.micro,
                color = TesseraSpatialPalette.AlertCoral,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = onOpen,
                enabled = pr.htmlUrl.startsWith("http"),
            ) {
                Text(stringResource(R.string.ui_github_da_ac))
            }
            if (pr.ciStatus == PullRequestCiStatus.FAILURE) {
                FilledTonalButton(onClick = onFix) {
                    Text(stringResource(R.string.ui_ci_hatasini_cozdur))
                }
            }
            if (showAutopilotHeal) {
                FilledTonalButton(onClick = onAutopilotHeal) {
                    Text(stringResource(R.string.ui_otopilot_iyilestir))
                }
            }
        }
    }
}

@Composable
private fun RadarChip(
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
        )
    }
}
