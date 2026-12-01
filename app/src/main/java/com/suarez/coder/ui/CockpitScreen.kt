package com.suarez.coder.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Brush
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
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.shader.AgslQualityMode
import com.suarez.coder.ui.shader.AuraState
import com.suarez.coder.ui.shader.LiquidGlassRefraction.liquidGlass
import com.suarez.coder.ui.shader.ObsidianNebulaMesh.obsidianNebula
import com.suarez.coder.ui.shader.conicAura
import com.suarez.coder.ui.shader.rememberShaderTelemetryState
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.SapphireShapes
import com.suarez.coder.ui.theme.SapphireType
import com.suarez.coder.ui.theme.TesseraTypographyTokens

/**
 * Tessera Apple TV Hero Kokpit: ferah tipografik metrikler, FlowRow chip/aksiyonlar (sıfır kesilme)
 * ve 0 aktif iş durumunda kesin IDLE (0 FPS) kilidi.
 */
@OptIn(ExperimentalLayoutApi::class)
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
    val activeJobs = vps?.activeJobs ?: 0
    val activeAura = when {
        vm.running -> AuraState.STREAMING
        activeJobs > 0 -> AuraState.BOTS_ACTIVE
        else -> AuraState.IDLE
    }
    LaunchedEffect(activeJobs, vm.running) {
        telemetryState.syncActiveJobs(activeJobs = activeJobs, running = vm.running)
    }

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
            // Frameless Editorial Header
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "Kokpit",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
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
                    modifier = Modifier.pressScale(hapticOnPress = false),
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Yenile", tint = SapphirePalette.SapphireAccent)
                }
                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.pressScale(hapticOnPress = false),
                ) {
                    Icon(Icons.Outlined.Settings, contentDescription = "Ayarlar", tint = coder.muted)
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 108.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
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
                        color = if (isDark) SapphirePalette.Panel else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(0.5.dp, if (isDark) SapphirePalette.SpecularRim else coder.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Harness v5 — Atomik Mesh Telemetrisi", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                            val totalRuns = mesh?.totalRuns ?: 0
                            val greenPct = mesh?.firstPassGreenPercent ?: 0
                            val avgUsd = mesh?.avgCostUsd ?: 0.0
                            val mcSaves = mesh?.microConsultSaves ?: 0
                            val breakers = mesh?.circuitBreaks ?: 0
                            Text(
                                "Toplam Görev: $totalRuns · İlk Seferde Yeşil: %$greenPct · Ort. Maliyet: $${"%.4f".format(avgUsd)}",
                                style = SapphireType.numericStyle.copy(fontSize = 11.5.sp),
                                color = SapphirePalette.SapphireAccent,
                            )
                            Text(
                                "MicroConsult Kurtarma: $mcSaves · Maliyet Sigortası: $breakers · Sembol İndeksi: ${vm.agent.tools.dependencyGraph.sources().size} dosya",
                                style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                                color = coder.muted,
                            )
                        }
                    }
                }

                item(key = "cockpit-agsl") {
                    Surface(
                        shape = SapphireShapes.CardShape,
                        color = if (isDark) SapphirePalette.Panel else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(0.5.dp, if (isDark) SapphirePalette.SpecularRim else coder.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("AGSL Sapphire Studio Motoru", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                            Text(
                                "Mod: ${telemetryState.qualityMode.label} · Saat: ${if (telemetryState.clockRunning) "Aktif" else "0 FPS Kilitli"} · İndeks: ${vm.agent.tools.dependencyGraph.sources().size} dosya",
                                style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                                color = coder.muted,
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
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
                                        shape = CircleShape,
                                        color = if (selected) accent.copy(alpha = 0.16f) else (if (isDark) SapphirePalette.Interactive else MaterialTheme.colorScheme.surfaceVariant),
                                        modifier = Modifier.pressScale(hapticOnPress = false),
                                    ) {
                                        Text(
                                            when (mode) {
                                                AgslQualityMode.FULL_120HZ -> "Tam 120Hz"
                                                AgslQualityMode.BALANCED_60HZ -> "Dengeli 60Hz"
                                                AgslQualityMode.POWER_SAVE_0FPS -> "Pil Tasarrufu 0 FPS"
                                            },
                                            style = MaterialTheme.typography.labelMedium,
                                            color = accent,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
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

                item(key = "cockpit-bottom-spacer") {
                    Spacer(Modifier.navigationBarsPadding().height(12.dp))
                }
            }
        }
    }
}

/** Apple TV Hero Kokpit Kartı: yumuşak AGSL ışık + canlı VPS gecikmesi + büyük 3 metrik + FlowRow chip/butonlar. */
@OptIn(ExperimentalLayoutApi::class)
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
    val activeJobs = telemetry?.activeJobs ?: 0
    val indexedFiles = vm.agent.tools.dependencyGraph.sources().size
    val pillColor = when {
        loadingTelemetry -> coder.cacheMid
        ok -> SapphirePalette.EmeraldLive
        else -> coder.muted
    }

    Surface(
        shape = SapphireShapes.LargeShape,
        color = if (isDark) SapphirePalette.Panel else MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.5.dp, if (isDark) SapphirePalette.SpecularRim else coder.border),
        modifier = Modifier
            .fillMaxWidth()
            .clip(SapphireShapes.LargeShape)
            .let { if (isDark) it.liquidGlass(blurRadius = 20.dp, refractionPx = 1.0f) else it }
            .let {
                // Only run aura animation when jobs are actually active (0 jobs -> 0 FPS IDLE)
                if (activeJobs > 0 && vm.settings.agslQualityMode != AgslQualityMode.POWER_SAVE_0FPS) {
                    it.conicAura(state = AuraState.BOTS_ACTIVE, cornerRadius = SapphireShapes.LargeCorner, borderWidth = 1.1.dp)
                } else it
            },
    ) {
        Column(
            Modifier
                .then(
                    if (isDark) {
                        Modifier.background(
                            Brush.verticalGradient(
                                listOf(
                                    SapphirePalette.SapphireAccent.copy(alpha = 0.08f),
                                    Color.Transparent,
                                ),
                            ),
                        )
                    } else Modifier,
                )
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("Canlı VPS & LSP Kokpiti", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        "Sıcak sandbox LSP daemonları ve repo indeksi",
                        style = MaterialTheme.typography.bodySmall,
                        color = coder.muted,
                        maxLines = 2,
                    )
                }
                Spacer(Modifier.size(8.dp))
                Surface(
                    shape = CircleShape,
                    color = pillColor.copy(alpha = 0.14f),
                ) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(pillColor))
                        Text(
                            when {
                                loadingTelemetry -> "Ölçülüyor"
                                ok -> "VPS Çevrimiçi · ${telemetry?.elapsedMs ?: 0}ms"
                                else -> "Beklemede"
                            },
                            style = SapphireType.numericStyle.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                            color = pillColor,
                            maxLines = 1,
                        )
                    }
                }
            }

            // 3 Large Typographic Hero Metrics (frameless, zero nested boxes)
            val t = telemetry
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                HeroMetricColumn(
                    value = "${t?.activeJobs ?: 0}",
                    label = "Aktif İş",
                    accent = if ((t?.activeJobs ?: 0) > 0) SapphirePalette.SapphireAccent else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                HeroMetricColumn(
                    value = "${t?.lspActive?.size ?: 0}/$indexedFiles",
                    label = "LSP / İndeks",
                    accent = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                HeroMetricColumn(
                    value = "${t?.idleSeconds ?: 0}s",
                    label = "Boşta · WH ${t?.webhookEvents ?: 0}",
                    accent = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }

            val lspList = t?.lspActive.orEmpty()
            Text(
                if (lspList.isEmpty()) "Aktif LSP daemon: henüz yok (lsp_query kullanılınca otomatik başlar)"
                else "Aktif LSP daemonlar: ${lspList.joinToString(", ")}",
                style = MaterialTheme.typography.bodySmall,
                color = coder.muted,
            )

            val badges = (t?.features?.takeIf { it.isNotEmpty() }
                ?: listOf("lsp", "workflow", "visual_qa", "browser", "mcp_stdio", "ssd_files", "fetch_md"))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                badges.forEach { feat ->
                    val label = when (feat) {
                        "lsp" -> "LSP <100ms"
                        "workflow" -> "Batch Script"
                        "visual_qa" -> "Visual QA"
                        "browser" -> "Playwright"
                        "mcp_stdio" -> "MCP"
                        "ssd_files" -> "SSD Dosya"
                        "autofix" -> "Otonom PR"
                        "fetch_md" -> "fetch_md"
                        else -> feat
                    }
                    Surface(
                        shape = CircleShape,
                        color = if (isDark) SapphirePalette.Interactive else MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Text(
                            label,
                            style = MaterialTheme.typography.labelSmall,
                            color = SapphirePalette.SapphireGlow.let { if (isDark) it else MaterialTheme.colorScheme.primary },
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                }
            }

            if (onMeasureTelemetry != null || onWarmRepo != null || onTriggerAutofix != null) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    onMeasureTelemetry?.let { act ->
                        FilledTonalButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                act()
                            },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            modifier = Modifier.pressScale(hapticOnPress = false),
                        ) { Text("Test & Telemetri", style = MaterialTheme.typography.labelLarge) }
                    }
                    onWarmRepo?.let { act ->
                        FilledTonalButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                act()
                            },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            modifier = Modifier.pressScale(hapticOnPress = false),
                        ) { Text("Repoyu Isıt", style = MaterialTheme.typography.labelLarge) }
                    }
                    onTriggerAutofix?.let { act ->
                        FilledTonalButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                act()
                            },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            modifier = Modifier.pressScale(hapticOnPress = false),
                        ) { Text("Otonom Teşhis", style = MaterialTheme.typography.labelLarge) }
                    }
                }
            }

            if (statusLine.isNotBlank()) {
                Text(statusLine, style = MaterialTheme.typography.bodySmall, color = SapphirePalette.SapphireGlow)
            }
        }
    }
}

