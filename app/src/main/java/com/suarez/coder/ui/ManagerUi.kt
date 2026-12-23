package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.suarez.coder.ui.components.TesseraFacetSwitch
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.evolution.Experiment

private val ink @Composable get() = MaterialTheme.colorScheme.onSurface
private val dim @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
private val rule @Composable get() = MaterialTheme.colorScheme.outlineVariant

@Composable
private fun Card(content: @Composable () -> Unit) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface, border = BorderStroke(1.dp, rule), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
    }
}

@Composable
private fun Heading(text: String) = Text(text, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = ink)

/** Thumbs under the latest answer: the clearest signal for the learned model choice and the exams. */
@Composable
fun RateRow(vm: ChatViewModel) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 4.dp)) {
        Text(stringResource(R.string.ui_bu_cevap), style = Mono.tiny, color = dim)
        IconButton(onClick = { vm.rate(1) }) {
            Icon(Icons.Outlined.ThumbUp, "İyi", tint = if (vm.lastRating > 0) ink else dim, modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = { vm.rate(-1) }) {
            Icon(Icons.Outlined.ThumbUp, "Kötü", tint = if (vm.lastRating < 0) ink else dim, modifier = Modifier.size(18.dp).graphicsLayer(rotationZ = 180f))
        }
        if (vm.lastRating != 0) Text(stringResource(R.string.ui_kaydedildi_ogrenmede_kullanilacak), style = Mono.tiny, color = dim)
    }
}

