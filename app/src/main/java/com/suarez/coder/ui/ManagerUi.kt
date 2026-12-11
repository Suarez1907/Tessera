package com.suarez.coder.ui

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
        Text("Bu cevap", style = Mono.tiny, color = dim)
        IconButton(onClick = { vm.rate(1) }) {
            Icon(Icons.Outlined.ThumbUp, "İyi", tint = if (vm.lastRating > 0) ink else dim, modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = { vm.rate(-1) }) {
            Icon(Icons.Outlined.ThumbUp, "Kötü", tint = if (vm.lastRating < 0) ink else dim, modifier = Modifier.size(18.dp).graphicsLayer(rotationZ = 180f))
        }
        if (vm.lastRating != 0) Text("kaydedildi, öğrenmede kullanılacak", style = Mono.tiny, color = dim)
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
            OutlinedButton(onClick = { vm.rollbackLastMerge() }, enabled = !vm.evoBusy, border = BorderStroke(1.dp, rule)) { Text("Son güncellemeyi geri al", color = ink) }
        }
    }

    Card {
        Heading("Taslak Hakemi (DRAFT Kural & Antikor)")
        Text(
            "Model: " + com.suarez.coder.evolution.DraftJudge.resolveJudgeModel(s.draftJudgeModel, s.currentModel).ifBlank { "varsayılan" } +
                " · Mimar modeli kilitli",
            style = MaterialTheme.typography.bodySmall,
            color = dim,
        )
        OutlinedButton(
            onClick = { vm.judgeDrafts() },
            enabled = !vm.draftJudgeBusy && !vm.evoBusy,
            border = BorderStroke(1.dp, rule),
        ) {
            Text(if (vm.draftJudgeBusy) "Hakem inceliyor…" else "Taslakları Hakeme İncelet", color = ink)
        }
        vm.draftJudgeReport?.let { rep ->
            Text(rep.summary, style = MaterialTheme.typography.bodySmall, color = ink)
            rep.decisions.take(8).forEach { d ->
                val badge = when (d.verdict) {
                    com.suarez.coder.evolution.DraftVerdict.PROMOTE -> "PROMOTE"
                    com.suarez.coder.evolution.DraftVerdict.KEEP_FREE_ONLY -> "FREE_ONLY"
                    com.suarez.coder.evolution.DraftVerdict.REJECT -> "REJECT"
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
            Text("Hafızayı incele", color = ink)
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
        if (vm.modelRows.isEmpty()) Text("Henüz yeterli görev yok.", style = MaterialTheme.typography.bodySmall, color = dim)
        vm.modelRows.take(10).forEach { r ->
            Text(r.model, style = MaterialTheme.typography.bodyMedium, color = ink)
            Text("${r.tasks} görev · başarı ${com.suarez.coder.cost.ModelReport.pct(r.successRate)} · görev başı ${com.suarez.coder.cost.Pricing.formatUsd(r.avgCost)}" +
                (r.ciFirstTry?.let { " · CI ilk sefer ${com.suarez.coder.cost.ModelReport.pct(it)}" } ?: "") +
                (if (r.tasks < com.suarez.coder.cost.ModelReport.MIN_TASKS) " · az veri" else ""),
                style = MaterialTheme.typography.bodySmall, color = dim)
        }
        if (vm.modelRows.isNotEmpty()) Text("Birden çok model kullanılan görevler her birine sayılır; sonuçlar yaklaşık.", style = MaterialTheme.typography.bodySmall, color = dim)
        if (vm.suggestedChain.isNotEmpty()) {
            Text("Verine göre önerilen yükseltme sıralaması: " + vm.suggestedChain.joinToString(" → "), style = MaterialTheme.typography.bodySmall, color = ink)
            OutlinedButton(onClick = { vm.applySuggestedChain() }, border = BorderStroke(1.dp, rule)) { Text("Sıralamaya uygula", color = ink) }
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
            OutlinedButton(onClick = { vm.runEvalNow() }, enabled = vm.evalSuiteSize >= 2 || vm.evalRuns.isEmpty(), border = BorderStroke(1.dp, rule)) { Text("Şimdi çalıştır", color = ink) }
            TextButton(onClick = { vm.rebuildEvalSuite() }) { Text("Seti yenile", color = dim) }
        }
    }

    if (vm.policyRows.isNotEmpty()) Card {
        Heading("Model seçim kuralları (çevrimdışı değerlendirme)")
        Text("Kayıtlı kararlar üzerinden, hiç çalıştırmadan: başka bir seçim kuralı aynı görevlerde ne skor alırdı (başarı − maliyet cezası; " +
            "doubly robust tahmin, %95 aralık). Etkin örneklem küçükse aralık geniştir.", style = MaterialTheme.typography.bodySmall, color = dim)
        vm.policyRows.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = ink) }
    }

    if (vm.cacheRows.isNotEmpty()) Card {
        Heading("Önbellek isabeti (son 30 gün)")
        vm.cacheRows.take(8).forEach { c ->
            Text("${c.role} · ${c.model}: ${com.suarez.coder.cost.ModelReport.pct(c.hitRate)} (${c.calls} çağrı)", style = MaterialTheme.typography.bodySmall, color = ink)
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
            Text("Yalnızca rapor: sürüm yükseltmeleri otomatik yapılmaz; istersen sohbette iste.", style = MaterialTheme.typography.bodySmall, color = dim)
            vm.health.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = ink) }
        }
    }

    Card {
        Heading("Yönetici")
        Text("Hedefini kendi cümlelerinle yaz; yönetici bunu sınırlı ayarlara çevirir ve uygulamadan önce gösterir.",
            style = MaterialTheme.typography.bodySmall, color = dim)
        var goal by remember { mutableStateOf(s.managerGoal) }
        OutlinedTextField(goal, { goal = it }, modifier = Modifier.fillMaxWidth(), minLines = 2,
            placeholder = { Text("ör. Bu ay en fazla 5 dolar harca, kaliteyi düşürmeden ucuzlat") })
        OutlinedButton(onClick = { vm.planGoal(goal) }, enabled = goal.isNotBlank() && !vm.evoBusy, border = BorderStroke(1.dp, rule)) { Text("Hedefi yorumla", color = ink) }
        vm.goalPlan?.let { plan ->
            Surface(shape = RoundedCornerShape(10.dp), border = BorderStroke(1.dp, rule), color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(plan.summary, style = MaterialTheme.typography.bodyMedium, color = ink)
                    val changes = plan.changes(s)
                    if (changes.isEmpty()) Text("Değişiklik yok.", style = MaterialTheme.typography.bodySmall, color = dim)
                    changes.forEach { Text("- $it", style = MaterialTheme.typography.bodySmall, color = ink) }
                    Row {
                        TextButton(onClick = { vm.applyGoal() }, enabled = changes.isNotEmpty()) { Text("Uygula", color = ink) }
                        TextButton(onClick = { vm.dismissGoal() }) { Text("Vazgeç", color = dim) }
                    }
                }
            }
        }
        HorizontalDivider(color = rule)

        Text("Yetki seviyesi", style = MaterialTheme.typography.labelLarge, color = dim)
        var level by remember { mutableStateOf(s.autonomyLevel) }
        var confirmLevel3 by remember { mutableStateOf(false) }
        // Level 3 lets the app merge its own code: it is never switched on by a single tap.
        if (confirmLevel3) androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmLevel3 = false },
            title = { Text("Seviye 3 açılsın mı?") },
            text = { Text("Uygulama kendi koduna açtığı PR'ları kurallar sağlanınca (CI yeşil, küçük değişiklik, korumalı dosya yok) " +
                "sana sormadan merge edebilir. Merge geri alınamaz; çökme artarsa geri alma denenir.") },
            confirmButton = { TextButton(onClick = { confirmLevel3 = false; level = 3; s.autonomyLevel = 3; vm.refreshSettings() }) { Text("Aç") } },
            dismissButton = { TextButton(onClick = { confirmLevel3 = false }) { Text("Vazgeç") } },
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

        Text("Kalite ↔ maliyet", style = MaterialTheme.typography.labelLarge, color = dim)
        var cw by remember { mutableFloatStateOf(s.costWeight.toFloat()) }
        Slider(cw, { cw = it }, onValueChangeFinished = { s.costWeight = cw.toDouble() }, valueRange = 0f..1f,
            colors = SliderDefaults.colors(thumbColor = ink, activeTrackColor = ink, inactiveTrackColor = rule))
        Row { Text("En iyi sonuç", style = Mono.tiny, color = dim, modifier = Modifier.weight(1f)); Text("En ucuz", style = Mono.tiny, color = dim) }

        var learned by remember { mutableStateOf(s.learnedRouting) }
        ManagerSwitch("Öğrenen model seçimi", "Havuzdan, iş türüne göre başarı/maliyet geçmişiyle seçer; arada alternatif dener.", learned) { learned = it; s.learnedRouting = it }
        PoolRow(vm)
        var scout by remember { mutableStateOf(s.scoutEnabled) }
        ManagerSwitch("GitHub keşfi", "Haftada bir yeni yetenek arar; bulduklarını yalnızca sınavı kazanırsa açar.", scout) { scout = it; s.scoutEnabled = it }
        var budget by remember { mutableStateOf(s.examWeeklyBudget.toString()) }
        OutlinedTextField(budget, { budget = it; it.replace(',', '.').toDoubleOrNull()?.let { v -> s.examWeeklyBudget = v } }, singleLine = true,
            textStyle = Mono.body, label = { Text("Haftalık sınav bütçesi (USD)") }, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
        OutlinedButton(onClick = { vm.runWeeklyNow() }, enabled = !vm.evoBusy, border = BorderStroke(1.dp, rule)) {
            Icon(Icons.Outlined.PlayArrow, null, Modifier.size(18.dp), tint = ink); Spacer(Modifier.width(6.dp))
            Text("Haftalık döngüyü şimdi çalıştır", color = ink)
        }
        if (!s.evoEnabled) Text("Not: arka plan döngüsü için yukarıda öz-gelişimi açın; elle çalıştırma her zaman olur.",
            style = MaterialTheme.typography.bodySmall, color = dim)
    }

    if (vm.experiments.isNotEmpty()) Card {
        Heading("Deneyler")
        Text("Her değişiklik geçmişteki başarılı işlerinden oluşan sınavda mevcut halle karşılaştırılır; yalnızca kazanan kalır.",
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
        Text("Model havuzu (${pool.size})", style = MaterialTheme.typography.bodyLarge, color = ink)
        Text(if (pool.size < 2) "En az 2 model seçin; yoksa senin sabit seçimin kullanılır." else pool.joinToString { it.substringAfter('/') },
            style = MaterialTheme.typography.bodySmall, color = dim, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    if (open) {
        val options = vm.modelOptions().map { it.key }
        var picked by remember { mutableStateOf(pool.toSet()) }
        var q by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text("Model havuzu") },
            text = {
                Column {
                    Text("Yönetici yalnızca bunlardan seçer. Pahalı ve ucuz modelleri birlikte koyun.", style = MaterialTheme.typography.bodySmall, color = dim)
                    if (options.size > 12) OutlinedTextField(q, { q = it }, singleLine = true, placeholder = { Text("Ara") }, textStyle = Mono.small, modifier = Modifier.fillMaxWidth())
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
            confirmButton = { TextButton(onClick = { vm.settings.modelPool = picked.toList(); vm.refreshSettings(); open = false }) { Text("Kaydet") } },
            dismissButton = { TextButton(onClick = { open = false }) { Text("Vazgeç") } },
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
            TextButton(onClick = { vm.decideExperiment(e, true) }) { Text("Uygula", color = ink) }
            TextButton(onClick = { vm.decideExperiment(e, false) }) { Text("Reddet", color = dim) }
        }
        Spacer(Modifier.size(4.dp))
        HorizontalDivider(color = rule)
    }
}
