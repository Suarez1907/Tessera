package com.suarez.coder.ui

import kotlinx.coroutines.launch
import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Bookmark
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.suarez.coder.ui.components.DisclosureSection
import com.suarez.coder.ui.components.TesseraFacetSwitch
import com.suarez.coder.ui.components.TesseraSurfaceCard
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.cost.Pricing
import com.suarez.coder.evolution.ClusterStatus
import com.suarez.coder.evolution.CostToGreenScorer
import com.suarez.coder.evolution.EvoTier
import com.suarez.coder.evolution.ErrorCluster
import com.suarez.coder.evolution.EvolutionLogEntry
import com.suarez.coder.evolution.PendingSelfPr
import com.suarez.coder.evolution.PrState
import com.suarez.coder.evolution.RuleSource
import com.suarez.coder.evolution.ScopedRule
import com.suarez.coder.evolution.TaskDomain
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Outlined "auto awesome" sparkle (material-icons-core does not ship it; drawn here to avoid the extended icon set). */
val AutoAwesomeOutlined: ImageVector by lazy {
    ImageVector.Builder("AutoAwesomeOutlined", 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(19f, 9f); lineToRelative(1.25f, -2.75f); lineTo(23f, 5f); lineToRelative(-2.75f, -1.25f); lineTo(19f, 1f)
            lineToRelative(-1.25f, 2.75f); lineTo(15f, 5f); lineToRelative(2.75f, 1.25f); close()
            moveTo(19f, 15f); lineToRelative(-1.25f, 2.75f); lineTo(15f, 19f); lineToRelative(2.75f, 1.25f); lineTo(19f, 23f)
            lineToRelative(1.25f, -2.75f); lineTo(23f, 19f); lineToRelative(-2.75f, -1.25f); close()
            moveTo(11.5f, 9.5f); lineTo(9f, 4f); lineTo(6.5f, 9.5f); lineTo(1f, 12f); lineToRelative(5.5f, 2.5f); lineTo(9f, 20f)
            lineToRelative(2.5f, -5.5f); lineTo(17f, 12f); close()
            moveTo(9.99f, 12.99f); lineTo(9f, 15.17f); lineToRelative(-0.99f, -2.18f); lineTo(5.83f, 12f); lineToRelative(2.18f, -0.99f)
            lineTo(9f, 8.83f); lineToRelative(0.99f, 2.18f); lineTo(12.17f, 12f); close()
        }
    }.build()
}

/** Monochrome palette for the evolution screen: surface tones only, no accent colours. */
private object Mono2 {
    val strong @Composable get() = MaterialTheme.colorScheme.onSurface
    val weak @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
    val line @Composable get() = MaterialTheme.colorScheme.outlineVariant
}

@Composable
private fun EvoCard(content: @Composable () -> Unit) {
    TesseraSurfaceCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
    }
}

@Composable
private fun CardTitle(text: String) = Text(text, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = Mono2.strong)

@Composable
private fun MonoSwitch(title: String, subtitle: String?, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = if (enabled) Mono2.strong else Mono2.weak)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Mono2.weak) }
        }
        TesseraFacetSwitch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            contentDescription = title,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MonoChips(labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        labels.forEachIndexed { i, label ->
            val on = i == selected
            Surface(
                onClick = { onSelect(i) },
                modifier = Modifier.semantics {
                    role = androidx.compose.ui.semantics.Role.Tab
                    this.selected = on
                },
                shape = RoundedCornerShape(18.dp),
                color = if (on) Mono2.strong else Color.Transparent,
                border = BorderStroke(1.dp, if (on) Mono2.strong else Mono2.line),
            ) {
                Text(label, style = MaterialTheme.typography.labelLarge, color = if (on) MaterialTheme.colorScheme.surface else Mono2.strong,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
            }
        }
    }
}

@Composable
fun EvolutionPage(vm: ChatViewModel) {
    LaunchedEffect(Unit) { vm.refreshEvolution(); vm.refreshSkills() }
    var tab by remember { mutableStateOf(0) }
    Column(Modifier.fillMaxWidth().statusBarsPadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        MonoChips(listOf("Özet", "Hatalar", "Hafıza", "Modeller", "Ayarlar"), tab) { tab = it }
        when (tab) {
            0 -> SummaryTab(vm)
            1 -> ClustersTab(vm)
            2 -> MemoryTab(vm)
            3 -> ModelsTab(vm)
            else -> SettingsTab(vm)
        }
    }
}

/** Teknik özet anahtarlarını kısa, düz Türkçeye çevirir. Değerler olduğu gibi kalır. */
internal fun friendlyEvolutionKpiLabel(raw: String): String = when (raw) {
    "İncelenen seans" -> "İncelenen iş"
    "Öğrenilen kural" -> "Öğrenilen kural"
    "Yönlendirme ayarı" -> "Değişen ayar"
    "Derlenmiş kural (\$0) / Genom" -> "Denetim / kalıp"
    "Açılan / merge edilen PR" -> "Açılan PR"
    "Toplam evrim maliyeti" -> "Toplam maliyet"
    "Bugün" -> "Bugünkü harcama"
    else -> raw
}