/** Crash notice, weekly report, the manager (goal, autonomy, quality/cost, model pool) and the experiments. */
@Composable
fun ManagerSection(vm: ChatViewModel) {
    val s = vm.settings
    LaunchedEffect(Unit) { vm.refreshManager() }

    vm.crashNotice?.let { msg ->
        Card {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Warning, null, tint = ink, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(msg, style = MaterialTheme.typography.bodyMedium, color = ink, modifier = Modifier.weight(1f))
            }
            OutlinedButton(onClick = { vm.rollbackLastMerge() }, enabled = !vm.evoBusy, border = BorderStroke(1.dp, rule)) { Text(stringResource(R.string.ui_son_guncellemeyi_geri_al), color = ink) }
        }
    }

    Card {
        Heading("Öğrenilen kural taslakları")
        Text(
            "Geçmiş hatalardan çıkan kural taslaklarını bir modele denetletir; onaylananlar telefonda yürüyen işlerde kullanılır. Model: " + com.suarez.coder.evolution.DraftJudge.resolveJudgeModel(s.draftJudgeModel, s.currentModel).ifBlank { "varsayılan" },
            style = MaterialTheme.typography.bodySmall,
            color = dim,
        )
        OutlinedButton(
            onClick = { vm.judgeDrafts() },
            enabled = !vm.draftJudgeBusy && !vm.evoBusy,
            border = BorderStroke(1.dp, rule),
        ) {
            Text(if (vm.draftJudgeBusy) "Denetleniyor…" else "Taslakları denetlet", color = ink)
        }
        vm.draftJudgeReport?.let { rep ->
            Text(rep.summary, style = MaterialTheme.typography.bodySmall, color = ink)
            rep.decisions.take(8).forEach { d ->
                val badge = when (d.verdict) {
                    com.suarez.coder.evolution.DraftVerdict.PROMOTE -> "Onaylandı"
                    com.suarez.coder.evolution.DraftVerdict.KEEP_FREE_ONLY -> "Yalnız ücretsiz denetimlerde"
                    com.suarez.coder.evolution.DraftVerdict.REJECT -> "Reddedildi"
                }
                Text("[$badge] ${d.item.text.take(90)}", style = Mono.tiny, color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(d.reason, style = MaterialTheme.typography.bodySmall, color = dim)
            }
        }
    }

    var memoryOpen by remember { mutableStateOf(false) }
    Card {
        Heading("Hafıza Denetleyici")
        Text(
            "Yapay zekânın bu repo hakkında ne hatırladığını gör: kararlar, tuzaklar, kurallar. Tümü yereldir " +
                "(0 API anahtarı); eski kararlar superseded olarak saklanır.",
            style = MaterialTheme.typography.bodySmall,
            color = dim,
        )
        OutlinedButton(onClick = { memoryOpen = true }, border = BorderStroke(1.dp, rule)) {
            Text(stringResource(R.string.ui_hafizayi_incele), color = ink)
        }
    }
    if (memoryOpen) {
        MemoryInspectorSheet(
            repoKey = vm.agent.tools.activeRepo(),
            settings = vm.settings,
            onDismiss = { memoryOpen = false },
        )
    }

    Card {
        Heading("Model karnesi (son 60 gün, kendi görevlerin)")
        if (vm.modelRows.isEmpty()) Text(stringResource(R.string.ui_henuz_yeterli_gorev_yok), style = MaterialTheme.typography.bodySmall, color = dim)
        vm.modelRows.take(10).forEach { r ->
            Text(r.model, style = MaterialTheme.typography.bodyMedium, color = ink)
            Text("${r.tasks} görev · başarı ${com.suarez.coder.cost.ModelReport.pct(r.successRate)} · görev başı ${com.suarez.coder.cost.Pricing.formatUsd(r.avgCost)}" +
                (r.ciFirstTry?.let { " · CI ilk sefer ${com.suarez.coder.cost.ModelReport.pct(it)}" } ?: "") +
                (if (r.tasks < com.suarez.coder.cost.ModelReport.MIN_TASKS) " · az veri" else ""),
                style = MaterialTheme.typography.bodySmall, color = dim)
        }
        if (vm.modelRows.isNotEmpty()) Text(stringResource(R.string.ui_birden_cok_model_kullanilan_gorevler_her), style = MaterialTheme.typography.bodySmall, color = dim)
        if (vm.suggestedChain.isNotEmpty()) {
            Text(stringResource(R.string.ui_verine_gore_onerilen_yukseltme_siralamas) + vm.suggestedChain.joinToString(" → "), style = MaterialTheme.typography.bodySmall, color = ink)
            OutlinedButton(onClick = { vm.applySuggestedChain() }, border = BorderStroke(1.dp, rule)) { Text(stringResource(R.string.ui_siralamaya_uygula), color = ink) }
        }
    }

    Card {
        Heading("Değerlendirme seti (sürüm karşılaştırması)")
        Text("Repolarındaki ${vm.evalSuiteSize} başarılı görev her yeni sürümde aynı şekilde geçici dallarda yeniden çözülür ve CI ile ölçülür. " +
            "Sonuçlar güven aralığıyla verilir; iki sürüm eşleştirilmiş testle (McNemar) karşılaştırılır. Haftalık sınav bütçesinden harcar.",
            style = MaterialTheme.typography.bodySmall, color = dim)
        vm.evalRuns.takeLast(5).asReversed().forEach { r ->
            Text(r.summary(), style = MaterialTheme.typography.bodySmall, color = ink)
            Text(r.config, style = MaterialTheme.typography.bodySmall, color = dim)
        }
        if (vm.evalRuns.size >= 2) Text(com.suarez.coder.evolution.EvalRun.compare(vm.evalRuns[vm.evalRuns.size - 2], vm.evalRuns.last()),
            style = MaterialTheme.typography.bodySmall, color = ink)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { vm.runEvalNow() }, enabled = vm.evalSuiteSize >= 2 || vm.evalRuns.isEmpty(), border = BorderStroke(1.dp, rule)) { Text(stringResource(R.string.ui_simdi_calistir_2), color = ink) }
            TextButton(onClick = { vm.rebuildEvalSuite() }) { Text(stringResource(R.string.ui_seti_yenile), color = dim) }
        }
    }

    if (vm.policyRows.isNotEmpty()) Card {
        Heading("Model seçim kuralları (çevrimdışı değerlendirme)")
        Text(stringResource(R.string.ui_kayitli_kararlar_uzerinden_hic_calistirm) +
            "doubly robust tahmin, %95 aralık). Etkin örneklem küçükse aralık geniştir.", style = MaterialTheme.typography.bodySmall, color = dim)
        vm.policyRows.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = ink) }
    }

    if (vm.cacheRows.isNotEmpty()) Card {
        Heading("Önbellek isabeti (son 30 gün)")
        vm.cacheRows.take(8).forEach { c ->
            Text(stringResource(R.string.uif_cagri, c.role, c.model, com.suarez.coder.cost.ModelReport.pct(c.hitRate), c.calls), style = MaterialTheme.typography.bodySmall, color = ink)
            com.suarez.coder.cost.ModelReport.cacheHint(c)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = dim) }
        }
    }

    vm.weekly?.let { r ->
        Card {
            Heading("Haftalık rapor (son 7 gün)")
            r.lines().forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = ink) }
        }
    }

    if (vm.health.isNotEmpty()) {
        Card {
            Heading("Proje sağlığı (haftalık)")
            Text(stringResource(R.string.ui_yalnizca_rapor_surum_yukseltmeleri_otoma), style = MaterialTheme.typography.bodySmall, color = dim)
            vm.health.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = ink) }
        }
    }

    Card {
        Heading("Yönetici")
        Text(stringResource(R.string.ui_hedefini_kendi_cumlelerinle_yaz_yonetici),
            style = MaterialTheme.typography.bodySmall, color = dim)
        var goal by remember { mutableStateOf(s.managerGoal) }
        OutlinedTextField(goal, { goal = it }, modifier = Modifier.fillMaxWidth(), minLines = 2,
            placeholder = { Text(stringResource(R.string.ui_or_bu_ay_en_fazla_5_dolar_harca_kaliteyi)) })
        OutlinedButton(onClick = { vm.planGoal(goal) }, enabled = goal.isNotBlank() && !vm.evoBusy, border = BorderStroke(1.dp, rule)) { Text(stringResource(R.string.ui_hedefi_yorumla), color = ink) }
        vm.goalPlan?.let { plan ->
            Surface(shape = RoundedCornerShape(10.dp), border = BorderStroke(1.dp, rule), color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(plan.summary, style = MaterialTheme.typography.bodyMedium, color = ink)
                    val changes = plan.changes(s)
                    if (changes.isEmpty()) Text(stringResource(R.string.ui_degisiklik_yok), style = MaterialTheme.typography.bodySmall, color = dim)
                    changes.forEach { Text("- $it", style = MaterialTheme.typography.bodySmall, color = ink) }
                    Row {
                        TextButton(onClick = { vm.applyGoal() }, enabled = changes.isNotEmpty()) { Text(stringResource(R.string.ui_uygula), color = ink) }
                        TextButton(onClick = { vm.dismissGoal() }) { Text(stringResource(R.string.ui_vazgec), color = dim) }
                    }
                }
            }
        }
        HorizontalDivider(color = rule)

        Text(stringResource(R.string.ui_yetki_seviyesi), style = MaterialTheme.typography.labelLarge, color = dim)
        var level by remember { mutableStateOf(s.autonomyLevel) }
        var confirmLevel3 by remember { mutableStateOf(false) }
        // Level 3 lets the app merge its own code: it is never switched on by a single tap.
        if (confirmLevel3) androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmLevel3 = false },
            title = { Text(stringResource(R.string.ui_seviye_3_acilsin_mi)) },
            text = { Text(stringResource(R.string.ui_uygulama_kendi_koduna_actigi_pr_lari_kur) +
                "sana sormadan merge edebilir. Merge geri alınamaz; çökme artarsa geri alma denenir.") },
            confirmButton = { TextButton(onClick = { confirmLevel3 = false; level = 3; s.autonomyLevel = 3; vm.refreshSettings() }) { Text(stringResource(R.string.ui_ac)) } },
            dismissButton = { TextButton(onClick = { confirmLevel3 = false }) { Text(stringResource(R.string.ui_vazgec)) } },
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            listOf(1, 2, 3).forEachIndexed { i, l ->
                SegmentedButton(selected = level == l, onClick = { if (l == 3 && level != 3) confirmLevel3 = true else { level = l; s.autonomyLevel = l; vm.refreshSettings() } },
                    shape = SegmentedButtonDefaults.itemShape(i, 3),
                    colors = SegmentedButtonDefaults.colors(activeContainerColor = MaterialTheme.colorScheme.surfaceVariant, activeContentColor = ink,
                        inactiveContainerColor = MaterialTheme.colorScheme.surface, inactiveContentColor = dim, activeBorderColor = rule, inactiveBorderColor = rule),
                ) { Text("$l") }
            }
        }
        Text(when (level) {
            1 -> "1: Önerir, sen onaylarsın."
            2 -> "2: Sınavı kazanan model, kural ve yetenek değişikliklerini kendisi uygular (günlükten geri alınabilir)."
            else -> "3: Ayrıca kendi koduna PR'ları kurallar sağlanırsa kendisi merge eder (CI yeşil, küçük, korumalı dosya yok, en az 2 sorunsuz geçmiş merge); güncellemeden sonra çökme artarsa kendisi geri alır."
        }, style = MaterialTheme.typography.bodySmall, color = dim)

        Text(stringResource(R.string.ui_kalite_maliyet), style = MaterialTheme.typography.labelLarge, color = dim)
        var cw by remember { mutableFloatStateOf(s.costWeight.toFloat()) }
        Slider(cw, { cw = it }, onValueChangeFinished = { s.costWeight = cw.toDouble() }, valueRange = 0f..1f,
            colors = SliderDefaults.colors(thumbColor = ink, activeTrackColor = ink, inactiveTrackColor = rule))
        Row { Text(stringResource(R.string.ui_en_iyi_sonuc), style = Mono.tiny, color = dim, modifier = Modifier.weight(1f)); Text(stringResource(R.string.ui_en_ucuz), style = Mono.tiny, color = dim) }

        var learned by remember { mutableStateOf(s.learnedRouting) }
        ManagerSwitch("Öğrenen model seçimi", "Havuzdan, iş türüne göre başarı/maliyet geçmişiyle seçer; arada alternatif dener.", learned) { learned = it; s.learnedRouting = it }
        PoolRow(vm)
        var scout by remember { mutableStateOf(s.scoutEnabled) }
        ManagerSwitch("GitHub keşfi", "Haftada bir yeni yetenek arar; bulduklarını yalnızca sınavı kazanırsa açar.", scout) { scout = it; s.scoutEnabled = it }
        var budget by remember { mutableStateOf(s.examWeeklyBudget.toString()) }
        OutlinedTextField(budget, { budget = it; it.replace(',', '.').toDoubleOrNull()?.let { v -> s.examWeeklyBudget = v } }, singleLine = true,
            textStyle = Mono.body, label = { Text(stringResource(R.string.ui_haftalik_sinav_butcesi_usd)) }, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
        OutlinedButton(onClick = { vm.runWeeklyNow() }, enabled = !vm.evoBusy, border = BorderStroke(1.dp, rule)) {
            Icon(Icons.Outlined.PlayArrow, null, Modifier.size(18.dp), tint = ink); Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.ui_haftalik_donguyu_simdi_calistir), color = ink)
        }
        if (!s.evoEnabled) Text(stringResource(R.string.ui_not_arka_plan_dongusu_icin_yukarida_oz_g),
            style = MaterialTheme.typography.bodySmall, color = dim)
    }

    if (vm.experiments.isNotEmpty()) Card {
        Heading("Deneyler")
        Text(stringResource(R.string.ui_her_degisiklik_gecmisteki_basarili_isler),
            style = MaterialTheme.typography.bodySmall, color = dim)
        vm.experiments.take(20).forEach { e -> ExperimentRow(vm, e) }
    }
}

