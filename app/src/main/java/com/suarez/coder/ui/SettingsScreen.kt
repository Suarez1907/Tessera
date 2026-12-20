package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.util.runCatchingCancellable
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.llm.CredentialPoolManager
import com.suarez.coder.llm.ModelPresetRegistry
import com.suarez.coder.llm.AmdTokenLabProvider
import com.suarez.coder.llm.NvidiaNimProvider
import com.suarez.coder.llm.RoleBindingResolver
import com.suarez.coder.ui.components.DisclosureSection
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraFacetSwitch
import com.suarez.coder.ui.components.TesseraTopBarStatus
import com.suarez.coder.ui.components.TesseraScreenHeader
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.components.tesseraSpatialCanvas
import com.suarez.coder.ui.motion.TesseraMotion
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.shader.AgslQualityMode
import com.suarez.coder.ui.shader.AuraState
import com.suarez.coder.ui.shader.rememberShaderTelemetryState
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.SapphireShapes
import com.suarez.coder.ui.theme.SapphireType
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraTone
import com.suarez.coder.ui.theme.roleTone
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class Page(
    val title: String,
    val vectorIcon: androidx.compose.ui.graphics.vector.ImageVector,
    val blurb: String,
    val tone: TesseraTone,
) {
    HOME("Ayarlar", Icons.Outlined.Tune, "", TesseraTone.SETTINGS),
    PROVIDERS(
        "Sağlayıcılar & API",
        Icons.Outlined.Key,
        "Anahtarlar, Bedrock, Azure AI, NVIDIA NIM, AMD Token Lab ve bağlantı testi",
        TesseraTone.SETTINGS,
    ),
    ROLE_ROUTING(
        "Rol Bazlı API & Model Yönlendirme",
        Icons.Outlined.Hub,
        "Mimar, Uygulayıcı, Ajan, Planlayıcı, Doğrulayıcı ve Evrim kilitleri",
        TesseraTone.CHAT,
    ),
    ARCHITECT("Mimar & Yönlendirme", Icons.Outlined.Tune, "Düşünme, çıktı sınırları, Decision 1, Flex", TesseraTone.COCKPIT),
    CACHE("Önbellek & Bağlam", Icons.Outlined.Layers, "Context Caching, sıkıştırma, geçmiş", TesseraTone.BOTS),
    GITHUB("GitHub & Bütçe", Icons.Outlined.AccountBalanceWallet, "Token, repo, onay, bütçe ve fiyatlar", TesseraTone.VPS),
    TEMPLATES("Komut şablonları", Icons.Outlined.Terminal, "Sohbette / ile açılan hazır istemler", TesseraTone.CHAT),
    EVOLUTION("Öz-Gelişim", Icons.Outlined.Memory, "Kümeler, koşullu hafıza, modeller ve self-PR", TesseraTone.SETTINGS),
    SKILLS("Yetenekler (Skills)", Icons.Outlined.Star, "Sistem talimatına ad ve açıklama; tam metin load_skill ile", TesseraTone.NPU),
    MCP("MCP & Dokümantasyon", Icons.Outlined.Hub, "Uzak sunucular, Context7, belge önbelleği", TesseraTone.BOTS),
    EXECUTION("Yürütme & Cihaz-İçi Zeka", Icons.Outlined.Memory, "Sandbox, Tier-0, görsel QA ve eleştirmen", TesseraTone.NPU),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    vm: ChatViewModel,
    embeddedInDock: Boolean = false,
    onBack: () -> Unit,
) {
    var page by rememberSaveable { mutableStateOf(Page.HOME) }
    val isDark = LocalIsDark.current
    val vScroll = rememberScrollState()

    @Suppress("UNUSED_VARIABLE")
    val settingsVer = vm.settingsVersion
    val shaderTelemetry = rememberShaderTelemetryState(vm.settings)
    LaunchedEffect(vm.settingsVersion) {
        shaderTelemetry.qualityMode = vm.settings.agslQualityMode
    }
    LaunchedEffect(Unit) { shaderTelemetry.phase = AuraState.IDLE.name }
    val scrollOffset by remember { derivedStateOf { vScroll.value / 1800f } }
    BackHandler(enabled = page != Page.HOME) { page = Page.HOME }

    Box(
        Modifier
            .fillMaxSize()
            .tesseraSpatialCanvas(isDark, shaderTelemetry, scrollOffset = scrollOffset, aura = AuraState.IDLE),
    ) {
        Scaffold(
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onBackground,
            topBar = {
                if (page == Page.HOME && embeddedInDock) {
                    TesseraScreenHeader(
                        title = "Ayarlar",
                        subtitle = "API, Roller, AGSL & Cihaz-İçi Zeka",
                        vm = vm,
                        telemetry = shaderTelemetry,
                        leading = {
                            TesseraDuotoneIcon(
                                icon = Icons.Outlined.Tune,
                                tone = TesseraTone.SETTINGS,
                            )
                        },
                        modifier = Modifier.padding(top = 24.dp),
                    )
                } else {
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                        title = {
                            Text(
                                page.title,
                                style =
                                    if (page ==
                                        Page.HOME
                                    ) {
                                        MaterialTheme.typography.headlineMedium
                                    } else {
                                        MaterialTheme.typography.titleLarge
                                    },
                            )
                        },
                        navigationIcon = {
                            IconButton(
                                onClick = { if (page == Page.HOME) onBack() else page = Page.HOME },
                                modifier = Modifier.pressScale(hapticOnPress = false),
                            ) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Geri")
                            }
                        },
                        actions = {
                            TesseraTopBarStatus(
                                vm = vm,
                                telemetry = shaderTelemetry,
                                modifier = Modifier.padding(end = 10.dp),
                            )
                        },
                    )
                }
            },
        ) { pad ->
            val opaquePageBg = if (isDark) SapphirePalette.Obsidian else TesseraSpatialPalette.CanvasGrouped
            val dockBottomSpace = if (embeddedInDock) 96.dp else 24.dp
            AnimatedContent(
                targetState = page,
                transitionSpec = { TesseraMotion.tabTransitionSpec },
                label = "settingsPageTransition",
            ) { currentPage ->
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(opaquePageBg),
                ) {
                    if (currentPage == Page.ROLE_ROUTING) {
                        RoleRoutingPage(
                            vm = vm,
                            modifier =
                                Modifier
                                    .padding(pad)
                                    .consumeWindowInsets(pad)
                                    .fillMaxSize()
                                    .imePadding(),
                            bottomDockSpace = dockBottomSpace,
                        )
                    } else {
                        val pageScroll = rememberScrollState()
                        Column(
                            Modifier
                                .padding(pad)
                                .consumeWindowInsets(pad)
                                .fillMaxSize()
                                .imePadding()
                                .verticalScroll(pageScroll)
                                .testTag("settings_scroll_column")
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            when (currentPage) {
                                Page.HOME -> HomePage(vm) { page = it }
                                Page.PROVIDERS -> ProvidersPage(vm)
                                Page.ROLE_ROUTING -> Unit
                                Page.ARCHITECT -> ArchitectPage(vm) { page = it }
                                Page.CACHE -> CachePage(vm)
                                Page.GITHUB -> GitHubPage(vm)
                                Page.TEMPLATES -> TemplatesPage(vm)
                                Page.EVOLUTION -> EvolutionPage(vm)
                                Page.SKILLS -> SkillsPage(vm)
                                Page.MCP -> McpPage(vm)
                                Page.EXECUTION -> ExecutionPage(vm)
                            }
                            Spacer(Modifier.height(dockBottomSpace + 40.dp))
                            Spacer(Modifier.navigationBarsPadding())
                        }
                    }
                }
            }
        }
    }
}

// ---- Home ----

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun HomePage(
    vm: ChatViewModel,
    open: (Page) -> Unit,
) {
    val s = vm.settings
    val isDark = LocalIsDark.current
    var theme by remember(s.themeMode) { mutableStateOf(s.themeMode) }
    val isVps = s.executionMode != com.suarez.coder.execution.ExecutionMode.ZERO_VPS_ACTIONS && s.sandboxUrl.isNotBlank()
    val status =
        listOf(
            "Gemini" to s.geminiKey.isNotBlank(),
            "DeepSeek" to s.deepseekKey.isNotBlank(),
            "OpenRouter" to s.openrouterKey.isNotBlank(),
            "Claude" to s.anthropicKey.isNotBlank(),
            "Qwen" to s.qwenKey.isNotBlank(),
            "NVIDIA" to s.nvidiaNimKey.isNotBlank(),
            "AMD" to s.amdTokenLabKey.isNotBlank(),
            "Bedrock" to s.awsBedrockKey.isNotBlank(),
            "Azure" to s.azureAiKey.isNotBlank(),
            "GitHub" to s.githubToken.isNotBlank(),
        )

    s.storageWarning?.let { warning ->
        androidx.compose.material3.Text(warning, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }

    SwitchSetting(
        "Veri paylaşımı onayı",
        "Mesajlar ve kod yalnızca ayarladığın yapay zeka servislerine, VPS'e ve GitHub'a gider (PRIVACY.md). Kapalıyken ilk mesajda tekrar sorulur.",
        s.dataConsentAccepted,
    ) { s.dataConsentAccepted = it }

    TesseraSurfaceCard {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    TesseraDuotoneIcon(
                        icon = Icons.Outlined.Tune,
                        tone = TesseraTone.SETTINGS,
                        boxSize = 32.dp,
                        iconSize = 17.dp,
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(stringResource(R.string.ui_tessera), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            if (s.architectMode) {
                                "Mimar · ${shortModel(
                                    vm.agent.architectRef().model,
                                )}"
                            } else {
                                "Tek Model · ${shortModel(vm.agent.singleRef().model)}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = coder.muted,
                        )
                    }
                }
                val envColor = if (isVps) TesseraSpatialPalette.SuccessEmerald else coder.muted
                Surface(
                    shape = CircleShape,
                    color = envColor.copy(alpha = 0.14f),
                ) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(envColor))
                        Text(
                            if (isVps) "Sıcak VPS" else "GitHub CI",
                            style = MaterialTheme.typography.labelSmall,
                            color = envColor,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                status.forEach { (name, ok) ->
                    val dot = if (ok) TesseraSpatialPalette.SuccessEmerald else coder.muted.copy(alpha = 0.45f)
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (isDark) SapphirePalette.Interactive else TesseraSpatialPalette.CanvasGrouped,
                    ) {
                        Row(
                            Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(Modifier.size(6.dp).clip(CircleShape).background(dot))
                            Text(
                                name,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (ok) MaterialTheme.colorScheme.onSurface else coder.muted,
                            )
                        }
                    }
                }
            }
        }
    }

    val haptic = LocalHapticFeedback.current
    var agslQuality by remember(s.agslQualityMode) { mutableStateOf(s.agslQualityMode) }
    ViewSelector(
        options = listOf("spatial" to "Spatial", "oled" to "OLED", "dark" to "Koyu", "system" to "Sistem"),
        selected = theme,
    ) {
        theme = it
        s.themeMode = it
        vm.refreshSettings()
    }

    TesseraSurfaceCard {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.ui_agsl_gorsel_motor_kalitesi), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(agslQuality.label, style = SapphireType.numericStyle.copy(fontSize = 11.sp), color = TesseraSpatialPalette.SettingsFg)
            }
            ViewSelector(
                options =
                    listOf(
                        AgslQualityMode.FULL_120HZ.name to "Tam 120Hz",
                        AgslQualityMode.BALANCED_60HZ.name to "Dengeli 60Hz",
                        AgslQualityMode.POWER_SAVE_0FPS.name to "Pil Tasarrufu 0 FPS",
                    ),
                selected = agslQuality.name,
            ) { name ->
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                val parsed = AgslQualityMode.from(name)
                agslQuality = parsed
                s.agslQualityMode = parsed
                vm.refreshSettings()
            }
        }
    }

    TesseraSurfaceCard {
        Column(Modifier.fillMaxWidth()) {
            val pages =
                listOf(
                    Page.PROVIDERS,
                    Page.ROLE_ROUTING,
                    Page.ARCHITECT,
                    Page.CACHE,
                    Page.GITHUB,
                    Page.TEMPLATES,
                    Page.SKILLS,
                    Page.EVOLUTION,
                    Page.MCP,
                    Page.EXECUTION,
                )
            pages.forEachIndexed { i, p ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .pressScale(targetScale = 0.985f, hapticOnPress = false)
                        .clickable { open(p) }
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TesseraDuotoneIcon(
                        icon = p.vectorIcon,
                        tone = p.tone,
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            p.title,
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            p.blurb,
                            style = MaterialTheme.typography.bodySmall,
                            color = coder.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = coder.muted, modifier = Modifier.size(19.dp))
                }
                if (i <
                    pages.lastIndex
                ) {
                    HorizontalDivider(color = coder.border, thickness = 0.5.dp, modifier = Modifier.padding(start = 64.dp))
                }
            }
        }
    }
}