/** Özet metriklerini üstte 2x2 temiz KPI ızgarasında, kalanları sade satırlarda gösterir. */
@Composable
private fun EvoKpiGrid(summary: Map<String, String>) {
    val entries = summary.entries.toList()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        entries.take(4).chunked(2).forEach { rowEntries ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                rowEntries.forEach { (k, v) ->
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                        border = BorderStroke(0.6.dp, Mono2.line),
                        shadowElevation = 1.dp,
                        modifier = Modifier.weight(1f),
                    ) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                friendlyEvolutionKpiLabel(k),
                                style = MaterialTheme.typography.labelMedium,
                                color = Mono2.weak,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                v,
                                style = Mono.body.copy(fontSize = MaterialTheme.typography.titleLarge.fontSize, fontFeatureSettings = "tnum"),
                                color = Mono2.strong,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (rowEntries.size == 1) Spacer(Modifier.weight(1f))
            }
        }
        entries.drop(4).forEach { (k, v) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(friendlyEvolutionKpiLabel(k), style = MaterialTheme.typography.bodyMedium, color = Mono2.weak, modifier = Modifier.weight(1f))
                Text(v, style = MaterialTheme.typography.bodySmall, color = Mono2.strong, maxLines = 1, softWrap = false)
            }
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun SummaryTab(vm: ChatViewModel) {
    val s = vm.settings
    val uri = LocalUriHandler.current
    var inspecting by remember { mutableStateOf<com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CrashNotice(vm)
        EvoCard {
            CardTitle("Özet")
            EvoKpiGrid(vm.evoSummary())
        }
        if (vm.evoActiveProposals.isNotEmpty()) {
            CardTitle("Onayını bekleyen öneriler")
            vm.evoActiveProposals.forEach { proposal ->
                EvolutionProposalCard(
                    proposal = proposal,
                    onInspectDiff = { inspecting = proposal },
                    onApprovePr = { vm.approveEvolutionCandidate(proposal.proposalId) },
                    onReject = { vm.rejectEvolutionCandidate(proposal.proposalId) },
                )
            }
        }
        vm.evoPending?.let { PendingPrCard(vm, it) }
        EvoCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CardTitle("Son olanlar")
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { vm.refreshEvolution() }) { Icon(Icons.Outlined.Refresh, "Yenile", tint = Mono2.weak) }
            }
            if (vm.evoLog.isEmpty()) Text(stringResource(R.string.ui_henuz_kayit_yok), style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
            vm.evoLog.take(60).forEach { e -> LogRow(vm, e) }
        }
    }
    inspecting?.let { proposal ->
        EvolutionDiffInspectDialog(
            proposal = proposal,
            onOpenUrl = { url -> uri.openUri(url) },
            onDismiss = { inspecting = null },
        )
    }
}

