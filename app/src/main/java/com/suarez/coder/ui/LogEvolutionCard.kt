package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.suarez.coder.evolution.science.AxisScheduler
import com.suarez.coder.evolution.science.CurvePoint
import com.suarez.coder.evolution.science.EvolutionCurve
import com.suarez.coder.evolution.science.EvolvableConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.ln

/** Snapshot of the measured evolution for the screen (read off the main thread). */
private data class LogEvoView(
    val scenarios: Int,
    val fresh: Int,
    val points: List<CurvePoint>,
    val cumulative: List<Pair<Int, Double>>,
    val fit: EvolutionCurve.Fit,
    val openAxes: List<Int>,
    val capability: List<com.suarez.coder.evolution.science.CapabilityLedger.Point> = emptyList(),
    val frozen: List<com.suarez.coder.evolution.science.FrozenBenchmark.Point> = emptyList(),
    val frozenSize: Int = 0,
    val expFit: com.suarez.coder.evolution.science.ExponentialFit.Fit? = null,
    val plan: com.suarez.coder.evolution.science.CompoundingBudget.Plan? = null,
    val arms: List<com.suarez.coder.evolution.science.AxisBandit.Arm> = emptyList(),
    val championDiff: Map<String, Pair<Any?, Any?>>,
    val csv: String,
    val minRoundCost: Double,
    val spentToday: Double,
)

/**
 * "Ölçülen evrim": the curve of real, replayed improvement. x is the round on a log scale, so logarithmic growth is a
 * straight line; the fitted a + b·ln(round) and its R² tell whether growth really is logarithmic. Nothing here is a
 * simulation: every point is a round of VPS replays.
 */
