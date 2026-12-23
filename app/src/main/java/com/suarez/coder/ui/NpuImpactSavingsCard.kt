package com.suarez.coder.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraTone
import com.suarez.coder.wheel.NpuImpactTelemetry

/**
 * NPU sekmesi ve Ayarlar'daki cihaz-içi zeka görünümü için canlı tasarruf kartı.
 * Rakamlar [NpuImpactTelemetry.Snapshot.liveCloudSearchTurnsSaved] ve
 * [NpuImpactTelemetry.Snapshot.liveInputTokensSaved] üzerinden gelir; açık tur
 * henüz kapanmadan da tahmini yansıtır.
 */
@Composable
fun NpuImpactSavingsCard(snapshot: NpuImpactTelemetry.Snapshot) {
    val turns = snapshot.liveCloudSearchTurnsSaved.toString()
    val tokens = formatSavedTokens(snapshot.liveInputTokensSaved)
    val latency = NpuImpactTelemetry.formatAvg(snapshot.avgNpuLatencyMs)
    val kv = NpuImpactTelemetry.formatPercent(snapshot.avgKvCachePercent)
    TesseraSurfaceCard(modifier = Modifier.testTag("npu-impact-savings")) {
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
                    icon = Icons.Outlined.Speed,
                    tone = TesseraTone.NPU,
                    boxSize = 30.dp,
                    iconSize = 16.dp,
                )
                Text(
                    "NPU ne kazandırdı (tahmin)",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                KpiTile("Atlanan arama turu", turns, Modifier.weight(1f))
                KpiTile("Gönderilmeyen token", tokens, Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                KpiTile("Ortalama arama süresi (ms)", latency, Modifier.weight(1f))
                KpiTile("Önbellekten okunan (%)", kv, Modifier.weight(1f))
            }
            Text(
                "Epizodik Hata Eşleşmesi: ${snapshot.failureChordEpisodicHits}",
                style = Mono.small.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                color = TesseraSpatialPalette.NpuFg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "Ön-getirme: ${snapshot.npuPreFetchHits} görev · Embedding: ${snapshot.totalNpuEmbeddings}",
                style = Plain.tiny,
                color = coder.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun KpiTile(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(TesseraSpatialPalette.NpuBg.copy(alpha = 0.72f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            label,
            style = Plain.tiny,
            color = coder.muted,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            value,
            style = Mono.small.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun formatSavedTokens(tokens: Long): String {
    if (tokens <= 0L) return "0"
    return "~${NpuImpactTelemetry.formatTokensCompact(tokens)}"
}

internal fun NpuImpactTelemetry.Snapshot.hasSomethingToShow(): Boolean =
    liveCloudSearchTurnsSaved > 0 || liveInputTokensSaved > 0 || totalNpuEmbeddings > 0 || npuPreFetchHits > 0