@Composable
private fun SettingsTab(vm: ChatViewModel) {
    val s = vm.settings
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        EvoCard {
            CardTitle("Otomasyon")
            var enabled by remember { mutableStateOf(s.evoEnabled) }
            var k1 by remember { mutableStateOf(s.evoMemory) }
            var k2 by remember { mutableStateOf(s.evoRouting) }
            var k3 by remember { mutableStateOf(s.evoSelfPr) }
            var wifi by remember { mutableStateOf(s.evoWifiOnly) }
            MonoSwitch("Kendi kendine gelişsin", "Bir iş bitince telefon boştayken değerlendirir, sohbeti bekletmez.", enabled) { enabled = it; s.evoEnabled = it; vm.refreshSettings() }
            HorizontalDivider(color = Mono2.line)
            MonoSwitch("Hatalardan ders çıkarsın", "Her depo için kısa dersler tutar ve sonraki işlerde kullanır.", k1, enabled) { k1 = it; s.evoMemory = it }
            MonoSwitch("Ayarlarını kendisi iyileştirsin", "Dar sınırlar içinde dener. Her değişikliği geri alabilirsin.", k2, enabled) { k2 = it; s.evoRouting = it }
            MonoSwitch("Tessera'nın koduna PR açsın", "Aynı hata yeterince tekrarlanınca düzeltmeyi yazar. Birleştirme kararı hep senin.", k3, enabled) { k3 = it; s.evoSelfPr = it }
            MonoSwitch("Sadece Wi-Fi'de çalıştır", null, wifi, enabled) { wifi = it; s.evoWifiOnly = it }
            var notesSync by remember { mutableStateOf(s.syncProjectNotes) }
            MonoSwitch("Notları depoya yazsın", "Proje notlarını (NOTES.md) bir sonraki commit'e ekler.", notesSync, enabled) {
                notesSync = it; s.syncProjectNotes = it
            }
            DisclosureSection("Gelişmiş · eşikler ve ölçümler") {
            var sessions by remember { mutableStateOf(s.clusterMinSessions.toString()) }
            var floor by remember { mutableStateOf(s.clusterMinCostUsd.toString()) }
            OutlinedTextField(sessions, {
                sessions = it.filter { c -> c.isDigit() }.take(2)
                sessions.toIntOrNull()?.let { n -> s.clusterMinSessions = n }
            }, singleLine = true, textStyle = Mono.body, label = { Text(stringResource(R.string.ui_self_pr_kume_esigi_farkli_seans)) }, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            OutlinedTextField(floor, {
                floor = it
                it.replace(',', '.').toDoubleOrNull()?.let { v -> s.clusterMinCostUsd = v }
            }, singleLine = true, textStyle = Mono.body, label = { Text(stringResource(R.string.ui_self_pr_kume_esigi_usd)) }, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                supportingText = { Text(stringResource(R.string.ui_t_2_farkli_seans_bu_maliyet_veya_3_basaris)) })
            var ctx by remember { mutableStateOf(s.contextualRouting) }
            var pe by remember { mutableStateOf(s.promptEvolution) }
            var pm by remember { mutableStateOf(s.procedureMining) }
            var eu by remember { mutableStateOf(s.evalOnUpdate) }
            MonoSwitch("İşe göre model seçsin", "Görevin zorluğuna, dosya sayısına ve diline göre model seçer.", ctx, enabled) { ctx = it; s.contextualRouting = it }
            MonoSwitch("Talimatlarını yeniden yazsın", "Son hatalara göre kendi talimatının bir bölümünü değiştirir. Yalnız sınavı geçerse kullanılır.", pe, enabled) { pe = it; s.promptEvolution = it }
            MonoSwitch("Tekrarlanan işlerden beceri çıkarsın", "İyi sonuç veren adımları beceriye çevirir. Yalnız sınavı geçerse açılır.", pm, enabled) { pm = it; s.procedureMining = it }
            MonoSwitch("Güncellemeden sonra kendini ölçsün", "Her yeni sürümde aynı görevleri bir kez çalıştırır.", eu, enabled) { eu = it; s.evalOnUpdate = it }
            }
        }

        EvoCard {
            CardTitle("Model ve bütçe")
            Text(stringResource(R.string.uif_mimar_kilitli, shortModel(s.architectModel)), style = MaterialTheme.typography.bodySmall, color = Mono2.strong)
            Text(stringResource(R.string.ui_evrim_modeli_mimar_secimini_okumaz_ve_ya), style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
            // Any provider with a key can run evolution; OpenRouter and Gemini keep their own fields.
            val providers = com.suarez.coder.data.Provider.entries
            var provider by remember {
                mutableStateOf(com.suarez.coder.llm.ModelRef.parse(s.evoModelRef)?.provider?.name ?: s.evoProvider)
            }
            MonoChips(providers.map { it.label }, providers.indexOfFirst { it.name == provider }) { i ->
                val p = providers[i]
                provider = p.name
                when (p) {
                    com.suarez.coder.data.Provider.GEMINI, com.suarez.coder.data.Provider.OPENROUTER -> {
                        s.evoModelRef = ""
                        s.evoProvider = p.name
                    }
                    else -> {
                        val keep = com.suarez.coder.llm.ModelRef.parse(s.evoModelRef)?.takeIf { it.provider == p }
                        val first = s.modelCatalog.firstOrNull { it.startsWith(p.name.lowercase() + "/") }
                        s.evoModelRef = keep?.key ?: first.orEmpty()
                    }
                }
            }
            val other = providers.firstOrNull { it.name == provider }
                ?.takeIf { it != com.suarez.coder.data.Provider.GEMINI && it != com.suarez.coder.data.Provider.OPENROUTER }
            if (other != null) {
                val prefix = other.name.lowercase() + "/"
                var model by remember(other) { mutableStateOf(s.evoModelRef.removePrefix(prefix).takeIf { s.evoModelRef.startsWith(prefix) }.orEmpty()) }
                OutlinedTextField(model, {
                    model = it
                    s.evoModelRef = if (it.isBlank()) "" else prefix + it.trim()
                }, singleLine = true, textStyle = Mono.body, label = { Text("${other.label} modeli") }, modifier = Modifier.fillMaxWidth(),
                    supportingText = {
                        Text(
                            when {
                                s.keyFor(other).isBlank() -> "${other.label} anahtarı yok. Sağlayıcılar ekranındaki anahtar alanını doldurun."
                                model.isBlank() -> "Model kimliğini yazın ya da aşağıdan seçin. Boş kalırsa önceki OpenRouter/Gemini seçimi kullanılır."
                                else -> "Öz-gelişim bu modeli kullanır. Sohbet ve Mimar modelleri değişmez."
                            },
                        )
                    })
                val ids = (s.modelCatalog.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) } + vm.modelOptionsFor(other)).distinct()
                if (ids.isNotEmpty()) {
                    MonoChips(ids.take(12), ids.indexOf(model)) { i ->
                        model = ids[i]
                        s.evoModelRef = prefix + ids[i]
                    }
                }
            } else if (provider == "GEMINI") {
                var gemini by remember { mutableStateOf(s.evoGeminiModel) }
                OutlinedTextField(gemini, {
                    gemini = it
                    s.evoGeminiModel = it.ifBlank { "gemini-2.5-flash" }
                }, singleLine = true, textStyle = Mono.body, label = { Text(stringResource(R.string.ui_gemini_modeli)) }, modifier = Modifier.fillMaxWidth(),
                    supportingText = {
                        Text(if (s.geminiKey.isBlank()) "Gemini anahtarı yok. Sağlayıcılar ekranındaki anahtar alanını doldurun."
                        else "Doğrudan Gemini API. Sohbet ve Mimar modellerinden ayrıdır.")
                    })
                val geminiIds = (s.modelCatalog.filter { it.startsWith("gemini/") }.map { it.removePrefix("gemini/") } +
                    listOf("gemini-2.5-flash", "gemini-2.5-pro")).distinct()
                MonoChips(geminiIds.take(12), geminiIds.indexOf(gemini)) { i ->
                    val id = geminiIds[i]
                    gemini = id
                    s.evoGeminiModel = id
                }
            } else {
                var model by remember { mutableStateOf(s.evoModel) }
                val known = remember { vm.agent.openRouterModels().keys.sorted() }
                var query by remember { mutableStateOf("") }
                val valid = known.isEmpty() || model.trim().removePrefix("openrouter/") in known
                OutlinedTextField(model, { model = it; s.evoModel = it.ifBlank { "nvidia/nemotron-3-ultra" } }, singleLine = true, textStyle = Mono.body,
                    label = { Text(stringResource(R.string.ui_openrouter_modeli)) }, modifier = Modifier.fillMaxWidth(), isError = !valid,
                    supportingText = {
                        Text(when {
                            !valid -> "Bu kimlik OpenRouter listesinde yok."
                            known.isEmpty() -> "Liste yok: Sağlayıcılar > OpenRouter > Modelleri getir."
                            else -> "Varsayılan nvidia/nemotron-3-ultra. Mimar modeli değişmez."
                        })
                    })
                if (known.isNotEmpty()) {
                    OutlinedTextField(query, { query = it }, singleLine = true, textStyle = Mono.small, label = { Text(stringResource(R.string.ui_model_ara)) }, modifier = Modifier.fillMaxWidth())
                    val shown = (listOf("nvidia/nemotron-3-ultra").filter { it in known } + known.filter { query.isBlank() || it.contains(query, true) })
                        .distinct().take(12)
                    if (shown.isNotEmpty()) {
                        MonoChips(shown, shown.indexOf(model)) { i ->
                            model = shown[i]
                            s.evoModel = shown[i]
                        }
                    }
                }
                if (s.openrouterKey.isBlank()) Text(stringResource(R.string.ui_openrouter_anahtari_gerekli_saglayicilar), style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
            }
            var budget by remember { mutableStateOf(s.evoDailyBudget.toString()) }
            OutlinedTextField(budget, { budget = it; it.replace(',', '.').toDoubleOrNull()?.let { v -> s.evoDailyBudget = v } }, singleLine = true,
                textStyle = Mono.body, label = { Text(stringResource(R.string.ui_gunluk_evrim_butcesi_usd)) }, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { vm.evoRunNow() }, enabled = !vm.evoBusy, border = BorderStroke(1.dp, Mono2.line)) {
                    Icon(Icons.Outlined.PlayArrow, null, Modifier.size(18.dp), tint = Mono2.strong)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.ui_son_seansi_simdi_degerlendir), color = Mono2.strong)
                }
            }
            vm.evoStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Mono2.weak) }
        }

        EvoCard {
            DisclosureSection("Gelişmiş · ücretsiz denetimler") { FreeChecks(vm) }
        }
        EvoCard {
            DisclosureSection("Gelişmiş · ölçümler ve taslaklar") {
                LogEvolutionCard(vm, Mono2.strong, Mono2.weak, Mono2.line)
                Scorecard(vm)
            }
        }
        DisclosureSection("Gelişmiş · raporlar ve yönetici") { ManagerSection(vm) }
        DisclosureSection("Gelişmiş · deneyler ve bekçi") { MotorTab(vm) }
        EvoCard {
            CardTitle("Kayıtları paylaş")
            Text(
                "Oturum, maliyet ve öz-gelişim kayıtlarını tek ZIP dosyasında toplar. API anahtarları, token'lar ve parolalar girmez.",
                style = MaterialTheme.typography.bodySmall, color = Mono2.weak,
            )
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            var status by remember { mutableStateOf("") }
            var busy by remember { mutableStateOf(false) }
            OutlinedButton(
                onClick = {
                    busy = true
                    status = "Hazırlanıyor..."
                    scope.launch {
                        val r = runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { vm.buildDiagnosticsBundle() } }
                        busy = false
                        r.onSuccess {
                            status = "${it.files} dosya, ${it.bytes / 1024} KB" + if (it.skipped > 0) " (${it.skipped} dosya boyut sınırından atlandı)" else ""
                            runCatching { vm.shareDiagnosticsBundle(it) }.onFailure { e -> status = "Paylaşılamadı: ${e.message}" }
                        }.onFailure { status = "Hazırlanamadı: ${it.message}" }
                    }
                },
                enabled = !busy,
                border = BorderStroke(1.dp, Mono2.line),
            ) { Text("Paketi hazırla ve paylaş", color = Mono2.strong) }
            if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
        }
    }
}

