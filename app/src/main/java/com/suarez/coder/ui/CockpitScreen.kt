@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.Analytics
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.Hub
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.cost.CostBreakdown
import com.suarez.coder.cost.FinOpsReport
import com.suarez.coder.cost.Pricing
import com.suarez.coder.cost.ProviderBalanceClient
import com.suarez.coder.execution.HotSandboxBackend
import com.suarez.coder.llm.CredentialPoolManager
import com.suarez.coder.ui.components.DisclosureSection
import com.suarez.coder.ui.components.TesseraCircularProgressRing
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraFacetSwitch
import com.suarez.coder.ui.components.TesseraScreenHeader
import com.suarez.coder.ui.components.TesseraSegmentedControl
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.components.tesseraSpatialCanvas
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.shader.AgslQualityMode
import com.suarez.coder.ui.shader.AuraState
import com.suarez.coder.ui.shader.conicAura
import com.suarez.coder.ui.shader.rememberShaderTelemetryState
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.SapphireShapes
import com.suarez.coder.ui.theme.SapphireType
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraTone
import com.suarez.coder.ui.theme.TesseraTypographyTokens
import java.util.Locale

/**
 * 3. Ekran: Kokpit & FinOps.
 *
 * - Üstte 2'li Segmented Control (`Kredi Havuzu` / `Maliyet & CI`)
 * - Dairesel KV-Cache ve Bütçe halkaları + Canvas 7 günlük maliyet/önbellek alan grafiği
 * - Canlı VPS & LSP Kokpiti (`TesseraFacetSwitch`), API Bakiyeleri, Harness v5, AGSL ve Öz-Gelişim Hızı
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CockpitScreen(
    vm: ChatViewModel,
    onOpenSettings: () -> Unit,
) {
    val isDark = LocalIsDark.current
    val haptic = LocalHapticFeedback.current
    val scrollState = rememberScrollState()

    @Suppress("UNUSED_VARIABLE")
    val version = vm.settingsVersion

    var activeSegment by remember { mutableStateOf("POOL") }
    var loadingTelemetry by remember { mutableStateOf(false) }
    var actionStatus by remember { mutableStateOf("") }
    var balances by remember {
        mutableStateOf(
            vm.providerBalances.ifEmpty {
                com.suarez.coder.data.Provider.entries.map { provider ->
                    ProviderBalanceClient.BalanceInfo(
                        provider = provider,
                        live = false,
                        remainingUsd = null,
                        usedUsd = 0.0,
                        label = "…",
                    )
                }
            },
        )
    }
    var balLoading by remember { mutableStateOf(false) }
    var costData by remember { mutableStateOf<CostBreakdown?>(null) }
    var finOps by remember { mutableStateOf<FinOpsReport.Summary?>(null) }
    var dailyHistory by remember { mutableStateOf<List<ChatViewModel.DailyFinOpsPoint>>(emptyList()) }

    val telemetryState = rememberShaderTelemetryState(vm.settings)
    LaunchedEffect(vm.settingsVersion) {
        telemetryState.qualityMode = vm.settings.agslQualityMode
    }

    val vps = vm.vpsTelemetry
    val activeJobs = vps?.activeJobs ?: 0
    val activeAura =
        when {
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
        vm.loadBenchmarkRuns()
        costData = vm.costBreakdown()
        finOps = vm.finOpsSummary()
        dailyHistory = vm.dailyFinOpsHistory(7)
    }

    val scrollOffset by remember {
        derivedStateOf { scrollState.value / 1800f }
    }

    Box(
        Modifier
            .fillMaxSize()
            .tesseraSpatialCanvas(isDark, telemetryState, scrollOffset = scrollOffset, aura = activeAura),
    ) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            TesseraScreenHeader(
                title = "Kokpit",
                subtitle =
                    if (LocalDeveloperTelemetry.current) {
                        "AGSL ${telemetryState.qualityMode.label} · ${telemetryState.fpsDisplay} FPS · ${telemetryState.phase}"
                    } else {
                        "VPS, maliyet ve öz-gelişim"
                    },
                vm = vm,
                telemetry = telemetryState,
                leading = {
                    TesseraDuotoneIcon(
                        icon = Icons.Outlined.Hub,
                        tone = TesseraTone.COCKPIT,
                    )
                },
                trailing = {
                    IconButton(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            loadingTelemetry = true
                            balLoading = true
                            vm.fetchSandboxTelemetry { loadingTelemetry = false }
                            vm.fetchProviderBalances(forceRefresh = true) { list ->
                                balances = list
                                balLoading = false
                            }
                            vm.loadHarnessTelemetry()
                            vm.loadEvolutionVelocity()
                            vm.loadBenchmarkRuns()
                            vm.refreshGardener()
                        },
                        modifier = Modifier.pressScale(hapticOnPress = false),
                    ) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Yenile", tint = TesseraSpatialPalette.CockpitFg)
                    }
                    IconButton(
                        onClick = onOpenSettings,
                        modifier = Modifier.pressScale(hapticOnPress = false),
                    ) {
                        Icon(Icons.Outlined.Settings, contentDescription = "Ayarlar", tint = coder.muted)
                    }
                },
            )

            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(scrollState)
                        .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 108.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TesseraSegmentedControl(
                    options =
                        listOf(
                            "POOL" to "Kredi Havuzu",
                            "COST_CI" to "Maliyet & CI",
                        ),
                    selectedKey = activeSegment,
                    onSelect = { activeSegment = it },
                    accentColor = TesseraSpatialPalette.CockpitFg,
                )

                CockpitSummaryStrip(
                    activeJobs = activeJobs,
                    openPrCount = vm.openPrRadar.size,
                    healthLabel = cockpitHealthLabel(vps),
                )

                OpenPrCiRadarCard(vm = vm)

                FinOpsRingsRow(
                    vm = vm,
                    costData = costData,
                )

                if (activeSegment == "POOL") {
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

                    FreeTierPoolCard(vm = vm)

                    VpsJobsCard(vm = vm)

                    CockpitCollapsibleSection(title = "Öz-Gelişim & Gardener", stateKey = "cockpit_self_evolution") {
                        RepoGardenerCard(vm = vm)
                        AutoMergeReleaseCard(vm = vm)
                        MutationGateCard(vm = vm)
                        EvolutionVelocityCard(
                            snapshot = vm.evolutionVelocity,
                            onRunBenchmark = { vm.benchmarkEmbeddings() },
                        )
                    }

                    CockpitCollapsibleSection(title = "Gelişmiş Telemetri", stateKey = "cockpit_advanced_telemetry") {
                        BenchmarkAbCard(vm = vm)
                        ParallelSwarmCard(vm = vm)
                        FinOpsSevenDayAreaChartCard(points = dailyHistory)
                        HarnessMeshTelemetryCard(vm)
                        AgslEngineControlCard(vm, telemetryState)
                    }
                } else {
                    AutopilotCard(vm = vm)

                    FinOpsSevenDayAreaChartCard(
                        points = dailyHistory,
                    )

                    finOps?.let { summary ->
                        FinOpsSavingsCard(summary)
                    }

                    costData?.let { d ->
                        CostBreakdownSummaryCard(d, vm.settings.usdTry)
                    }

                    SapphireVpsCockpitCard(
                        vm = vm,
                        telemetry = vps,
                        loadingTelemetry = loadingTelemetry,
                        statusLine = actionStatus,
                    )

                    CockpitCollapsibleSection(title = "Gelişmiş Telemetri", stateKey = "cockpit_advanced_telemetry_cost") {
                        BenchmarkAbCard(vm = vm)
                        HarnessMeshTelemetryCard(vm)
                    }
                }

                Spacer(Modifier.navigationBarsPadding().height(12.dp))
            }
        }
    }
}

/** VPS sağlık özeti: ölçüm yok → "Bilinmiyor", ölçüm başarılı → "İyi", başarısız → "Erişilemiyor". */
internal fun cockpitHealthLabel(telemetry: com.suarez.coder.execution.HotSandboxBackend.SandboxTelemetry?): String =
    when {
        telemetry == null -> "Bilinmiyor"
        telemetry.ok -> "İyi"
        else -> "Erişilemiyor"
    }