@Composable
private fun ViewSelector(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    val isDark = LocalIsDark.current
    val compact = options.any { it.second.length > 14 }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (isDark) SapphirePalette.Interactive else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { (value, label) ->
            val isSelected = value == selected
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (isSelected) {
                            if (isDark) SapphirePalette.Panel else MaterialTheme.colorScheme.surface
                        } else {
                            Color.Transparent
                        },
                    ).pressScale(targetScale = 0.96f, hapticOnPress = false)
                    .clickable { onSelect(value) }
                    .padding(vertical = 8.dp, horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    style =
                        MaterialTheme.typography.labelMedium.copy(
                            fontSize = if (compact) 11.sp else 12.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                    color = if (isSelected) MaterialTheme.colorScheme.onSurface else coder.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// ---- 1. Providers & API ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProvidersPage(vm: ChatViewModel) {
    val s = vm.settings
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    var provider by remember(s.provider) { mutableStateOf(s.provider) }
    var fetchedModels by remember {
        mutableStateOf(
            mapOf(
                Provider.NVIDIA_NIM to s.nvidiaNimCatalog,
                Provider.AMD_TOKENLAB to s.amdTokenLabCatalog,
                Provider.AWS_BEDROCK to s.awsBedrockCatalog,
                Provider.AZURE_AI to s.azureAiCatalog,
            ),
        )
    }
    var pickerProvider by remember { mutableStateOf<Provider?>(null) }
    var fetchStatus by remember { mutableStateOf("") }
    var modelVersion by remember { mutableIntStateOf(0) }
    var ping by remember { mutableStateOf("") }
    var balances by remember { mutableStateOf<List<com.suarez.coder.cost.ProviderBalanceClient.BalanceInfo>>(emptyList()) }
    var balLoading by remember { mutableStateOf(false) }

    fun modelsForSheet(p: Provider): List<String> =
        (fetchedModels[p].orEmpty() + vm.modelOptionsFor(p))
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

    fun applyPickedModel(
        p: Provider,
        picked: String,
    ) {
        s.setModelFor(p, picked)
        modelVersion++
        vm.refreshSettings()
    }

    suspend fun refreshProviderModels(p: Provider): List<String> {
        val list = vm.fetchModels(p)
        vm.mergeCatalog(p, list)
        fetchedModels = fetchedModels + (p to list)
        return list
    }

    LaunchedEffect(Unit) {
        balLoading = true
        vm.fetchProviderBalances(forceRefresh = false) {
            balances = it
            balLoading = false
        }
    }

    pickerProvider?.let { activeProvider ->
        ModelPickerBottomSheet(
            provider = activeProvider,
            models = modelsForSheet(activeProvider),
            selectedModel = s.modelFor(activeProvider),
            vm = vm,
            onSelect = { picked ->
                applyPickedModel(activeProvider, picked)
                pickerProvider = null
            },
            onRefresh = {
                fetchStatus = "${activeProvider.label} modelleri alınıyor…"
                runCatching {
                    val live = refreshProviderModels(activeProvider)
                    fetchStatus = "${live.size} ${activeProvider.label} modeli"
                    live
                }.getOrElse { err ->
                    fetchStatus = err.message ?: "Hata"
                    modelsForSheet(activeProvider)
                }
            },
            onDismiss = { pickerProvider = null },
        )
    }

    SapphireBalanceBadgesCard(
        vm = vm,
        balances = balances,
        balLoading = balLoading,
        onRefresh = {
            balLoading = true
            vm.fetchProviderBalances(forceRefresh = true) {
                balances = it
                balLoading = false
            }
        },
    )

    Group {
        Title("Varsayılan yapay zekâ", "Mimar Modu kapalıyken tek model ajanın sağlayıcısı.")
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Provider.entries.forEach { p ->
                val keyOk = s.keyFor(p).isNotBlank()
                FilterChip(
                    selected = provider == p,
                    onClick = {
                        provider = p
                        s.provider = p
                        vm.refreshSettings()
                    },
                    leadingIcon = {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(if (keyOk) coder.cacheGood else coder.muted.copy(alpha = 0.45f)),
                        )
                    },
                    label = { Text(p.label, style = Mono.tiny) },
                )
            }
        }
    }

    Group {
        ProviderCardHeader("Gemini", s.geminiKey)
        TextSetting("API anahtarı", s.geminiKey, secret = true) {
            s.geminiKey = it
            vm.refreshSettings()
        }
        TextButton(onClick = { uri.openUri("https://aistudio.google.com/app/apikey") }) { Text(stringResource(R.string.ui_anahtar_al_aistudio_google_com)) }
        key(modelVersion) {
            TextSetting("Model", s.geminiModel, mono = true) {
                s.geminiModel = it.ifBlank { "gemini-2.5-pro" }
                vm.refreshSettings()
            }
        }
        ProviderActions(
            provider = Provider.GEMINI,
            fetchingLabel = "Gemini modelleri alınıyor…",
            countLabel = "Gemini modeli",
            onPick = { pickerProvider = Provider.GEMINI },
            onFetch = { refreshProviderModels(Provider.GEMINI).size },
            onStatus = { fetchStatus = it },
            onTest = { vm.testProviderConnection(Provider.GEMINI) },
        )
    }

    Group {
        ProviderCardHeader("DeepSeek", s.deepseekKey, "OpenAI uyumlu herhangi bir API de kullanılabilir: adresi değiştirin.")
        TextSetting("API anahtarı", s.deepseekKey, secret = true) {
            s.deepseekKey = it
            vm.refreshSettings()
        }
        TextButton(onClick = { uri.openUri("https://platform.deepseek.com/api_keys") }) { Text(stringResource(R.string.ui_anahtar_al_platform_deepseek_com)) }
        key(modelVersion) {
            TextSetting("Model", s.deepseekModel, mono = true) {
                s.deepseekModel = it.ifBlank { "deepseek-chat" }
                vm.refreshSettings()
            }
        }
        TextSetting("API adresi", s.deepseekBaseUrl, mono = true) { s.deepseekBaseUrl = it.ifBlank { "https://api.deepseek.com" } }
        ProviderActions(
            provider = Provider.DEEPSEEK,
            fetchingLabel = "DeepSeek modelleri alınıyor…",
            countLabel = "DeepSeek modeli",
            onPick = { pickerProvider = Provider.DEEPSEEK },
            onFetch = { refreshProviderModels(Provider.DEEPSEEK).size },
            onStatus = { fetchStatus = it },
            onTest = { vm.testProviderConnection(Provider.DEEPSEEK) },
        )
    }
    Group {
        ProviderCardHeader(
            "OpenRouter",
            s.openrouterKey,
            "Tek anahtarla Claude, GPT, Llama, Qwen ve diğer yüzlerce model. Liste alınınca fiyatlar ve görsel " +
                "desteği otomatik öğrenilir; yalnızca araç çağırabilen modeller listelenir. Maliyet OpenRouter'ın " +
                "bildirdiği gerçek tutardır; düşünme seviyesi destekleyen modellere gönderilir. " +
                "Geçici hatalar (429, 502, 503…) 3 kez yeniden denenir.",
        )
        TextSetting("API anahtarı", s.openrouterKey, secret = true) {
            s.openrouterKey = it
            vm.refreshSettings()
        }
        TextButton(onClick = { uri.openUri("https://openrouter.ai/settings/keys") }) { Text(stringResource(R.string.ui_anahtar_al_openrouter_ai)) }
        key(modelVersion) {
            TextSetting("Model", s.openrouterModel, mono = true, placeholder = "anthropic/claude-sonnet-4.5") {
                s.openrouterModel = it.ifBlank { "deepseek/deepseek-chat" }
                vm.refreshSettings()
            }
        }
        ProviderActions(
            provider = Provider.OPENROUTER,
            fetchingLabel = "OpenRouter modelleri alınıyor…",
            countLabel = "OpenRouter modeli (araç destekli)",
            onPick = { pickerProvider = Provider.OPENROUTER },
            onFetch = { refreshProviderModels(Provider.OPENROUTER).size },
            onStatus = { fetchStatus = it },
            onTest = { vm.testProviderConnection(Provider.OPENROUTER) },
        )
    }
    Group {
        ProviderCardHeader(
            "Claude (Anthropic)",
            s.anthropicKey,
            "Doğrudan Anthropic Messages API: prompt caching (ephemeral), genişletilmiş düşünme, görsel okuma ve araç çağrısı. Geçici hatalar (429/529/5xx) otomatik yeniden denenir.",
        )
        TextSetting("API anahtarı", s.anthropicKey, secret = true) {
            s.anthropicKey = it
            vm.refreshSettings()
        }
        TextButton(onClick = { uri.openUri("https://console.anthropic.com/settings/keys") }) { Text(stringResource(R.string.ui_anahtar_al_console_anthropic_com)) }
        key(modelVersion) {
            TextSetting("Model", s.anthropicModel, mono = true, placeholder = "claude-sonnet-4-6") {
                s.anthropicModel = it.ifBlank { "claude-sonnet-4-6" }
                vm.refreshSettings()
            }
        }
        TextSetting("API adresi", s.anthropicBaseUrl, mono = true) { s.anthropicBaseUrl = it.ifBlank { "https://api.anthropic.com" } }
        ProviderActions(
            provider = Provider.ANTHROPIC,
            fetchingLabel = "Claude modelleri alınıyor…",
            countLabel = "Claude modeli",
            onPick = { pickerProvider = Provider.ANTHROPIC },
            onFetch = { refreshProviderModels(Provider.ANTHROPIC).size },
            onStatus = { fetchStatus = it },
            onTest = { vm.testProviderConnection(Provider.ANTHROPIC) },
        )
    }
    Group {
        ProviderCardHeader(
            "Qwen (Alibaba DashScope)",
            s.qwenKey,
            "OpenAI uyumlu DashScope API üzerinden doğrudan Qwen3-Coder ve Qwen3 modelleri.",
        )
        TextSetting("API anahtarı", s.qwenKey, secret = true) {
            s.qwenKey = it
            vm.refreshSettings()
        }
        TextButton(
            onClick = { uri.openUri("https://dashscope.console.aliyun.com/apiKey") },
        ) { Text(stringResource(R.string.ui_anahtar_al_dashscope_console_aliyun_com)) }
        key(modelVersion) {
            TextSetting("Model", s.qwenModel, mono = true, placeholder = "qwen3-coder-plus") {
                s.qwenModel = it.ifBlank { "qwen3-coder-plus" }
                vm.refreshSettings()
            }
        }
        TextSetting("API adresi", s.qwenBaseUrl, mono = true) {
            s.qwenBaseUrl =
                it.ifBlank { "https://dashscope-intl.aliyuncs.com/compatible-mode/v1" }
        }
        ProviderActions(
            provider = Provider.QWEN,
            fetchingLabel = "Qwen modelleri alınıyor…",
            countLabel = "Qwen modeli",
            onPick = { pickerProvider = Provider.QWEN },
            onFetch = { refreshProviderModels(Provider.QWEN).size },
            onStatus = { fetchStatus = it },
            onTest = { vm.testProviderConnection(Provider.QWEN) },
        )
    }
    Group {
        ProviderCardHeader(
            "NVIDIA NIM",
            s.nvidiaNimKey,
            "Birinci sınıf NVIDIA NIM API (${NvidiaNimProvider.DEFAULT_BASE_URL}). `nvapi-` ile başlayan birden fazla anahtar virgül/satırla girilebilir; 429 hız sınırında Retry-After soğuması ve otomatik yedek anahtar rotasyonu çalışır.",
        )
        TextSetting(
            "API anahtarı (nvapi-... çoklu havuz destekli)",
            s.nvidiaNimKey,
            secret = true,
            placeholder = "nvapi-...",
        ) {
            s.nvidiaNimKey = it
            vm.refreshSettings()
        }
        if (s.nvidiaNimKey.isNotBlank() && !NvidiaNimProvider.hasValidNvapiKey(s.nvidiaNimKey)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = coder.warn, modifier = Modifier.size(14.dp))
                Text(stringResource(R.string.ui_nvidia_nim_anahtarlari_genellikle_nvapi), style = Mono.tiny, color = coder.warn)
            }
        }
        TextButton(onClick = { uri.openUri("https://build.nvidia.com/explore/discover") }) { Text(stringResource(R.string.ui_anahtar_al_build_nvidia_com)) }
        key(modelVersion) {
            TextSetting("Model", s.nvidiaNimModel, mono = true, placeholder = NvidiaNimProvider.DEFAULT_MODEL) {
                s.nvidiaNimModel = it.ifBlank { NvidiaNimProvider.DEFAULT_MODEL }
                vm.refreshSettings()
            }
        }
        TextSetting("API adresi", s.nvidiaNimBaseUrl, mono = true, placeholder = NvidiaNimProvider.DEFAULT_BASE_URL) {
            s.nvidiaNimBaseUrl = it.ifBlank { NvidiaNimProvider.DEFAULT_BASE_URL }
        }
        ProviderActions(
            provider = Provider.NVIDIA_NIM,
            fetchingLabel = "NVIDIA NIM modelleri alınıyor…",
            countLabel = "NVIDIA NIM modeli",
            onPick = { pickerProvider = Provider.NVIDIA_NIM },
            onFetch = { refreshProviderModels(Provider.NVIDIA_NIM).size },
            onStatus = { fetchStatus = it },
            onTest = { vm.testProviderConnection(Provider.NVIDIA_NIM) },
        )
    }
    Group {
        ProviderCardHeader(
            "AMD Token Lab",
            s.amdTokenLabKey,
            "Birinci sınıf AMD Token Lab API (${AmdTokenLabProvider.DEFAULT_BASE_URL}). Ücretsiz puan katmanı OpenAI-uyumlu uç nokta; birden fazla anahtar virgül/satırla girilebilir ve 429 hız sınırında otomatik yedek anahtar rotasyonu çalışır.",
        )
        TextSetting(
            "AMD Token Lab API anahtarı (çoklu havuz destekli)",
            s.amdTokenLabKey,
            secret = true,
            placeholder = "API anahtarı...",
        ) {
            s.amdTokenLabKey = it
            vm.refreshSettings()
        }
        TextButton(onClick = { uri.openUri("https://tokenlab.amd.com") }) { Text(stringResource(R.string.ui_anahtar_al_tokenlab_amd_com)) }
        key(modelVersion) {
            TextSetting("Model", s.amdTokenLabModel, mono = true, placeholder = AmdTokenLabProvider.DEFAULT_MODEL) {
                s.amdTokenLabModel = it.ifBlank { AmdTokenLabProvider.DEFAULT_MODEL }
                vm.refreshSettings()
            }
        }
        TextSetting("API adresi", s.amdTokenLabBaseUrl, mono = true, placeholder = AmdTokenLabProvider.DEFAULT_BASE_URL) {
            s.amdTokenLabBaseUrl = it.ifBlank { AmdTokenLabProvider.DEFAULT_BASE_URL }
        }
        ProviderActions(
            provider = Provider.AMD_TOKENLAB,
            fetchingLabel = "AMD Token Lab modelleri alınıyor…",
            countLabel = "AMD Token Lab modeli",
            onPick = { pickerProvider = Provider.AMD_TOKENLAB },
            onFetch = { refreshProviderModels(Provider.AMD_TOKENLAB).size },
            onStatus = { fetchStatus = it },
            onTest = { vm.testProviderConnection(Provider.AMD_TOKENLAB) },
        )
    }
    Group {
        ProviderCardHeader(
            "AWS Bedrock",
            s.awsBedrockKey,
            "OpenAI uyumlu Bedrock Mantle (${RoleBindingResolver.BEDROCK_MANTLE_DEFAULT_URL}) + Claude modelleri için otomatik bedrock-runtime.{region}.amazonaws.com/anthropic (Authorization: Bearer) yönlendirmesi.",
        )
        TextSetting("Bedrock API anahtarı (Bearer token)", s.awsBedrockKey, secret = true) {
            s.awsBedrockKey = it
            vm.refreshSettings()
        }
        TextSetting("Bölge (Region)", s.awsBedrockRegion, mono = true, placeholder = "us-east-1") {
            s.awsBedrockRegion = it.ifBlank { "us-east-1" }
            vm.refreshSettings()
        }
        key(modelVersion) {
            TextSetting("Model", s.awsBedrockModel, mono = true, placeholder = "anthropic.claude-sonnet-4-6") {
                s.awsBedrockModel = it.ifBlank { "anthropic.claude-sonnet-4-6" }
                vm.refreshSettings()
            }
        }
        TextSetting("Mantle / API adresi", s.awsBedrockBaseUrl, mono = true, placeholder = RoleBindingResolver.BEDROCK_MANTLE_DEFAULT_URL) {
            s.awsBedrockBaseUrl = it.ifBlank { RoleBindingResolver.BEDROCK_MANTLE_DEFAULT_URL }
            vm.refreshSettings()
        }
        if (RoleBindingResolver.isBedrockClaudeModel(s.awsBedrockModel)) {
            Text(
                "Claude uç noktası: ${RoleBindingResolver.bedrockAnthropicBaseUrl(
                    s.awsBedrockBaseUrl,
                    s.awsBedrockRegion,
                )} (Authorization: Bearer)",
                style = Mono.tiny,
                color = TesseraSpatialPalette.PrimaryBlue,
            )
        }
        ProviderActions(
            provider = Provider.AWS_BEDROCK,
            fetchingLabel = "AWS Bedrock modelleri alınıyor…",
            countLabel = "AWS Bedrock modeli",
            onPick = { pickerProvider = Provider.AWS_BEDROCK },
            onFetch = { refreshProviderModels(Provider.AWS_BEDROCK).size },
            onStatus = { fetchStatus = it },
            onTest = { vm.testProviderConnection(Provider.AWS_BEDROCK) },
        )
    }
    Group {
        ProviderCardHeader(
            "Azure AI Foundry",
            s.azureAiKey,
            "Azure AI Foundry / Azure OpenAI (${RoleBindingResolver.AZURE_AI_DEFAULT_URL}). İsteklerde hem api-key hem Authorization: Bearer başlıklarını birlikte gönderir.",
        )
        TextSetting("Azure API anahtarı", s.azureAiKey, secret = true) {
            s.azureAiKey = it
            vm.refreshSettings()
        }
        key(modelVersion) {
            TextSetting("Model / Deployment", s.azureAiModel, mono = true, placeholder = "gpt-5.4") {
                s.azureAiModel = it.ifBlank { "gpt-5.4" }
                vm.refreshSettings()
            }
        }
        TextSetting("Azure API adresi", s.azureAiBaseUrl, mono = true, placeholder = RoleBindingResolver.AZURE_AI_DEFAULT_URL) {
            s.azureAiBaseUrl = it.ifBlank { RoleBindingResolver.AZURE_AI_DEFAULT_URL }
            vm.refreshSettings()
        }
        ProviderActions(
            provider = Provider.AZURE_AI,
            fetchingLabel = "Azure AI modelleri alınıyor…",
            countLabel = "Azure AI modeli",
            onPick = { pickerProvider = Provider.AZURE_AI },
            onFetch = { refreshProviderModels(Provider.AZURE_AI).size },
            onStatus = { fetchStatus = it },
            onTest = { vm.testProviderConnection(Provider.AZURE_AI) },
        )
    }
    if (fetchStatus.isNotBlank()) Text(fetchStatus, style = Mono.tiny, color = coder.muted)

    Group {
        Title("Bağlantı", "Tekil, Mimar, Uygulayıcı ve atanmış rol modellerine küçük bir istek gönderir; süreyi veya hatayı gösterir.")
        OutlinedButton(onClick = {
            scope.launch {
                ping = "Test ediliyor…"
                ping = vm.testConnections()
            }
        }) { Text(stringResource(R.string.ui_tum_baglantilari_test_et)) }
        if (ping.isNotBlank()) Text(ping, style = Mono.small)
    }
}

