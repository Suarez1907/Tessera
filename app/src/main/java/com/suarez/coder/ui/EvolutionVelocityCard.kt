package com.suarez.coder.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.evolution.GoldenEvalSuite
import com.suarez.coder.evolution.MapElitesEvolutionArchive
import com.suarez.coder.evolution.ParetoEvolutionGate
import com.suarez.coder.memory.LiteRtEmbeddingEngine
import com.suarez.coder.memory.MemoryConsolidator
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import com.suarez.coder.mesh.SemanticDecisionCache
import com.suarez.coder.qa.VisualRegressionMemory
import com.suarez.coder.ui.shader.LiquidGlassRefraction.liquidGlass
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.SapphireShapes
import com.suarez.coder.ui.theme.SapphireType
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Kokpit ekranı için bileşik öz-gelişim telemetrisi özeti (`EvolutionVelocitySnapshot`).
 */
data class EvolutionVelocitySnapshot(
    val passAt1BeforePct: Int = 0,
    val passAt1CurrentPct: Int = 0,
    val avgCostBeforeUsd: Double = 0.0,
    val avgCostCurrentUsd: Double = 0.0,
    val cacheHitRatePct: Int = 0,
    val cacheHits: Int = 0,
    val cacheLookups: Int = 0,
    val savedTokensEstimate: Long = 0L,
    val activePrinciples: Int = 0,
    val supersededPrinciples: Int = 0,
    val universalPrinciples: Int = 0,
    val mapElitesFilled: Int = 0,
    val mapElitesTotal: Int = MapElitesEvolutionArchive.TOTAL_CELLS,
    val activeAccelerator: OnDeviceEmbeddingManager.Accelerator = OnDeviceEmbeddingManager.Accelerator.NONE,
    val goldenDifficulty: GoldenEvalSuite.DifficultyLevel = GoldenEvalSuite.DifficultyLevel.L1,
    val goldenFramesCount: Int = 0,
    val lineageNodesCount: Int = 0,
    val metaRoundsCount: Int = 0,
    val alphaEvolveRecordsCount: Int = 0,
    val experienceCardsCount: Int = 0,
    val acceleratorBadge: String = LiteRtEmbeddingEngine.ActiveAccelerator.fromLegacy(activeAccelerator).badgeLabel,
    val modelSizeBytes: Long = 0L,
    val lastBenchmarkMs: Long? = null,
    val isBenchmarking: Boolean = false,
    val benchmarkNote: String = "",
) {
    val passAt1DeltaPct: Int get() = passAt1CurrentPct - passAt1BeforePct

    val costDeltaPct: Int
        get() = if (avgCostBeforeUsd > 1e-9) {
            (((avgCostCurrentUsd - avgCostBeforeUsd) / avgCostBeforeUsd) * 100.0).roundToInt()
        } else 0

    val mapElitesOccupancyPct: Int
        get() = if (mapElitesTotal <= 0) 0 else ((mapElitesFilled.toDouble() / mapElitesTotal) * 100.0).roundToInt().coerceIn(0, 100)

    fun formatPassAt1Trend(): String {
        val sign = if (passAt1DeltaPct >= 0) "+" else ""
        return "%$passAt1BeforePct → %$passAt1CurrentPct ($sign%$passAt1DeltaPct)"
    }

    fun formatCostChange(): String {
        val pctStr = if (costDeltaPct >= 0) "+%$costDeltaPct" else "-%${kotlin.math.abs(costDeltaPct)}"
        return String.format(
            Locale.US,
            "\$%.4f → \$%.4f (%s)",
            avgCostBeforeUsd,
            avgCostCurrentUsd,
            pctStr,
        )
    }

    companion object {
        fun collect(
            paretoEvals: List<ParetoEvolutionGate.CandidateEvaluation>,
            cacheStats: SemanticDecisionCache.CacheStats,
            consolidationStats: MemoryConsolidator.ConsolidationStats,
            mapOccupancy: MapElitesEvolutionArchive.OccupancyStats,
            embeddingState: OnDeviceEmbeddingManager.ManagerState?,
            goldenSuite: GoldenEvalSuite? = null,
            visualFramesCount: Int = 0,
            lineageNodesCount: Int = 0,
            metaRoundsCount: Int = 0,
            alphaEvolveRecordsCount: Int = 0,
            experienceCardsCount: Int = 0,
        ): EvolutionVelocitySnapshot {
            val latest = paretoEvals.lastOrNull()
            val first = paretoEvals.firstOrNull()
            val beforePass = ((first?.baseline?.passAt1Rate ?: 0.0) * 100.0).roundToInt().coerceIn(0, 100)
            val currentPass = ((latest?.candidate?.passAt1Rate ?: latest?.baseline?.passAt1Rate ?: 0.0) * 100.0)
                .roundToInt()
                .coerceIn(0, 100)
            val beforeCost = first?.baseline?.avgCostToGreenUsd ?: 0.0
            val currentCost = latest?.candidate?.avgCostToGreenUsd ?: latest?.baseline?.avgCostToGreenUsd ?: 0.0

            return EvolutionVelocitySnapshot(
                passAt1BeforePct = beforePass,
                passAt1CurrentPct = currentPass,
                avgCostBeforeUsd = beforeCost,
                avgCostCurrentUsd = currentCost,
                cacheHitRatePct = cacheStats.hitRatePercent,
                cacheHits = cacheStats.cacheHits,
                cacheLookups = cacheStats.totalLookups,
                savedTokensEstimate = cacheStats.savedTokensEstimate,
                activePrinciples = consolidationStats.activePrinciples,
                supersededPrinciples = consolidationStats.supersededItems,
                universalPrinciples = consolidationStats.universalPrinciples,
                mapElitesFilled = mapOccupancy.filledCells,
                mapElitesTotal = mapOccupancy.totalCells,
                activeAccelerator = embeddingState?.activeAccelerator ?: OnDeviceEmbeddingManager.Accelerator.NONE,
                goldenDifficulty = goldenSuite?.currentDifficultyLevel() ?: GoldenEvalSuite.DifficultyLevel.L1,
                goldenFramesCount = visualFramesCount,
                lineageNodesCount = lineageNodesCount,
                metaRoundsCount = metaRoundsCount,
                alphaEvolveRecordsCount = alphaEvolveRecordsCount,
                experienceCardsCount = experienceCardsCount,
                acceleratorBadge = embeddingState?.activeBadgeLabel
                    ?: LiteRtEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25.badgeLabel,
                modelSizeBytes = embeddingState?.totalDownloadedBytes ?: 0L,
                lastBenchmarkMs = embeddingState?.lastBenchmarkMs,
                isBenchmarking = embeddingState?.isBenchmarking ?: false,
                benchmarkNote = embeddingState?.benchmarkSummary ?: "",
            )
        }
    }
}

