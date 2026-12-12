package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Analytics
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.PauseCircle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.suarez.coder.cost.FinOpsReport
import com.suarez.coder.cost.Pricing
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.theme.TesseraTone

/** Tessera Spatial FinOps savings card. No emoji; monospace tabular figures. */
@Composable
fun FinOpsSavingsCard(summary: FinOpsReport.Summary) {
    TesseraSurfaceCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TesseraDuotoneIcon(
                    icon = Icons.Outlined.Analytics,
                    tone = TesseraTone.COCKPIT,
                    boxSize = 30.dp,
                    iconSize = 16.dp,
                )
                Text(stringResource(R.string.ui_finops_tasarruflari), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            }
            RowLine(Icons.Outlined.Analytics, TesseraTone.CHAT, "Turn-0 Paketleyici",
                "${summary.turn0Runs} görev · ${summary.turn0SavedTurns} tur · ${Pricing.formatTokens(summary.turn0SavedTokens)}", money = false)
            RowLine(Icons.Outlined.PauseCircle, TesseraTone.NPU, "Akış Devre Kesicisi",
                "${summary.watchdogCuts} kesinti · ${Pricing.formatUsd(summary.watchdogSavedUsd)}", money = true)
            RowLine(Icons.Outlined.DriveFileRenameOutline, TesseraTone.BOTS, "Sıfır-Token Code-Mod",
                "${summary.codeModFiles} dosya", money = false)
            RowLine(Icons.Outlined.Layers, TesseraTone.COCKPIT, "Flex/Önbellek", Pricing.formatUsd(summary.flexSavedUsd), money = true)
        }
    }
}

@Composable
private fun RowLine(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tone: TesseraTone,
    label: String,
    value: String,
    money: Boolean,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TesseraDuotoneIcon(
            icon = icon,
            tone = tone,
            boxSize = 26.dp,
            iconSize = 14.dp,
        )
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = 1)
        Text(value, style = Mono.small.copy(fontFeatureSettings = "tnum"), color = if (money) coder.cost else coder.muted, maxLines = 1)
    }
}