@Composable
private fun ProviderCardHeader(
    title: String,
    rawKeys: String,
    info: String? = null,
) {
    val keys = CredentialPoolManager.parseKeys(rawKeys)
    val ok = keys.isNotEmpty()
    val dotColor = if (ok) TesseraSpatialPalette.SuccessEmerald else coder.muted.copy(alpha = 0.45f)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f),
        ) {
            TesseraDuotoneIcon(
                icon = Icons.Outlined.Key,
                tone = TesseraTone.SETTINGS,
                boxSize = 28.dp,
                iconSize = 15.dp,
            )
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            if (info != null) InfoButton(title, info)
        }
        Surface(
            shape = CircleShape,
            color = dotColor.copy(alpha = 0.14f),
            border = BorderStroke(0.8.dp, dotColor.copy(alpha = 0.45f)),
        ) {
            Row(
                Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
                Text(
                    when {
                        keys.size > 1 -> "${keys.size}× havuz"
                        ok -> "Hazır"
                        else -> "Anahtar yok"
                    },
                    style = Mono.micro,
                    color = if (ok) MaterialTheme.colorScheme.onSurface else coder.muted,
                )
            }
        }
    }
}

private enum class ModelPickerFilter(
    val label: String,
) {
    ALL("Tümü"),
    THINKING("Düşünme"),
    FREE("Ücretsiz"),
    CODE("Kod"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelPickerBottomSheet(
    provider: Provider,
    models: List<String>,
    selectedModel: String,
    vm: ChatViewModel,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
    onRefresh: (suspend () -> List<String>)? = null,
) {
    val isDark = LocalIsDark.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by remember(provider) { mutableStateOf("") }
    var filter by remember(provider) { mutableStateOf(ModelPickerFilter.ALL) }
    var liveModels by remember(provider, models) { mutableStateOf(models) }
    var refreshing by remember(provider) { mutableStateOf(false) }

    val filtered =
        remember(liveModels, query, filter, provider, vm.settingsVersion) {
            val q = query.trim()
            liveModels.filter { m ->
                val matchesQuery = q.isBlank() || m.contains(q, ignoreCase = true)
                val matchesFilter =
                    when (filter) {
                        ModelPickerFilter.ALL -> {
                            true
                        }

                        ModelPickerFilter.THINKING -> {
                            ModelPresetRegistry.supportsThinking(m)
                        }

                        ModelPickerFilter.FREE -> {
                            RoleBindingResolver.isFreeEndpoint(vm.settings, provider, m)
                        }

                        ModelPickerFilter.CODE -> {
                            val low = m.lowercase()
                            low.contains("coder") || low.contains("codex") || low.contains("devstral") ||
                                low.contains("sonnet") || low.contains("opus") || low.contains("neon") ||
                                low.contains("pro") || low.contains("gpt-5") || low.contains("deepseek")
                        }
                    }
                matchesQuery && matchesFilter
            }
        }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = if (isDark) SapphirePalette.Panel else MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "${provider.label} · Model Seç",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "${filtered.size} / ${liveModels.size} model",
                        style = Mono.tiny,
                        color = coder.muted,
                    )
                }
                if (onRefresh != null) {
                    TextButton(
                        enabled = !refreshing,
                        onClick = {
                            scope.launch {
                                refreshing = true
                                val next = runCatching { onRefresh() }.getOrDefault(liveModels)
                                if (next.isNotEmpty()) {
                                    liveModels = (next + liveModels).distinct()
                                }
                                refreshing = false
                            }
                        },
                    ) {
                        Text(if (refreshing) "Yenileniyor…" else "Canlı Yenile", style = Mono.tiny)
                    }
                }
            }

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                trailingIcon =
                    if (query.isNotEmpty()) {
                        {
                            IconButton(onClick = { query = "" }) {
                                Icon(Icons.Rounded.Close, contentDescription = "Temizle", modifier = Modifier.size(16.dp))
                            }
                        }
                    } else {
                        null
                    },
                placeholder = { Text(stringResource(R.string.ui_model_ara_or_claude_gemini_4_neon_gpt_5)) },
                textStyle = Mono.small,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ModelPickerFilter.entries.forEach { f ->
                    FilterChip(
                        selected = filter == f,
                        onClick = { filter = f },
                        label = { Text(f.label, style = Mono.tiny) },
                    )
                }
            }

            LazyColumn(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 400.dp)
                        .testTag("model_picker_list_${provider.name}"),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val customId = query.trim()
                if (customId.isNotBlank() && liveModels.none { it.equals(customId, ignoreCase = true) }) {
                    item(key = "custom_model_$customId") {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.35f)),
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelect(customId) },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    "Özel model kullan: $customId",
                                    style = Mono.small,
                                    color = TesseraSpatialPalette.PrimaryBlue,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = TesseraSpatialPalette.PrimaryBlue)
                            }
                        }
                    }
                }

                if (filtered.isEmpty()) {
                    item(key = "empty_models") {
                        Text(
                            "Filtreye uyan model bulunamadı.",
                            style = MaterialTheme.typography.bodySmall,
                            color = coder.muted,
                            modifier = Modifier.padding(vertical = 18.dp),
                        )
                    }
                } else {
                    items(filtered, key = { "${provider.name}:$it" }) { candidate ->
                        val isSelected = candidate == selectedModel
                        val preset = remember(candidate) { ModelPresetRegistry.resolve(candidate) }
                        val supportsThinking = remember(candidate) { ModelPresetRegistry.supportsThinking(candidate) }
                        val isFree =
                            remember(candidate, provider, vm.settingsVersion) {
                                RoleBindingResolver.isFreeEndpoint(vm.settings, provider, candidate)
                            }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color =
                                if (isSelected) {
                                    TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.14f)
                                } else if (isDark) {
                                    SapphirePalette.Interactive
                                } else {
                                    TesseraSpatialPalette.CanvasGrouped
                                },
                            border =
                                if (isSelected) {
                                    BorderStroke(1.dp, TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.6f))
                                } else {
                                    BorderStroke(0.5.dp, coder.border)
                                },
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .testTag("model_option_${provider.name}_$candidate")
                                    .clickable { onSelect(candidate) },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        candidate,
                                        style = Mono.small.copy(fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            "${preset.displayName} · ${preset.contextWindow / 1000}K",
                                            style = Mono.micro,
                                            color = coder.muted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (supportsThinking) {
                                            Text(stringResource(R.string.ui_dusunme), style = Mono.micro, color = TesseraSpatialPalette.PrimaryBlue)
                                        }
                                        if (isFree) {
                                            Text(stringResource(R.string.ui_ucretsiz), style = Mono.micro, color = TesseraSpatialPalette.SuccessEmerald)
                                        }
                                    }
                                }
                                if (isSelected) {
                                    Icon(
                                        Icons.Rounded.Check,
                                        contentDescription = "Seçili",
                                        tint = TesseraSpatialPalette.PrimaryBlue,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---- 1b. Rol Bazlı API & Model Yönlendirme ----

@Composable
private fun RoleRoutingPage(
    vm: ChatViewModel,
    modifier: Modifier = Modifier,
    bottomDockSpace: Dp = 96.dp,
) {
    val s = vm.settings
    val matrix = remember(s.roleRoutingMatrixJson, vm.settingsVersion) { s.roleRoutingMatrix }
    var expandedRoleNames by rememberSaveable { mutableStateOf(listOf(AgentRole.ARCHITECT.name)) }
    val allExpanded = expandedRoleNames.size >= AgentRole.entries.size

    LazyColumn(
        modifier = modifier.testTag("role_routing_list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomDockSpace),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "role_routing_intro") {
            Group {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "Rol Bazlı API & Model Yönlendirme",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = {
                            expandedRoleNames = if (allExpanded) emptyList() else AgentRole.entries.map { it.name }
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(if (allExpanded) "Tümünü Daralt" else "Tümünü Aç", style = Mono.micro)
                    }
                }
                Text(
                    "Her rol kendi API anahtarı, Base URL'si ve istemcisi üzerinden eşzamanlı konuşabilir (ör. Mimar Gemini, Planlayıcı gemini-4-neon, Uygulayıcı AWS Bedrock / Azure AI / Qwen). Kilitli (locked = true) roller otomatik yönlendiriciler tarafından ASLA ezilemez.",
                    style = MaterialTheme.typography.bodySmall,
                    color = coder.muted,
                )
            }
        }

        items(AgentRole.entries, key = { it.name }) { role ->
            val resolved =
                remember(role, matrix, vm.settingsVersion) {
                    RoleBindingResolver.resolve(s, role)
                }
            val explicitBinding =
                remember(role, matrix, vm.settingsVersion) {
                    matrix.bindingFor(role) ?: RoleEndpointBinding(
                        provider = resolved.ref.provider,
                        modelId = resolved.ref.model,
                        effortOverride = resolved.effortOverride,
                        locked = resolved.locked,
                    )
                }
            val isExpanded = role.name in expandedRoleNames
            RoleBindingAccordionCard(
                role = role,
                initial = explicitBinding,
                hasExplicit = matrix.bindingFor(role) != null,
                expanded = isExpanded,
                onToggleExpand = {
                    expandedRoleNames =
                        if (isExpanded) {
                            expandedRoleNames - role.name
                        } else {
                            expandedRoleNames + role.name
                        }
                },
                vm = vm,
                onUpdate = { updated ->
                    s.setRoleBinding(role, updated)
                    vm.refreshSettings()
                },
                onReset = {
                    s.setRoleBinding(role, null)
                    vm.refreshSettings()
                },
            )
        }

        item(key = "role_routing_nav_spacer") {
            Spacer(Modifier.navigationBarsPadding())
        }
    }
}

private fun roleDisplayLabel(role: AgentRole): String =
    when (role) {
        AgentRole.IMPLEMENTER -> "${role.label} (Swarm 1)"
        AgentRole.AGENT -> "${role.label} (Swarm 2)"
        AgentRole.PLANNER -> "${role.label} (Swarm 3)"
        else -> role.label
    }

@Composable
private fun RoleBindingAccordionCard(
    role: AgentRole,
    initial: RoleEndpointBinding,
    hasExplicit: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    vm: ChatViewModel,
    onUpdate: (RoleEndpointBinding) -> Unit,
    onReset: () -> Unit,
) {
    val s = vm.settings
    var selectedProvider by remember(role, initial.provider, initial.modelId, initial.locked) { mutableStateOf(initial.provider) }
    var modelId by remember(role, initial.provider, initial.modelId, initial.locked) { mutableStateOf(initial.modelId) }
    var effort by remember(role, initial.effortOverride) { mutableStateOf(initial.effortOverride ?: "auto") }
    var locked by remember(role, initial.locked) { mutableStateOf(initial.locked) }
    var showModelPicker by remember(role) { mutableStateOf(false) }

    val availableModels =
        remember(selectedProvider, vm.settingsVersion) {
            vm.modelOptionsFor(selectedProvider)
        }
    val keyConfigured = s.keyFor(selectedProvider).isNotBlank()

    fun commit(
        nextProvider: Provider = selectedProvider,
        nextModel: String = modelId,
        nextEffort: String = effort,
        nextLocked: Boolean = locked,
    ) {
        onUpdate(
            RoleEndpointBinding(
                provider = nextProvider,
                modelId = nextModel.trim(),
                effortOverride = nextEffort.takeIf { it != "auto" },
                locked = nextLocked,
            ),
        )
    }

    if (showModelPicker) {
        ModelPickerBottomSheet(
            provider = selectedProvider,
            models = availableModels,
            selectedModel = modelId.ifBlank { s.modelFor(selectedProvider) },
            vm = vm,
            onSelect = { picked ->
                modelId = picked
                commit(nextModel = picked)
                showModelPicker = false
            },
            onRefresh = {
                val live = vm.fetchModels(selectedProvider)
                vm.mergeCatalog(selectedProvider, live)
                live
            },
            onDismiss = { showModelPicker = false },
        )
    }

    Group {
        Row(
            Modifier
                .fillMaxWidth()
                .testTag("role_header_${role.name}")
                .clickable(onClick = onToggleExpand),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val tone = roleTone(role)
            TesseraDuotoneIcon(
                icon = roleIcon(role),
                tone = tone,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(
                        if (locked) Icons.Outlined.Lock else Icons.Outlined.LockOpen,
                        contentDescription = null,
                        tint = if (locked) tone.fg else coder.muted,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(roleDisplayLabel(role), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = (if (locked) tone.fg else coder.muted).copy(alpha = 0.14f),
                    ) {
                        Text(
                            if (locked) "Kilitli" else "Esnek",
                            style = Mono.micro,
                            color = if (locked) tone.fg else coder.muted,
                            modifier =
                                Modifier
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                                    .testTag("role_lock_badge_${role.name}"),
                        )
                    }
                }
                Text(
                    "${selectedProvider.label} · ${modelId.ifBlank { s.modelFor(selectedProvider) }}",
                    style = Mono.tiny,
                    color = if (keyConfigured) coder.muted else coder.warn,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TesseraFacetSwitch(
                checked = locked,
                onCheckedChange = {
                    locked = it
                    commit(nextLocked = it)
                },
                activeColor = tone.fg,
                contentDescription = "${role.label} Kilidi",
            )
            Icon(
                imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = if (expanded) "Daralt" else "Genişlet",
                tint = coder.muted,
                modifier = Modifier.size(20.dp),
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                HorizontalDivider(color = coder.border, thickness = 0.5.dp)
                Text(role.description, style = MaterialTheme.typography.bodySmall, color = coder.muted)

                // Provider picker (all providers including AWS Bedrock & Azure AI)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Provider.entries.forEach { p ->
                        val hasKey = s.keyFor(p).isNotBlank()
                        FilterChip(
                            selected = selectedProvider == p,
                            onClick = {
                                selectedProvider = p
                                val defaultForProvider = s.modelFor(p)
                                modelId = defaultForProvider
                                commit(nextProvider = p, nextModel = defaultForProvider)
                            },
                            leadingIcon = {
                                Box(
                                    Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(if (hasKey) coder.cacheGood else coder.muted.copy(alpha = 0.45f)),
                                )
                            },
                            label = { Text(p.label, style = Mono.tiny) },
                        )
                    }
                }

                if (!keyConfigured) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WarningAmber,
                            contentDescription = null,
                            tint = coder.warn,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            "${selectedProvider.label} için API anahtarı girilmemiş.",
                            style = Mono.tiny,
                            color = coder.warn,
                        )
                    }
                }

                // Model input + ModelPickerBottomSheet trigger
                key(selectedProvider, modelId) {
                    TextSetting(
                        label = "Model (${selectedProvider.label})",
                        initial = modelId,
                        mono = true,
                        placeholder = s.modelFor(selectedProvider),
                    ) { savedModel ->
                        modelId = savedModel
                        commit(nextModel = savedModel)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = { showModelPicker = true },
                        modifier = Modifier.testTag("role_model_picker_${role.name}"),
                    ) {
                        Text(stringResource(R.string.uif_katalogdan_model_sec, availableModels.size))
                    }
                    if (hasExplicit) {
                        TextButton(
                            onClick = onReset,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(stringResource(R.string.ui_varsayilana_sifirla), style = Mono.micro, color = coder.muted)
                        }
                    }
                }

                // Effort override
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.ui_efor), style = Mono.tiny, color = coder.muted)
                    listOf(
                        "auto" to "Oto",
                        "minimal" to "minimal",
                        "low" to "low",
                        "medium" to "medium",
                        "high" to "high",
                    ).forEach { (valKey, label) ->
                        FilterChip(
                            selected = effort == valKey,
                            onClick = {
                                effort = valKey
                                commit(nextEffort = valKey)
                            },
                            label = { Text(label, style = Mono.micro) },
                        )
                    }
                }
            }
        }
    }
}

