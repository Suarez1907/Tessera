package com.suarez.coder.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.cost.ProviderBalanceClient
import com.suarez.coder.execution.HotSandboxBackend
import com.suarez.coder.llm.CredentialPoolManager
import com.suarez.coder.ui.shader.AgslQualityMode
import com.suarez.coder.ui.shader.AuraState
import com.suarez.coder.ui.shader.LiquidGlassRefraction.liquidGlass
import com.suarez.coder.ui.shader.ObsidianNebulaMesh.obsidianNebula
import com.suarez.coder.ui.shader.touchCaustic
import com.suarez.coder.ui.shader.conicAura
import com.suarez.coder.ui.shader.rememberShaderTelemetryState
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.SapphireShapes
import com.suarez.coder.ui.theme.SapphireType
import kotlinx.coroutines.launch

/**
 * Canlı VPS gecikme, LSP indeks, API bakiye ve AGSL motor telemetrisini tek cam yüzeyde sunan Kokpit ekranı.
 */
@Composable
fun CockpitScreen(
    vm: ChatViewModel,
    onOpenSettings: () -> Unit,
) {
    val isDark = LocalIsDark.current
    val haptic = LocalHapticFeedback.current
    val listState = rememberLazyListState()
    @Suppress("UNUSED_VARIABLE") val version = vm.settingsVersion

    var loadingTelemetry by remember { mutableStateOf(false) }
    var actionStatus by remember { mutableStateOf("") }
    var balances by remember { mutableStateOf(vm.providerBalances) }
    var balLoading by remember { mutableStateOf(false) }

    val telemetryState = rememberShaderTelemetryState(vm.settings)
    LaunchedEffect(vm.settingsVersion) {
        telemetryState.qualityMode = vm.settings.agslQualityMode
    }

    val vps = vm.vpsTelemetry
    val activeAura = when {
        vm.crashBanner != null -> AuraState.ALERT
        vm.running -> AuraState.STREAMING
        vps?.ok == true -> AuraState.BOTS_ACTIVE
        else -> AuraState.IDLE
    }
    LaunchedEffect(activeAura) { telemetryState.phase = activeAura.name }

    LaunchedEffect(vm.settings.sandboxUrl, vm.settingsVersion) {
        if (vm.settings.sandboxUrl.isNotBlank()) {
            loadingTelemetry = true
            vm.fetchSandboxTelemetry { loadingTelemetry = false }
        }
        balLoading = true
        vm.fetchProviderBalances(forceRefresh = false) { list ->
            balances = list
            balLoading = false
        }
        vm.loadHarnessTelemetry()
        vm.loadEvolutionVelocity()
    }

    val scrollOffset by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex * 0.14f + (listState.firstVisibleItemScrollOffset / 1800f)
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .then(
                if (isDark) Modifier.obsidianNebula(telemetryState, scrollOffset = scrollOffset, aura = activeAura)
                else Modifier.background(MaterialTheme.colorScheme.background),
            ),
    ) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Surface(
                shape = SapphireShapes.RowShape,
                color = if (isDark) SapphirePalette.Glass.copy(alpha = 0.84f) else MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, SapphirePalette.SapphireAccent.copy(alpha = 0.28f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .clip(SapphireShapes.RowShape)
                    .let { if (isDark) it.liquidGlass(blurRadius = 20.dp, refractionPx = 1.2f) else it },
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(Icons.Outlined.Hub, contentDescription = null, tint = SapphirePalette.SapphireAccent, modifier = Modifier.size(20.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Kokpit", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            "AGSL ${telemetryState.qualityMode.label} · ${telemetryState.fps.toInt()} FPS · ${telemetryState.phase}",
                            style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                            color = coder.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            loadingTelemetry = true
                            balLoading = true
                            vm.fetchSandboxTelemetry { loadingTelemetry = false }
                            vm.fetchProviderBalances(forceRefresh = true) { list -> balances = list; balLoading = false }
                            vm.loadHarnessTelemetry()
                            vm.loadEvolutionVelocity()
                        },
                        modifier = Modifier.touchCaustic(colorA = SapphirePalette.SapphireAccent, colorB = SapphirePalette.SapphireIris),
                    ) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Yenile", tint = SapphirePalette.SapphireAccent)
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Outlined.Settings, contentDescription = "Ayarlar", tint = coder.muted)
                    }
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "cockpit-vps-lsp") {
                    SapphireVpsCockpitCard(
                        vm = vm,
                        telemetry = vps,
                        loadingTelemetry = loadingTelemetry,
                        statusLine = actionStatus,
                        onMeasureTelemetry = {
                            loadingTelemetry = true
                            actionStatus = "Ölçülüyor & uyandırılıyor…"
                            vm.fetchSandboxTelemetry { t ->
                                loadingTelemetry = false
                                actionStatus = if (t.ok) "Çevrimiçi · ${t.elapsedMs} ms" else "Erişilemedi · GitHub Actions"
                            }
                        },
                        onWarmRepo = {
                            actionStatus = "Repo ısıtılıyor…"
                            vm.warmSandboxRepo { actionStatus = it }
                        },
                        onTriggerAutofix = {
                            actionStatus = "Otonom teşhis başlatılıyor…"
                            vm.triggerAutofixNow { actionStatus = it }
                        },
                    )
                }

                item(key = "cockpit-balances") {
                    SapphireBalanceBadgesCard(
                        vm = vm,
                        balances = balances,
                        balLoading = balLoading,
                        onRefresh = {
                            balLoading = true
                            vm.fetchProviderBalances(forceRefresh = true) { list ->
                                balances = list
                                balLoading = false
                            }
                        },
                    )
                }

                item(key = "cockpit-harness-mesh") {
                    val mesh = vm.harnessTelemetry
                    Surface(
                        shape = SapphireShapes.CardShape,
                        color = if (isDark) SapphirePalette.Glass.copy(alpha = 0.78f) else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, SapphirePalette.SapphireAccent.copy(alpha = 0.30f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(SapphireShapes.CardShape)
                            .let { if (isDark) it.liquidGlass(blurRadius = 18.dp, refractionPx = 1.0f) else it },
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Harness v5 — Atomik Mesh Telemetrisi", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                            val totalRuns = mesh?.totalRuns ?: 0
                            val greenPct = mesh?.firstPassGreenPercent ?: 0
                            val avgUsd = mesh?.avgCostUsd ?: 0.0
                            val mcSaves = mesh?.microConsultSaves ?: 0
                            val breakers = mesh?.circuitBreaks ?: 0
                            Text(
                                "Toplam Görev: $totalRuns · İlk Seferde Yeşil: %$greenPct · Ort. Maliyet: $${"%.4f".format(avgUsd)}",
                                style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                                color = SapphirePalette.SapphireAccent,
                            )
                            Text(
                                "Tier-2.5 MicroConsult Kurtarma: $mcSaves · Maliyet Sigortası: $breakers · Sembol İndeksi: ${vm.agent.tools.dependencyGraph.sources().size} dosya",
                                style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                                color = coder.muted,
                            )
                        }
                    }
                }

                item(key = "cockpit-agsl") {
                    Surface(
                        shape = SapphireShapes.CardShape,
                        color = if (isDark) SapphirePalette.Glass.copy(alpha = 0.78f) else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, coder.border),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(SapphireShapes.CardShape)
                            .let { if (isDark) it.liquidGlass(blurRadius = 18.dp, refractionPx = 1.0f) else it },
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("AGSL Sapphire Studio Motoru", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                            Text(
                                "Mod: ${telemetryState.qualityMode.label} · Saat: ${if (telemetryState.clockRunning) "Aktif" else "0 FPS Kilitli"} · Indexed: ${vm.agent.tools.dependencyGraph.sources().size} dosya",
                                style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                                color = coder.muted,
                            )
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                AgslQualityMode.entries.forEach { mode ->
                                    val selected = telemetryState.qualityMode == mode
                                    val accent = if (selected) SapphirePalette.SapphireAccent else coder.muted
                                    Surface(
                                        onClick = {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            vm.settings.agslQualityMode = mode
                                            telemetryState.qualityMode = mode
                                            vm.refreshSettings()
                                        },
                                        shape = SapphireShapes.ChipShape,
                                        color = if (selected) accent.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                                        border = BorderStroke(0.8.dp, if (selected) accent.copy(alpha = 0.55f) else coder.border),
                                    ) {
                                        Text(
                                            when (mode) {
                                                AgslQualityMode.FULL_120HZ -> "Tam 120Hz"
                                                AgslQualityMode.BALANCED_60HZ -> "Dengeli 60Hz"
                                                AgslQualityMode.POWER_SAVE_0FPS -> "Pil Tasarrufu 0 FPS"
                                            },
                                            style = Mono.tiny,
                                            color = accent,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "cockpit-evolution-velocity") {
                    EvolutionVelocityCard(
                        snapshot = vm.evolutionVelocity,
                        onRunBenchmark = { vm.benchmarkEmbeddings() },
                    )
                }
            }
        }
    }
}