@Composable
private fun FreeChecks(vm: ChatViewModel) {
    val s = vm.settings
    var v2 by remember { mutableStateOf(s.evoV2Enabled) }
    var cg by remember { mutableStateOf(s.compiledGuardsEnabled) }
    var ah by remember { mutableStateOf(s.adaptiveHarnessEnabled) }
    MonoSwitch("Ücretsiz denetimler", "Tekrarlanan hataları izler ve model kullanmadan çalışan denetimlere çevirir.", v2) {
        v2 = it; s.evoV2Enabled = it
    }
    MonoSwitch("Commit'ten önce denetle", "Bilinen hataları commit'ten önce yakalar.", cg, v2) {
        cg = it; s.compiledGuardsEnabled = it
    }
    MonoSwitch("Model ayarlarını iyileştir", "Yarıda kesilen ya da kararsız yanıtlara göre ayarları dar sınırlar içinde değiştirir.", ah, v2) {
        ah = it; s.adaptiveHarnessEnabled = it
    }
    OutlinedButton(onClick = { vm.evoRunDeterministicNow() }, border = BorderStroke(1.dp, Mono2.line)) {
        Text(stringResource(R.string.ui_ucretsiz_kural_uret_gecmis_seanslarda_te), color = Mono2.strong)
    }
    vm.evoReplayReport?.let { rep ->
        Text(
            "Geri oynatma: ${rep.totalTraces} seans (${rep.troubledTraces} sorunlu, ${rep.cleanTraces} temiz) · " +
                "%${rep.interceptionRatePercent} yakalama (${rep.interceptedTroubled}/${rep.troubledTraces}) · " +
                "${rep.falsePositives} yanlış alarm · ~${Pricing.formatUsd(rep.estimatedSavedUsd)} tasarruf",
            style = MaterialTheme.typography.bodySmall,
            color = Mono2.weak,
        )
    }
    if (vm.evoGenomes.isNotEmpty()) {
        HorizontalDivider(color = Mono2.line)
        Text(stringResource(R.string.uif_sik_tekrarlanan_hatalar, vm.evoGenomes.size), style = MaterialTheme.typography.bodySmall, color = Mono2.strong)
        vm.evoGenomes.take(5).forEach { g ->
            Text(
                "• [${g.axis.label}] ${g.family} (${g.occurrences}x, ${Pricing.formatUsd(g.wastedUsd)}) — ${g.signature.take(80)}",
                style = MaterialTheme.typography.bodySmall,
                color = Mono2.weak,
            )
        }
    }
    if (vm.evoCompiledGuards.isNotEmpty()) {
        HorizontalDivider(color = Mono2.line)
        Text(stringResource(R.string.uif_otomatik_commit_kontrolleri, vm.evoCompiledGuards.size), style = MaterialTheme.typography.bodySmall, color = Mono2.strong)
        vm.evoCompiledGuards.take(8).forEach { g ->
            MonoSwitch("${g.id} (${g.hits} yakalama)", g.message, g.enabled, v2 && cg) { on ->
                vm.evoToggleCompiledGuard(g.id, on)
            }
        }
    }
    val pendingTunes = vm.evoHarnessTunes.filter { !it.applied }
    if (pendingTunes.isNotEmpty()) {
        HorizontalDivider(color = Mono2.line)
        Text(stringResource(R.string.uif_bekleyen_model_ayari_onerileri, pendingTunes.size), style = MaterialTheme.typography.bodySmall, color = Mono2.strong)
        pendingTunes.take(5).forEach { tp ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${tp.modelId}: ${tp.parameter} ${tp.oldValue}→${tp.newValue} (${tp.reason})",
                    style = MaterialTheme.typography.bodySmall,
                    color = Mono2.weak,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { vm.evoApplyHarnessTune(tp.id) }) {
                    Text(stringResource(R.string.ui_uygula), color = Mono2.strong)
                }
            }
        }
    }
}