/** Kokpit'in en üstündeki üç metrikli özet şeridi: aktif iş, açık PR, VPS sağlığı. */
@Composable
private fun CockpitSummaryStrip(
    activeJobs: Int,
    openPrCount: Int,
    healthLabel: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CockpitSummaryTile(label = "Aktif İş", value = activeJobs.toString(), modifier = Modifier.weight(1f))
        CockpitSummaryTile(label = "Açık PR", value = openPrCount.toString(), modifier = Modifier.weight(1f))
        CockpitSummaryTile(label = "Sağlık", value = healthLabel, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun CockpitSummaryTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = Mono.micro, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Varsayılan KAPALI katlanabilir Kokpit grubu. Kartlar açılınca 16dp iç boşlukla dizilir. */
@Composable
private fun CockpitCollapsibleSection(
    title: String,
    stateKey: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    DisclosureSection(title = title, stateKey = stateKey) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

/**
 * Free Tier Mode canlı kontrol kartı: anahtar `vm.settings.freeTierModeEnabled`'a bağlıdır;
 * aktif ücretsiz sağlayıcı hapı ve rotasyon/cooldown özeti `vm.freeTierPoolStatus` akışından gelir.
 * Anahtar bilgisi bu kartta asla gösterilmez.
 */
@Composable
fun FreeTierPoolCard(vm: ChatViewModel) {
    val status by vm.freeTierPoolStatus.collectAsState()

    @Suppress("UNUSED_VARIABLE")
    val version = vm.settingsVersion
    val enabled = vm.settings.freeTierModeEnabled
    val isDark = LocalIsDark.current
    TesseraSurfaceCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                TesseraDuotoneIcon(
                    icon = Icons.Outlined.AccountBalanceWallet,
                    tone = TesseraTone.COCKPIT,
                    boxSize = 32.dp,
                    iconSize = 17.dp,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        "Free Tier Mode",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        if (enabled) "Yalnızca ücretsiz uçlar · ücretli uçlar kapalı" else "Kapalı · Normal Mode",
                        style = Mono.tiny,
                        color = coder.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (enabled) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = TesseraSpatialPalette.SuccessEmerald.copy(alpha = 0.16f),
                    ) {
                        Text(
                            "$0.00",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = TesseraSpatialPalette.SuccessEmerald,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
                TesseraFacetSwitch(
                    checked = enabled,
                    onCheckedChange = { vm.setFreeTierModeEnabled(it) },
                    activeColor = TesseraSpatialPalette.SuccessEmerald,
                    contentDescription = "Free Tier Mode",
                )
            }
            if (enabled) {
                val pillLabel =
                    status.activeLabel.ifBlank {
                        listOf(status.activeProvider, status.activeModel)
                            .filter { it.isNotBlank() }
                            .joinToString(" · ")
                    }
                if (pillLabel.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = if (isDark) SapphirePalette.Interactive else TesseraSpatialPalette.CockpitBg,
                    ) {
                        Text(
                            pillLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = TesseraSpatialPalette.CockpitFg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
                Text(
                    when {
                        status.summary.isNotBlank() -> status.summary
                        status.rotationCount > 0 -> "Rotasyon: ${status.rotationCount}"
                        else -> "Aktif ücretsiz uç bekleniyor…"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = coder.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (status.rotationCount > 0) {
                    Text(
                        "Rotasyon sayısı: ${status.rotationCount}",
                        style = Mono.tiny,
                        color = coder.muted,
                    )
                }
            }
        }
    }
}

/**
 * Parallel Swarm DAG canlı kontrol kartı: anahtar `vm.setParallelSwarmEnabled`'a,
 * dal seçici `vm.setSwarmMaxBranches`'a bağlıdır; canlı haplar `vm.swarmStatus` akışından gelir.
 * Anahtar bilgisi bu kartta asla gösterilmez.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ParallelSwarmCard(vm: ChatViewModel) {
    val status by vm.swarmStatus.collectAsState()

    @Suppress("UNUSED_VARIABLE")
    val version = vm.settingsVersion
    val enabled = status.enabled
    val isDark = LocalIsDark.current
    TesseraSurfaceCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                TesseraDuotoneIcon(
                    icon = Icons.Outlined.Hub,
                    tone = TesseraTone.COCKPIT,
                    boxSize = 32.dp,
                    iconSize = 17.dp,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        "Parallel Swarm DAG",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        if (enabled) "VPS görevi 2..3 paralel dala bölünür" else "Kapalı · tek dal akışı",
                        style = Mono.tiny,
                        color = coder.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TesseraFacetSwitch(
                    checked = enabled,
                    onCheckedChange = { vm.setParallelSwarmEnabled(it) },
                    activeColor = TesseraSpatialPalette.PrimaryBlue,
                    contentDescription = "Parallel Swarm DAG",
                )
            }
            if (enabled) {
                TesseraSegmentedControl(
                    options =
                        listOf(
                            "2" to "2 Dal",
                            "3" to "3 Dal",
                        ),
                    selectedKey = status.maxBranches.toString(),
                    onSelect = { vm.setSwarmMaxBranches(it.toIntOrNull() ?: 3) },
                    accentColor = TesseraSpatialPalette.PrimaryBlue,
                )
                if (status.subtasks.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        status.subtasks.forEachIndexed { index, subtask ->
                            val label =
                                listOf("Dal ${index + 1}", subtask.status)
                                    .filter { it.isNotBlank() }
                                    .joinToString(" · ")
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = if (isDark) SapphirePalette.Interactive else TesseraSpatialPalette.CockpitBg,
                            ) {
                                Text(
                                    label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TesseraSpatialPalette.CockpitFg,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }
                val phaseLabel =
                    when (status.phase) {
                        SwarmPhase.IDLE -> "Hazır"
                        SwarmPhase.PLANNING -> "Planlanıyor"
                        SwarmPhase.RUNNING -> "Çalışıyor"
                        SwarmPhase.MERGING -> "Birleştiriliyor"
                        SwarmPhase.INTEGRATED -> "Entegre edildi"
                        SwarmPhase.FALLBACK -> "Tek dala düşüldü"
                    }
                Surface(
                    shape = RoundedCornerShape(50),
                    color =
                        if (status.phase == SwarmPhase.FALLBACK) {
                            TesseraSpatialPalette.SuccessEmerald.copy(alpha = 0.16f)
                        } else if (isDark) {
                            SapphirePalette.Interactive
                        } else {
                            TesseraSpatialPalette.CockpitBg
                        },
                ) {
                    Text(
                        phaseLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = TesseraSpatialPalette.CockpitFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
                if (status.mergedBranches.isNotEmpty()) {
                    Text(
                        "Birleşen dallar: ${status.mergedBranches.size}",
                        style = Mono.tiny,
                        color = coder.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (status.summary.isNotBlank()) {
                    Text(
                        status.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = coder.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * Safe Auto-Merge + kuyruk sonu Release kartı: iki opt-in anahtar (varsayılan kapalı).
 * `blockMain=true` her zaman korunur; merge yalnızca 5 kapı (CI yeşil) sonrası açıkça yapılır.
 */
@Composable
fun AutoMergeReleaseCard(vm: ChatViewModel) {
    @Suppress("UNUSED_VARIABLE")
    val version = vm.settingsVersion
    val autoMerge = vm.settings.autoMergeOnGreenCi
    val autoRelease = vm.settings.autoReleaseOnQueueEnd
    TesseraSurfaceCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                TesseraDuotoneIcon(
                    icon = Icons.Outlined.Hub,
                    tone = TesseraTone.COCKPIT,
                    boxSize = 32.dp,
                    iconSize = 17.dp,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        "Otomatik Merge (CI Yeşilse)",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "5 kapı CI yeşilse PR merge edilir; blockMain=true korunur, main'e doğrudan yazılmaz.",
                        style = Mono.tiny,
                        color = coder.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TesseraFacetSwitch(
                    checked = autoMerge,
                    onCheckedChange = { vm.setAutoMergeOnGreenCi(it) },
                    activeColor = TesseraSpatialPalette.PrimaryBlue,
                    contentDescription = "Otomatik Merge (CI Yeşilse)",
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                TesseraDuotoneIcon(
                    icon = Icons.Outlined.Hub,
                    tone = TesseraTone.COCKPIT,
                    boxSize = 32.dp,
                    iconSize = 17.dp,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        "Kuyruk Sonu Release Yayınla",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "Sıralı kuyruğun son promptu başarıyla merge edilince bir kez Release yayınlanır.",
                        style = Mono.tiny,
                        color = coder.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TesseraFacetSwitch(
                    checked = autoRelease,
                    onCheckedChange = { vm.setAutoReleaseOnQueueEnd(it) },
                    activeColor = TesseraSpatialPalette.PrimaryBlue,
                    contentDescription = "Kuyruk Sonu Release Yayınla",
                )
            }
            if (vm.lastMergeReleaseNotice.isNotBlank()) {
                Text(
                    vm.lastMergeReleaseNotice,
                    style = Mono.tiny,
                    color = coder.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Mutation Kill Score canlı kontrol kartı: anahtar `vm.setMutationGateEnabled`'a,
 * mutant seçici `vm.setMutationMaxMutants`'a bağlıdır; canlı haplar `vm.mutationStatus` akışından gelir.
 * Anahtar bilgisi bu kartta asla gösterilmez.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MutationGateCard(vm: ChatViewModel) {
    val status by vm.mutationStatus.collectAsState()

    @Suppress("UNUSED_VARIABLE")
    val version = vm.settingsVersion
    val enabled = status.enabled
    val isDark = LocalIsDark.current
    TesseraSurfaceCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                TesseraDuotoneIcon(
                    icon = Icons.Outlined.Hub,
                    tone = TesseraTone.COCKPIT,
                    boxSize = 32.dp,
                    iconSize = 17.dp,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        "Mutation Kill Score",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        if (enabled) "VPS teslimatı öncesi diff mutantları koşulur" else "Kapalı · mutant koşusu yok",
                        style = Mono.tiny,
                        color = coder.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TesseraFacetSwitch(
                    checked = enabled,
                    onCheckedChange = { vm.setMutationGateEnabled(it) },
                    activeColor = TesseraSpatialPalette.PrimaryBlue,
                    contentDescription = "Mutation Kill Score",
                )
            }
            if (enabled) {
                TesseraSegmentedControl(
                    options =
                        listOf(
                            "3" to "3 Mutant",
                            "6" to "6 Mutant",
                            "12" to "12 Mutant",
                        ),
                    selectedKey = status.maxMutants.toString(),
                    onSelect = { vm.setMutationMaxMutants(it.toIntOrNull() ?: 6) },
                    accentColor = TesseraSpatialPalette.PrimaryBlue,
                )
                val phaseLabel =
                    when (status.phase) {
                        MutationPhase.IDLE -> "Hazır"
                        MutationPhase.RUNNING -> "Koşuluyor"
                        MutationPhase.DONE -> "Kill Score: %${status.killScorePercent}"
                        MutationPhase.UNAVAILABLE -> "Hesaplanamadı"
                    }
                Surface(
                    shape = RoundedCornerShape(50),
                    color =
                        if (status.phase == MutationPhase.UNAVAILABLE) {
                            TesseraSpatialPalette.SuccessEmerald.copy(alpha = 0.16f)
                        } else if (isDark) {
                            SapphirePalette.Interactive
                        } else {
                            TesseraSpatialPalette.CockpitBg
                        },
                ) {
                    Text(
                        phaseLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = TesseraSpatialPalette.CockpitFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
                if (status.phase == MutationPhase.DONE) {
                    Text(
                        "Killed: ${status.killed} · Survived: ${status.survived} · " +
                            "Compile errors: ${status.compileErrors} · Timeouts: ${status.timeouts}",
                        style = Mono.tiny,
                        color = coder.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (status.survivedLocations.isNotEmpty()) {
                        Text(
                            "Survived: ${status.survivedLocations.joinToString(", ")}",
                            style = Mono.tiny,
                            color = coder.muted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (status.summary.isNotBlank()) {
                    Text(
                        status.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = coder.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun FinOpsRingsRow(
    vm: ChatViewModel,
    costData: CostBreakdown?,
) {
    val isDark = LocalIsDark.current
    val cacheHitRate = (costData?.cacheHitRate ?: 0.0).toFloat().coerceIn(0f, 1f)
    val cacheHitPct = (cacheHitRate * 100f).toInt().coerceIn(0, 100)
    val monthUsd = costData?.monthUsd ?: 0.0
    val budgetUsd = vm.settings.budgetUsd.coerceAtLeast(0.01)
    val budgetFrac = (monthUsd / budgetUsd).toFloat().coerceIn(0f, 1f)

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TesseraSurfaceCard(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TesseraCircularProgressRing(
                    progress = cacheHitRate,
                    progressColor = TesseraSpatialPalette.SuccessEmerald,
                    trackColor = if (isDark) SapphirePalette.Interactive else TesseraSpatialPalette.BotsBg,
                    centerLabel = "%$cacheHitPct",
                    size = 46.dp,
                    strokeWidth = 4.5.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "KV-Cache İsabeti",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "Giriş önbellek oranı",
                        style = Mono.micro,
                        color = coder.muted,
                        maxLines = 1,
                    )
                }
            }
        }

        TesseraSurfaceCard(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TesseraCircularProgressRing(
                    progress = budgetFrac,
                    progressColor = if (budgetFrac > 0.85f) TesseraSpatialPalette.AlertCoral else TesseraSpatialPalette.CockpitFg,
                    trackColor = if (isDark) SapphirePalette.Interactive else TesseraSpatialPalette.CockpitBg,
                    centerLabel = "%${(budgetFrac * 100).toInt()}",
                    size = 46.dp,
                    strokeWidth = 4.5.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "Aylık Bütçe",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                    Text(
                        "${Pricing.formatUsd(monthUsd)} / ${Pricing.formatUsd(budgetUsd)}",
                        style = Mono.micro,
                        color = coder.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * Jetpack Compose `Canvas` ile çizilen 7 günlük maliyet ve KV-Cache önbellek alan grafiği.
 */
@Composable
fun FinOpsSevenDayAreaChartCard(
    points: List<ChatViewModel.DailyFinOpsPoint>,
    modifier: Modifier = Modifier,
) {
    val safePoints =
        if (points.isNotEmpty()) {
            points
        } else {
            listOf("Pzt", "Sal", "Çar", "Per", "Cum", "Cmt", "Paz").map {
                ChatViewModel.DailyFinOpsPoint(it, 0.0, 0f)
            }
        }
    val total7dUsd = safePoints.sumOf { it.costUsd }
    val avgCachePct = ((safePoints.map { it.cacheHitRate }.average()) * 100.0).toInt().coerceIn(0, 100)
    val maxUsd = safePoints.maxOfOrNull { it.costUsd }?.takeIf { it > 0.0 } ?: 1.0

    TesseraSurfaceCard(modifier = modifier) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TesseraDuotoneIcon(
                    icon = Icons.Outlined.Analytics,
                    tone = TesseraTone.COCKPIT,
                    boxSize = 32.dp,
                    iconSize = 17.dp,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        "7 Günlük Maliyet & Önbellek",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "Toplam ${Pricing.formatUsd(total7dUsd)} · Ort. KV-Cache %$avgCachePct",
                        style = Mono.tiny,
                        color = coder.muted,
                    )
                }
            }

            Canvas(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(116.dp),
            ) {
                val w = size.width.coerceAtLeast(1f)
                val h = size.height.coerceAtLeast(1f)
                val topPad = 10.dp.toPx()
                val bottomPad = 10.dp.toPx()
                val plotH = (h - topPad - bottomPad).coerceAtLeast(1f)
                val gridColor = Color(0xFF94A3B8).copy(alpha = 0.22f)

                for (g in 0..2) {
                    val gy = topPad + plotH * (g / 2f)
                    drawLine(gridColor, Offset(0f, gy), Offset(w, gy), strokeWidth = 1f)
                }

                val count = safePoints.size.coerceAtLeast(2)
                val stepX = w / (count - 1).toFloat()

                val costPoints =
                    safePoints.mapIndexed { idx, p ->
                        val norm = (p.costUsd / maxUsd).toFloat().coerceIn(0f, 1f)
                        Offset(idx * stepX, topPad + plotH * (1f - norm))
                    }
                val cachePoints =
                    safePoints.mapIndexed { idx, p ->
                        val norm = p.cacheHitRate.coerceIn(0f, 1f)
                        Offset(idx * stepX, topPad + plotH * (1f - norm))
                    }

                // Maliyet alan dolgusu + çizgisi
                val areaPath =
                    Path().apply {
                        moveTo(costPoints.first().x, h - bottomPad)
                        costPoints.forEach { pt -> lineTo(pt.x, pt.y) }
                        lineTo(costPoints.last().x, h - bottomPad)
                        close()
                    }
                drawPath(
                    path = areaPath,
                    brush =
                        Brush.verticalGradient(
                            listOf(
                                TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.26f),
                                TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.02f),
                            ),
                        ),
                )
                val costStroke =
                    Path().apply {
                        moveTo(costPoints.first().x, costPoints.first().y)
                        for (i in 1 until costPoints.size) {
                            val prev = costPoints[i - 1]
                            val cur = costPoints[i]
                            val midX = (prev.x + cur.x) * 0.5f
                            cubicTo(midX, prev.y, midX, cur.y, cur.x, cur.y)
                        }
                    }
                drawPath(
                    path = costStroke,
                    color = TesseraSpatialPalette.PrimaryBlue,
                    style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )

                // KV-Cache eğrisi
                val cacheStroke =
                    Path().apply {
                        moveTo(cachePoints.first().x, cachePoints.first().y)
                        for (i in 1 until cachePoints.size) {
                            val prev = cachePoints[i - 1]
                            val cur = cachePoints[i]
                            val midX = (prev.x + cur.x) * 0.5f
                            cubicTo(midX, prev.y, midX, cur.y, cur.x, cur.y)
                        }
                    }
                drawPath(
                    path = cacheStroke,
                    color = TesseraSpatialPalette.SuccessEmerald,
                    style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )

                costPoints.forEach { pt ->
                    drawCircle(color = TesseraSpatialPalette.PrimaryBlue, radius = 3.dp.toPx(), center = pt)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                safePoints.forEach { p ->
                    Text(
                        text = p.dayLabel,
                        style = Mono.micro,
                        color = coder.muted,
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(TesseraSpatialPalette.PrimaryBlue))
                    Text("Maliyet ($)", style = Mono.micro, color = coder.muted)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(TesseraSpatialPalette.SuccessEmerald))
                    Text(stringResource(R.string.ui_kv_cache), style = Mono.micro, color = coder.muted)
                }
            }
        }
    }
}

@Composable
private fun CostBreakdownSummaryCard(
    data: CostBreakdown,
    usdTry: Double,
) {
    TesseraSurfaceCard {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.ui_harcama_dagilimi), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    "${Pricing.formatUsd(data.totalUsd)} (${Pricing.formatTry(data.totalUsd * usdTry)})",
                    style = Mono.small.copy(fontWeight = FontWeight.SemiBold),
                    color = coder.cost,
                )
            }
            if (data.byRole.isEmpty()) {
                Text(stringResource(R.string.ui_henuz_kaydedilmis_maliyet_yok), style = Mono.tiny, color = coder.muted)
            } else {
                val maxVal = data.byRole.maxOfOrNull { it.second }?.takeIf { it > 0.0 } ?: 1.0
                data.byRole.take(5).forEach { (role, usd) ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(role, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                            Text(Pricing.formatUsd(usd), style = Mono.tiny, color = coder.cost)
                        }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .clip(CircleShape)
                                .background(coder.border),
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth((usd / maxVal).toFloat().coerceIn(0.03f, 1f))
                                    .height(5.dp)
                                    .clip(CircleShape)
                                    .background(TesseraSpatialPalette.PrimaryBlue),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HarnessMeshTelemetryCard(vm: ChatViewModel) {
    val mesh = vm.harnessTelemetry
    val wt = vm.wheelTelemetry
    TesseraSurfaceCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Harness v5 — Atomik Mesh Telemetrisi",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            val totalRuns = mesh?.totalRuns ?: 0
            val greenPct = mesh?.firstPassGreenPercent ?: 0
            val avgUsd = mesh?.avgCostUsd ?: 0.0
            val mcSaves = mesh?.microConsultSaves ?: 0
            val breakers = mesh?.circuitBreaks ?: 0
            Text(
                "Toplam Görev: $totalRuns · İlk Seferde Yeşil: %$greenPct · Ort. Maliyet: $${"%.4f".format(avgUsd)}",
                style = SapphireType.numericStyle.copy(fontSize = 11.5.sp),
                color = TesseraSpatialPalette.PrimaryBlue,
            )
            Text(
                "MicroConsult Kurtarma: $mcSaves · Maliyet Sigortası: $breakers · Sembol İndeksi: ${vm.agent.tools.dependencyGraph.sources().size} dosya",
                style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                color = coder.muted,
            )
            val hashTag = if (wt.activePrefixHash.isNotBlank()) " (#${wt.activePrefixHash.take(8)})" else ""
            Text(
                "Wheel v2: ${wt.activeRing.shortLabel} (${wt.activeGear.shortLabel}) · İşçi: ${wt.parallelWorkerCount} · " +
                    "FailureChord: ${wt.failureChordCount} · Önek Cache: %${wt.prefixCacheReusePercent}$hashTag",
                style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                color = coder.muted,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgslEngineControlCard(
    vm: ChatViewModel,
    telemetryState: com.suarez.coder.ui.shader.ShaderTelemetryState,
) {
    val isDark = LocalIsDark.current
    val haptic = LocalHapticFeedback.current
    TesseraSurfaceCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.ui_agsl_sapphire_studio_motoru), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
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
                    val accent = if (selected) TesseraSpatialPalette.PrimaryBlue else coder.muted
                    Surface(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            vm.settings.agslQualityMode = mode
                            telemetryState.qualityMode = mode
                            vm.refreshSettings()
                        },
                        shape = RoundedCornerShape(12.dp),
                        color =
                            if (selected) {
                                TesseraTone.CHAT.containerColor(
                                    isDark,
                                )
                            } else {
                                (if (isDark) SapphirePalette.Interactive else TesseraSpatialPalette.RecessedSurface)
                            },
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

/** Canlı VPS & LSP Kokpiti kartı: 22dp köşeler, pastel duotone ikon, TesseraFacetSwitch, 3 büyük metrik. */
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
    val indexedFiles =
        vm.agent.tools.dependencyGraph
            .sources()
            .size
    val pillColor =
        when {
            loadingTelemetry -> coder.cacheMid
            ok -> TesseraSpatialPalette.SuccessEmerald
            else -> coder.muted
        }
    var sandboxEnabled by remember(vm.settings.executionBackend, vm.settingsVersion) {
        mutableStateOf(vm.settings.executionBackend == "sandbox")
    }

    TesseraSurfaceCard(
        modifier =
            Modifier
                .clip(com.suarez.coder.ui.theme.TesseraSpatialShapes.CardShape)
                .let {
                    if (activeJobs > 0 && vm.settings.agslQualityMode != AgslQualityMode.POWER_SAVE_0FPS) {
                        it.conicAura(state = AuraState.BOTS_ACTIVE, cornerRadius = 22.dp, borderWidth = 1.1.dp)
                    } else {
                        it
                    }
                },
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                TesseraDuotoneIcon(
                    icon = Icons.Outlined.CloudQueue,
                    tone = TesseraTone.VPS,
                    boxSize = 34.dp,
                    iconSize = 18.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "Canlı VPS & LSP Kokpiti",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        when {
                            loadingTelemetry -> "Ölçülüyor…"
                            ok -> "VPS Çevrimiçi · ${telemetry?.elapsedMs ?: 0}ms"
                            else -> "Sıcak sandbox LSP daemonları"
                        },
                        style = Mono.tiny,
                        color = pillColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TesseraFacetSwitch(
                    checked = sandboxEnabled,
                    onCheckedChange = { enabled ->
                        sandboxEnabled = enabled
                        vm.settings.executionBackend = if (enabled) "sandbox" else "github"
                        vm.refreshSettings()
                    },
                    activeColor = TesseraSpatialPalette.VpsFg,
                    contentDescription = "Sıcak VPS Sandbox",
                )
            }

            val t = telemetry
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                HeroMetricColumn(
                    value = "${t?.activeJobs ?: 0}",
                    label = "Aktif İş",
                    accent = if ((t?.activeJobs ?: 0) > 0) TesseraSpatialPalette.PrimaryBlue else MaterialTheme.colorScheme.onSurface,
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
                if (lspList.isEmpty()) {
                    "Aktif LSP daemon: henüz yok (lsp_query ile otomatik başlar)"
                } else {
                    "Aktif LSP daemonlar: ${lspList.joinToString(", ")}"
                },
                style = MaterialTheme.typography.bodySmall,
                color = coder.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            val badges = (
                t?.features?.takeIf { it.isNotEmpty() }
                    ?: listOf("lsp", "workflow", "visual_qa", "browser", "mcp_stdio", "ssd_files")
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                badges.forEach { feat ->
                    val label =
                        when (feat) {
                            "lsp" -> "LSP <100ms"
                            "workflow" -> "Batch Script"
                            "visual_qa" -> "Visual QA"
                            "browser" -> "Playwright"
                            "mcp_stdio" -> "MCP"
                            "ssd_files" -> "SSD Dosya"
                            "autofix" -> "Otonom PR"
                            else -> feat
                        }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = TesseraTone.VPS.containerColor(isDark),
                    ) {
                        Text(
                            label,
                            style = MaterialTheme.typography.labelSmall,
                            color = TesseraSpatialPalette.VpsFg,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            if (onMeasureTelemetry != null || onWarmRepo != null || onTriggerAutofix != null) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    onMeasureTelemetry?.let { act ->
                        FilledTonalButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                act()
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.pressScale(hapticOnPress = false),
                        ) { Text(stringResource(R.string.ui_test_telemetri), style = MaterialTheme.typography.labelMedium) }
                    }
                    onWarmRepo?.let { act ->
                        FilledTonalButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                act()
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.pressScale(hapticOnPress = false),
                        ) { Text(stringResource(R.string.ui_repoyu_isit), style = MaterialTheme.typography.labelMedium) }
                    }
                    onTriggerAutofix?.let { act ->
                        FilledTonalButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                act()
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.pressScale(hapticOnPress = false),
                        ) { Text(stringResource(R.string.ui_otonom_teshis), style = MaterialTheme.typography.labelMedium) }
                    }
                }
            }

            if (statusLine.isNotBlank()) {
                Text(statusLine, style = MaterialTheme.typography.bodySmall, color = TesseraSpatialPalette.VpsFg)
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
    val haptic = LocalHapticFeedback.current
    val hasLow = balances.any { it.lowBalance }

    TesseraSurfaceCard(
        borderColor = if (hasLow) TesseraSpatialPalette.AlertCoral.copy(alpha = 0.45f) else null,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                TesseraDuotoneIcon(
                    icon = Icons.Outlined.AccountBalanceWallet,
                    tone = TesseraTone.COCKPIT,
                    boxSize = 32.dp,
                    iconSize = 17.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "Canlı API Bakiyeleri & Anahtar Havuzu",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "OpenRouter & DeepSeek canlı bakiye; diğerleri yerel kullanım özeti.",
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
                ) {
                    Text(
                        if (balLoading) "…" else "Yenile",
                        style = MaterialTheme.typography.labelLarge,
                        color = TesseraSpatialPalette.CockpitFg,
                    )
                }
            }
            balances.forEach { b ->
                val poolCount = CredentialPoolManager.parseKeys(s.keyFor(b.provider)).size
                val badge =
                    when {
                        b.lowBalance -> TesseraSpatialPalette.AlertCoral
                        b.live -> TesseraSpatialPalette.SuccessEmerald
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
                        color = if (b.lowBalance) TesseraSpatialPalette.AlertCoral else coder.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