/** Hem Kokpit sekmesinde hem Settings > ExecutionPage içinde kullanılan paylaşımlı VPS & LSP cam kartı. */
@Composable
fun SapphireVpsCockpitCard(
    vm: ChatViewModel,
    telemetry: HotSandboxBackend.SandboxTelemetry?,
    loadingTelemetry: Boolean,
    statusLine: String = "",
    onMeasureTelemetry: (() -> Unit)? = null,
    onWarmRepo: (() -> Unit)? = null,
    onTriggerAutofix: (() -> Unit)? = null,
) {
    val isDark = LocalIsDark.current
    val haptic = LocalHapticFeedback.current
    val ok = telemetry?.ok == true
    val indexedFiles = vm.agent.tools.dependencyGraph.sources().size
    val pillColor = when {
        loadingTelemetry -> coder.cacheMid
        ok -> Color(0xFF10B981)
        else -> coder.muted
    }

    Surface(
        shape = SapphireShapes.CardShape,
        color = if (isDark) SapphirePalette.Glass.copy(alpha = 0.80f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, if (ok) Color(0xFF10B981).copy(alpha = 0.35f) else coder.border),
        modifier = Modifier
            .fillMaxWidth()
            .clip(SapphireShapes.CardShape)
            .let { if (isDark) it.liquidGlass(blurRadius = 18.dp, refractionPx = 1.1f) else it }
            .let {
                if (ok && vm.settings.agslQualityMode != AgslQualityMode.POWER_SAVE_0FPS) {
                    it.conicAura(state = AuraState.CI_GREEN, cornerRadius = SapphireShapes.MediumCorner, borderWidth = 1.1.dp)
                } else it
            },
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Canlı VPS & LSP Kokpiti", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        "Sıcak sandbox üzerindeki LSP daemonları, repo indeksi ve gecikme.",
                        style = MaterialTheme.typography.bodySmall,
                        color = coder.muted,
                        maxLines = 2,
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = pillColor.copy(alpha = 0.14f),
                    border = BorderStroke(0.8.dp, pillColor.copy(alpha = 0.45f)),
                ) {
                    Text(
                        when {
                            loadingTelemetry -> "Ölçülüyor"
                            ok -> "Çevrimiçi · ${telemetry?.elapsedMs ?: 0}ms"
                            else -> "Beklemede"
                        },
                        style = SapphireType.numericStyle.copy(fontSize = 10.sp),
                        color = pillColor,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
            val t = telemetry
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    "Aktif İş" to "${t?.activeJobs ?: 0}",
                    "Boşta" to "${t?.idleSeconds ?: 0}s",
                    "Webhook" to "${t?.webhookEvents ?: 0}",
                    "LSP/İndeks" to "${t?.lspActive?.size ?: 0}/$indexedFiles",
                ).forEach { (k, v) ->
                    Surface(
                        shape = SapphireShapes.ChipShape,
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.50f),
                        border = BorderStroke(0.8.dp, coder.border),
                        modifier = Modifier.weight(1f),
                    ) {
                        Column(Modifier.padding(vertical = 8.dp, horizontal = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(v, style = SapphireType.numericStyle.copy(fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
                            Text(k, style = Mono.micro, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            val lspList = t?.lspActive.orEmpty()
            Text(
                if (lspList.isEmpty()) "Aktif LSP daemon: henüz yok (lsp_query kullanılınca otomatik başlar)"
                else "Aktif LSP daemonlar: ${lspList.joinToString(", ")}",
                style = Mono.tiny,
                color = coder.muted,
            )
            val badges = (t?.features?.takeIf { it.isNotEmpty() }
                ?: listOf("lsp", "workflow", "visual_qa", "browser", "mcp_stdio", "ssd_files", "fetch_md"))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                badges.forEach { feat ->
                    val label = when (feat) {
                        "lsp" -> "LSP <100ms"
                        "workflow" -> "Batch Script"
                        "visual_qa" -> "Visual QA"
                        "browser" -> "Playwright"
                        "mcp_stdio" -> "MCP stdio"
                        "ssd_files" -> "SSD Dosya"
                        "autofix" -> "Otonom PR"
                        "fetch_md" -> "fetch_md"
                        else -> feat
                    }
                    Surface(
                        shape = SapphireShapes.ChipShape,
                        color = SapphirePalette.SapphireAccent.copy(alpha = 0.10f),
                        border = BorderStroke(0.8.dp, SapphirePalette.SapphireAccent.copy(alpha = 0.30f)),
                    ) {
                        Text(label, style = Mono.micro, color = SapphirePalette.SapphireAccent, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                    }
                }
            }
            if (onMeasureTelemetry != null || onWarmRepo != null || onTriggerAutofix != null) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    onMeasureTelemetry?.let { act ->
                        OutlinedButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                act()
                            },
                            modifier = Modifier.touchCaustic(colorA = SapphirePalette.SapphireAccent, colorB = SapphirePalette.SapphireIris),
                        ) { Text("Test & Telemetri", style = Mono.tiny) }
                    }
                    onWarmRepo?.let { act ->
                        OutlinedButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                act()
                            },
                        ) { Text("Repoyu Isıt", style = Mono.tiny) }
                    }
                    onTriggerAutofix?.let { act ->
                        OutlinedButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                act()
                            },
                        ) { Text("Otonom Teşhis", style = Mono.tiny) }
                    }
                }
            }
            if (statusLine.isNotBlank()) {
                Text(statusLine, style = Mono.tiny, color = SapphirePalette.SapphireGlow)
            }
        }
    }
}