@Composable
fun LogEvolutionCard(vm: ChatViewModel, ink: Color, dim: Color, line: Color) {
    var view by remember { mutableStateOf<LogEvoView?>(null) }
    val clipboard = LocalClipboardManager.current
    LaunchedEffect(vm.logEvoBusy) {
        view = withContext(Dispatchers.IO) {
            runCatching {
                val svc = vm.logEvolution
                val pts = svc.curve.points()
                LogEvoView(
                    scenarios = svc.pool.size(), fresh = svc.pool.freshHeldOut().size, points = pts,
                    cumulative = svc.curve.cumulative(), fit = svc.curve.fit(), openAxes = AxisScheduler(pts).openAxes(),
                    championDiff = svc.currentConfig().diff(EvolvableConfig.DEFAULT), csv = svc.curve.csv(),
                    minRoundCost = svc.minRoundCostUsd(), spentToday = svc.spentToday(),
                    capability = svc.ledger.points(), expFit = svc.compoundingFit(), plan = svc.compoundingPlan(),
                    frozen = svc.frozen.points(), frozenSize = svc.frozen.ids().size,
                    arms = com.suarez.coder.evolution.science.AxisBandit.arms(pts, AxisScheduler(pts).openAxes()),
                )
            }.getOrNull()
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.ui_olculen_evrim_logaritmik), style = MaterialTheme.typography.titleSmall, color = ink)
        Text(stringResource(R.string.ui_her_gercek_gorev_tekrar_kosturulabilir_b) +
            "senaryolar VPS'te push/PR olmadan ikişer kez yeniden oynatılır; aday ancak gürültüyü aşan bir farkla ve taze görevlerde " +
            "kötüleşmeden kabul edilir. Eksenler, açık olanlar doyunca sırayla açılır.", style = MaterialTheme.typography.bodySmall, color = dim)
        val v = view
        if (v == null) {
            Text(stringResource(R.string.ui_yukleniyor), style = MaterialTheme.typography.bodySmall, color = dim)
        } else {
            val accepted = v.points.count { it.accepted }
            Text(stringResource(R.string.uif_senaryo_taze_tur_kabul_acik_eksenler, v.scenarios, v.fresh, v.points.size, accepted, v.openAxes.joinToString()),
                style = MaterialTheme.typography.bodySmall, color = ink)
            if (v.cumulative.size >= 2) {
                CurveChart(v.cumulative, v.fit, ink, dim, line)
                Text(String.format(Locale.US, "y = %.1f + %.2f·ln(tur) · R² = %.2f · ", v.fit.a, v.fit.b, v.fit.r2) +
                    if (v.fit.logarithmic) "büyüme logaritmik" else "logaritmik eğri henüz oturmadı (en az 5 tur, b > 0, R² ≥ 0,6)",
                    style = MaterialTheme.typography.bodySmall, color = ink)
                CostChart(v.points, dim, line)
            } else {
                Text(stringResource(R.string.ui_ilk_egri_havuzda_tekrar_kosturulabilir_s),
                    style = MaterialTheme.typography.bodySmall, color = dim)
            }
            if (vm.settings.logEvoCompounding) {
                Text(stringResource(R.string.ui_bilesik_buyume), style = MaterialTheme.typography.labelMedium, color = dim)
                val last = v.frozen.lastOrNull()
                val fit = v.expFit
                Text(
                    when {
                        v.frozenSize == 0 -> "Dondurulmuş set havuz 20 senaryoya ulaşınca seçilir; evrim o senaryoları hiç görmez ve büyüme yalnızca orada ölçülür."
                        last == null -> "Dondurulmuş set: ${v.frozenSize} senaryo. İlk ölçüm bir sonraki turda (bütçe yeterse) yapılır."
                        else -> String.format(Locale.US, "Dondurulmuş sette başarı %%%.0f (%d/%d) · çözülen iş başına %.2f $ · %d ölçüm",
                            last.passRate * 100, last.solved, last.n, last.usdPerSolved.takeIf { it.isFinite() } ?: 0.0, v.frozen.size) +
                            if (fit != null && fit.compounding) String.format(Locale.US, " · verimlilik tur başına %%%.1f artıyor, %.1f turda ikiye katlanıyor (R² %.2f)", fit.b * 100, fit.doublingRounds, fit.r2)
                            else " · verimlilik eğrisi henüz oturmadı (en az 5 ölçüm, artış > 0, R² ≥ 0,7)"
                    },
                    style = MaterialTheme.typography.bodySmall, color = ink,
                )
                v.capability.lastOrNull()?.let { c ->
                    Text(String.format(Locale.US, "Kapsam: şimdiye kadar %d / %d farklı senaryo çözüldü (havuzla büyür, gelişim ölçüsü değildir)", c.solved, c.poolSize),
                        style = MaterialTheme.typography.bodySmall, color = dim)
                }
                v.plan?.let { Text(it.reason, style = MaterialTheme.typography.bodySmall, color = dim) }
                if (v.arms.any { it.accepts + it.rejects > 0 }) {
                    Text(stringResource(R.string.ui_eksen_basarisi) + v.arms.joinToString(" · ") { "${it.axis}: ${it.accepts}/${it.accepts + it.rejects}" },
                        style = MaterialTheme.typography.bodySmall, color = dim)
                }
            }
            if (v.championDiff.isNotEmpty()) {
                Text(stringResource(R.string.ui_sampiyonun_degistirdikleri), style = MaterialTheme.typography.labelMedium, color = dim)
                v.championDiff.forEach { (k, d) ->
                    val label = runCatching { EvolvableConfig.param(k).description }.getOrDefault(k)
                    Text("· $label: ${d.first} → ${d.second}", style = MaterialTheme.typography.bodySmall, color = ink)
                }
            }
            var budget by remember { mutableStateOf(vm.settings.logEvoDailyBudgetUsd.let { if (it == 0.0) "" else it.toString() }) }
            androidx.compose.material3.OutlinedTextField(
                budget,
                { t -> budget = t; t.replace(',', '.').toDoubleOrNull()?.let { vm.settings.logEvoDailyBudgetUsd = it } ?: run { if (t.isBlank()) vm.settings.logEvoDailyBudgetUsd = 0.0 } },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.ui_olculen_evrim_gunluk_butcesi_usd_0_kapal)) },
                supportingText = { Text(String.format(Locale.US, "Bir tur en az ≈ %.2f $ (2 yapılandırma × 2 tekrar × 12 senaryo). Bugün harcanan: %.2f $. " +
                    "Arka planda şarjda ve Wi-Fi'da, bütçe bitene kadar tur atılır.", v.minRoundCost, v.spentToday)) },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.runLogEvolutionRound() }, enabled = !vm.logEvoBusy) { Text(if (vm.logEvoBusy) "Tur sürüyor…" else "Şimdi tur çalıştır") }
                OutlinedButton(onClick = { clipboard.setText(AnnotatedString(v.csv)) }, enabled = v.points.isNotEmpty()) { Text(stringResource(R.string.ui_csv_yi_kopyala)) }
            }
        }
        if (vm.logEvoStatus.isNotBlank()) Text(vm.logEvoStatus, style = MaterialTheme.typography.bodySmall, color = ink)
    }
}