private fun roleIcon(role: AgentRole): androidx.compose.ui.graphics.vector.ImageVector =
    when (role) {
        AgentRole.ARCHITECT -> Icons.Outlined.Hub
        AgentRole.IMPLEMENTER -> Icons.Outlined.Terminal
        AgentRole.AGENT -> Icons.Outlined.Memory
        AgentRole.PLANNER -> Icons.Outlined.Layers
        AgentRole.VERIFIER -> Icons.Outlined.Tune
        AgentRole.EVOLUTION -> Icons.Outlined.Star
    }

// ---- 2. Architect & routing ----

@Composable
private fun ArchitectPage(
    vm: ChatViewModel,
    openPage: (Page) -> Unit = {},
) {
    val s = vm.settings
    val levels = listOf("minimal", "low", "medium", "high").map { it to it }

    Group {
        Title(
            "Rol Bazlı API & Model Yönlendirme",
            "Mimar, Uygulayıcı, Ajan, Planlayıcı, Doğrulayıcı ve Evrim için bağımsız sağlayıcı ve sert kilitler.",
        )
        val lockedSummary =
            AgentRole.entries.filter { s.isRoleLocked(it) }.joinToString(" · ") { r ->
                val resolved = RoleBindingResolver.resolve(s, r)
                "${r.label}: ${resolved.ref.provider.label}"
            }
        Text(
            if (lockedSummary.isBlank()) "Kilitli rol yok" else "Kilitli: $lockedSummary",
            style = Mono.tiny,
            color = TesseraSpatialPalette.PrimaryBlue,
        )
        OutlinedButton(onClick = { openPage(Page.ROLE_ROUTING) }) {
            Text(stringResource(R.string.ui_rol_yonlendirme_matrisini_ac))
        }
    }

    Group {
        Title("Ücretsiz Mod", "Tüm model seçimleri ve otomatik yükseltmeler yalnızca ücretsiz (:free veya \$0) modellerle sınırlanır.")
        var freeOnly by remember(s.freeOnlyMode) { mutableStateOf(s.freeOnlyMode) }
        SwitchSetting(
            "Yalnızca Ücretsiz Modeller (Free-Only)",
            "Ücretli modele otomatik yükseltme yapılmaz; kapatınca kilitli Mimar korunur",
            freeOnly,
        ) {
            freeOnly = it
            s.freeOnlyMode = it
            vm.refreshSettings()
        }
    }

    Group {
        Title(
            "Free Tier Modu",
            "VPS işleri yalnızca yapılandırılmış ücretsiz uçlar arasında döner (NVIDIA NIM, AMD Token Lab, Gemini Free, OpenRouter :free, Qwen flat-rate, CUSTOM_FREE). Ücretli uçlar sert şekilde dışlanır; kapatınca Normal Mode aynen sürer.",
        )
        var freeTier by remember(s.freeTierModeEnabled) { mutableStateOf(s.freeTierModeEnabled) }
        SwitchSetting(
            "Free Tier Modu",
            "429/5xx'te sıradaki sağlıklı ücretsiz uca geç, aynı worktree'de devam et",
            freeTier,
        ) {
            freeTier = it
            s.freeTierModeEnabled = it
            vm.refreshSettings()
        }
        var geminiFree by remember(s.freeTierGeminiKeyIsFree) { mutableStateOf(s.freeTierGeminiKeyIsFree) }
        SwitchSetting(
            "Gemini anahtarı ücretsiz katmanda",
            "Yalnızca ücretsiz AI Studio anahtarıysa aç; ücretli anahtar Free Tier Modu'nda kullanılmaz",
            geminiFree,
        ) {
            geminiFree = it
            s.freeTierGeminiKeyIsFree = it
            vm.refreshSettings()
        }
        var includeQwen by remember(s.freeTierIncludeQwenFlatRate) { mutableStateOf(s.freeTierIncludeQwenFlatRate) }
        SwitchSetting(
            "Qwen flat-rate dahil",
            "Qwen Token Plan ücretli bir abonelik; açarsan Free Tier Modu bu planı da kullanır",
            includeQwen,
        ) {
            includeQwen = it
            s.freeTierIncludeQwenFlatRate = it
            vm.refreshSettings()
        }
        TextSetting(
            "Özel ücretsiz uçlar (JSON)",
            s.freeTierCustomEndpointsJson,
            mono = true,
            singleLine = false,
            placeholder =
                """[{"id":"meta-muse","label":"Meta Muse","provider":"CUSTOM_FREE","model":"muse-ember-1.1",""" +
                    """"baseUrl":"https://api.meta.ai/v1","apiKey":"","rpmLimit":15,"tpmLimit":60000,""" +
                    """"priority":10,"enabled":true}]""",
            info =
                "OpenAI-uyumlu CUSTOM_FREE uçlar: Meta Muse, AMD/vLLM, Groq, Cerebras. " +
                    "apiKey yalnızca şifreli ayarda saklanır, loglanmaz.",
        ) {
            s.freeTierCustomEndpointsJson = it
            vm.refreshSettings()
        }
        val poolSize =
            remember(
                s.freeTierModeEnabled,
                s.freeTierIncludeQwenFlatRate,
                s.freeTierGeminiKeyIsFree,
                s.freeTierCustomEndpointsJson,
            ) {
                s.buildFreeTierPool().size
            }
        Text(
            if (!freeTier) "Free Tier kapalı · Normal Mode" else "Havuz: $poolSize ücretsiz uç yapılandırıldı",
            style = Mono.tiny,
            color = TesseraSpatialPalette.PrimaryBlue,
        )
    }

    Group {
        Title(
            "Düşünme seviyesi",
            "Düşünme tokenları çıktı fiyatından ödenir. 'minimal' yalnızca bazı Flash modellerinde vardır; diğerlerinde 'low' kullanılır. Tek model ajanın seviyesi sohbet ekranındaki kontrol çubuğundan seçilir.",
        )
        var arch by remember(s.thinkingArchitect) { mutableStateOf(s.thinkingArchitect) }
        var editor by remember(s.thinkingEditor) { mutableStateOf(s.thinkingEditor) }
        Label("Mimar", coder.architect)
        Segmented(levels, arch) {
            arch = it
            s.thinkingArchitect = it
        }
        Label("Uygulayıcı", coder.editor)
        Segmented(levels, editor) {
            editor = it
            s.thinkingEditor = it
        }
    }

    Group {
        Title(
            "Çıktı sınırları (token)",
            "Gemini'de düşünme tokenları da dahildir. Kesilen yanıt bir kez iki katıyla yeniden denenir. En fazla 1.048.576; Gemini 4'te uzun yanıtlar parça parça (devam ettirme ile) alınır. Uzun yanıtlar pahalıdır (Carbon'da 100k çıktı ≈ \$1).",
        )
        var adaptive by remember(s.adaptiveBudget) { mutableStateOf(s.adaptiveBudget) }
        SwitchSetting(
            "Uyarlanabilir çıktı bütçesi",
            "Gerçek yanıtlardan öğrenilen tavan; kod rollerinde en az 8192 token",
            adaptive,
        ) {
            adaptive = it
            s.adaptiveBudget = it
            vm.refreshSettings()
        }
        NumberSetting("Mimar", s.maxOutArchitect) { s.maxOutArchitect = it }
        NumberSetting("Uygulayıcı", s.maxOutEditor) { s.maxOutEditor = it }
        NumberSetting("Tek model ajan", s.maxOutAgent) { s.maxOutAgent = it }
    }

    Group {
        Title("Mimar")
        SwitchSetting(
            "Tek seferde planla",
            "Önce araçsız tek çağrı",
            s.architectSingleShot,
            "Mimar önce yalnızca harita ve bağlamla tek çağrıda plan yapar; bilgi yetmezse istediği dosyalar okunup araçlı adımlara geçilir.",
        ) {
            s.architectSingleShot =
                it
        }
        SwitchSetting(
            "Repo Haritası",
            "Ham kod yerine imzalar",
            s.repoMapForArchitect,
            "Mimar'a dosya yolları, sınıflar ve fonksiyon imzalarından oluşan hafif bir harita gönderilir; en fazla 3 dosya okur.",
        ) {
            s.repoMapForArchitect =
                it
        }
        SwitchSetting(
            "Sadece Diff",
            "Açıklamasız, kısa yanıtlar",
            s.terseMode,
            "Selamlama, açıklama ve özet yazılmaz; kod yalnızca SEARCH/REPLACE bloklarıyla değişir.",
        ) { s.terseMode = it }
        SwitchSetting(
            "Proje notları",
            ".coder/NOTES.md",
            s.projectNotes,
            "Repodaki kalıcı proje notları sabit bağlama eklenir; ajan önemli değişikliklerde aynı commit'te günceller.",
        ) {
            s.projectNotes =
                it
        }
        SwitchSetting(
            "Karmaşık görevlerde kodlama öncesi Spec onayı",
            "3+ dosya veya kontratlı DAG",
            s.specApproval,
            "Küçük işler bölünmez. Açıkken kilitli Mimar bir spec kartı üretir; onaydan sonra yürütme başlar. Mimar modeli değişmez.",
        ) {
            s.specApproval =
                it
        }
        SwitchSetting(
            "Ekonomi modu (Flex)",
            "%50 ucuz, dakikalar sürebilir",
            s.economyMode,
            "Gemini istekleri Flex kademesinden gider: yarı fiyat, ama yanıtlar 1-15 dakika sürebilir ve kapasite dolabilir. Kapasite dolarsa standart fiyata geçmeden önce sorulur.",
        ) {
            s.economyMode =
                it
            ; vm.refreshSettings()
        }
        DisclosureSection("Gelişmiş · model yükseltme zinciri") {
            TextSetting(
                "Orta zorlukta Mimar modeli",
                s.architectModelMedium,
                mono = true,
                placeholder = "gemini/gemini-3.8-flash",
                info = "Decision 1 işin zorluğunu 0-3 arası puanlar; 1.5'in altındaysa bu model ve düşük düşünme kullanılır. Boş = kapalı.",
            ) {
                s.architectModelMedium =
                    it
            }
            TextSetting(
                "Yükseltme modeli",
                s.escalationModel,
                mono = true,
                placeholder = "boş = otomatik, none = kapalı",
                info =
                    "Uygulayıcı iki kez başarısız olursa Mimar'dan önce denenen ara model (sağlayıcı/model). " +
                        "VPS işlerinde kademeli yükseltme: virgülle birden çok model yazılabilir (ucuzdan pahalıya); işçi ucuz " +
                        "modelle başlar, doğrulama art arda düşerse sıradakine geçer. Telefondaki ajan ilkini kullanır.",
            ) { s.escalationModel = it }
        }
    }

    Group {
        Title(
            "Otonom Botlar",
            "Farklı repolardaki botlar birbirini beklemeden paralel çalışır; aynı repo+dal hedefleyenler sıraya girer. Normal sohbet bundan etkilenmez.",
        )
        NumberSetting(
            "Paralel bot yuvası (1-8)",
            s.maxConcurrentBots,
            info = "Aynı anda kaç bot görevi çalışır. Ücretsiz (:free) modeller 3,2 sn arayla ortak hız freniyle istenir.",
        ) {
            s.maxConcurrentBots =
                it
        }
    }

    Group {
        Title(
            "Faz 7–9 canlı bağlantılar",
            "Hepsi modele ek çağrı yapmadan ya da yalnızca normal turda çalışır. Kapalıyken ilgili kapı/harfiyat devre dışı kalır; Mimar modeli ve sabit sistem öneki değişmez.",
        )
        DisclosureSection("Gelişmiş · kapılar ve maliyet anahtarları") {
        SwitchSetting(
            "Değişmez kapısı",
            ".coder/invariants.json commit öncesi ($0)",
            s.architecturalImmunityEnabled,
            "Kanıt taşıyan yama kapısı: commit'ten önce tüm değişmezler doğrulanır, biri kırılırsa commit durur ve sohbete monokrom bir uyarı düşer.",
        ) {
            s.architecturalImmunityEnabled =
                it
        }
        SwitchSetting(
            "Kademe 0 onarım kancası",
            "$0 mekanik onarım tarifi",
            s.tier0RepairHook,
            "Kırmızı CI'da derleyici hataları mekanikse (eksik import, @OptIn, val→var, çift import) model çağrısı yapmadan deterministik tarif eklenir.",
        ) {
            s.tier0RepairHook =
                it
        }
        SwitchSetting(
            "Çıktı diyeti",
            "Sıkı max_tokens + düşünme tavanı",
            s.outputDietEnabled,
            "Zorluğa göre düşünme bütçesi ve hedef satır sayısına göre sıkı çıktı tavanı; yalnızca kesilmede bir kez 2x genişler.",
        ) {
            s.outputDietEnabled =
                it
        }
        SwitchSetting(
            "Spekülatif ön-getirme",
            "İlk turdan önce bağlam hazır",
            s.speculativePrefetchEnabled,
            "Kullanıcı yazarken repo haritası ve sık dosyalar önceden hazırlanır; ilk yanıt gecikmesi kısalır.",
        ) {
            s.speculativePrefetchEnabled =
                it
        }
        SwitchSetting(
            "Sıfır maliyet şelalesi",
            "Ücretsiz kota → ucuz → ücretli",
            s.zeroCostWaterfallEnabled,
            "İstek önce ücretsiz kota ve yerel Tier-0'a, sonra ucuz modele, en son ücretli modele gider.",
        ) { s.zeroCostWaterfallEnabled = it }
        }
    }

    Group {
        Title(
            "Orkestratör",
            "Yalnızca Mimar'a giden (çok dosyalı) işlerde kullanılır. Kapalı: normal akış, ek çağrı yok. " +
                "Hafif Sıralı: plan → alt görevler sırayla, her biri ayrı commit. Tam: plan → dosyaları çakışmayan işçiler paralel → " +
                "İnceleyici → tek commit. Sohbet ekranındaki kontrol panelinden görev başına değiştirilebilir.",
        )
        var orch by remember(s.orchestratorMode) { mutableStateOf(s.orchestratorMode) }
        Segmented(
            com.suarez.coder.orchestrator.OrchestratorMode.entries
                .map { it.name to it.label },
            orch,
        ) {
            orch = it
            s.orchestratorMode = it
            vm.refreshSettings()
        }
        NumberSetting(
            "Tam mod: en fazla paralel işçi (1-3)",
            s.orchMaxParallel,
            info = "Mobil ağ ve hız sınırları için 2 önerilir.",
        ) { s.orchMaxParallel = it }
        NumberSetting(
            "Tam mod: en fazla inceleme turu",
            s.orchMaxReviewRounds,
            info = "İnceleyici'nin açabileceği düzeltme turu; sınırda durup size sorar.",
        ) { s.orchMaxReviewRounds = it }
        SwitchSetting(
            "Başarısız alt görevi otomatik dene",
            "Devam Et beklemeden toparla",
            s.autoRetryFailedSubtask,
            "Ön-kontrol veya derleme hatası alan alt görev önce uygulayıcıyla, yine düşerse kilitli Mimara danışılarak otomatik yeniden denenir.",
        ) {
            s.autoRetryFailedSubtask =
                it
        }
        NumberSetting(
            "Alt görev otomatik deneme (0-5)",
            s.maxSubtaskAutoRetries,
            info =
                "1. deneme uygulayıcıya hata çıktısıyla, 2.+ deneme kilitli Mimara danışılarak yapılır; " +
                    "yalnızca sınırda veya bütçe tavanında durur.",
        ) {
            s.maxSubtaskAutoRetries =
                it
        }
    }

    Group {
        Title(
            "Model önayarları (22 parametre)",
            "Claude, GPT, Gemini, DeepSeek, Qwen, Grok, Llama, Mistral, Kimi, GLM ve MiniMax için sıcaklık, düşünme modu, JSON şeması, önbellek ve watchdog sınırlarını otomatik ayarlar.",
        )
        var presetsOn by remember(s.modelPresetsEnabled) { mutableStateOf(s.modelPresetsEnabled) }
        var overrideVer by remember { mutableIntStateOf(0) }
        SwitchSetting("Otomatik model önayarları", "${com.suarez.coder.llm.ModelPresetRegistry.PRESETS.size} yerleşik profil", presetsOn) {
            presetsOn = it
            s.modelPresetsEnabled = it
            vm.refreshSettings()
        }
        val archPreset = remember(s.architectModel, s.modelPresetOverrides, presetsOn, overrideVer) { s.presetFor(s.architectModel) }
        val edPreset = remember(s.editorModel, s.modelPresetOverrides, presetsOn, overrideVer) { s.presetFor(s.editorModel) }
        Text(
            "Mimar (${archPreset.family.label}): temp=${archPreset.architectTemperature ?: "kilitli"} · düşünme=${archPreset.thinkingMode.name} · bağlam=${archPreset.contextWindow / 1000}k · tavan=${archPreset.maxOutputTokens}",
            style = Mono.tiny,
            color = coder.muted,
        )
        Text(
            "Uygulayıcı (${edPreset.family.label}): temp=${edPreset.editorTemperature ?: "kilitli"} · düşünme=${edPreset.thinkingMode.name} · watchdog=${edPreset.watchdogProseLimit} · paralelAraç=${edPreset.supportsParallelToolCalls}",
            style = Mono.tiny,
            color = coder.muted,
        )
        key(overrideVer) {
            TextSetting(
                label = "Özel önayar JSON (model kimliği → alanlar)",
                initial = s.modelPresetOverrides,
                mono = true,
                singleLine = false,
                placeholder = "{\"anthropic/claude-sonnet-4.6\": {\"editorTemperature\": 0.0}}",
                info =
                    "Model kimliğine göre 22 parametreden herhangi birini ezebilirsiniz " +
                        "(ör. editorTemperature, watchdogProseLimit, defaultEditorThinking).",
            ) {
                s.modelPresetOverrides = it
                overrideVer++
                vm.refreshSettings()
            }
        }
        if (s.modelPresetOverrides.trim() != "{}" && s.modelPresetOverrides.isNotBlank()) {
            OutlinedButton(onClick = {
                s.modelPresetOverrides = "{}"
                overrideVer++
                vm.refreshSettings()
            }) {
                Text(stringResource(R.string.ui_ozel_onayarlari_sifirla))
            }
        }
    }

    Group {
        Title("Yönlendirme", "Akıllı Yönlendirme açıkken sıra: yerel kural ($0) → Decision 1 → ucuz model → manuel ayar.")
        SwitchSetting("Akıllı Yönlendirme", "Görevi otomatik sınıflandır", s.smartRouting) {
            s.smartRouting = it
            vm.refreshSettings()
        }
        SwitchSetting(
            "Decision 1 kullan",
            "Sınıflandırma + dosya seçimi + zorluk",
            s.useDecision1,
            "Kapalıysa yalnızca yerel kural ve ucuz model kullanılır.",
        ) { s.useDecision1 = it }
        var dp by remember(s.decisionProvider) { mutableStateOf(s.decisionProvider) }
        Label("Karar sağlayıcısı", coder.muted)
        Segmented(listOf("gemini" to "Google", "openrouter" to "OpenRouter", "auto" to "Yedekli"), dp) {
            dp = it
            s.decisionProvider = it
        }
        Text(
            when (dp) {
                "gemini" -> "Yalnızca Gemini Decisions (Gemini anahtarı gerekir)."
                "openrouter" -> "Yalnızca OpenRouter Decisions, ör. Jev (OpenRouter anahtarı gerekir)."
                else -> "Önce Gemini; kota, hata veya zaman aşımında hemen OpenRouter. İkisi de olmazsa ucuz model ve yerel kurallar."
            },
            style = MaterialTheme.typography.bodySmall,
            color = coder.muted,
        )
        TextSetting("Gemini karar modeli", s.decisionModel, mono = true) { s.decisionModel = it.ifBlank { "gemini-decision-1" } }
        TextSetting(
            "OpenRouter karar modeli",
            s.openrouterDecisionModel,
            mono = true,
            placeholder = "typesafe/jev-1.14",
            info =
                "Decisions API'deki karar modelleri (ör. typesafe/jev-1.14 veya ~typesafe/jev-latest). " +
                    "Sohbet modeli değildir; kod yazmaz.",
        ) {
            s.openrouterDecisionModel = it.ifBlank { "typesafe/jev-1.14" }
        }
        TextSetting("Karar zaman aşımı (sn)", (s.decisionTimeoutMs / 1000.0).toString(), keyboard = KeyboardType.Decimal) {
            s.decisionTimeoutMs = ((it.replace(',', '.').toDoubleOrNull() ?: 2.0) * 1000).toLong()
        }
        TextSetting(
            "Ucuz sınıflandırma modeli",
            s.routerModel,
            mono = true,
            placeholder = "boş = otomatik",
            info = "Yerel kural emin olamazsa ve Decision 1 kullanılamazsa tek kelimelik sınıflandırma yapan model (sağlayıcı/model).",
        ) {
            s.routerModel =
                it
        }
        TextSetting(
            "Hakem modeli (taslak kurallar)",
            s.draftJudgeModel,
            mono = true,
            placeholder = "boş = mevcut model",
            info = "Taslak (DRAFT) kural ve antikorları değerlendirir. Boşsa aktif model kullanılır; Mimar modelini değiştirmez.",
        ) {
            s.draftJudgeModel =
                it
        }
    }
}