@Composable
private fun Scorecard(vm: ChatViewModel) {
    var scorecard by remember { mutableStateOf("Hesaplanıyor…") }
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(tick, vm.evoLog.size) { scorecard = vm.goldenEvalScorecard() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        CardTitle("Aynı görevlerle önce ve sonra")
        Spacer(Modifier.weight(1f))
        TextButton(onClick = { tick++ }) { Icon(Icons.Outlined.Refresh, "Yenile", tint = Mono2.weak) }
    }
    Text(scorecard, style = MaterialTheme.typography.bodySmall, color = Mono2.strong)
}

@Composable
private fun LogRow(vm: ChatViewModel, e: EvolutionLogEntry) {
    val fmt = remember { SimpleDateFormat("d MMM HH:mm", Locale("tr")) }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = RoundedCornerShape(6.dp), border = BorderStroke(1.dp, Mono2.line), color = Color.Transparent) {
                Text(e.tier.label, style = MaterialTheme.typography.bodySmall, color = Mono2.strong, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
            }
            Spacer(Modifier.width(8.dp))
            Text(fmt.format(Date(e.at)), style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
            if (e.costUsd > 0) Text(stringResource(R.string.ui_text) + Pricing.formatUsd(e.costUsd), style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
            Spacer(Modifier.weight(1f))
            if (e.tier == EvoTier.ROUTING && e.undo != null && !e.undone) {
                TextButton(onClick = { vm.evoUndo(e) }) { Text(stringResource(R.string.ui_geri_al), color = Mono2.strong) }
            } else if (e.undone) Text(stringResource(R.string.ui_geri_alindi), style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
        }
        Text(e.summary, style = MaterialTheme.typography.bodySmall, color = Mono2.strong)
        Spacer(Modifier.size(4.dp))
        HorizontalDivider(color = Mono2.line)
    }
}

@Composable
private fun PendingPrCard(vm: ChatViewModel, p: PendingSelfPr) {
    var reviewing by remember { mutableStateOf(false) }
    var confirmReject by remember { mutableStateOf(false) }
    var confirmMerge by remember { mutableStateOf(false) }
    EvoCard {
        when (p.state) {
            PrState.PENDING, PrState.CONFLICT -> {
                Text(stringResource(R.string.uif_pr_olusturuldu_merge_edip_yeni_release_a, p.number, p.title),
                    style = MaterialTheme.typography.bodyLarge, color = Mono2.strong)
                Text(p.rootCause, style = MaterialTheme.typography.bodySmall, color = Mono2.weak, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (p.clusterKey.isNotBlank()) Text(p.clusterKey, style = MaterialTheme.typography.bodySmall, color = Mono2.weak, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (p.evalTotal > 0) {
                    Surface(shape = RoundedCornerShape(6.dp), border = BorderStroke(1.dp, Mono2.line), color = Color.Transparent) {
                        Text(stringResource(R.string.uif_eval_yeni_test_gerileme, p.evalPassed, p.evalTotal, p.evalAdded, p.evalRegressions),
                            style = MaterialTheme.typography.bodySmall, color = Mono2.strong, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                    }
                }
                Text("${p.files.size} dosya · CI ${if (p.ciPassed) "Geçti" else "Bilinmiyor"} · " + Pricing.formatUsd(p.costUsd),
                    style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
                if (p.state == PrState.CONFLICT) Text(stringResource(R.string.ui_merge_cakismasi_dal_korunuyor_github_da),
                    style = MaterialTheme.typography.bodySmall, color = Mono2.strong)
                Button(onClick = { confirmMerge = true }, enabled = !vm.evoBusy && p.state == PrState.PENDING, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Mono2.strong, contentColor = MaterialTheme.colorScheme.surface)) {
                    Icon(Icons.Outlined.Check, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.ui_merge_et_release_yayinla))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { reviewing = true }, border = BorderStroke(1.dp, Mono2.line), modifier = Modifier.weight(1f)) {
                        Icon(Icons.Outlined.Search, null, Modifier.size(18.dp), tint = Mono2.strong); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.ui_incele), color = Mono2.strong)
                    }
                    OutlinedButton(onClick = { confirmReject = true }, enabled = !vm.evoBusy, border = BorderStroke(1.dp, Mono2.line), modifier = Modifier.weight(1f)) {
                        Icon(Icons.Outlined.Close, null, Modifier.size(18.dp), tint = Mono2.strong); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.ui_reddet), color = Mono2.strong)
                    }
                }
            }
            PrState.MERGED -> {
                Text(stringResource(R.string.uif_pr_merge_edildi, p.number, p.title), style = MaterialTheme.typography.bodyLarge, color = Mono2.strong)
                if (p.apkUrl != null) ApkActions(vm, p.apkUrl)
                else Text(if (vm.evoBusy) "Release derlemesi bekleniyor." else "APK bağlantısı bulunamadı; Releases sayfasına bakın.",
                    style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
                TextButton(onClick = { vm.evoDismiss() }, enabled = !vm.evoBusy) { Text(stringResource(R.string.ui_karti_kapat), color = Mono2.strong) }
            }
            PrState.REJECTED -> Unit
        }
    }
    if (reviewing) ReviewDialog(vm, p) { reviewing = false }
    // Merging the app's own code and publishing an APK is irreversible: one more explicit step, like rejecting.
    if (confirmMerge) AlertDialog(
        onDismissRequest = { confirmMerge = false },
        icon = { Icon(Icons.Outlined.Info, null) },
        title = { Text(stringResource(R.string.ui_merge_edilip_release_yayinlansin_mi)) },
        text = { Text("PR #${p.number}: ${p.title}\n${p.files.size} dosya, dal ${p.branch}. CI: ${if (p.ciPassed) "geçti" else "doğrulanmadı"}.\n" +
            "Merge geri alınamaz; yeni APK tüm kurulumlara güncelleme olarak gider.") },
        confirmButton = { TextButton(onClick = { confirmMerge = false; vm.evoMerge() }) { Text(stringResource(R.string.ui_merge_et)) } },
        dismissButton = { TextButton(onClick = { confirmMerge = false }) { Text(stringResource(R.string.ui_vazgec)) } },
    )
    if (confirmReject) AlertDialog(
        onDismissRequest = { confirmReject = false },
        icon = { Icon(Icons.Outlined.Info, null) },
        title = { Text(stringResource(R.string.ui_pr_reddedilsin_mi)) },
        text = { Text(stringResource(R.string.uif_pr_kapatilir_dali_silinir_ve_bu_konu_tek, p.branch)) },
        confirmButton = { TextButton(onClick = { confirmReject = false; vm.evoReject() }) { Text(stringResource(R.string.ui_reddet)) } },
        dismissButton = { TextButton(onClick = { confirmReject = false }) { Text(stringResource(R.string.ui_vazgec)) } },
    )
}