@Composable
private fun CurveChart(cum: List<Pair<Int, Double>>, fit: EvolutionCurve.Fit, ink: Color, dim: Color, line: Color) {
    val minY = cum.minOf { it.second }.coerceAtMost(fit.predict(1))
    val maxY = cum.maxOf { it.second }.coerceAtLeast(minY + 1.0)
    val maxX = ln(cum.maxOf { it.first }.toDouble().coerceAtLeast(2.0))
    Canvas(
        Modifier.fillMaxWidth().height(140.dp).semantics {
            contentDescription = "Evrim eğrisi: ${cum.size} tur, net skor ${"%.1f".format(cum.first().second)} → ${"%.1f".format(cum.last().second)}"
        },
    ) {
        fun x(r: Int) = (ln(r.toDouble()) / maxX * size.width).toFloat()
        fun y(v: Double) = (size.height - (v - minY) / (maxY - minY) * size.height).toFloat()
        drawLine(line, Offset(0f, size.height), Offset(size.width, size.height), 2f)
        val p = Path()
        cum.forEachIndexed { i, (r, v) -> if (i == 0) p.moveTo(x(r), y(v)) else p.lineTo(x(r), y(v)) }
        drawPath(p, ink, style = Stroke(width = 4f))
        val f = Path()
        (1..cum.maxOf { it.first }).forEachIndexed { i, r -> if (i == 0) f.moveTo(x(r), y(fit.predict(r))) else f.lineTo(x(r), y(fit.predict(r))) }
        drawPath(f, dim, style = Stroke(width = 2f))
    }
}

@Composable
private fun CostChart(points: List<CurvePoint>, dim: Color, line: Color) {
    if (points.size < 2) return
    val max = points.maxOf { it.avgCostUsd }.coerceAtLeast(1e-6)
    Text(stringResource(R.string.ui_gorev_basina_maliyet_turlar_boyunca_dusm), style = MaterialTheme.typography.labelSmall, color = dim)
    Canvas(Modifier.fillMaxWidth().height(60.dp).semantics { contentDescription = "Görev başına maliyet eğrisi" }) {
        val maxR = ln(points.maxOf { it.round }.toDouble().coerceAtLeast(2.0))
        val p = Path()
        points.sortedBy { it.round }.forEachIndexed { i, pt ->
            val xx = (ln(pt.round.toDouble()) / maxR * size.width).toFloat()
            val yy = (size.height - pt.avgCostUsd / max * size.height).toFloat()
            if (i == 0) p.moveTo(xx, yy) else p.lineTo(xx, yy)
        }
        drawLine(line, Offset(0f, size.height), Offset(size.width, size.height), 2f)
        drawPath(p, dim, style = Stroke(width = 3f))
    }
}
