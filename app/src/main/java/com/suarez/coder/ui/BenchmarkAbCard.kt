package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Analytics
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.benchmark.BenchmarkComparator
import com.suarez.coder.benchmark.BenchmarkExecutionMode
import com.suarez.coder.benchmark.BenchmarkMarkdownExporter
import com.suarez.coder.benchmark.SessionBenchmarkRecord
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraTone

/**
 * Kokpit'teki kompakt "Benchmark & A/B" bölümü.
 *
 * - Son koşular: mod rozeti, süre, KV %, gerçek USD maliyeti, RTK/dedup tasarrufu.
 * - Herhangi 2 koşu seçilince canlı A→B yüzde deltaları gösterilir.
 * - "Markdown Kopyala": `docs/BENCHMARKS.md` için hazır GitHub Markdown tablosunu panoya yazar.
 */
@Composable
fun BenchmarkAbCard(vm: ChatViewModel) {
    val runs = vm.benchmarkRuns
    val clipboard = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    var selected by remember { mutableStateOf<List<String>>(emptyList()) }
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(runs) {
        selected = selected.filter { id -> runs.any { it.jobId == id } }
        copied = false
    }

    val selectedRuns = selected.mapNotNull { id -> runs.firstOrNull { it.jobId == id } }
    val comparison = if (selectedRuns.size == 2) BenchmarkComparator.compare(selectedRuns[0], selectedRuns[1]) else null

    TesseraSurfaceCard(modifier = Modifier.testTag("benchmark-ab-card")) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(18.dp),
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
                Text(
                    "Benchmark & A/B",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            if (runs.isEmpty()) {
                Text(
                    "Henüz benchmark kaydı yok. VPS işi tamamlandığında benchmark_summary otomatik kaydedilir.",
                    style = Mono.small,
                    color = coder.muted,
                )
            } else {
                Text(
                    "${runs.size} koşu · karşılaştırmak için 2 kayıt seç",
                    style = Mono.tiny,
                    color = coder.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                runs.take(MAX_VISIBLE_RUNS).forEach { record ->
                    BenchmarkRunRow(
                        record = record,
                        label =
                            when (selected.indexOf(record.jobId)) {
                                0 -> "A"
                                1 -> "B"
                                else -> ""
                            },
                        onSelect = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            selected = BenchmarkClipboard.toggleSelection(selected, record.jobId)
                            copied = false
                        },
                    )
                }
            }

            if (comparison != null) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "A → B canlı deltalar",
                        style = Mono.small.copy(fontWeight = FontWeight.SemiBold),
                        color = TesseraSpatialPalette.CockpitFg,
                    )
                    DeltaLine("Süre", comparison.elapsedDeltaPct)
                    DeltaLine("Adım", comparison.stepsDeltaPct)
                    DeltaLine("Giriş token", comparison.inputTokensDeltaPct)
                    DeltaLine("Çıkış token", comparison.outputTokensDeltaPct)
                    DeltaLine("Maliyet", comparison.costDeltaPct)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        clipboard.setText(AnnotatedString(BenchmarkClipboard.markdownFor(runs, selected)))
                        copied = true
                    },
                    modifier = Modifier.testTag("benchmark-copy-markdown"),
                ) {
                    Text(stringResource(R.string.ui_markdown_kopyala), color = TesseraSpatialPalette.CockpitFg)
                }
                if (selected.isNotEmpty()) {
                    TextButton(onClick = {
                        selected = emptyList()
                        copied = false
                    }) {
                        Text(stringResource(R.string.ui_secimi_temizle), color = coder.muted)
                    }
                }
                if (copied) {
                    Text(
                        "Panoya kopyalandı",
                        style = Mono.tiny,
                        color = TesseraSpatialPalette.CockpitFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun BenchmarkRunRow(
    record: SessionBenchmarkRecord,
    label: String,
    onSelect: () -> Unit,
) {
    val active = label.isNotBlank()
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(
                    if (active) TesseraSpatialPalette.CockpitFg.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surface,
                ).clickable(onClick = onSelect)
                .testTag("benchmark-run-${record.jobId}")
                .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            label.ifBlank { "·" },
            style = Mono.small.copy(fontWeight = FontWeight.Bold),
            color = TesseraSpatialPalette.CockpitFg,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                "${modeBadge(record.executionMode)} · ${record.jobId}",
                style = Mono.small.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${formatDuration(record.elapsedMs)} · KV %${BenchmarkMarkdownExporter.pct(record.kvCacheHitPct)} · " +
                    "$${BenchmarkMarkdownExporter.usd(record.actualCostUsd)}",
                style = Mono.tiny,
                color = coder.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "RTK ${record.rtkBytesSaved} B · dedup ${record.dedupHits} · tasarruf " +
                    "%${BenchmarkMarkdownExporter.pct(record.costSavingsPct)} · ${record.outcome.name}",
                style = Mono.tiny,
                color = coder.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DeltaLine(
    label: String,
    delta: Double?,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = Mono.tiny, color = coder.muted)
        Text(
            BenchmarkMarkdownExporter.formatDeltaPct(delta),
            style = Mono.small.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
            color =
                when {
                    delta == null -> coder.muted
                    delta < 0.0 -> TesseraSpatialPalette.CockpitFg
                    else -> MaterialTheme.colorScheme.onSurface
                },
        )
    }
}

private fun modeBadge(mode: BenchmarkExecutionMode): String =
    when (mode) {
        BenchmarkExecutionMode.SINGLE_MODEL -> "TEK MODEL"
        BenchmarkExecutionMode.FULL_STACK_DAG_NPU -> "DAG+NPU"
        BenchmarkExecutionMode.COUNCIL -> "KONSEY"
    }

private fun formatDuration(elapsedMs: Long): String {
    val sec = elapsedMs.coerceAtLeast(0L) / 1_000L
    return if (sec >= 60L) "${sec / 60L}dk ${sec % 60L}sn" else "${sec}sn"
}

private const val MAX_VISIBLE_RUNS = 8