@Composable
private fun ReviewDialog(vm: ChatViewModel, p: PendingSelfPr, onDismiss: () -> Unit) {
    val uri = LocalUriHandler.current
    var files by remember { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(p.number) { files = vm.evoPrFiles() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.uif_pr, p.number)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(p.title, style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(R.string.ui_kok_neden), style = MaterialTheme.typography.labelLarge, color = Mono2.weak)
                Text(p.rootCause, style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.ui_degisen_dosyalar), style = MaterialTheme.typography.labelLarge, color = Mono2.weak)
                (files ?: p.files).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                Text(stringResource(R.string.uif_dal_2, p.branch), style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
                if (p.evalTotal > 0) Text(stringResource(R.string.uif_golden_eval_yeni_vaka_gerileme, p.evalPassed, p.evalTotal, p.evalAdded, p.evalRegressions), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { uri.openUri(p.url) }) { Text(stringResource(R.string.ui_github_da_ac_2)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_kapat)) } },
    )
}

@Composable
private fun ClustersTab(vm: ChatViewModel) {
    if (vm.evoClusters.isEmpty()) {
        Text(stringResource(R.string.ui_henuz_hata_kumesi_yok), style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        vm.evoClusters.forEach { cluster -> ClusterRow(vm, cluster) }
    }
}

@Composable
private fun ClusterRow(vm: ChatViewModel, c: ErrorCluster) {
    var open by remember(c.clusterKey) { mutableStateOf(false) }
    val usd = String.format(java.util.Locale.US, "%.2f", c.estimatedWastedCostUsd)
    val state = when (c.status) {
        ClusterStatus.COLLECTING -> "Toplanıyor"
        ClusterStatus.READY_FOR_PR -> "PR için hazır"
        ClusterStatus.PR_OPEN -> "PR açık"
        ClusterStatus.RESOLVED -> "Çözüldü"
        ClusterStatus.DISMISSED -> "Yoksayıldı"
    }
    EvoCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.uif_seans_kayip, c.clusterKey, c.distinctSessionIds.size, usd, state), style = MaterialTheme.typography.bodySmall, color = Mono2.strong)
            }
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, if (open) "Kapat" else "Detay",
                tint = Mono2.weak, modifier = Modifier.clickable { open = !open }.padding(4.dp))
        }
        if (open) {
            c.sampleTraces.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = Mono2.weak) }
            if (c.sampleTraces.isEmpty()) Text(stringResource(R.string.ui_ornek_iz_yok), style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
        }
        if (c.status != ClusterStatus.DISMISSED) {
            TextButton(onClick = { vm.evoDismissCluster(c.clusterKey) }) { Text(stringResource(R.string.ui_yoksay), color = Mono2.strong) }
        }
    }
}

