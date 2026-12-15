@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.report.CleanResultReport
import com.suarez.coder.report.ReportStatus
import com.suarez.coder.ui.theme.TesseraSpatialPalette

/**
 * Gemini / Claude Code tarzı temiz sonuç kartı.
 *
 * Birincil yüzey yalnızca üç bölüm gösterir:
 *  1. Ne yapıldı (1-3 cümle),
 *  2. Değişen dosyalar (kompakt çip listesi + sayaç),
 *  3. Sonuç / PR (durum rozeti, PR bağlantısı, test/CI kararı).
 *
 * Tüm teknik telemetri (KV-cache, SHA-256, SSE, ham araç çıktıları) varsayılan
 * olarak KAPALI gelen "Detaylar" bölümünün arkasındadır.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ResultSummaryCard(
    report: CleanResultReport,
    modifier: Modifier = Modifier,
    title: String = "Sonuç Özeti",
) {
    val uriHandler = LocalUriHandler.current
    val statusColor =
        when (report.status) {
            ReportStatus.SUCCESS -> TesseraSpatialPalette.SuccessEmerald
            ReportStatus.PARTIAL -> TesseraSpatialPalette.WarningAmber
            ReportStatus.FAILED -> MaterialTheme.colorScheme.error
            ReportStatus.RUNNING -> MaterialTheme.colorScheme.primary
            ReportStatus.EMPTY -> MaterialTheme.colorScheme.onSurfaceVariant
        }
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.7.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
        modifier = modifier.fillMaxWidth().testTag("result_summary_card"),
    ) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                StatusBadge(report.statusLabelTr, statusColor)
            }

            SectionLabel("Ne yapıldı")
            Text(
                report.whatHappened,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                lineHeight = 20.sp,
                modifier = Modifier.testTag("result_what_happened"),
            )

            SectionLabel("Değişen dosyalar")
            if (report.fileCount > 0) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.testTag("result_changed_files"),
                ) {
                    report.changedFiles.take(6).forEach { path ->
                        FileChip(path.substringAfterLast('/').ifBlank { path })
                    }
                    if (report.fileCount > report.changedFiles.size.coerceAtMost(6)) {
                        FileChip("+${report.fileCount - report.changedFiles.size.coerceAtMost(6)} dosya")
                    }
                }
            } else {
                Text(
                    "Değişen dosya yok",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            SectionLabel("Sonuç / PR")
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.testTag("result_outcome_row"),
            ) {
                report.testVerdict?.let { StatusBadge("Test: $it", statusColor) }
                report.ciVerdict?.let { StatusBadge("CI: $it", statusColor) }
                val pr = report.prUrl
                if (pr != null) {
                    Surface(
                        onClick = { runCatching { uriHandler.openUri(pr) } },
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                        border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.30f)),
                        modifier = Modifier.testTag("result_pr_link"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                Icons.AutoMirrored.Outlined.OpenInNew,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                report.prNumber?.let { "PR #$it" } ?: "PR",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }

            if (report.detailsRaw.isNotBlank()) {
                // Ham telemetri YALNIZ bu katlanık bölümde render edilir; varsayılan kapalı.
                DisclosureSection(
                    title = "Detaylar",
                    initiallyExpanded = false,
                    stateKey = "sonuc_detay_${report.hashCode()}",
                ) {
                    Text(
                        report.detailsRaw.take(20_000),
                        style =
                            MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("result_details_payload"),
                    )
                    if (report.redacted) {
                        Text(
                            "Hassas token/anahtar değerleri maskelendi.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.6.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun StatusBadge(
    text: String,
    color: androidx.compose.ui.graphics.Color,
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = color.copy(alpha = 0.12f),
        border = BorderStroke(0.6.dp, color.copy(alpha = 0.35f)),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun FileChip(label: String) {
    Surface(
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                Icons.Outlined.Description,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(12.dp),
            )
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