/** Hem Kokpit sekmesinde hem Settings > ProvidersPage içinde kullanılan paylaşımlı Bakiye & Anahtar Havuzu cam kartı. */
@Composable
fun SapphireBalanceBadgesCard(
    vm: ChatViewModel,
    balances: List<ProviderBalanceClient.BalanceInfo>,
    balLoading: Boolean,
    onRefresh: () -> Unit,
) {
    val s = vm.settings
    val isDark = LocalIsDark.current
    val haptic = LocalHapticFeedback.current
    val hasLow = balances.any { it.lowBalance }

    Surface(
        shape = SapphireShapes.CardShape,
        color = if (isDark) SapphirePalette.Glass.copy(alpha = 0.80f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, if (hasLow) Color(0xFFFB7185).copy(alpha = 0.45f) else coder.border),
        modifier = Modifier
            .fillMaxWidth()
            .clip(SapphireShapes.CardShape)
            .let { if (isDark) it.liquidGlass(blurRadius = 18.dp, refractionPx = 1.1f) else it },
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text("Canlı API Bakiyeleri & Anahtar Havuzu", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        "OpenRouter & DeepSeek canlı bakiye; diğerleri yerel kullanım özeti (5 dk önbellek).",
                        style = MaterialTheme.typography.bodySmall,
                        color = coder.muted,
                        maxLines = 2,
                    )
                }
                TextButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onRefresh()
                    },
                    modifier = Modifier.touchCaustic(colorA = SapphirePalette.SapphireAccent, colorB = SapphirePalette.SapphireIris),
                ) { Text(if (balLoading) "…" else "Yenile", style = Mono.tiny, color = SapphirePalette.SapphireAccent) }
            }
            balances.forEach { b ->
                val poolCount = CredentialPoolManager.parseKeys(s.keyFor(b.provider)).size
                val badge = when {
                    b.lowBalance -> Color(0xFFFB7185)
                    b.live -> Color(0xFF10B981)
                    else -> coder.muted
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(badge))
                        Text(b.provider.label + if (poolCount > 1) " ($poolCount× havuz)" else "", style = Mono.small)
                    }
                    Text(
                        b.label,
                        style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                        color = if (b.lowBalance) Color(0xFFFB7185) else coder.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