// ---- 3. Cache & context ----

@Composable
private fun CachePage(vm: ChatViewModel) {
    val s = vm.settings
    val scope = rememberCoroutineScope()
    var cacheMsg by remember { mutableStateOf(vm.agent.cacheStatus) }

    Group {
        Title(
            "Context Caching",
            "Otomatik (implicit) önbellek her zaman çalışır. Bu ayarlar açık (explicit) önbelleği yönetir; Gemini 4 modelleri yalnızca otomatik önbellek destekler.",
        )
        DisclosureSection("Gelişmiş · açık önbellek ince ayarı") {
        SwitchSetting("Açık önbellek", "Sabit bağlam büyükse önbelleğe al", s.cacheEnabled) { s.cacheEnabled = it }
        SwitchSetting(
            "Ölçüme göre kullan",
            "Otomatik önbellek tutuyorsa kapalı",
            s.explicitCacheAuto,
            "Otomatik önbelleğin isabet oranı ölçülür; iyi tutuyorsa açık önbellek (ve saatlik depolama ücreti) kullanılmaz.",
        ) {
            s.explicitCacheAuto =
                it
        }
        NumberSetting("Önbellek süresi (dakika)", s.cacheTtlMinutes) { s.cacheTtlMinutes = it }
        NumberSetting(
            "En az sabit bağlam (token)",
            s.cacheMinTokens,
            info = "Açık önbellek yalnızca sistem talimatı + araçlar + sabit bağlam bu boyutu aşarsa oluşturulur.",
        ) { s.cacheMinTokens = it }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(
                onClick = { scope.launch { cacheMsg = runCatching { vm.agent.clearCache() }.getOrElse { it.message ?: "Hata" } } },
            ) {
                Text(stringResource(R.string.ui_onbellegi_temizle))
            }
        }
        Text(cacheMsg, style = Mono.tiny, color = coder.muted)
        }
    }

    Group {
        Title(
            "Geçmiş",
            "Geçmiş eşiğe kadar yalnızca büyür (önbellek tutar); aşınca eski kısım bir kerede kısaltılır ve gerekirse özetlenir.",
        )
        DisclosureSection("Gelişmiş · geçmiş sıkıştırma") {
        NumberSetting("Toplu sıkıştırma eşiği (karakter)", s.compactTailChars) { s.compactTailChars = it }
        NumberSetting("Tam gönderilecek son tur", s.keepTurns) { s.keepTurns = it }
        }
    }
}