/**
 * 6. Bileşik Öğrenme Kokpit Kartı (`EvolutionVelocityCard`).
 *
 * Sapphire Studio cam yüzeyi üzerinde `FontFamily.Monospace + tnum` tipografisiyle canlı
 * Öz-Gelişim Hızı metriklerini gösterir:
 *  - `Pass@1` trendi
 *  - Ortalama `Cost-to-Green` değişimi
 *  - `SemanticDecisionCache` 0-token isabet yüzdesi
 *  - Konsolide edilmiş aktif / superseded prensip sayısı
 *  - MAP-Elites ızgara doluluk oranı
 *  - Aktif NPU/GPU/CPU durumu
 */
@Composable
fun EvolutionVelocityCard(
    snapshot: EvolutionVelocitySnapshot,
    modifier: Modifier = Modifier,
    onRunBenchmark: (() -> Unit)? = null,
) {
    val isDark = LocalIsDark.current
    val ink = MaterialTheme.colorScheme.onSurface
    val monoTnum = SapphireType.numericStyle.copy(
        fontFamily = FontFamily.Monospace,
        fontFeatureSettings = "tnum",
    )
    val accelColor = when (snapshot.activeAccelerator) {
        OnDeviceEmbeddingManager.Accelerator.NPU -> Color(0xFF10B981)
        OnDeviceEmbeddingManager.Accelerator.GPU -> SapphirePalette.SapphireAccent
        OnDeviceEmbeddingManager.Accelerator.CPU -> Color(0xFFF59E0B)
        OnDeviceEmbeddingManager.Accelerator.NONE -> coder.muted
    }

    Surface(
        shape = SapphireShapes.CardShape,
        color = if (isDark) SapphirePalette.Glass.copy(alpha = 0.80f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, SapphirePalette.SapphireIris.copy(alpha = 0.34f)),
        modifier = modifier
            .fillMaxWidth()
            .clip(SapphireShapes.CardShape)
            .let { if (isDark) it.liquidGlass(blurRadius = 18.dp, refractionPx = 1.05f) else it },
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Öz-Gelişim Hızı",
                        style = MaterialTheme.typography.titleSmall,
                        color = ink,
                    )
                    Text(
                        "Bileşik Öğrenme · Zorluk ${snapshot.goldenDifficulty.name} · Altın Kare: ${snapshot.goldenFramesCount}",
                        style = monoTnum.copy(fontSize = 10.sp),
                        color = coder.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = accelColor.copy(alpha = 0.14f),
                    border = BorderStroke(0.8.dp, accelColor.copy(alpha = 0.45f)),
                ) {
                    Text(
                        snapshot.activeAccelerator.detailLabel,
                        style = monoTnum.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                        color = accelColor,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VelocityMetricChip(
                    label = "Pass@1 Trendi",
                    value = snapshot.formatPassAt1Trend(),
                    accent = if (snapshot.passAt1DeltaPct >= 0) Color(0xFF10B981) else Color(0xFFFB7185),
                    textStyle = monoTnum,
                    modifier = Modifier.weight(1f),
                )
                VelocityMetricChip(
                    label = "0-Token Önbellek",
                    value = "%${snapshot.cacheHitRatePct} (${snapshot.cacheHits}/${snapshot.cacheLookups})",
                    accent = SapphirePalette.SapphireAccent,
                    textStyle = monoTnum,
                    modifier = Modifier.weight(1f),
                )
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VelocityMetricChip(
                    label = "Ort. Cost-to-Green",
                    value = snapshot.formatCostChange(),
                    accent = if (snapshot.costDeltaPct <= 0) Color(0xFF10B981) else coder.cost,
                    textStyle = monoTnum,
                    modifier = Modifier.weight(1f),
                )
                VelocityMetricChip(
                    label = "MAP-Elites Doluluk",
                    value = "${snapshot.mapElitesFilled}/${snapshot.mapElitesTotal} (%${snapshot.mapElitesOccupancyPct})",
                    accent = SapphirePalette.SapphireIris,
                    textStyle = monoTnum,
                    modifier = Modifier.weight(1f),
                )
            }

            Text(
                "Konsolide Prensip: ${snapshot.activePrinciples} aktif / ${snapshot.supersededPrinciples} superseded " +
                    "(${snapshot.universalPrinciples} evrensel) · Tasarruf: ~${snapshot.savedTokensEstimate} tok",
                style = monoTnum.copy(fontSize = 11.sp),
                color = coder.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val modelSizeText = if (snapshot.modelSizeBytes > 0L) {
                String.format(Locale.US, "%.1f MB", snapshot.modelSizeBytes / (1024f * 1024f))
            } else {
                "0 MB (İndirilmedi)"
            }
            val benchMsText = snapshot.lastBenchmarkMs?.let { " · Benchmark: ${it} ms" } ?: ""
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "LiteRT 2.3.0: ${snapshot.acceleratorBadge} · Model: $modelSizeText$benchMsText",
                    style = monoTnum.copy(fontSize = 10.sp),
                    color = accelColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                if (onRunBenchmark != null) {
                    OutlinedButton(
                        onClick = onRunBenchmark,
                        enabled = !snapshot.isBenchmarking,
                    ) {
                        Text(
                            if (snapshot.isBenchmarking) "Test..." else "Canlı Test / Benchmark (ms)",
                            style = monoTnum.copy(fontSize = 10.sp),
                        )
                    }
                }
            }
            if (snapshot.lineageNodesCount > 0 || snapshot.metaRoundsCount > 0 || snapshot.alphaEvolveRecordsCount > 0 || snapshot.experienceCardsCount > 0) {
                Text(
                    "HyperAgent V3: Soy=${snapshot.lineageNodesCount} · MetaTur=${snapshot.metaRoundsCount} · " +
                        "AlphaRekor=${snapshot.alphaEvolveRecordsCount} · MekanizmaKart=${snapshot.experienceCardsCount}",
                    style = monoTnum.copy(fontSize = 11.sp),
                    color = SapphirePalette.SapphireAccent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun VelocityMetricChip(
    label: String,
    value: String,
    accent: Color,
    textStyle: androidx.compose.ui.text.TextStyle,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = SapphireShapes.ChipShape,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.48f),
        border = BorderStroke(0.8.dp, coder.border),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                label,
                style = textStyle.copy(fontSize = 10.sp),
                color = coder.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                value,
                style = textStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                color = accent,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