@Composable
private fun HeroMetricColumn(
    value: String,
    label: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            value,
            style = TesseraTypographyTokens.HeroMetric,
            color = accent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = coder.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Hem Kokpit sekmesinde hem Settings > ProvidersPage içinde kullanılan paylaşımlı Bakiye & Anahtar Havuzu kartı. */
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
        color = if (isDark) SapphirePalette.Panel else MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.5.dp, if (hasLow) Color(0xFFFB7185).copy(alpha = 0.45f) else (if (isDark) SapphirePalette.SpecularRim else coder.border)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
                    modifier = Modifier.pressScale(hapticOnPress = false),
                ) { Text(if (balLoading) "…" else "Yenile", style = MaterialTheme.typography.labelLarge, color = SapphirePalette.SapphireAccent) }
            }
            balances.forEach { b ->
                val poolCount = CredentialPoolManager.parseKeys(s.keyFor(b.provider)).size
                val badge = when {
                    b.lowBalance -> Color(0xFFFB7185)
                    b.live -> SapphirePalette.EmeraldLive
                    else -> coder.muted
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(badge))
                        Text(
                            b.provider.label + if (poolCount > 1) " ($poolCount× havuz)" else "",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Text(
                        b.label,
                        style = SapphireType.numericStyle.copy(fontSize = 11.5.sp),
                        color = if (b.lowBalance) Color(0xFFFB7185) else coder.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