// ---- 4. GitHub & budget ----

@Composable
private fun GitHubPage(vm: ChatViewModel) {
    val s = vm.settings
    val uri = LocalUriHandler.current

    Group {
        Title(
            "GitHub",
            "Klasik token için 'repo' ve 'workflow' izinleri; ince ayarlı token için Contents, Pull requests ve Actions: Read and write.",
        )
        TextSetting("Token", s.githubToken, secret = true) { s.githubToken = it }
        TextButton(onClick = { uri.openUri("https://github.com/settings/tokens/new?scopes=repo,workflow&description=Coder%20Android") }) {
            Text(stringResource(R.string.ui_token_olustur_github_com))
        }
        TextSetting("Varsayılan repo", s.defaultRepo, mono = true, placeholder = "sahip/isim") {
            s.defaultRepo = it
            vm.refreshSettings()
        }
        TextSetting("Varsayılan branch", s.defaultBranch, mono = true, placeholder = "main") {
            s.defaultBranch = it
            vm.refreshSettings()
        }
        Text(
            "Repo, branch ve özel talimatlar etkin proje profiline kaydedilir. Profiller arasında üst çubuktaki repo rozetine dokunarak geçiş yapılır.",
            style = MaterialTheme.typography.bodySmall,
            color = coder.muted,
        )
    }

    Group {
        Title("Ajan")
        SwitchSetting("Değişiklikleri otomatik onayla", "Commit, PR, merge için sorma", s.autoApprove) { s.autoApprove = it }
        NumberSetting("Bir istekte en fazla adım", s.maxSteps) { s.maxSteps = it }
        NumberSetting(
            "Uygulayıcı yeniden deneme",
            s.maxExecutorRetries,
            info =
                "Dosya grubu başına öz-onarım denemesi (1..15, varsayılan 10); tükenirse koşu kullanıcı için " +
                    "duraklar, Mimar otomatik çağrılmaz.",
        ) {
            s.maxExecutorRetries =
                it
        }
        NumberSetting(
            "İstek zaman aşımı (sn)",
            s.requestTimeoutSec,
            info = "Akış sırasında bu süre boyunca hiç veri gelmezse istek takıldı sayılır (Flex hariç).",
        ) { s.requestTimeoutSec = it }
        TextSetting("Özel talimatlar", s.customInstructions, singleLine = false) { s.customInstructions = it }
    }

    Group {
        Title("Bütçe ve fiyatlar")
        TextSetting("Oturum bütçe eşiği (USD)", s.budgetUsd.toString(), keyboard = KeyboardType.Decimal, mono = true) {
            s.budgetUsd = it.replace(',', '.').toDoubleOrNull() ?: 1.0
        }
        TextSetting("Dolar kuru (1 USD = ? TL)", s.usdTry.toString(), keyboard = KeyboardType.Decimal, mono = true) {
            it.replace(',', '.').toDoubleOrNull()?.let { v -> s.usdTry = v }
        }
        SwitchSetting(
            "Token önizlemesi",
            "Gönderim öncesi tahmini maliyet",
            s.tokenPreview,
            "Gemini'nin ücretsiz countTokens ucuyla hesaplanır.",
        ) { s.tokenPreview = it }
        SwitchSetting(
            "Canlı akış devre kesicisi",
            "Tekrar, düzyazı ve tam dosya yazımını keser",
            s.streamWatchdog,
            "Yanıt raydan çıkarsa akış durur, tüketilen token kaydedilir ve en fazla bir kez yeniden denenir. Kilitli mimar modeli değişmez.",
        ) {
            s.streamWatchdog = it
        }
        SwitchSetting(
            "Arka plan Flex/Ekonomik katman arbitrajı",
            "Acil olmayan işlerde indirimli uç",
            s.flexArbitrage,
            "Evolution, beceri sentezi ve repo sentinel arka plan işleri destekleyen sağlayıcıda Flex veya ekonomik yönlendirme kullanır. Destek yoksa standart uç noktaya düşer.",
        ) {
            s.flexArbitrage = it
        }
        SwitchSetting(
            "Turn-0 bağlam paketi",
            "İlk yazma turundan önce ilgili semboller",
            s.turn0Pack,
            "Paket sabit sistem talimatına yazılmaz; yalnızca ilk görev mesajına eklenir.",
        ) { s.turn0Pack = it }
        NumberSetting(
            "Turn-0 karakter tavanı",
            s.turn0CharCap,
            "Varsayılan 14000. Sıra: hedef semboller, çağrı noktaları, test, kurallar.",
        ) { s.turn0CharCap = it }
        TextSetting(
            "Fiyat düzeltmeleri",
            s.priceOverrides,
            singleLine = false,
            mono = true,
            placeholder = "gemini-2.5-pro = 1.25, 10, 0.125, 4.5",
            info =
                "Satır başına: model = giriş, çıkış, önbellekli giriş, saatlik depolama (1M token başına USD). " +
                    "Boşsa yerleşik tablo kullanılır; tabloda olmayan modeller maliyet özetinde * ile işaretlenir.",
        ) {
            s.priceOverrides =
                it
        }
    }
}

// ---- 5. Slash templates ----

@Composable
private fun TemplatesPage(vm: ChatViewModel) {
    val s = vm.settings
    var list by remember { mutableStateOf(s.promptTemplates) }
    var version by remember { mutableIntStateOf(0) }

    fun save(new: List<Pair<String, String>>) {
        list = new
        s.promptTemplates = new
    }

    Text(
        "Sohbette mesaj kutusuna / yazınca bu şablonlar listelenir; seçilen metin kutuya yerleşir.",
        style = MaterialTheme.typography.bodySmall,
        color = coder.muted,
    )
    list.forEachIndexed { i, (name, text) ->
        key(version, i) {
            Group {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.ui_text_3), style = Mono.body, color = coder.architect)
                    Spacer(Modifier.width(4.dp))
                    Column(Modifier.weight(1f)) {
                        TextSetting("Ad", name, mono = true) { v ->
                            val clean = v.trim().removePrefix("/").replace(Regex("\\s+"), "-")
                            save(list.toMutableList().also { it[i] = clean to it[i].second })
                        }
                    }
                    TextButton(onClick = {
                        save(list.filterIndexed { j, _ -> j != i })
                        version++
                    }) { Text(stringResource(R.string.ui_sil), color = coder.warn) }
                }
                TextSetting("Metin", text, singleLine = false) { v -> save(list.toMutableList().also { it[i] = it[i].first to v }) }
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = {
            save(list + ("yeni${list.size + 1}" to ""))
            version++
        }) { Text(stringResource(R.string.ui_sablon_ekle)) }
        TextButton(onClick = {
            save(com.suarez.coder.data.Settings.DEFAULT_TEMPLATES)
            version++
        }) { Text(stringResource(R.string.ui_varsayilanlara_don)) }
    }
}

// ---- Building blocks ----

@Composable
private fun Group(content: @Composable ColumnScope.() -> Unit) {
    TesseraSurfaceCard {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
private fun Title(
    text: String,
    info: String? = null,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (info != null) InfoButton(text, info)
    }
}

@Composable
private fun Label(
    text: String,
    color: androidx.compose.ui.graphics.Color,
) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = color)
}

@Composable
private fun InfoButton(
    title: String,
    info: String,
) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }, modifier = Modifier.size(32.dp)) {
        Icon(Icons.Outlined.Info, "Bilgi", tint = coder.muted, modifier = Modifier.size(18.dp))
    }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(title) },
            text = { Text(info, style = MaterialTheme.typography.bodyMedium) },
            confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.ui_tamam)) } },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Segmented(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { i, (value, label) ->
            SegmentedButton(
                selected = value == selected,
                onClick = { onSelect(value) },
                shape = SegmentedButtonDefaults.itemShape(i, options.size),
                colors =
                    SegmentedButtonDefaults.colors(
                        activeContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        activeContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        inactiveContainerColor = MaterialTheme.colorScheme.surface,
                        activeBorderColor = coder.border,
                        inactiveBorderColor = coder.border,
                    ),
                icon = {},
            ) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium) }
        }
    }
}

/** Saved immediately on toggle. */
@Composable
private fun SwitchSetting(
    title: String,
    subtitle: String,
    initial: Boolean,
    info: String? = null,
    onChange: (Boolean) -> Unit,
) {
    var value by remember(initial) { mutableStateOf(initial) }
    // The whole row is one switch for TalkBack (role + checked state) with a 48dp touch target.
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(value = value, role = androidx.compose.ui.semantics.Role.Switch) {
                value = it
                onChange(it)
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                if (info != null) InfoButton(title, info)
            }
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        TesseraFacetSwitch(
            checked = value,
            onCheckedChange = {
                value = it
                onChange(it)
            },
            activeColor = TesseraSpatialPalette.SettingsFg,
            contentDescription = title,
        )
    }
}

/**
 * Saved automatically shortly after typing stops, with a brief inline confirmation.
 */
@Composable
private fun TextSetting(
    label: String,
    initial: String,
    secret: Boolean = false,
    mono: Boolean = false,
    singleLine: Boolean = true,
    keyboard: KeyboardType = KeyboardType.Text,
    placeholder: String? = null,
    info: String? = null,
    onSave: (String) -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial) }
    var saved by remember(initial) { mutableStateOf(initial) }
    var justSaved by remember { mutableStateOf(false) }
    var show by remember { mutableStateOf(false) }
    // Sayfadan 700 ms dolmadan çıkılırsa son yazılan değer kaybolmasın.
    val latestText by rememberUpdatedState(text)
    val latestSaved by rememberUpdatedState(saved)
    val latestOnSave by rememberUpdatedState(onSave)
    DisposableEffect(Unit) {
        onDispose { if (latestText != latestSaved) latestOnSave(latestText) }
    }
    LaunchedEffect(text) {
        if (text == saved) return@LaunchedEffect
        delay(700)
        onSave(text)
        saved = text
        justSaved = true
        delay(1500)
        justSaved = false
    }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it, style = Mono.small) } },
        singleLine = singleLine,
        minLines = if (singleLine) 1 else 3,
        textStyle = if (mono) Mono.body else MaterialTheme.typography.bodyLarge,
        visualTransformation = if (secret && !show) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else keyboard),
        trailingIcon =
            when {
                secret -> {
                    { TextButton(onClick = { show = !show }) { Text(if (show) "Gizle" else "Göster") } }
                }

                info != null -> {
                    { InfoButton(label, info) }
                }

                else -> {
                    null
                }
            },
        supportingText =
            if (justSaved) {
                { Text(stringResource(R.string.ui_kaydedildi), color = coder.cacheGood, style = MaterialTheme.typography.labelSmall) }
            } else {
                null
            },
        shape = RoundedCornerShape(12.dp),
        colors =
            OutlinedTextFieldDefaults.colors(
                unfocusedBorderColor = coder.border,
                focusedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
            ),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun NumberSetting(
    label: String,
    initial: Int,
    info: String? = null,
    onSave: (Int) -> Unit,
) {
    TextSetting(label, initial.toString(), mono = true, keyboard = KeyboardType.Number, info = info) { v ->
        v.filter(Char::isDigit).toIntOrNull()?.let(onSave)
    }
}

