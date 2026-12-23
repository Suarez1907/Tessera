@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.cost.CostBreakdown
import com.suarez.coder.cost.FinOpsReport
import com.suarez.coder.cost.Pricing
import com.suarez.coder.execution.RunnerColab
import com.suarez.coder.ui.theme.TesseraSpatialPalette

/** What was spent this month, by day, by model and by repository. The cockpit and the chat show the same. */
@Composable
fun SpendingContent(vm: ChatViewModel) {
    var costs by remember { mutableStateOf<CostBreakdown?>(null) }
    var days by remember { mutableStateOf<List<ChatViewModel.DailyFinOpsPoint>>(emptyList()) }
    var saved by remember { mutableStateOf<FinOpsReport.Summary?>(null) }
    LaunchedEffect(vm.settingsVersion) {
        costs = vm.costBreakdown()
        days = vm.dailyFinOpsHistory(DAYS)
        saved = vm.finOpsSummary()
    }
    LaunchedEffect(Unit) { vm.colabCtl.look() }
    val known = costs
    if (known == null) {
        Text("Hesaplanıyor…", style = MaterialTheme.typography.bodyMedium, color = coder.muted)
        return
    }
    val rate = vm.settings.usdTry
    Group {
        Text("Bu ay", style = MaterialTheme.typography.titleSmall, color = coder.muted)
        Text(Pricing.formatUsd(known.monthUsd), style = MaterialTheme.typography.displaySmall, color = MaterialTheme.colorScheme.onSurface)
        Text(
            "${Pricing.formatTry(known.monthUsd * rate)} · şimdiye kadar toplam ${Pricing.formatUsd(known.totalUsd)}",
            style = MaterialTheme.typography.bodyMedium,
            color = coder.muted,
        )
        known.cacheHitRate?.let {
            Text(
                "Modellerin okuduğu metnin %${(it * 100).toInt()}'i önbellekten geldi. Bu kısım çok daha ucuza sayılır.",
                style = MaterialTheme.typography.bodyMedium,
                color = coder.muted,
            )
        }
    }
    ColabUnits(vm.colabCtl.there)
    if (known.totalUsd <= 0.0) {
        Text("Henüz harcama yok. İlk işten sonra günlere, modellere ve depolara göre burada görünür.", style = MaterialTheme.typography.bodyMedium, color = coder.muted)
        return
    }
    if (days.any { it.costUsd > 0.0 }) {
        Group {
            Title("Son $DAYS gün")
            DayBars(days)
        }
    }
    Shares("Modellere göre", known.byModel.map { (model, usd) -> Share(shortModel(model), usd) })
    Shares("Depolara göre", known.byRepo.map { (repo, usd, hit) -> Share(repo, usd, hit?.let { "%${(it * 100).toInt()} önbellekten" }) })
    if (known.byMonth.size > 1) Shares("Aylara göre", known.byMonth.map { (month, usd) -> Share(monthName(month), usd) })
    saved?.takeIf { it.isWorthShowing() }?.let { FinOpsSavingsCard(it) }
    Text(
        "Tutarlar, işin yapıldığı andaki fiyatlarla hesaplanır. Ücretsiz modeller 0 $ sayılır. 1 $ = ${Pricing.formatTry(rate)}",
        style = MaterialTheme.typography.bodySmall,
        color = coder.muted,
    )
}

/** Colab counts in units of its own, which come with the user's plan, so they stand beside the money and not in it. */
@Composable
internal fun ColabUnits(there: RunnerColab?) {
    if (there?.state != RunnerColab.State.ON) return
    Group {
        Title("Google Colab")
        Text(
            "Tessera bu ay ${units(there.month)} birim kullandı" + there.balance?.let { ", ${units(it)} birim kaldı" }.orEmpty() + ". Birimler üyeliğinle gelir, yukarıdaki tutara girmez.",
            style = MaterialTheme.typography.bodyMedium,
            color = coder.muted,
        )
    }
}

/** One bar per day; the amount stands on each, so there is no axis to read. */
@Composable
private fun DayBars(days: List<ChatViewModel.DailyFinOpsPoint>) {
    val most = days.maxOf { it.costUsd }
    Row(Modifier.fillMaxWidth().testTag("spending_days"), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (day in days) {
            Column(
                Modifier.weight(1f).clearAndSetSemantics { contentDescription = "${day.dayLabel}: ${Pricing.formatUsd(day.costUsd)}" },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(Modifier.fillMaxWidth().height(BARS_HEIGHT), contentAlignment = Alignment.BottomCenter) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        if (day.costUsd > 0.0) {
                            Text(Pricing.formatUsd(day.costUsd), style = MaterialTheme.typography.labelSmall, color = coder.muted, maxLines = 1, softWrap = false)
                        }
                        val part = (day.costUsd / most).toFloat().coerceIn(SMALLEST_BAR, 1f)
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height((BARS_HEIGHT - LABEL_HEIGHT) * part)
                                .clip(RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp, bottomStart = 2.dp, bottomEnd = 2.dp))
                                .background(if (day.costUsd > 0.0) TesseraSpatialPalette.PrimaryBlue else coder.border),
                        )
                    }
                }
                Text(day.dayLabel, style = MaterialTheme.typography.labelSmall, color = coder.muted, maxLines = 1)
            }
        }
    }
}

private class Share(
    val name: String,
    val usd: Double,
    val note: String? = null,
)

@Composable
private fun Shares(
    title: String,
    all: List<Share>,
) {
    val shown = all.filter { it.usd > 0.0 }.take(MOST_ROWS)
    if (shown.isEmpty()) return
    val most = shown.maxOf { it.usd }
    Group {
        Title(title)
        for (share in shown) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(share.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (share.note != null) Text(share.note, style = MaterialTheme.typography.bodySmall, color = coder.muted)
                    }
                    Text(Pricing.formatUsd(share.usd), style = MaterialTheme.typography.bodyMedium)
                }
                Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(coder.border)) {
                    Box(Modifier.fillMaxWidth((share.usd / most).toFloat().coerceIn(SMALLEST_BAR, 1f)).fillMaxHeight().clip(CircleShape).background(TesseraSpatialPalette.PrimaryBlue))
                }
            }
        }
        if (all.size > shown.size) Text("ve ${all.size - shown.size} tane daha", style = MaterialTheme.typography.bodySmall, color = coder.muted)
    }
}

private fun FinOpsReport.Summary.isWorthShowing(): Boolean = turn0Runs > 0 || watchdogCuts > 0 || codeModFiles > 0 || flexSavedUsd > 0.0

/** "2026-12" → "Aralık 2026"; what is not a month stays as it is. */
internal fun monthName(key: String): String {
    val month = key.substringAfter('-', "").toIntOrNull()?.takeIf { it in 1..12 } ?: return key
    return "${MONTHS[month - 1]} ${key.substringBefore('-')}"
}

private val MONTHS = listOf("Ocak", "Şubat", "Mart", "Nisan", "Mayıs", "Haziran", "Temmuz", "Ağustos", "Eylül", "Ekim", "Kasım", "Aralık")
private const val DAYS = 7
private const val MOST_ROWS = 6
private const val SMALLEST_BAR = 0.03f
private val BARS_HEIGHT = 120.dp
private val LABEL_HEIGHT = 20.dp