@Composable
private fun ManagerSwitch(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = ink)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = dim)
        }
        TesseraFacetSwitch(
            checked = checked,
            onCheckedChange = onChange,
            activeColor = TesseraSpatialPalette.PrimaryBlue,
            contentDescription = title,
        )
    }
}

@Composable
private fun PoolRow(vm: ChatViewModel) {
    var open by remember { mutableStateOf(false) }
    val pool = vm.settings.modelPool
    Column(Modifier.fillMaxWidth().clickable { open = true }.padding(vertical = 4.dp)) {
        Text(stringResource(R.string.uif_model_havuzu, pool.size), style = MaterialTheme.typography.bodyLarge, color = ink)
        Text(if (pool.size < 2) "En az 2 model seçin; yoksa senin sabit seçimin kullanılır." else pool.joinToString { it.substringAfter('/') },
            style = MaterialTheme.typography.bodySmall, color = dim, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    if (open) {
        val options = vm.modelOptions().map { it.key }
        var picked by remember { mutableStateOf(pool.toSet()) }
        var q by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(stringResource(R.string.ui_model_havuzu)) },
            text = {
                Column {
                    Text(stringResource(R.string.ui_yonetici_yalnizca_bunlardan_secer_pahali), style = MaterialTheme.typography.bodySmall, color = dim)
                    if (options.size > 12) OutlinedTextField(q, { q = it }, singleLine = true, placeholder = { Text(stringResource(R.string.ui_ara)) }, textStyle = Mono.small, modifier = Modifier.fillMaxWidth())
                    LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        items(options.filter { q.isBlank() || it.contains(q, true) }, key = { it }) { m ->
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { picked = if (m in picked) picked - m else picked + m }) {
                                Checkbox(m in picked, { on -> picked = if (on) picked + m else picked - m },
                                    colors = CheckboxDefaults.colors(checkedColor = ink, checkmarkColor = MaterialTheme.colorScheme.surface, uncheckedColor = dim))
                                Column {
                                    Text(m.substringAfter('/'), style = Mono.small, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    com.suarez.coder.llm.ModelRef.parse(m)?.let { Text(vm.priceLabel(it), style = Mono.tiny, color = dim) }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { vm.settings.modelPool = picked.toList(); vm.refreshSettings(); open = false }) { Text(stringResource(R.string.ui_kaydet)) } },
            dismissButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.ui_vazgec)) } },
        )
    }
}

@Composable
private fun ExperimentRow(vm: ChatViewModel, e: Experiment) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = RoundedCornerShape(6.dp), border = BorderStroke(1.dp, rule), color = MaterialTheme.colorScheme.surface) {
                Text(e.state.label, style = Mono.tiny, color = ink, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
            }
            Spacer(Modifier.width(8.dp))
            Text(e.title, style = MaterialTheme.typography.bodyMedium, color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        }
        val detail = listOfNotNull(e.source.ifBlank { null }, e.baseline?.let { "mevcut $it" }, e.candidate?.let { "aday $it" }, e.note).joinToString(" · ")
        if (detail.isNotBlank()) Text(detail, style = Mono.tiny, color = dim)
        if (e.state == Experiment.State.PROPOSED) Row {
            TextButton(onClick = { vm.decideExperiment(e, true) }) { Text(stringResource(R.string.ui_uygula), color = ink) }
            TextButton(onClick = { vm.decideExperiment(e, false) }) { Text(stringResource(R.string.ui_reddet), color = dim) }
        }
        Spacer(Modifier.size(4.dp))
        HorizontalDivider(color = rule)
    }
}