@Composable
private fun McpPage(vm: ChatViewModel) {
    val s = vm.settings
    var version by remember { mutableIntStateOf(0) }
    val servers =
        remember(version, s.mcpServers) {
            com.suarez.coder.mcp.McpRegistry
                .serversFromJson(s.mcpServers)
        }
    Group {
        Title("Context7", "Anahtar isteğe bağlıdır. Boşsa belge araması anahtarsız devam eder.")
        TextSetting("Context7 API anahtarı", s.context7Key, secret = true) { s.context7Key = it }
        TextSetting("llms.txt veya belge adresi", s.docsLlmsUrl, mono = true, placeholder = "https://...") { s.docsLlmsUrl = it }
        OutlinedButton(onClick = { vm.clearDocsCache() }) { Text(stringResource(R.string.ui_belge_onbellegini_temizle)) }
    }
    Group {
        Title(
            "MCP sunucuları",
            "Salt okunur sunucular doğrudan çalışır. Yazma etkili araçlar onay ister. Özet alfabetik sıradadır ve sabit önekin dışındadır.",
        )
        var name by remember { mutableStateOf("") }
        var url by remember { mutableStateOf("") }
        var auth by remember { mutableStateOf("") }
        var readOnly by remember { mutableStateOf(true) }
        OutlinedTextField(
            name,
            { name = it },
            label = { Text(stringResource(R.string.ui_ad)) },
            singleLine = true,
            textStyle = Mono.body,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(url, {
            url = it
        }, label = { Text(stringResource(R.string.ui_uc_nokta)) }, singleLine = true, textStyle = Mono.body, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(auth, {
            auth = it
        }, label = { Text(stringResource(R.string.ui_yetki_basligi)) }, singleLine = true, textStyle = Mono.body, modifier = Modifier.fillMaxWidth())
        SwitchSetting("Salt okunur", "Yazma araçları ajana hiç verilmez", readOnly) { readOnly = it }
        OutlinedButton(onClick = {
            if (name.isBlank() || url.isBlank()) return@OutlinedButton
            val next =
                servers.filterNot { it.name.equals(name.trim(), true) } +
                    com.suarez.coder.mcp
                        .McpServerConfig(name.trim(), url.trim(), auth.trim().ifBlank { null }, true, readOnly)
            s.mcpServers =
                com.suarez.coder.mcp.McpRegistry
                    .serversToJson(next)
            name = ""
            url = ""
            auth = ""
            version++
            vm.refreshSettings()
            vm.discoverMcpTools()
        }) { Text(stringResource(R.string.ui_sunucu_ekle)) }
        if (servers.isNotEmpty()) {
            OutlinedButton(onClick = { vm.discoverMcpTools() }) { Text(stringResource(R.string.ui_araclari_kesfet)) }
            val toolCount = remember(version, s.mcpTools) { com.suarez.coder.mcp.McpRegistry.toolsFromJson(s.mcpTools).size }
            Text(stringResource(R.string.uif_kayitli_arac, toolCount), style = Mono.tiny, color = coder.muted)
            vm.mcpDiscoveryStatus?.let { Text(it, style = Mono.tiny, color = coder.muted) }
        }
        servers.forEach { server ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(server.name, style = Mono.small)
                    Text(
                        server.endpointUrl + if (server.readOnly) " · salt okunur" else " · onaylı yazma",
                        style = Mono.tiny,
                        color = coder.muted,
                        maxLines = 1,
                    )
                }
                TextButton(onClick = {
                    s.mcpServers =
                        com.suarez.coder.mcp.McpRegistry
                            .serversToJson(servers.filterNot { it.name == server.name })
                    version++
                }) { Text(stringResource(R.string.ui_sil)) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExecutionPage(vm: ChatViewModel) {
    val s = vm.settings
    val scope = rememberCoroutineScope()
    var ping by remember { mutableStateOf("") }
    var telemetry by remember { mutableStateOf<com.suarez.coder.execution.HotSandboxBackend.SandboxTelemetry?>(null) }
    var loadingTelemetry by remember { mutableStateOf(false) }
    val pick =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                vm.importTier0Model(uri)
            }
        }
    val pickEmbeddingModel =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                vm.importUnifiedEmbeddingModel(uri)
            }
        }
    LaunchedEffect(s.sandboxUrl) {
        if (s.sandboxUrl.isNotBlank()) {
            loadingTelemetry = true
            vm.fetchSandboxTelemetry { t ->
                telemetry = t
                loadingTelemetry = false
            }
        }
    }
    Group {
        Title(
            "Yürütme motoru & Modlar",
            "Sıfır VPS (GitHub Actions), Hibrit (telefon + sıcak VPS hızlı Gradle, varsayılan) veya VPS Persistent (/v2/jobs SSE).",
        )
        val execMode = remember(s.executionMode, vm.settingsVersion) { s.executionMode }
        Segmented(
            com.suarez.coder.execution.ExecutionMode.entries
                .map { it.name to it.badgeLabel },
            execMode.name,
        ) { picked ->
            vm.setExecutionMode(
                com.suarez.coder.execution.ExecutionMode
                    .fromIdOrName(picked),
            )
        }
        Text(execMode.description, style = Mono.tiny, color = coder.muted)
        if (!vm.executionModeNotice.isNullOrBlank()) {
            Text(vm.executionModeNotice.orEmpty(), style = Mono.tiny, color = TesseraSpatialPalette.WarningAmber)
        }
        DisclosureSection("Gelişmiş · VPS bağlantı ve teşhis") {
        TextSetting("Sandbox adresi", s.sandboxUrl, mono = true, placeholder = "https://34.x.y.z.sslip.io") { s.sandboxUrl = it }
        TextSetting("Uyandırma URL'si (Cloud Run)", s.sandboxWakeUrl, mono = true, placeholder = "https://coder-wake-....run.app") {
            s.sandboxWakeUrl =
                it
        }
        TextSetting("Bearer token", s.sandboxToken, secret = true) { s.sandboxToken = it }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(onClick = {
                scope.launch {
                    ping = "Ölçülüyor & uyandırılıyor…"
                    loadingTelemetry = true
                    vm.fetchSandboxTelemetry { t ->
                        telemetry = t
                        loadingTelemetry = false
                        ping = if (t.ok) "✓ Çevrimiçi · ${t.elapsedMs} ms" else "Erişilemedi · GitHub Actions"
                    }
                }
            }) { Text(stringResource(R.string.ui_test_telemetri)) }
            OutlinedButton(onClick = {
                ping = "Repo ısıtılıyor…"
                vm.warmSandboxRepo { ping = it }
            }) { Text(stringResource(R.string.ui_repoyu_isit)) }
            OutlinedButton(onClick = { vm.refreshWebhookEvents { ping = it } }) { Text(stringResource(R.string.ui_webhook_olaylari)) }
            OutlinedButton(onClick = {
                ping = "Otonom teşhis başlatılıyor…"
                vm.triggerAutofixNow { ping = it }
            }) { Text(stringResource(R.string.ui_otonom_teshis)) }
            OutlinedButton(onClick = {
                ping = "Araştırma skilleri senkronize ediliyor…"
                vm.syncResearchSkills { ping = it }
            }) { Text(stringResource(R.string.ui_arastirma_skillerini_guncelle)) }
        }
        if (s.researchSkillsCount > 0) {
            Text(stringResource(R.string.uif_indeksli_arastirma_becerisi_lazy, s.researchSkillsCount), style = Mono.tiny, color = coder.muted)
        }
        if (ping.isNotBlank()) Text(ping, style = Mono.tiny, color = coder.muted)
        }
    }

    Group {
        Title("Proaktif Brifing & Bildirim", "Sabah/Akşam bot brifingini ve gece sürekli görev bildirimlerini yönetir.")
        SwitchSetting(
            "Proaktif Brifing Bildirimi",
            "Tamamlanan işler, bekleyen onaylar ve Araştırmacı bulguları",
            s.proactiveBriefingEnabled,
        ) {
            s.proactiveBriefingEnabled = it
            vm.refreshSettings()
        }
        var briefHour by remember(s.proactiveBriefingHour) { mutableIntStateOf(s.proactiveBriefingHour) }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Brifing Saati: ${String.format(java.util.Locale.US, "%02d:00", briefHour)}",
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurface,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(8, 9, 18, 21).forEach { h ->
                    val selected = briefHour == h
                    Surface(
                        onClick = {
                            briefHour = h
                            s.proactiveBriefingHour = h
                            vm.refreshSettings()
                        },
                        shape = CircleShape,
                        color =
                            if (selected) {
                                SapphirePalette.SapphireAccent.copy(
                                    alpha = 0.18f,
                                )
                            } else {
                                (if (LocalIsDark.current) SapphirePalette.Interactive else MaterialTheme.colorScheme.surfaceVariant)
                            },
                        modifier = Modifier.pressScale(hapticOnPress = false),
                    ) {
                        Text(
                            String.format(java.util.Locale.US, "%02d:00", h),
                            style =
                                SapphireType.numericStyle.copy(
                                    fontSize = 11.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                ),
                            color = if (selected) SapphirePalette.SapphireAccent else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
        OutlinedButton(onClick = { vm.triggerBriefingNotificationNow() }) {
            Text(stringResource(R.string.ui_brifing_bildirimini_simdi_test_et))
        }
    }

    NpuImpactSavingsCard(snapshot = vm.npuImpact)
    // Live VPS, LSP & Advanced Tools Cockpit Card (shared Sapphire component)
    SapphireVpsCockpitCard(
        vm = vm,
        telemetry = telemetry,
        loadingTelemetry = loadingTelemetry,
    )
    Group {
        Title(
            "Cihaz-içi Anlamsal Hafıza (ONNX Runtime · EmbeddingGemma 2 / E5 / MiniLM)",
            "Ağırlıklar ASLA APK içine gömülmez; seçtiğiniz .onnx + tokenizer dosyası filesDir/models/embeddinggemma2/ klasörüne indirilir veya telefondan kopyalanır. NNAPI → 4-thread CPU XNNPACK.",
        )
        val embState by vm.embeddingManager.state.collectAsState()
        val unified = embState.unifiedModel
        val visionTower = embState.visionTower
        val intel =
            remember(embState, vm.settingsVersion, vm.hybridSearchTestResult) {
                vm.onDeviceIntelligenceTelemetry()
            }
        var modelUrl by remember(s.embeddingGemmaModelUrl) { mutableStateOf(s.embeddingGemmaModelUrl) }
        var visionUrl by remember(s.embeddingGemmaVisionOnnxUrl) { mutableStateOf(s.embeddingGemmaVisionOnnxUrl) }
        val activeAccel =
            com.suarez.coder.memory.OnnxEmbeddingEngine.ActiveAccelerator.fromLegacy(
                embState.activeAccelerator,
            )
        val accelColor =
            when (activeAccel) {
                com.suarez.coder.memory.OnnxEmbeddingEngine.ActiveAccelerator.NNAPI -> Color(0xFF10B981)
                com.suarez.coder.memory.OnnxEmbeddingEngine.ActiveAccelerator.CPU -> SapphirePalette.SapphireAccent
                com.suarez.coder.memory.OnnxEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25 -> coder.muted
            }
        val embSizeText =
            if (embState.totalDownloadedBytes > 0L) {
                String.format(java.util.Locale.US, "%.1f MB", embState.totalDownloadedBytes / (1024f * 1024f))
            } else {
                "0 MB (İndirilmedi)"
            }
        val embBenchText = embState.lastBenchmarkMs?.let { "$it ms" } ?: "Henüz ölçülmedi"

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = CircleShape,
                color = accelColor.copy(alpha = 0.16f),
                border = BorderStroke(1.dp, accelColor.copy(alpha = 0.5f)),
            ) {
                Text(
                    "Hızlandırıcı: ${activeAccel.badgeLabel}",
                    style = Mono.tiny,
                    color = accelColor,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
            Text(
                "$embSizeText · ${embState.vectorDim}-dim (Hedef: ${intel.targetDim}-dim)",
                style = Mono.tiny,
                color = coder.muted,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = embState.targetVectorDim == com.suarez.coder.memory.OnDeviceEmbeddingManager.NATIVE_DIMS,
                onClick = { vm.setEmbeddingTargetDim(com.suarez.coder.memory.OnDeviceEmbeddingManager.NATIVE_DIMS) },
                label = { Text(stringResource(R.string.ui_tam_kalite_768_dim), style = Mono.tiny) },
            )
            FilterChip(
                selected = embState.targetVectorDim == com.suarez.coder.memory.OnDeviceEmbeddingManager.MATRYOSHKA_DIMS,
                onClick = { vm.setEmbeddingTargetDim(com.suarez.coder.memory.OnDeviceEmbeddingManager.MATRYOSHKA_DIMS) },
                label = { Text(stringResource(R.string.ui_hafif_256_dim), style = Mono.tiny) },
            )
        }
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = if (LocalIsDark.current) SapphirePalette.Interactive else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "Model: ${intel.activeModelLabel} · ${embState.vectorDim}-dim",
                    style = Mono.tiny,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "İndeks: ${intel.indexedFilesCount} dosya / ${intel.indexedChunksCount} parça · Karar Arşivi: ${intel.offlineDecisionCount} karar · ${intel.offlinePrCount} PR · ${intel.offlineRecoveryCount} kurtarma",
                    style = Mono.tiny,
                    color = coder.muted,
                )
                Text(
                    "Vision Tower: ${if (intel.visionTowerReady) "Aktif (${intel.visionTowerFileName})" else "Pasif/İndirilmedi"} · Evrim Tekilleştirme: ${intel.deduplicatedProposalsCount} elenen tekrar",
                    style = Mono.tiny,
                    color = coder.muted,
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (embState.benchmarkSummary.isNotBlank()) {
                    "Son Test: ${embState.benchmarkSummary}"
                } else {
                    "Öncelik: ONNX NNAPI → CPU (XNNPACK) → BM25/VPS · Süre: $embBenchText"
                },
                style = Mono.tiny,
                color = coder.muted,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { vm.benchmarkEmbeddings() },
                    enabled = !embState.isBenchmarking,
                ) {
                    Text(if (embState.isBenchmarking) "Test..." else "Canlı Test (ms)")
                }
                OutlinedButton(
                    onClick = { vm.runHybridSearchDiagnostic() },
                    enabled = !vm.hybridSearchTesting,
                ) {
                    Text(if (vm.hybridSearchTesting) "Aranıyor..." else "Hibrit Arama Testi")
                }
            }
            if (vm.hybridSearchTestResult.isNotBlank()) {
                Text(
                    vm.hybridSearchTestResult,
                    style = Mono.tiny,
                    color = SapphirePalette.SapphireAccent,
                )
            }
        }
        if (embState.lastErrorDiagnostics.isNotBlank()) {
            val diagIsError = activeAccel == com.suarez.coder.memory.OnnxEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25
            Surface(
                shape = RoundedCornerShape(10.dp),
                color =
                    if (diagIsError) {
                        MaterialTheme.colorScheme.error.copy(alpha = 0.12f)
                    } else if (LocalIsDark.current) {
                        SapphirePalette.Interactive
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                    },
                border =
                    BorderStroke(
                        1.dp,
                        if (diagIsError) MaterialTheme.colorScheme.error.copy(alpha = 0.45f) else coder.border,
                    ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                androidx.compose.foundation.text.selection.SelectionContainer {
                    Text(
                        "Motor Teşhisi: ${embState.lastErrorDiagnostics}",
                        style = Mono.tiny,
                        color = if (diagIsError) MaterialTheme.colorScheme.error else coder.muted,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
        }
        EmbeddingGemmaUnifiedCard(
            unifiedState = unified,
            url = modelUrl,
            onUrlChange = { next ->
                modelUrl = next
                s.embeddingGemmaModelUrl = next
            },
            onSelectPreset = { presetUrl ->
                modelUrl = presetUrl
                s.embeddingGemmaModelUrl = presetUrl
            },
            onToggleEnabled = { vm.setUnifiedEmbeddingEnabled(it) },
            onDownload = { vm.downloadUnifiedEmbeddingModel(modelUrl) },
            onCancel = { vm.cancelUnifiedEmbeddingDownload() },
            onPickLocalFile = { pickEmbeddingModel.launch(arrayOf("*/*")) },
            onDelete = { vm.deleteUnifiedEmbeddingModel() },
        )
        EmbeddingGemmaVisionTowerCard(
            visionState = visionTower,
            url = visionUrl,
            onUrlChange = { next ->
                visionUrl = next
                s.embeddingGemmaVisionOnnxUrl = next
            },
            onToggleEnabled = { vm.setVisionTowerEnabled(it) },
            onDownload = { vm.downloadVisionTower(visionUrl) },
            onCancel = { vm.cancelVisionTowerDownload() },
            onDelete = { vm.deleteVisionTower() },
        )
    }
    Group {
        Title(
            "Cihaz-içi Tier-0",
            "Ağırlıklar APK'ya gömülmez. .litertlm ve .task için NPU, GPU, sonra CPU. .gguf köprüsü yok. Köprü yoksa HeuristicFallback.",
        )
        Text(vm.tier0Status(), style = Mono.tiny, color = coder.muted)
        Text(s.tier0ModelPath.ifBlank { "Model seçilmedi" }, style = Mono.tiny, color = coder.muted, maxLines = 2)
        vm.tier0ImportNotice?.let { Text(it, style = Mono.tiny, color = coder.muted, maxLines = 2) }
        OutlinedButton(onClick = { pick.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.ui_model_dosyasi_sec)) }
        TextButton(onClick = {
            s.tier0ModelPath = ""
            vm.refreshSettings()
        }) { Text(stringResource(R.string.ui_modeli_kaldir)) }
        SwitchSetting("Gizlilik maskeleme", "Buluta gitmeden [REDACTED_N]", s.tier0Redact) { s.tier0Redact = it }
        SwitchSetting("Sesli not düzeni", "Dağınık isteği maddeye çevirir", s.tier0Voice) { s.tier0Voice = it }
        SwitchSetting("Çevrimdışı ön-sınıflandırma", "Basit işi kuyruğa alır", s.tier0Classify) { s.tier0Classify = it }
    }
    Group {
        Title("Tarayıcı", "VPS tarayıcı araçlarının gizlenme ayarı.")
        SwitchSetting(
            "Tarayıcı gizlenme modu",
            "Obscura gizlenme varsayılan açık; hata olursa otomatik normal moda döner",
            s.browserStealthEnabled,
            info =
                "Açıkken VPS sohbet oturumları browserStealth=true ile açılır ve tarayıcı Obscura gizlenmesiyle çalışır. " +
                    "Gizlenme başarısız olursa VPS normal tarayıcıya otomatik geçer. Kapatırsan gizlenme hiç denenmez.",
        ) {
            s.browserStealthEnabled = it
            vm.refreshSettings()
        }
    }
    Group {
        Title(
            "Kapılar & Turnuva",
            "Modellerin ürettiği yamaları doğrular; turnuva modu açıksa adaylar VPS worktree'lerde paralel derlenir.",
        )
        SwitchSetting("Best-of-N Worktree Turnuvası", "Aday yamaları VPS worktree'lerde paralel doğrula", s.tournamentEnabled) {
            s.tournamentEnabled = it
            vm.refreshSettings()
        }
        SwitchSetting("Tembel araç şeması yükleme", "İkincil/MCP araçlarını discover_tools ile aç", s.lazyToolSchemas) {
            s.lazyToolSchemas = it
            vm.refreshSettings()
        }
        SwitchSetting("Görsel QA", "Önizleme artifact'larını denetler", s.visualQa) { s.visualQa = it }
        SwitchSetting("Karşıt eleştirmen", "Merge öncesi farklı model ailesi", s.adversarialCritic) { s.adversarialCritic = it }
        SwitchSetting("Mağaza Uyumluluk Kapısı", "Merge öncesi Play Store / App Store BLOCKER denetimi", s.storeComplianceGate) {
            s.storeComplianceGate = it
            vm.refreshSettings()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmbeddingGemmaUnifiedCard(
    unifiedState: com.suarez.coder.memory.OnDeviceEmbeddingManager.UnifiedModelState,
    url: String,
    onUrlChange: (String) -> Unit,
    onSelectPreset: (String) -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onPickLocalFile: () -> Unit,
    onDelete: () -> Unit,
) {
    val downloadedMb = unifiedState.downloadedBytes / (1024f * 1024f)
    val totalMb = unifiedState.totalBytes / (1024f * 1024f)
    val statusLabel =
        when (unifiedState.status) {
            com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.NOT_DOWNLOADED -> {
                "İndirilmedi"
            }

            com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.DOWNLOADING -> {
                val fileTag =
                    unifiedState.activeFileLabel
                        .takeIf { it.isNotBlank() }
                        ?.let { " ($it)" }
                        .orEmpty()
                if (unifiedState.totalBytes > 0L) {
                    String.format(
                        java.util.Locale.US,
                        "%%%d · %.1f MB / %.1f MB%s",
                        unifiedState.progressPercent,
                        downloadedMb,
                        totalMb,
                        fileTag,
                    )
                } else {
                    String.format(java.util.Locale.US, "İndiriliyor · %.1f MB%s", downloadedMb, fileTag)
                }
            }

            com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.PAUSED -> {
                "İptal edildi"
            }

            com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.READY -> {
                String.format(
                    java.util.Locale.US,
                    "Hazır · %s (%.1f MB%s)",
                    unifiedState.fileName.ifBlank { "model.onnx" },
                    downloadedMb,
                    if (unifiedState.tokenizerReady) " · Tokenizer ✓" else " · Tokenizer eksik!",
                )
            }

            com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.ERROR -> {
                "Hata: ${unifiedState.errorMessage ?: "bilinmeyen"}"
            }
        }
    val isDark = LocalIsDark.current
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isDark) SapphirePalette.Interactive else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "ONNX Embedding Modeli (.onnx + Tokenizer)",
                        style = Mono.small,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "MiniLM 22 MB · E5 Multilingual 113 MB · EmbeddingGemma 2 ONNX",
                        style = Mono.tiny,
                        color = coder.muted,
                    )
                }
                TesseraFacetSwitch(
                    checked = unifiedState.enabled,
                    onCheckedChange = onToggleEnabled,
                    activeColor = TesseraSpatialPalette.NpuFg,
                    contentDescription = "Cihaz-İçi ONNX Modeli",
                )
            }
            Text(
                "Durum: $statusLabel",
                style = Mono.tiny,
                color =
                    if (unifiedState.status == com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.ERROR) {
                        MaterialTheme.colorScheme.error
                    } else {
                        coder.muted
                    },
            )
            if (unifiedState.status == com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.DOWNLOADING) {
                if (unifiedState.totalBytes > 0L) {
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { unifiedState.progress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    androidx.compose.material3.LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                com.suarez.coder.memory.OnDeviceEmbeddingManager.ModelPreset.entries.forEach { preset ->
                    val selected = url.trim() == preset.defaultUrl
                    FilterChip(
                        selected = selected,
                        onClick = { onSelectPreset(preset.defaultUrl) },
                        label = { Text(preset.title, style = Mono.tiny) },
                    )
                }
            }
            OutlinedTextField(
                value = url,
                onValueChange = onUrlChange,
                label = { Text(stringResource(R.string.ui_ozel_onnx_onnx_model_url)) },
                placeholder = {
                    Text(
                        com.suarez.coder.memory.OnDeviceEmbeddingManager.DEFAULT_MINILM_URL,
                        style = Mono.tiny,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                singleLine = true,
                textStyle = Mono.small,
                shape = RoundedCornerShape(12.dp),
                colors =
                    OutlinedTextFieldDefaults.colors(
                        unfocusedBorderColor = coder.border,
                        focusedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                    ),
                modifier = Modifier.fillMaxWidth(),
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (unifiedState.status == com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.DOWNLOADING) {
                    OutlinedButton(onClick = onCancel) {
                        Text(stringResource(R.string.ui_iptal))
                    }
                } else {
                    OutlinedButton(onClick = onDownload) {
                        Text(
                            if (unifiedState.status == com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.READY) {
                                "Yeniden İndir"
                            } else {
                                "İndir"
                            },
                        )
                    }
                    OutlinedButton(onClick = onPickLocalFile) {
                        Text(stringResource(R.string.ui_telefondan_dosya_sec))
                    }
                }
                if (unifiedState.downloadedBytes > 0L ||
                    unifiedState.status == com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.READY
                ) {
                    TextButton(onClick = onDelete) { Text(stringResource(R.string.ui_sil)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmbeddingGemmaVisionTowerCard(
    visionState: com.suarez.coder.memory.OnDeviceEmbeddingManager.VisionTowerState,
    url: String,
    onUrlChange: (String) -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val downloadedMb = visionState.downloadedBytes / (1024f * 1024f)
    val totalMb = visionState.totalBytes / (1024f * 1024f)
    val statusLabel =
        when (visionState.status) {
            com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.NOT_DOWNLOADED -> {
                "İndirilmedi (yokken metin-only akış sorunsuz sürer)"
            }

            com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.DOWNLOADING -> {
                val fileTag =
                    visionState.activeFileLabel
                        .takeIf { it.isNotBlank() }
                        ?.let { " ($it)" }
                        .orEmpty()
                if (visionState.totalBytes > 0L) {
                    String.format(
                        java.util.Locale.US,
                        "%%%d · %.1f MB / %.1f MB%s",
                        visionState.progressPercent,
                        downloadedMb,
                        totalMb,
                        fileTag,
                    )
                } else {
                    String.format(java.util.Locale.US, "İndiriliyor · %.1f MB%s", downloadedMb, fileTag)
                }
            }

            com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.PAUSED -> {
                "İptal edildi"
            }

            com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.READY -> {
                String.format(
                    java.util.Locale.US,
                    "Hazır · %s (%.1f MB)",
                    visionState.fileName.ifBlank { com.suarez.coder.memory.OnDeviceEmbeddingManager.GEMMA2_VISION_FILE_NAME },
                    downloadedMb,
                )
            }

            com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.ERROR -> {
                "Hata: ${visionState.errorMessage ?: "bilinmeyen"}"
            }
        }
    val isDark = LocalIsDark.current
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isDark) SapphirePalette.Interactive else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        "EmbeddingGemma 2 Vision Tower (vision_encoder ONNX)",
                        style = Mono.small,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "Görsel → Compose/UI 768-dim ortak uzay · APK içine gömülmez",
                        style = Mono.tiny,
                        color = coder.muted,
                    )
                }
                TesseraFacetSwitch(
                    checked = visionState.enabled,
                    onCheckedChange = onToggleEnabled,
                    activeColor = TesseraSpatialPalette.NpuFg,
                    contentDescription = "EmbeddingGemma 2 Vision Tower",
                )
            }
            Text(
                "Durum: $statusLabel",
                style = Mono.tiny,
                color =
                    if (visionState.status == com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.ERROR) {
                        MaterialTheme.colorScheme.error
                    } else {
                        coder.muted
                    },
            )
            if (visionState.status == com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.DOWNLOADING) {
                if (visionState.totalBytes > 0L) {
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { visionState.progress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    androidx.compose.material3.LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            OutlinedTextField(
                value = url,
                onValueChange = onUrlChange,
                label = { Text(stringResource(R.string.ui_vision_tower_onnx_url)) },
                singleLine = true,
                textStyle = Mono.small,
                shape = RoundedCornerShape(12.dp),
                colors =
                    OutlinedTextFieldDefaults.colors(
                        unfocusedBorderColor = coder.border,
                        focusedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                    ),
                modifier = Modifier.fillMaxWidth(),
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (visionState.status == com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.DOWNLOADING) {
                    OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.ui_iptal)) }
                } else {
                    OutlinedButton(onClick = onDownload) {
                        Text(
                            if (visionState.status == com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.READY) {
                                "Vision Tower Yeniden İndir"
                            } else {
                                "Vision Tower İndir"
                            },
                        )
                    }
                }
                if (visionState.downloadedBytes > 0L ||
                    visionState.status == com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.READY
                ) {
                    TextButton(onClick = onDelete) { Text(stringResource(R.string.ui_sil)) }
                }
            }
        }
    }
}

@Suppress("unused")
@Composable
private fun Divider() = HorizontalDivider(color = coder.border)

/** Per-provider actions: model picker, model list fetch, connection test; the test result shows below. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ProviderActions(
    provider: Provider,
    fetchingLabel: String,
    countLabel: String,
    onPick: () -> Unit,
    onFetch: suspend () -> Int,
    onStatus: (String) -> Unit,
    onTest: suspend () -> String,
) {
    val scope = rememberCoroutineScope()
    var ping by remember(provider) { mutableStateOf("") }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = onPick,
            modifier = Modifier.testTag("provider_model_picker_${provider.name}"),
        ) { Text(stringResource(R.string.ui_model_sec)) }
        OutlinedButton(onClick = {
            scope.launch {
                onStatus(fetchingLabel)
                onStatus(runCatchingCancellable { "${onFetch()} $countLabel" }.getOrElse { it.message ?: "Hata" })
            }
        }) { Text(stringResource(R.string.ui_modelleri_getir)) }
        OutlinedButton(onClick = {
            scope.launch {
                ping = "Test ediliyor…"
                ping = onTest()
            }
        }) { Text(stringResource(R.string.ui_baglantiyi_test_et)) }
    }
    if (ping.isNotBlank()) Text(ping, style = Mono.tiny, color = coder.muted)
}