@Composable
private fun MemoryTab(vm: ChatViewModel) {
    var archived by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    MonoChips(listOf("Aktif", "Arşiv"), if (archived) 1 else 0) { archived = it == 1 }
    val rows = vm.evoRules.filter { it.archived == archived }
    if (rows.isEmpty()) Text(if (archived) "Arşiv boş." else "Bu repo için aktif kural yok.", style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rows.forEach { rule -> RuleRow(vm, rule) }
        if (!archived) {
            OutlinedButton(onClick = { adding = true }, border = BorderStroke(1.dp, Mono2.line)) {
                Icon(Icons.Outlined.Add, null, Modifier.size(18.dp), tint = Mono2.strong)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.ui_manuel_kural), color = Mono2.strong)
            }
        }
    }
    if (adding) AddRuleDialog(onDismiss = { adding = false }) { globs, text ->
        adding = false
        vm.evoAddRule(globs, text)
    }
}

@Composable
private fun RuleRow(vm: ChatViewModel, rule: ScopedRule) {
    EvoCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(rule.scopeGlobs.joinToString(", "), style = MaterialTheme.typography.bodySmall, color = Mono2.strong, modifier = Modifier.weight(1f))
            Text("${rule.hitCount}", style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
        }
        Text(rule.ruleText, style = MaterialTheme.typography.bodySmall, color = Mono2.strong)
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (rule.source == RuleSource.CI_VERIFIED) {
                Surface(shape = RoundedCornerShape(6.dp), border = BorderStroke(1.dp, Mono2.line), color = Color.Transparent) {
                    Text(stringResource(R.string.ui_ci_dogrulandi), style = MaterialTheme.typography.bodySmall, color = Mono2.strong, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                }
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { if (rule.archived) vm.evoRestoreRule(rule.id) else vm.evoArchiveRule(rule.id) }) {
                Text(if (rule.archived) "Geri al" else "Arşivle", color = Mono2.strong)
            }
        }
    }
}

@Composable
private fun AddRuleDialog(onDismiss: () -> Unit, onAdd: (String, String) -> Unit) {
    var globs by remember { mutableStateOf("**/*.kt") }
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ui_manuel_kural)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(globs, { globs = it }, singleLine = true, textStyle = Mono.body, label = { Text(stringResource(R.string.ui_kapsam_glob)) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(text, { text = it.take(220) }, textStyle = Mono.body, label = { Text(stringResource(R.string.ui_kural_en_fazla_220)) }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(onClick = { if (text.trim().length >= 8) onAdd(globs, text.trim()) }) { Text(stringResource(R.string.ui_ekle)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_vazgec)) } },
    )
}

@Composable
private fun ModelsTab(vm: ChatViewModel) {
    val s = vm.settings
    var domain by remember { mutableStateOf(0) }
    val domains = listOf(null, TaskDomain.UI_COMPOSE, TaskDomain.KOTLIN_CORE, TaskDomain.CI_GRADLE_YAML, TaskDomain.GAME_3D_SCRIPT)
    MonoChips(listOf("Tümü", "Arayüz", "Çekirdek", "CI", "Oyun"), domain) { domain = it }
    Text(stringResource(R.string.uif_mimar_kilitli, shortModel(s.architectModel)), style = MaterialTheme.typography.bodySmall, color = Mono2.strong)
    val selected = domains[domain]
    val rows = vm.evoCtg.filter { selected == null || it.domain == selected }
    if (rows.isEmpty()) Text(stringResource(R.string.ui_bu_alanda_henuz_uygulayici_olcumu_yok), style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
    rows.forEach { score -> CtgRow(vm, score) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { vm.evoResetCtg() }, border = BorderStroke(1.dp, Mono2.line)) {
            Icon(Icons.Outlined.Refresh, null, Modifier.size(18.dp), tint = Mono2.strong)
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.ui_istatistikleri_sifirla), color = Mono2.strong)
        }
    }
    if (s.pinnedImplementer.isNotBlank()) {
        TextButton(onClick = { vm.evoPinImplementer(s.pinnedImplementer) }) { Text(stringResource(R.string.ui_sabitlemeyi_kaldir), color = Mono2.strong) }
    }
}

@Composable
private fun CtgRow(vm: ChatViewModel, s: CostToGreenScorer.Score) {
    val now = System.currentTimeMillis()
    val cooling = s.cooldownUntil > now
    EvoCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(shortModel(s.modelId), style = MaterialTheme.typography.titleSmall, color = Mono2.strong, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (cooling) {
                Surface(shape = RoundedCornerShape(6.dp), border = BorderStroke(1.dp, Mono2.line), color = Color.Transparent) {
                    Text(stringResource(R.string.ui_sogutmada), style = MaterialTheme.typography.bodySmall, color = Mono2.strong, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                }
            }
        }
        Row {
            Text(stringResource(R.string.uif_ilk_gecis, (s.firstPassCiRate * 100).toInt()), style = MaterialTheme.typography.bodySmall, color = Mono2.weak, modifier = Modifier.weight(1f))
            Text("Yeşile kadar $${String.format(java.util.Locale.US, "%.4f", s.costToGreenUsd)}", style = MaterialTheme.typography.bodySmall, color = Mono2.weak, modifier = Modifier.weight(1f))
        }
        Row {
            Text(stringResource(R.string.uif_salinim, (s.oscillationRate * 100).toInt()), style = MaterialTheme.typography.bodySmall, color = Mono2.weak, modifier = Modifier.weight(1f))
            Text("Puan ${String.format(java.util.Locale.US, "%.2f", s.efficiencyScore)}", style = MaterialTheme.typography.bodySmall, color = Mono2.strong, modifier = Modifier.weight(1f))
        }
        TextButton(onClick = { vm.evoPinImplementer(s.modelId) }) {
            Icon(Icons.Outlined.Bookmark, null, Modifier.size(16.dp), tint = Mono2.strong)
            Spacer(Modifier.width(4.dp))
            Text(if (vm.settings.pinnedImplementer == s.modelId) "Sabitlendi" else "Hep bunu kullan", color = Mono2.strong)
        }
    }
}

