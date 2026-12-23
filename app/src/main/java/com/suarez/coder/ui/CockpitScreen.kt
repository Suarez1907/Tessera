@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.cost.Pricing
import com.suarez.coder.cost.ProviderBalanceClient
import com.suarez.coder.execution.HotSandboxBackend
import com.suarez.coder.llm.CredentialPoolManager
import com.suarez.coder.ui.components.DisclosureSection
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraFacetSwitch
import com.suarez.coder.ui.components.TesseraScreenHeader
import com.suarez.coder.ui.components.TesseraSegmentedControl
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.components.tesseraSpatialCanvas
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.shader.AuraState
import com.suarez.coder.ui.shader.rememberShaderTelemetryState
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.SapphireType
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraTone

/** What runs, what waits for the user, how the server is, and what all of it cost. */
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

    var activeSegment by remember { mutableStateOf("NOW") }
    var loadingTelemetry by remember { mutableStateOf(false) }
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
                        "İşler, PR'lar ve harcama"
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
                            "NOW" to "Şimdi",
                            "SPENDING" to "Harcama",
                        ),
                    selectedKey = activeSegment,
                    onSelect = { activeSegment = it },
                    accentColor = TesseraSpatialPalette.CockpitFg,
                )

                if (activeSegment == "NOW") {
                    CockpitSummaryStrip(
                        activeJobs = activeJobs,
                        openPrCount = vm.openPrRadar.size,
                        healthLabel = cockpitHealthLabel(vps),
                    )
                    OpenPrCiRadarCard(vm = vm)
                    if (vm.settings.sandboxUrl.isNotBlank()) VpsJobsCard(vm = vm)
                    ServerCard(vm, vps, loadingTelemetry) {
                        loadingTelemetry = true
                        vm.fetchSandboxTelemetry { loadingTelemetry = false }
                    }
                    CockpitCollapsibleSection(title = "Otomasyon", stateKey = "cockpit_self_evolution") {
                        AutoMergeReleaseCard(vm = vm)
                        ParallelSwarmCard(vm = vm)
                        AutopilotCard(vm = vm)
                        RepoGardenerCard(vm = vm)
                    }
                } else {
                    SpendingContent(vm)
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
        CockpitSummaryTile(label = "Çalışan iş", value = activeJobs.toString(), modifier = Modifier.weight(1f))
        CockpitSummaryTile(label = "Açık PR", value = openPrCount.toString(), modifier = Modifier.weight(1f))
        CockpitSummaryTile(label = "Sunucu", value = healthLabel, modifier = Modifier.weight(1f))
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
            Text(label, style = MaterialTheme.typography.bodySmall, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                        "Paralel çalışma (swarm)",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "Birbirinden bağımsız parçaları aynı anda yaptırır. Daha hızlı biter, daha çok harcar.",
                        style = MaterialTheme.typography.bodySmall,
                        color = coder.muted,
                    )
                }
                TesseraFacetSwitch(
                    checked = enabled,
                    onCheckedChange = { vm.setParallelSwarmEnabled(it) },
                    contentDescription = "Paralel çalışma",
                )
            }
            if (enabled) {
                TesseraSegmentedControl(
                    options =
                        listOf(
                            "2" to "2 parça",
                            "3" to "3 parça",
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
                        "CI yeşilse otomatik birleştir",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "PR, bütün denetimler geçince birleştirilir. main dalına doğrudan yazılmaz.",
                        style = MaterialTheme.typography.bodySmall,
                        color = coder.muted,
                    )
                }
                TesseraFacetSwitch(
                    checked = autoMerge,
                    onCheckedChange = { vm.setAutoMergeOnGreenCi(it) },
                    contentDescription = "CI yeşilse otomatik birleştir",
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
                        "Kuyruk bitince sürüm yayımla",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "Sıradaki son iş birleşince bir kez sürüm yayımlanır.",
                        style = MaterialTheme.typography.bodySmall,
                        color = coder.muted,
                    )
                }
                TesseraFacetSwitch(
                    checked = autoRelease,
                    onCheckedChange = { vm.setAutoReleaseOnQueueEnd(it) },
                    contentDescription = "Kuyruk bitince sürüm yayımla",
                )
            }
            if (vm.lastMergeReleaseNotice.isNotBlank()) {
                Text(
                    vm.lastMergeReleaseNotice,
                    style = Plain.tiny,
                    color = coder.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Whether the server answers and how fast. Without one: where to connect it. */
@Composable
private fun ServerCard(
    vm: ChatViewModel,
    telemetry: HotSandboxBackend.SandboxTelemetry?,
    isMeasuring: Boolean,
    onMeasure: () -> Unit,
) {
    val isConnected = vm.settings.sandboxUrl.isNotBlank()
    val (text, color) =
        when {
            !isConnected -> "Bağlı değil. Ayarlar > Sunucu bölümünden bağlayabilirsin." to coder.muted
            isMeasuring -> "Ölçülüyor…" to coder.muted
            telemetry == null -> "Henüz ölçülmedi" to coder.muted
            telemetry.ok -> "Çalışıyor, ${telemetry.elapsedMs} ms'de yanıt verdi" to TesseraSpatialPalette.SuccessEmerald
            else -> "Yanıt vermiyor" to TesseraSpatialPalette.AlertCoral
        }
    TesseraSurfaceCard {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TesseraDuotoneIcon(icon = Icons.Outlined.CloudQueue, tone = TesseraTone.VPS, boxSize = 32.dp, iconSize = 17.dp)
            Column(Modifier.weight(1f)) {
                Text("Sunucu", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(text, style = MaterialTheme.typography.bodySmall, color = color)
            }
            if (isConnected) TextButton(onClick = onMeasure, enabled = !isMeasuring) { Text("Ölç") }
        }
    }
}

/** What is left at, or was spent with, every provider that has a key. Nothing at all while there is no key. */
@Composable
fun SapphireBalanceBadgesCard(
    vm: ChatViewModel,
    balances: List<ProviderBalanceClient.BalanceInfo>,
    balLoading: Boolean,
    onRefresh: () -> Unit,
) {
    val s = vm.settings
    val haptic = LocalHapticFeedback.current
    val shown = balances.filter { s.keyFor(it.provider).isNotBlank() }
    if (shown.isEmpty()) return
    val hasLow = shown.any { it.lowBalance }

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
                        "Sağlayıcı bakiyeleri",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "Bakiyesini bildirmeyenlerde bu telefondan harcadığın yazar.",
                        style = MaterialTheme.typography.bodySmall,
                        color = coder.muted,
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
            shown.forEach { b ->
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
                            b.provider.label + if (poolCount > 1) ", $poolCount anahtar" else "",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Text(
                        if (b.live) b.label else "${Pricing.formatUsd(b.usedUsd ?: 0.0)} harcandı",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (b.lowBalance) TesseraSpatialPalette.AlertCoral else coder.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