@Composable
private fun MotorTab(vm: ChatViewModel) {
    val s = vm.settings
    val drafts = vm.skills.filter { it.source == com.suarez.coder.skills.Skill.Source.AUTO_SYNTHESIZED && (it.status == com.suarez.coder.skills.Skill.Status.DRAFT || it.status == com.suarez.coder.skills.Skill.Status.REVIEW_REQUIRED) }
    EvoCard {
        CardTitle("Beceri taslakları")
        if (drafts.isEmpty()) Text(stringResource(R.string.ui_taslak_yok), style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
        drafts.forEach { skill ->
            Column {
                Text("/${skill.name}", style = MaterialTheme.typography.bodySmall, color = Mono2.strong)
                Text(skill.description, style = MaterialTheme.typography.bodySmall, color = Mono2.weak, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row {
                    TextButton(onClick = { vm.evoApproveSkill(skill.name) }) { Text(stringResource(R.string.ui_onayla), color = Mono2.strong) }
                    TextButton(onClick = { vm.deleteSkill(skill.name); vm.refreshEvolution() }) { Text(stringResource(R.string.ui_sil), color = Mono2.strong) }
                }
            }
        }
    }
    EvoCard {
        CardTitle("Bütün depolarda geçerli kurallar")
        if (vm.evoGeneral.isEmpty()) Text(stringResource(R.string.ui_terfi_eden_genel_kural_yok), style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
        vm.evoGeneral.forEach { rule ->
            Column {
                Surface(shape = RoundedCornerShape(6.dp), border = BorderStroke(1.dp, Mono2.line), color = Color.Transparent) {
                    Text(rule.techTag, style = MaterialTheme.typography.bodySmall, color = Mono2.strong, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                }
                Text(rule.text, style = MaterialTheme.typography.bodySmall, color = Mono2.strong, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    EvoCard {
        CardTitle("İki yöntemi karşılaştır")
        Text(stringResource(R.string.ui_kapali_baslar_acilinca_varyant_once_gith), style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
        MonoSwitch("Karşılaştırmayı aç", "İşlerin %30'u yeni yöntemle yürür, kalanı bilinenle.", s.abEnabled) { vm.setAbEnabled(it) }
        val ab = vm.evoAb
        if (ab == null) Text(stringResource(R.string.ui_kayit_yok), style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
        else {
            Text(stringResource(R.string.uif_kontrol_gorev_ctg, ab.controlN, fmt(ab.controlCtg)), style = MaterialTheme.typography.bodySmall, color = Mono2.strong)
            Text(stringResource(R.string.uif_varyant_gorev_ctg, ab.variantN, fmt(ab.variantCtg)), style = MaterialTheme.typography.bodySmall, color = Mono2.strong)
            if (ab.note.isNotBlank()) Text(ab.note, style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
        }
        Text(stringResource(R.string.uif_mimar_kilitli, shortModel(s.architectModel)), style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
        OutlinedButton(onClick = { vm.evoResetAb() }, border = BorderStroke(1.dp, Mono2.line)) { Text(stringResource(R.string.ui_sifirla), color = Mono2.strong) }
    }
    EvoCard {
        CardTitle("Depo bekçisi")
        MonoSwitch("Depolarımı düzenli kontrol et", "Yalnız rapor yazar, ana dala dokunmaz.", s.sentinelEnabled) { vm.setSentinelEnabled(it) }
        MonoChips(listOf("6 saat", "12 saat", "24 saat"), when (s.sentinelHours) { 6 -> 0; 24 -> 2; else -> 1 }) {
            vm.setSentinelHours(when (it) { 0 -> 6; 2 -> 24; else -> 12 })
        }
        MonoSwitch("Düzeltmeyi de hazırlasın", "Ayrı bir dalda taslak PR açar.", s.sentinelDraft, s.sentinelEnabled) { vm.setSentinelDraft(it) }
        var repos by remember(s.sentinelRepos) { mutableStateOf(s.sentinelRepos) }
        var budget by remember(s.sentinelBudget) { mutableStateOf(s.sentinelBudget.toString()) }
        OutlinedTextField(repos, { repos = it; vm.setSentinelRepos(it) }, textStyle = Mono.body, label = { Text(stringResource(R.string.ui_izlenen_repolar_en_fazla_5)) }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(budget, {
            budget = it
            it.replace(',', '.').toDoubleOrNull()?.let { v -> vm.setSentinelBudget(v) }
        }, singleLine = true, textStyle = Mono.body, label = { Text(stringResource(R.string.ui_gunluk_butce_usd)) }, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
        if (vm.evoSentinel.isEmpty()) Text(stringResource(R.string.ui_bekci_raporu_yok), style = MaterialTheme.typography.bodySmall, color = Mono2.weak)
        vm.evoSentinel.takeLast(5).asReversed().forEach { report ->
            Text(report.text, style = MaterialTheme.typography.bodySmall, color = Mono2.strong)
        }
    }
}

private fun fmt(v: Double) = String.format(java.util.Locale.US, "%.4f", v)
