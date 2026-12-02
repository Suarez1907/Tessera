package com.suarez.coder.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Brush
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
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.llm.CredentialPoolManager
import com.suarez.coder.llm.NvidiaNimProvider
import com.suarez.coder.llm.RoleBindingResolver
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraFacetSwitch
import com.suarez.coder.ui.components.TesseraLiveStatusPill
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
    PROVIDERS("Sağlayıcılar & API", Icons.Outlined.Key, "Anahtarlar, NVIDIA NIM, modeller ve bağlantı testi", TesseraTone.SETTINGS),
    ROLE_ROUTING("Rol Bazlı API & Model Yönlendirme", Icons.Outlined.Hub, "Mimar, Uygulayıcı, Ajan, Planlayıcı, Doğrulayıcı ve Evrim kilitleri", TesseraTone.CHAT),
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
    @Suppress("UNUSED_VARIABLE") val settingsVer = vm.settingsVersion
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
                                style = if (page == Page.HOME) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge,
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
                            TesseraLiveStatusPill(
                                vm = vm,
                                telemetry = shaderTelemetry,
                                modifier = Modifier.padding(end = 10.dp),
                            )
                        },
                    )
                }
            },
        ) { pad ->
            AnimatedContent(
                targetState = page,
                transitionSpec = { TesseraMotion.tabTransitionSpec },
                label = "settingsPageTransition",
            ) { currentPage ->
                Column(
                    Modifier
                        .padding(pad)
                        .consumeWindowInsets(pad)
                        .fillMaxSize()
                        .imePadding()
                        .verticalScroll(vScroll)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    when (currentPage) {
                        Page.HOME -> HomePage(vm) { page = it }
                        Page.PROVIDERS -> ProvidersPage(vm)
                        Page.ROLE_ROUTING -> RoleRoutingPage(vm)
                        Page.ARCHITECT -> ArchitectPage(vm) { page = it }
                        Page.CACHE -> CachePage(vm)
                        Page.GITHUB -> GitHubPage(vm)
                        Page.TEMPLATES -> TemplatesPage(vm)
                        Page.EVOLUTION -> EvolutionPage(vm)
                        Page.SKILLS -> SkillsPage(vm)
                        Page.MCP -> McpPage(vm)
                        Page.EXECUTION -> ExecutionPage(vm)
                    }
                    Spacer(Modifier.navigationBarsPadding().height(if (embeddedInDock) 92.dp else 24.dp))
                }
            }
        }
    }
}

// ---- Home ----

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun HomePage(vm: ChatViewModel, open: (Page) -> Unit) {
    val s = vm.settings
    val isDark = LocalIsDark.current
    var theme by remember(s.themeMode) { mutableStateOf(s.themeMode) }
    val isVps = s.executionMode != com.suarez.coder.execution.ExecutionMode.ZERO_VPS_ACTIONS && s.sandboxUrl.isNotBlank()
    val status = listOf(
        "Gemini" to s.geminiKey.isNotBlank(),
        "DeepSeek" to s.deepseekKey.isNotBlank(),
        "OpenRouter" to s.openrouterKey.isNotBlank(),
        "Claude" to s.anthropicKey.isNotBlank(),
        "Qwen" to s.qwenKey.isNotBlank(),
        "NVIDIA" to s.nvidiaNimKey.isNotBlank(),
        "GitHub" to s.githubToken.isNotBlank(),
    )

    TesseraSurfaceCard {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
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
                        Text("Tessera", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            if (s.architectMode) "Mimar · ${shortModel(vm.agent.architectRef().model)}" else "Tek Model · ${shortModel(vm.agent.singleRef().model)}",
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
                        Text(if (isVps) "Sıcak VPS" else "GitHub CI", style = MaterialTheme.typography.labelSmall, color = envColor, fontWeight = FontWeight.SemiBold)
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
    ) { theme = it; s.themeMode = it; vm.refreshSettings() }

    TesseraSurfaceCard {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("AGSL Görsel Motor Kalitesi", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(agslQuality.label, style = SapphireType.numericStyle.copy(fontSize = 11.sp), color = TesseraSpatialPalette.SettingsFg)
            }
            ViewSelector(
                options = listOf(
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
            val pages = listOf(Page.PROVIDERS, Page.ROLE_ROUTING, Page.ARCHITECT, Page.CACHE, Page.GITHUB, Page.TEMPLATES, Page.SKILLS, Page.EVOLUTION, Page.MCP, Page.EXECUTION)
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
                        Text(p.title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium), color = MaterialTheme.colorScheme.onSurface)
                        Text(p.blurb, style = MaterialTheme.typography.bodySmall, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = coder.muted, modifier = Modifier.size(19.dp))
                }
                if (i < pages.lastIndex) HorizontalDivider(color = coder.border, thickness = 0.5.dp, modifier = Modifier.padding(start = 64.dp))
            }
        }
    }
}

@Composable
private fun ViewSelector(options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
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
                        } else Color.Transparent,
                    )
                    .pressScale(targetScale = 0.96f, hapticOnPress = false)
                    .clickable { onSelect(value) }
                    .padding(vertical = 8.dp, horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelMedium.copy(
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

@Composable
private fun ProvidersPage(vm: ChatViewModel) {
    val s = vm.settings
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    var provider by remember(s.provider) { mutableStateOf(s.provider) }
    var gModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var dModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var oModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var aModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var qModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var nModels by remember(s.nvidiaNimCatalog) { mutableStateOf(s.nvidiaNimCatalog) }
    var fetchStatus by remember { mutableStateOf("") }
    var modelVersion by remember { mutableIntStateOf(0) }
    var ping by remember { mutableStateOf("") }
    var geminiPing by remember { mutableStateOf("") }
    var deepseekPing by remember { mutableStateOf("") }
    var openrouterPing by remember { mutableStateOf("") }
    var anthropicPing by remember { mutableStateOf("") }
    var qwenPing by remember { mutableStateOf("") }
    var nimPing by remember { mutableStateOf("") }
    var balances by remember { mutableStateOf<List<com.suarez.coder.cost.ProviderBalanceClient.BalanceInfo>>(emptyList()) }
    var balLoading by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        balLoading = true
        vm.fetchProviderBalances(forceRefresh = false) { balances = it; balLoading = false }
    }

    SapphireBalanceBadgesCard(
        vm = vm,
        balances = balances,
        balLoading = balLoading,
        onRefresh = {
            balLoading = true
            vm.fetchProviderBalances(forceRefresh = true) { balances = it; balLoading = false }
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
                    onClick = { provider = p; s.provider = p; vm.refreshSettings() },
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
        TextSetting("API anahtarı", s.geminiKey, secret = true) { s.geminiKey = it; vm.refreshSettings() }
        TextButton(onClick = { uri.openUri("https://aistudio.google.com/app/apikey") }) { Text("Anahtar al: aistudio.google.com") }
        key(modelVersion) { TextSetting("Model", s.geminiModel, mono = true) { s.geminiModel = it.ifBlank { "gemini-2.5-pro" }; vm.refreshSettings() } }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            ModelFetch(gModels, onPick = { s.geminiModel = it; modelVersion++; vm.refreshSettings() }) {
                scope.launch {
                    fetchStatus = "Gemini modelleri alınıyor…"
                    fetchStatus = runCatching { gModels = vm.fetchModels(Provider.GEMINI); vm.mergeCatalog(Provider.GEMINI, gModels); "${gModels.size} Gemini modeli" }
                        .getOrElse { it.message ?: "Hata" }
                }
            }
            OutlinedButton(onClick = { scope.launch { geminiPing = "Test ediliyor…"; geminiPing = vm.testProviderConnection(Provider.GEMINI) } }) {
                Text("Bağlantıyı test et")
            }
        }
        if (geminiPing.isNotBlank()) Text(geminiPing, style = Mono.tiny, color = coder.muted)
    }

    Group {
        ProviderCardHeader("DeepSeek", s.deepseekKey, "OpenAI uyumlu herhangi bir API de kullanılabilir: adresi değiştirin.")
        TextSetting("API anahtarı", s.deepseekKey, secret = true) { s.deepseekKey = it; vm.refreshSettings() }
        TextButton(onClick = { uri.openUri("https://platform.deepseek.com/api_keys") }) { Text("Anahtar al: platform.deepseek.com") }
        key(modelVersion) { TextSetting("Model", s.deepseekModel, mono = true) { s.deepseekModel = it.ifBlank { "deepseek-chat" }; vm.refreshSettings() } }
        TextSetting("API adresi", s.deepseekBaseUrl, mono = true) { s.deepseekBaseUrl = it.ifBlank { "https://api.deepseek.com" } }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            ModelFetch(dModels, onPick = { s.deepseekModel = it; modelVersion++; vm.refreshSettings() }) {
                scope.launch {
                    fetchStatus = "DeepSeek modelleri alınıyor…"
                    fetchStatus = runCatching { dModels = vm.fetchModels(Provider.DEEPSEEK); vm.mergeCatalog(Provider.DEEPSEEK, dModels); "${dModels.size} DeepSeek modeli" }
                        .getOrElse { it.message ?: "Hata" }
                }
            }
            OutlinedButton(onClick = { scope.launch { deepseekPing = "Test ediliyor…"; deepseekPing = vm.testProviderConnection(Provider.DEEPSEEK) } }) {
                Text("Bağlantıyı test et")
            }
        }
        if (deepseekPing.isNotBlank()) Text(deepseekPing, style = Mono.tiny, color = coder.muted)
    }
    Group {
        ProviderCardHeader("OpenRouter", s.openrouterKey, "Tek anahtarla Claude, GPT, Llama, Qwen ve diğer yüzlerce model. Liste alınınca fiyatlar ve görsel desteği otomatik öğrenilir; " +
            "yalnızca araç çağırabilen modeller listelenir. Maliyet OpenRouter'ın bildirdiği gerçek tutardır; düşünme seviyesi destekleyen modellere gönderilir. " +
            "Geçici hatalar (429, 502, 503…) 3 kez yeniden denenir.")
        TextSetting("API anahtarı", s.openrouterKey, secret = true) { s.openrouterKey = it; vm.refreshSettings() }
        TextButton(onClick = { uri.openUri("https://openrouter.ai/settings/keys") }) { Text("Anahtar al: openrouter.ai") }
        key(modelVersion) {
            TextSetting("Model", s.openrouterModel, mono = true, placeholder = "anthropic/claude-sonnet-4.5") {
                s.openrouterModel = it.ifBlank { "deepseek/deepseek-chat" }; vm.refreshSettings()
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            ModelFetch(oModels, onPick = { s.openrouterModel = it; modelVersion++; vm.refreshSettings() }) {
                scope.launch {
                    fetchStatus = "OpenRouter modelleri alınıyor…"
                    fetchStatus = runCatching { oModels = vm.fetchModels(Provider.OPENROUTER); vm.mergeCatalog(Provider.OPENROUTER, oModels); "${oModels.size} OpenRouter modeli (araç destekli)" }
                        .getOrElse { it.message ?: "Hata" }
                }
            }
            OutlinedButton(onClick = { scope.launch { openrouterPing = "Test ediliyor…"; openrouterPing = vm.testProviderConnection(Provider.OPENROUTER) } }) {
                Text("Bağlantıyı test et")
            }
        }
        if (openrouterPing.isNotBlank()) Text(openrouterPing, style = Mono.tiny, color = coder.muted)
    }
    Group {
        ProviderCardHeader("Claude (Anthropic)", s.anthropicKey, "Doğrudan Anthropic Messages API: prompt caching (ephemeral), genişletilmiş düşünme, görsel okuma ve araç çağrısı. Geçici hatalar (429/529/5xx) otomatik yeniden denenir.")
        TextSetting("API anahtarı", s.anthropicKey, secret = true) { s.anthropicKey = it; vm.refreshSettings() }
        TextButton(onClick = { uri.openUri("https://console.anthropic.com/settings/keys") }) { Text("Anahtar al: console.anthropic.com") }
        key(modelVersion) {
            TextSetting("Model", s.anthropicModel, mono = true, placeholder = "claude-sonnet-4-6") {
                s.anthropicModel = it.ifBlank { "claude-sonnet-4-6" }; vm.refreshSettings()
            }
        }
        TextSetting("API adresi", s.anthropicBaseUrl, mono = true) { s.anthropicBaseUrl = it.ifBlank { "https://api.anthropic.com" } }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            ModelFetch(aModels, onPick = { s.anthropicModel = it; modelVersion++; vm.refreshSettings() }) {
                scope.launch {
                    fetchStatus = "Claude modelleri alınıyor…"
                    fetchStatus = runCatching { aModels = vm.fetchModels(Provider.ANTHROPIC); vm.mergeCatalog(Provider.ANTHROPIC, aModels); "${aModels.size} Claude modeli" }
                        .getOrElse { it.message ?: "Hata" }
                }
            }
            OutlinedButton(onClick = { scope.launch { anthropicPing = "Test ediliyor…"; anthropicPing = vm.testProviderConnection(Provider.ANTHROPIC) } }) {
                Text("Bağlantıyı test et")
            }
        }
        if (anthropicPing.isNotBlank()) Text(anthropicPing, style = Mono.tiny, color = coder.muted)
    }
    Group {
        ProviderCardHeader("Qwen (Alibaba DashScope)", s.qwenKey, "OpenAI uyumlu DashScope API üzerinden doğrudan Qwen3-Coder ve Qwen3 modelleri.")
        TextSetting("API anahtarı", s.qwenKey, secret = true) { s.qwenKey = it; vm.refreshSettings() }
        TextButton(onClick = { uri.openUri("https://dashscope.console.aliyun.com/apiKey") }) { Text("Anahtar al: dashscope.console.aliyun.com") }
        key(modelVersion) {
            TextSetting("Model", s.qwenModel, mono = true, placeholder = "qwen3-coder-plus") {
                s.qwenModel = it.ifBlank { "qwen3-coder-plus" }; vm.refreshSettings()
            }
        }
        TextSetting("API adresi", s.qwenBaseUrl, mono = true) { s.qwenBaseUrl = it.ifBlank { "https://dashscope-intl.aliyuncs.com/compatible-mode/v1" } }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            ModelFetch(qModels, onPick = { s.qwenModel = it; modelVersion++; vm.refreshSettings() }) {
                scope.launch {
                    fetchStatus = "Qwen modelleri alınıyor…"
                    fetchStatus = runCatching { qModels = vm.fetchModels(Provider.QWEN); vm.mergeCatalog(Provider.QWEN, qModels); "${qModels.size} Qwen modeli" }
                        .getOrElse { it.message ?: "Hata" }
                }
            }
            OutlinedButton(onClick = { scope.launch { qwenPing = "Test ediliyor…"; qwenPing = vm.testProviderConnection(Provider.QWEN) } }) {
                Text("Bağlantıyı test et")
            }
        }
        if (qwenPing.isNotBlank()) Text(qwenPing, style = Mono.tiny, color = coder.muted)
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
        ) { s.nvidiaNimKey = it; vm.refreshSettings() }
        if (s.nvidiaNimKey.isNotBlank() && !NvidiaNimProvider.hasValidNvapiKey(s.nvidiaNimKey)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = coder.warn, modifier = Modifier.size(14.dp))
                Text("NVIDIA NIM anahtarları genellikle 'nvapi-' ile başlar.", style = Mono.tiny, color = coder.warn)
            }
        }
        TextButton(onClick = { uri.openUri("https://build.nvidia.com/explore/discover") }) { Text("Anahtar al: build.nvidia.com") }
        key(modelVersion) {
            TextSetting("Model", s.nvidiaNimModel, mono = true, placeholder = NvidiaNimProvider.DEFAULT_MODEL) {
                s.nvidiaNimModel = it.ifBlank { NvidiaNimProvider.DEFAULT_MODEL }; vm.refreshSettings()
            }
        }
        TextSetting("API adresi", s.nvidiaNimBaseUrl, mono = true, placeholder = NvidiaNimProvider.DEFAULT_BASE_URL) {
            s.nvidiaNimBaseUrl = it.ifBlank { NvidiaNimProvider.DEFAULT_BASE_URL }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = {
                scope.launch {
                    fetchStatus = "NVIDIA NIM modelleri alınıyor…"
                    fetchStatus = runCatching {
                        nModels = vm.fetchModels(Provider.NVIDIA_NIM)
                        vm.mergeCatalog(Provider.NVIDIA_NIM, nModels)
                        "${nModels.size} NVIDIA NIM modeli"
                    }.getOrElse { it.message ?: "Hata" }
                }
            }) { Text("Modelleri getir") }
            OutlinedButton(onClick = {
                scope.launch {
                    nimPing = "Test ediliyor…"
                    nimPing = vm.testProviderConnection(Provider.NVIDIA_NIM)
                }
            }) { Text("Bağlantıyı test et") }
        }
        if (nModels.isNotEmpty()) {
            ModelSearchList(nModels) {
                s.nvidiaNimModel = it
                modelVersion++
                vm.refreshSettings()
            }
        }
        if (nimPing.isNotBlank()) Text(nimPing, style = Mono.tiny, color = coder.muted)
    }
    if (fetchStatus.isNotBlank()) Text(fetchStatus, style = Mono.tiny, color = coder.muted)

    Group {
        Title("Bağlantı", "Tekil, Mimar, Uygulayıcı ve atanmış rol modellerine küçük bir istek gönderir; süreyi veya hatayı gösterir.")
        OutlinedButton(onClick = { scope.launch { ping = "Test ediliyor…"; ping = vm.testConnections() } }) { Text("Tüm bağlantıları test et") }
        if (ping.isNotBlank()) Text(ping, style = Mono.small)
    }
}

@Composable
private fun ProviderCardHeader(title: String, rawKeys: String, info: String? = null) {
    val keys = CredentialPoolManager.parseKeys(rawKeys)
    val ok = keys.isNotEmpty()
    val dotColor = if (ok) TesseraSpatialPalette.SuccessEmerald else coder.muted.copy(alpha = 0.45f)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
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

@Composable
private fun ModelSearchList(models: List<String>, onPick: (String) -> Unit) {
    var q by remember(models) { mutableStateOf("") }
    if (models.size > 5) {
        OutlinedTextField(
            value = q,
            onValueChange = { q = it },
            singleLine = true,
            placeholder = { Text("Model ara (ör. nemotron, qwen, llama)") },
            textStyle = Mono.small,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    val shown = models.filter { q.isBlank() || it.contains(q.trim(), ignoreCase = true) }.take(40)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        shown.forEach { m -> AssistChip(onClick = { onPick(m) }, label = { Text(m, style = Mono.tiny) }) }
    }
}

@Composable
private fun ModelFetch(models: List<String>, onPick: (String) -> Unit, onFetch: () -> Unit) {
    OutlinedButton(onClick = onFetch) { Text("Modelleri getir") }
    if (models.isNotEmpty()) {
        ModelSearchList(models, onPick)
    }
}

// ---- 1b. Rol Bazlı API & Model Yönlendirme ----

@Composable
private fun RoleRoutingPage(vm: ChatViewModel) {
    val s = vm.settings
    val matrix = remember(s.roleRoutingMatrixJson, vm.settingsVersion) { s.roleRoutingMatrix }

    Group {
        Title(
            "Rol Bazlı API & Model Yönlendirme",
            "Her rol kendi API anahtarı, Base URL'si ve istemcisi üzerinden eşzamanlı konuşabilir (ör. Mimar Gemini, Uygulayıcı Qwen, Ajan NVIDIA NIM). Kilitli (locked = true) roller ConfidenceGatedRouter, SelfManager, SelfHealingLadder, EvolutionEngine ve CrossModelDiffVerifier tarafından ASLA ezilemez.",
        )
        Text(
            "Aynı görev içinde roller bağımsız uç noktalara yönlendirilir. Kilit anahtarı açıkken otomatik yönlendiriciler o rolün sağlayıcısını veya modelini değiştiremez.",
            style = MaterialTheme.typography.bodySmall,
            color = coder.muted,
        )
    }

    AgentRole.entries.forEach { role ->
        val resolved = remember(role, matrix, vm.settingsVersion) {
            RoleBindingResolver.resolve(s, role)
        }
        val explicitBinding = remember(role, matrix) {
            matrix.bindingFor(role) ?: RoleEndpointBinding(
                provider = resolved.ref.provider,
                modelId = resolved.ref.model,
                effortOverride = resolved.effortOverride,
                locked = resolved.locked,
            )
        }
        RoleBindingRowCard(
            role = role,
            initial = explicitBinding,
            hasExplicit = matrix.bindingFor(role) != null,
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
}

@Composable
private fun RoleBindingRowCard(
    role: AgentRole,
    initial: RoleEndpointBinding,
    hasExplicit: Boolean,
    vm: ChatViewModel,
    onUpdate: (RoleEndpointBinding) -> Unit,
    onReset: () -> Unit,
) {
    val s = vm.settings
    var selectedProvider by remember(role, initial.provider, initial.modelId, initial.locked) { mutableStateOf(initial.provider) }
    var modelId by remember(role, initial.provider, initial.modelId, initial.locked) { mutableStateOf(initial.modelId) }
    var effort by remember(role, initial.effortOverride) { mutableStateOf(initial.effortOverride ?: "auto") }
    var locked by remember(role, initial.locked) { mutableStateOf(initial.locked) }
    var modelQuery by remember(role, selectedProvider) { mutableStateOf("") }

    val availableModels = remember(selectedProvider, vm.settingsVersion) {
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

    Group {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val tone = roleTone(role)
            TesseraDuotoneIcon(
                icon = roleIcon(role),
                tone = tone,
            )
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(
                        if (locked) Icons.Outlined.Lock else Icons.Outlined.LockOpen,
                        contentDescription = null,
                        tint = if (locked) tone.fg else coder.muted,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(role.label, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = (if (locked) tone.fg else coder.muted).copy(alpha = 0.14f),
                    ) {
                        Text(
                            if (locked) "Kilitli" else "Esnek",
                            style = Mono.micro,
                            color = if (locked) tone.fg else coder.muted,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                Text(role.description, style = MaterialTheme.typography.bodySmall, color = coder.muted)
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
        }

        // Provider picker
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

        // Model input & searchable quick-pick chips
        TextSetting(
            label = "Model (${selectedProvider.label})",
            initial = modelId,
            mono = true,
            placeholder = s.modelFor(selectedProvider),
        ) { savedModel ->
            modelId = savedModel
            commit(nextModel = savedModel)
        }

        if (availableModels.size > 6) {
            OutlinedTextField(
                value = modelQuery,
                onValueChange = { modelQuery = it },
                singleLine = true,
                placeholder = { Text("Katalogda model ara…") },
                textStyle = Mono.tiny,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        val filteredModels = availableModels.filter { modelQuery.isBlank() || it.contains(modelQuery.trim(), ignoreCase = true) }.take(20)
        if (filteredModels.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                filteredModels.forEach { candidate ->
                    FilterChip(
                        selected = modelId == candidate,
                        onClick = {
                            modelId = candidate
                            commit(nextModel = candidate)
                        },
                        label = { Text(candidate, style = Mono.micro) },
                    )
                }
            }
        }

        // Effort override & reset
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Efor:", style = Mono.tiny, color = coder.muted)
            listOf("auto" to "Oto", "minimal" to "minimal", "low" to "low", "medium" to "medium", "high" to "high").forEach { (valKey, label) ->
                FilterChip(
                    selected = effort == valKey,
                    onClick = {
                        effort = valKey
                        commit(nextEffort = valKey)
                    },
                    label = { Text(label, style = Mono.micro) },
                )
            }
            if (hasExplicit) {
                TextButton(
                    onClick = onReset,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text("Varsayılana Sıfırla", style = Mono.micro, color = coder.muted)
                }
            }
        }
    }
}

private fun roleIcon(role: AgentRole): androidx.compose.ui.graphics.vector.ImageVector = when (role) {
    AgentRole.ARCHITECT -> Icons.Outlined.Hub
    AgentRole.IMPLEMENTER -> Icons.Outlined.Terminal
    AgentRole.AGENT -> Icons.Outlined.Memory
    AgentRole.PLANNER -> Icons.Outlined.Layers
    AgentRole.VERIFIER -> Icons.Outlined.Tune
    AgentRole.EVOLUTION -> Icons.Outlined.Star
}

// ---- 2. Architect & routing ----

@Composable
private fun ArchitectPage(vm: ChatViewModel, openPage: (Page) -> Unit = {}) {
    val s = vm.settings
    val levels = listOf("minimal", "low", "medium", "high").map { it to it }

    Group {
        Title("Rol Bazlı API & Model Yönlendirme", "Mimar, Uygulayıcı, Ajan, Planlayıcı, Doğrulayıcı ve Evrim için bağımsız sağlayıcı ve sert kilitler.")
        val lockedSummary = AgentRole.entries.filter { s.isRoleLocked(it) }.joinToString(" · ") { r ->
            val resolved = RoleBindingResolver.resolve(s, r)
            "${r.label}: ${resolved.ref.provider.label}"
        }
        Text(
            if (lockedSummary.isBlank()) "Kilitli rol yok" else "Kilitli: $lockedSummary",
            style = Mono.tiny,
            color = TesseraSpatialPalette.PrimaryBlue,
        )
        OutlinedButton(onClick = { openPage(Page.ROLE_ROUTING) }) {
            Text("Rol Yönlendirme Matrisini Aç")
        }
    }

    Group {
        Title("Ücretsiz Mod", "Tüm model seçimleri ve otomatik yükseltmeler yalnızca ücretsiz (:free veya \$0) modellerle sınırlanır.")
        var freeOnly by remember(s.freeOnlyMode) { mutableStateOf(s.freeOnlyMode) }
        SwitchSetting(
            "Yalnızca Ücretsiz Modeller (Free-Only)",
            "Ücretli modele otomatik yükseltme yapılmaz; kapatınca kilitli Mimar korunur",
            freeOnly,
        ) { freeOnly = it; s.freeOnlyMode = it; vm.refreshSettings() }
    }

    Group {
        Title("Düşünme seviyesi", "Düşünme tokenları çıktı fiyatından ödenir. 'minimal' yalnızca bazı Flash modellerinde vardır; diğerlerinde 'low' kullanılır. Tek model ajanın seviyesi sohbet ekranındaki kontrol çubuğundan seçilir.")
        var arch by remember(s.thinkingArchitect) { mutableStateOf(s.thinkingArchitect) }
        var editor by remember(s.thinkingEditor) { mutableStateOf(s.thinkingEditor) }
        Label("Mimar", coder.architect)
        Segmented(levels, arch) { arch = it; s.thinkingArchitect = it }
        Label("Uygulayıcı", coder.editor)
        Segmented(levels, editor) { editor = it; s.thinkingEditor = it }
    }

    Group {
        Title("Çıktı sınırları (token)", "Gemini'de düşünme tokenları da dahildir. Kesilen yanıt bir kez iki katıyla yeniden denenir. En fazla 1.048.576; Gemini 4'te uzun yanıtlar parça parça (devam ettirme ile) alınır. Uzun yanıtlar pahalıdır (Carbon'da 100k çıktı ≈ \$1).")
        var adaptive by remember(s.adaptiveBudget) { mutableStateOf(s.adaptiveBudget) }
        SwitchSetting(
            "Uyarlanabilir çıktı bütçesi",
            "Gerçek yanıtlardan öğrenilen tavan; kod rollerinde en az 8192 token",
            adaptive,
        ) { adaptive = it; s.adaptiveBudget = it; vm.refreshSettings() }
        NumberSetting("Mimar", s.maxOutArchitect) { s.maxOutArchitect = it }
        NumberSetting("Uygulayıcı", s.maxOutEditor) { s.maxOutEditor = it }
        NumberSetting("Tek model ajan", s.maxOutAgent) { s.maxOutAgent = it }
    }

    Group {
        Title("Mimar")
        SwitchSetting("Tek seferde planla", "Önce araçsız tek çağrı", s.architectSingleShot,
            "Mimar önce yalnızca harita ve bağlamla tek çağrıda plan yapar; bilgi yetmezse istediği dosyalar okunup araçlı adımlara geçilir.") { s.architectSingleShot = it }
        SwitchSetting("Repo Haritası", "Ham kod yerine imzalar", s.repoMapForArchitect,
            "Mimar'a dosya yolları, sınıflar ve fonksiyon imzalarından oluşan hafif bir harita gönderilir; en fazla 3 dosya okur.") { s.repoMapForArchitect = it }
        SwitchSetting("Sadece Diff", "Açıklamasız, kısa yanıtlar", s.terseMode,
            "Selamlama, açıklama ve özet yazılmaz; kod yalnızca SEARCH/REPLACE bloklarıyla değişir.") { s.terseMode = it }
        SwitchSetting("Proje notları", ".coder/NOTES.md", s.projectNotes,
            "Repodaki kalıcı proje notları sabit bağlama eklenir; ajan önemli değişikliklerde aynı commit'te günceller.") { s.projectNotes = it }
        SwitchSetting("Karmaşık görevlerde kodlama öncesi Spec onayı", "3+ dosya veya kontratlı DAG", s.specApproval,
            "Küçük işler bölünmez. Açıkken kilitli Mimar bir spec kartı üretir; onaydan sonra yürütme başlar. Mimar modeli değişmez.") { s.specApproval = it }
        SwitchSetting("Ekonomi modu (Flex)", "%50 ucuz, dakikalar sürebilir", s.economyMode,
            "Gemini istekleri Flex kademesinden gider: yarı fiyat, ama yanıtlar 1-15 dakika sürebilir ve kapasite dolabilir. Kapasite dolarsa standart fiyata geçmeden önce sorulur.") { s.economyMode = it; vm.refreshSettings() }
        TextSetting("Orta zorlukta Mimar modeli", s.architectModelMedium, mono = true, placeholder = "gemini/gemini-3.8-flash",
            info = "Decision 1 işin zorluğunu 0-3 arası puanlar; 1.5'in altındaysa bu model ve düşük düşünme kullanılır. Boş = kapalı.") { s.architectModelMedium = it }
        TextSetting("Yükseltme modeli", s.escalationModel, mono = true, placeholder = "boş = otomatik, none = kapalı",
            info = "Uygulayıcı iki kez başarısız olursa Mimar'dan önce denenen ara model (sağlayıcı/model).") { s.escalationModel = it }
    }

    Group {
        Title("Otonom Botlar", "Farklı repolardaki botlar birbirini beklemeden paralel çalışır; aynı repo+dal hedefleyenler sıraya girer. Normal sohbet bundan etkilenmez.")
        NumberSetting("Paralel bot yuvası (1-8)", s.maxConcurrentBots,
            info = "Aynı anda kaç bot görevi çalışır. Ücretsiz (:free) modeller 3,2 sn arayla ortak hız freniyle istenir.") { s.maxConcurrentBots = it }
    }

    Group {
        Title("Faz 7–9 canlı bağlantılar", "Hepsi modele ek çağrı yapmadan ya da yalnızca normal turda çalışır. Kapalıyken ilgili kapı/harfiyat devre dışı kalır; Mimar modeli ve sabit sistem öneki değişmez.")
        SwitchSetting("Değişmez kapısı", ".coder/invariants.json commit öncesi ($0)", s.architecturalImmunityEnabled,
            "Kanıt taşıyan yama kapısı: commit'ten önce tüm değişmezler doğrulanır, biri kırılırsa commit durur ve sohbete monokrom bir uyarı düşer.") { s.architecturalImmunityEnabled = it }
        SwitchSetting("Kademe 0 onarım kancası", "$0 mekanik onarım tarifi", s.tier0RepairHook,
            "Kırmızı CI'da derleyici hataları mekanikse (eksik import, @OptIn, val→var, çift import) model çağrısı yapmadan deterministik tarif eklenir.") { s.tier0RepairHook = it }
        SwitchSetting("Çıktı diyeti", "Sıkı max_tokens + düşünme tavanı", s.outputDietEnabled,
            "Zorluğa göre düşünme bütçesi ve hedef satır sayısına göre sıkı çıktı tavanı; yalnızca kesilmede bir kez 2x genişler.") { s.outputDietEnabled = it }
        SwitchSetting("Spekülatif ön-getirme", "İlk turdan önce bağlam hazır", s.speculativePrefetchEnabled,
            "Kullanıcı yazarken repo haritası ve sık dosyalar önceden hazırlanır; ilk yanıt gecikmesi kısalır.") { s.speculativePrefetchEnabled = it }
        SwitchSetting("Sıfır maliyet şelalesi", "Ücretsiz kota → ucuz → ücretli", s.zeroCostWaterfallEnabled,
            "İstek önce ücretsiz kota ve yerel Tier-0'a, sonra ucuz modele, en son ücretli modele gider.") { s.zeroCostWaterfallEnabled = it }
    }

    Group {
        Title("Orkestratör", "Yalnızca Mimar'a giden (çok dosyalı) işlerde kullanılır. Kapalı: normal akış, ek çağrı yok. " +
            "Hafif Sıralı: plan → alt görevler sırayla, her biri ayrı commit. Tam: plan → dosyaları çakışmayan işçiler paralel → " +
            "İnceleyici → tek commit. Sohbet ekranındaki kontrol panelinden görev başına değiştirilebilir.")
        var orch by remember(s.orchestratorMode) { mutableStateOf(s.orchestratorMode) }
        Segmented(com.suarez.coder.orchestrator.OrchestratorMode.entries.map { it.name to it.label }, orch) {
            orch = it; s.orchestratorMode = it; vm.refreshSettings()
        }
        NumberSetting("Tam mod: en fazla paralel işçi (1-3)", s.orchMaxParallel,
            info = "Mobil ağ ve hız sınırları için 2 önerilir.") { s.orchMaxParallel = it }
        NumberSetting("Tam mod: en fazla inceleme turu", s.orchMaxReviewRounds,
            info = "İnceleyici'nin açabileceği düzeltme turu; sınırda durup size sorar.") { s.orchMaxReviewRounds = it }
        SwitchSetting("Başarısız alt görevi otomatik dene", "Devam Et beklemeden toparla", s.autoRetryFailedSubtask,
            "Ön-kontrol veya derleme hatası alan alt görev önce uygulayıcıyla, yine düşerse kilitli Mimara danışılarak otomatik yeniden denenir.") { s.autoRetryFailedSubtask = it }
        NumberSetting("Alt görev otomatik deneme (0-5)", s.maxSubtaskAutoRetries,
            info = "1. deneme uygulayıcıya hata çıktısıyla, 2.+ deneme kilitli Mimara danışılarak yapılır; yalnızca sınırda veya bütçe tavanında durur.") { s.maxSubtaskAutoRetries = it }
    }

    Group {
        Title("Model önayarları (22 parametre)", "Claude, GPT, Gemini, DeepSeek, Qwen, Grok, Llama, Mistral, Kimi, GLM ve MiniMax için sıcaklık, düşünme modu, JSON şeması, önbellek ve watchdog sınırlarını otomatik ayarlar.")
        var presetsOn by remember(s.modelPresetsEnabled) { mutableStateOf(s.modelPresetsEnabled) }
        var overrideVer by remember { mutableIntStateOf(0) }
        SwitchSetting("Otomatik model önayarları", "${com.suarez.coder.llm.ModelPresetRegistry.PRESETS.size} yerleşik profil", presetsOn) {
            presetsOn = it; s.modelPresetsEnabled = it; vm.refreshSettings()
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
                info = "Model kimliğine göre 22 parametreden herhangi birini ezebilirsiniz (ör. editorTemperature, watchdogProseLimit, defaultEditorThinking).",
            ) {
                s.modelPresetOverrides = it
                overrideVer++
                vm.refreshSettings()
            }
        }
        if (s.modelPresetOverrides.trim() != "{}" && s.modelPresetOverrides.isNotBlank()) {
            OutlinedButton(onClick = { s.modelPresetOverrides = "{}"; overrideVer++; vm.refreshSettings() }) {
                Text("Özel önayarları sıfırla")
            }
        }
    }

    Group {
        Title("Yönlendirme", "Akıllı Yönlendirme açıkken sıra: yerel kural ($0) → Decision 1 → ucuz model → manuel ayar.")
        SwitchSetting("Akıllı Yönlendirme", "Görevi otomatik sınıflandır", s.smartRouting) { s.smartRouting = it; vm.refreshSettings() }
        SwitchSetting("Decision 1 kullan", "Sınıflandırma + dosya seçimi + zorluk", s.useDecision1,
            "Kapalıysa yalnızca yerel kural ve ucuz model kullanılır.") { s.useDecision1 = it }
        var dp by remember(s.decisionProvider) { mutableStateOf(s.decisionProvider) }
        Label("Karar sağlayıcısı", coder.muted)
        Segmented(listOf("gemini" to "Google", "openrouter" to "OpenRouter", "auto" to "Yedekli"), dp) { dp = it; s.decisionProvider = it }
        Text(when (dp) {
            "gemini" -> "Yalnızca Gemini Decisions (Gemini anahtarı gerekir)."
            "openrouter" -> "Yalnızca OpenRouter Decisions, ör. Jev (OpenRouter anahtarı gerekir)."
            else -> "Önce Gemini; kota, hata veya zaman aşımında hemen OpenRouter. İkisi de olmazsa ucuz model ve yerel kurallar."
        }, style = MaterialTheme.typography.bodySmall, color = coder.muted)
        TextSetting("Gemini karar modeli", s.decisionModel, mono = true) { s.decisionModel = it.ifBlank { "gemini-decision-1" } }
        TextSetting("OpenRouter karar modeli", s.openrouterDecisionModel, mono = true, placeholder = "typesafe/jev-1.14",
            info = "Decisions API'deki karar modelleri (ör. typesafe/jev-1.14 veya ~typesafe/jev-latest). Sohbet modeli değildir; kod yazmaz.") {
            s.openrouterDecisionModel = it.ifBlank { "typesafe/jev-1.14" }
        }
        TextSetting("Karar zaman aşımı (sn)", (s.decisionTimeoutMs / 1000.0).toString(), keyboard = KeyboardType.Decimal) {
            s.decisionTimeoutMs = ((it.replace(',', '.').toDoubleOrNull() ?: 2.0) * 1000).toLong()
        }
        TextSetting("Ucuz sınıflandırma modeli", s.routerModel, mono = true, placeholder = "boş = otomatik",
            info = "Yerel kural emin olamazsa ve Decision 1 kullanılamazsa tek kelimelik sınıflandırma yapan model (sağlayıcı/model).") { s.routerModel = it }
        TextSetting("Hakem modeli (taslak kurallar)", s.draftJudgeModel, mono = true, placeholder = "boş = mevcut model",
            info = "Taslak (DRAFT) kural ve antikorları değerlendirir. Boşsa aktif model kullanılır; Mimar modelini değiştirmez.") { s.draftJudgeModel = it }
    }
}

// ---- 3. Cache & context ----

@Composable
private fun CachePage(vm: ChatViewModel) {
    val s = vm.settings
    val scope = rememberCoroutineScope()
    var cacheMsg by remember { mutableStateOf(vm.agent.cacheStatus) }

    Group {
        Title("Context Caching", "Otomatik (implicit) önbellek her zaman çalışır. Bu ayarlar açık (explicit) önbelleği yönetir; Gemini 4 modelleri yalnızca otomatik önbellek destekler.")
        SwitchSetting("Açık önbellek", "Sabit bağlam büyükse önbelleğe al", s.cacheEnabled) { s.cacheEnabled = it }
        SwitchSetting("Ölçüme göre kullan", "Otomatik önbellek tutuyorsa kapalı", s.explicitCacheAuto,
            "Otomatik önbelleğin isabet oranı ölçülür; iyi tutuyorsa açık önbellek (ve saatlik depolama ücreti) kullanılmaz.") { s.explicitCacheAuto = it }
        NumberSetting("Önbellek süresi (dakika)", s.cacheTtlMinutes) { s.cacheTtlMinutes = it }
        NumberSetting("En az sabit bağlam (token)", s.cacheMinTokens,
            info = "Açık önbellek yalnızca sistem talimatı + araçlar + sabit bağlam bu boyutu aşarsa oluşturulur.") { s.cacheMinTokens = it }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { scope.launch { cacheMsg = runCatching { vm.agent.clearCache() }.getOrElse { it.message ?: "Hata" } } }) {
                Text("Önbelleği Temizle")
            }
        }
        Text(cacheMsg, style = Mono.tiny, color = coder.muted)
    }

    Group {
        Title("Geçmiş", "Geçmiş eşiğe kadar yalnızca büyür (önbellek tutar); aşınca eski kısım bir kerede kısaltılır ve gerekirse özetlenir.")
        NumberSetting("Toplu sıkıştırma eşiği (karakter)", s.compactTailChars) { s.compactTailChars = it }
        NumberSetting("Tam gönderilecek son tur", s.keepTurns) { s.keepTurns = it }
    }
}

// ---- 4. GitHub & budget ----

@Composable
private fun GitHubPage(vm: ChatViewModel) {
    val s = vm.settings
    val uri = LocalUriHandler.current

    Group {
        Title("GitHub", "Klasik token için 'repo' ve 'workflow' izinleri; ince ayarlı token için Contents, Pull requests ve Actions: Read and write.")
        TextSetting("Token", s.githubToken, secret = true) { s.githubToken = it }
        TextButton(onClick = { uri.openUri("https://github.com/settings/tokens/new?scopes=repo,workflow&description=Coder%20Android") }) {
            Text("Token oluştur: github.com")
        }
        TextSetting("Varsayılan repo", s.defaultRepo, mono = true, placeholder = "sahip/isim") { s.defaultRepo = it; vm.refreshSettings() }
        TextSetting("Varsayılan branch", s.defaultBranch, mono = true, placeholder = "main") { s.defaultBranch = it; vm.refreshSettings() }
        Text("Repo, branch ve özel talimatlar etkin proje profiline kaydedilir. Profiller arasında üst çubuktaki repo rozetine dokunarak geçiş yapılır.",
            style = MaterialTheme.typography.bodySmall, color = coder.muted)
    }

    Group {
        Title("Ajan")
        SwitchSetting("Değişiklikleri otomatik onayla", "Commit, PR, merge için sorma", s.autoApprove) { s.autoApprove = it }
        NumberSetting("Bir istekte en fazla adım", s.maxSteps) { s.maxSteps = it }
        NumberSetting("İstek zaman aşımı (sn)", s.requestTimeoutSec,
            info = "Akış sırasında bu süre boyunca hiç veri gelmezse istek takıldı sayılır (Flex hariç).") { s.requestTimeoutSec = it }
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
        SwitchSetting("Token önizlemesi", "Gönderim öncesi tahmini maliyet", s.tokenPreview,
            "Gemini'nin ücretsiz countTokens ucuyla hesaplanır.") { s.tokenPreview = it }
        SwitchSetting("Canlı akış devre kesicisi", "Tekrar, düzyazı ve tam dosya yazımını keser", s.streamWatchdog,
            "Yanıt raydan çıkarsa akış durur, tüketilen token kaydedilir ve en fazla bir kez yeniden denenir. Kilitli mimar modeli değişmez.") {
            s.streamWatchdog = it
        }
        SwitchSetting("Arka plan Flex/Ekonomik katman arbitrajı", "Acil olmayan işlerde indirimli uç", s.flexArbitrage,
            "Evolution, beceri sentezi ve repo sentinel arka plan işleri destekleyen sağlayıcıda Flex veya ekonomik yönlendirme kullanır. Destek yoksa standart uç noktaya düşer.") {
            s.flexArbitrage = it
        }
        SwitchSetting("Turn-0 bağlam paketi", "İlk yazma turundan önce ilgili semboller", s.turn0Pack,
            "Paket sabit sistem talimatına yazılmaz; yalnızca ilk görev mesajına eklenir.") { s.turn0Pack = it }
        NumberSetting("Turn-0 karakter tavanı", s.turn0CharCap,
            "Varsayılan 14000. Sıra: hedef semboller, çağrı noktaları, test, kurallar.") { s.turn0CharCap = it }
        TextSetting("Fiyat düzeltmeleri", s.priceOverrides, singleLine = false, mono = true, placeholder = "gemini-2.5-pro = 1.25, 10, 0.125, 4.5",
            info = "Satır başına: model = giriş, çıkış, önbellekli giriş, saatlik depolama (1M token başına USD). Boşsa yerleşik tablo kullanılır; tabloda olmayan modeller maliyet özetinde * ile işaretlenir.") { s.priceOverrides = it }
    }
}

// ---- 5. Slash templates ----

@Composable
private fun TemplatesPage(vm: ChatViewModel) {
    val s = vm.settings
    var list by remember { mutableStateOf(s.promptTemplates) }
    var version by remember { mutableIntStateOf(0) }
    fun save(new: List<Pair<String, String>>) { list = new; s.promptTemplates = new }

    Text("Sohbette mesaj kutusuna / yazınca bu şablonlar listelenir; seçilen metin kutuya yerleşir.",
        style = MaterialTheme.typography.bodySmall, color = coder.muted)
    list.forEachIndexed { i, (name, text) ->
        key(version, i) {
            Group {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("/", style = Mono.body, color = coder.architect)
                    Spacer(Modifier.width(4.dp))
                    Column(Modifier.weight(1f)) {
                        TextSetting("Ad", name, mono = true) { v ->
                            val clean = v.trim().removePrefix("/").replace(Regex("\\s+"), "-")
                            save(list.toMutableList().also { it[i] = clean to it[i].second })
                        }
                    }
                    TextButton(onClick = { save(list.filterIndexed { j, _ -> j != i }); version++ }) { Text("Sil", color = coder.warn) }
                }
                TextSetting("Metin", text, singleLine = false) { v -> save(list.toMutableList().also { it[i] = it[i].first to v }) }
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { save(list + ("yeni${list.size + 1}" to "")); version++ }) { Text("+ Şablon ekle") }
        TextButton(onClick = { save(com.suarez.coder.data.Settings.DEFAULT_TEMPLATES); version++ }) { Text("Varsayılanlara dön") }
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
private fun Title(text: String, info: String? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f, fill = false))
        if (info != null) InfoButton(text, info)
    }
}

@Composable
private fun Label(text: String, color: androidx.compose.ui.graphics.Color) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = color)
}

@Composable
private fun InfoButton(title: String, info: String) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }, modifier = Modifier.size(32.dp)) {
        Icon(Icons.Outlined.Info, "Bilgi", tint = coder.muted, modifier = Modifier.size(18.dp))
    }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(title) },
            text = { Text(info, style = MaterialTheme.typography.bodyMedium) },
            confirmButton = { TextButton(onClick = { open = false }) { Text("Tamam") } },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Segmented(options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { i, (value, label) ->
            SegmentedButton(
                selected = value == selected,
                onClick = { onSelect(value) },
                shape = SegmentedButtonDefaults.itemShape(i, options.size),
                colors = SegmentedButtonDefaults.colors(
                    activeContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    activeContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    inactiveContainerColor = MaterialTheme.colorScheme.surface,
                    activeBorderColor = coder.border, inactiveBorderColor = coder.border,
                ),
                icon = {},
            ) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium) }
        }
    }
}

/** Saved immediately on toggle. */
@Composable
private fun SwitchSetting(title: String, subtitle: String, initial: Boolean, info: String? = null, onChange: (Boolean) -> Unit) {
    var value by remember(initial) { mutableStateOf(initial) }
    Row(
        Modifier.fillMaxWidth().clickable { value = !value; onChange(value) },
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
            onCheckedChange = { value = it; onChange(it) },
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
        trailingIcon = when {
            secret -> { { TextButton(onClick = { show = !show }) { Text(if (show) "Gizle" else "Göster") } } }
            info != null -> { { InfoButton(label, info) } }
            else -> null
        },
        supportingText = if (justSaved) { { Text("✓ Kaydedildi", color = coder.cacheGood, style = MaterialTheme.typography.labelSmall) } } else null,
        shape = RoundedCornerShape(12.dp),
        colors = OutlinedTextFieldDefaults.colors(
            unfocusedBorderColor = coder.border,
            focusedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun NumberSetting(label: String, initial: Int, info: String? = null, onSave: (Int) -> Unit) {
    TextSetting(label, initial.toString(), mono = true, keyboard = KeyboardType.Number, info = info) { v ->
        v.filter(Char::isDigit).toIntOrNull()?.let(onSave)
    }
}

@Composable
private fun McpPage(vm: ChatViewModel) {
    val s = vm.settings
    var version by remember { mutableIntStateOf(0) }
    val servers = remember(version, s.mcpServers) { com.suarez.coder.mcp.McpRegistry.serversFromJson(s.mcpServers) }
    Group {
        Title("Context7", "Anahtar isteğe bağlıdır. Boşsa belge araması anahtarsız devam eder.")
        TextSetting("Context7 API anahtarı", s.context7Key, secret = true) { s.context7Key = it }
        TextSetting("llms.txt veya belge adresi", s.docsLlmsUrl, mono = true, placeholder = "https://...") { s.docsLlmsUrl = it }
        OutlinedButton(onClick = { vm.clearDocsCache() }) { Text("Belge önbelleğini temizle") }
    }
    Group {
        Title("MCP sunucuları", "Salt okunur sunucular doğrudan çalışır. Yazma etkili araçlar onay ister. Özet alfabetik sıradadır ve sabit önekin dışındadır.")
        var name by remember { mutableStateOf("") }
        var url by remember { mutableStateOf("") }
        var auth by remember { mutableStateOf("") }
        var readOnly by remember { mutableStateOf(true) }
        OutlinedTextField(name, { name = it }, label = { Text("Ad") }, singleLine = true, textStyle = Mono.body, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(url, { url = it }, label = { Text("Uç nokta") }, singleLine = true, textStyle = Mono.body, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(auth, { auth = it }, label = { Text("Yetki başlığı") }, singleLine = true, textStyle = Mono.body, modifier = Modifier.fillMaxWidth())
        SwitchSetting("Salt okunur", "Yazma araçları çalışmaz", readOnly) { readOnly = it }
        OutlinedButton(onClick = {
            if (name.isBlank() || url.isBlank()) return@OutlinedButton
            val next = servers.filterNot { it.name.equals(name.trim(), true) } +
                com.suarez.coder.mcp.McpServerConfig(name.trim(), url.trim(), auth.trim().ifBlank { null }, true, readOnly)
            s.mcpServers = com.suarez.coder.mcp.McpRegistry.serversToJson(next)
            name = ""; url = ""; auth = ""
            version++
            vm.refreshSettings()
        }) { Text("Sunucu ekle") }
        servers.forEach { server ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(server.name, style = Mono.small)
                    Text(server.endpointUrl + if (server.readOnly) " · salt okunur" else " · onaylı yazma", style = Mono.tiny, color = coder.muted, maxLines = 1)
                }
                TextButton(onClick = {
                    s.mcpServers = com.suarez.coder.mcp.McpRegistry.serversToJson(servers.filterNot { it.name == server.name })
                    version++
                }) { Text("Sil") }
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
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { s.tier0ModelPath = uri.toString(); vm.refreshSettings() }
    }
    val pickEmbeddingModel = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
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
            com.suarez.coder.execution.ExecutionMode.entries.map { it.name to it.badgeLabel },
            execMode.name,
        ) { picked ->
            vm.setExecutionMode(com.suarez.coder.execution.ExecutionMode.fromIdOrName(picked))
        }
        Text(execMode.description, style = Mono.tiny, color = coder.muted)
        if (!vm.executionModeNotice.isNullOrBlank()) {
            Text(vm.executionModeNotice.orEmpty(), style = Mono.tiny, color = TesseraSpatialPalette.WarningAmber)
        }
        TextSetting("Sandbox adresi", s.sandboxUrl, mono = true, placeholder = "https://34.x.y.z.sslip.io") { s.sandboxUrl = it }
        TextSetting("Uyandırma URL'si (Cloud Run)", s.sandboxWakeUrl, mono = true, placeholder = "https://coder-wake-....run.app") { s.sandboxWakeUrl = it }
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
            }) { Text("Test & Telemetri") }
            OutlinedButton(onClick = {
                ping = "Repo ısıtılıyor…"
                vm.warmSandboxRepo { ping = it }
            }) { Text("Repoyu Isıt") }
            OutlinedButton(onClick = { vm.refreshWebhookEvents { ping = it } }) { Text("Webhook Olayları") }
            OutlinedButton(onClick = {
                ping = "Otonom teşhis başlatılıyor…"
                vm.triggerAutofixNow { ping = it }
            }) { Text("Otonom Teşhis") }
            OutlinedButton(onClick = {
                ping = "Araştırma skilleri senkronize ediliyor…"
                vm.syncResearchSkills { ping = it }
            }) { Text("Araştırma Skillerini Güncelle") }
        }
        if (s.researchSkillsCount > 0) {
            Text("İndeksli araştırma becerisi: ${s.researchSkillsCount} (lazy)", style = Mono.tiny, color = coder.muted)
        }
        if (ping.isNotBlank()) Text(ping, style = Mono.tiny, color = coder.muted)
    }

    Group {
        Title("Proaktif Brifing & Bildirim", "Sabah/Akşam bot brifingini ve gece sürekli görev bildirimlerini yönetir.")
        SwitchSetting("Proaktif Brifing Bildirimi", "Tamamlanan işler, bekleyen onaylar ve Araştırmacı bulguları", s.proactiveBriefingEnabled) {
            s.proactiveBriefingEnabled = it; vm.refreshSettings()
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
                        color = if (selected) SapphirePalette.SapphireAccent.copy(alpha = 0.18f) else (if (LocalIsDark.current) SapphirePalette.Interactive else MaterialTheme.colorScheme.surfaceVariant),
                        modifier = Modifier.pressScale(hapticOnPress = false),
                    ) {
                        Text(
                            String.format(java.util.Locale.US, "%02d:00", h),
                            style = SapphireType.numericStyle.copy(fontSize = 11.5.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
                            color = if (selected) SapphirePalette.SapphireAccent else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
        OutlinedButton(onClick = { vm.triggerBriefingNotificationNow() }) {
            Text("Brifing Bildirimini Şimdi Test Et")
        }
    }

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
        val intel = remember(embState, vm.settingsVersion, vm.hybridSearchTestResult) {
            vm.onDeviceIntelligenceTelemetry()
        }
        var modelUrl by remember(s.embeddingGemmaModelUrl) { mutableStateOf(s.embeddingGemmaModelUrl) }
        var visionUrl by remember(s.embeddingGemmaVisionOnnxUrl) { mutableStateOf(s.embeddingGemmaVisionOnnxUrl) }
        val activeAccel = com.suarez.coder.memory.OnnxEmbeddingEngine.ActiveAccelerator.fromLegacy(
            embState.activeAccelerator,
        )
        val accelColor = when (activeAccel) {
            com.suarez.coder.memory.OnnxEmbeddingEngine.ActiveAccelerator.NNAPI -> Color(0xFF10B981)
            com.suarez.coder.memory.OnnxEmbeddingEngine.ActiveAccelerator.CPU -> SapphirePalette.SapphireAccent
            com.suarez.coder.memory.OnnxEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25 -> coder.muted
        }
        val embSizeText = if (embState.totalDownloadedBytes > 0L) {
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
                label = { Text("Tam Kalite 768-dim", style = Mono.tiny) },
            )
            FilterChip(
                selected = embState.targetVectorDim == com.suarez.coder.memory.OnDeviceEmbeddingManager.MATRYOSHKA_DIMS,
                onClick = { vm.setEmbeddingTargetDim(com.suarez.coder.memory.OnDeviceEmbeddingManager.MATRYOSHKA_DIMS) },
                label = { Text("Hafif 256-dim", style = Mono.tiny) },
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
                if (embState.benchmarkSummary.isNotBlank()) "Son Test: ${embState.benchmarkSummary}"
                else "Öncelik: ONNX NNAPI → CPU (XNNPACK) → BM25/VPS · Süre: $embBenchText",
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
                color = if (diagIsError) {
                    MaterialTheme.colorScheme.error.copy(alpha = 0.12f)
                } else if (LocalIsDark.current) {
                    SapphirePalette.Interactive
                } else {
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                },
                border = BorderStroke(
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
        Title("Cihaz-içi Tier-0", "Ağırlıklar APK'ya gömülmez. .litertlm ve .task için NPU, GPU, sonra CPU. .gguf köprüsü yok. Köprü yoksa HeuristicFallback.")
        Text(vm.tier0Status(), style = Mono.tiny, color = coder.muted)
        Text(s.tier0ModelPath.ifBlank { "Model seçilmedi" }, style = Mono.tiny, color = coder.muted, maxLines = 2)
        OutlinedButton(onClick = { pick.launch(arrayOf("*/*")) }) { Text("Model dosyası seç") }
        TextButton(onClick = { s.tier0ModelPath = ""; vm.refreshSettings() }) { Text("Modeli kaldır") }
        SwitchSetting("Gizlilik maskeleme", "Buluta gitmeden [REDACTED_N]", s.tier0Redact) { s.tier0Redact = it }
        SwitchSetting("Sesli not düzeni", "Dağınık isteği maddeye çevirir", s.tier0Voice) { s.tier0Voice = it }
        SwitchSetting("Çevrimdışı ön-sınıflandırma", "Basit işi kuyruğa alır", s.tier0Classify) { s.tier0Classify = it }
    }
    Group {
        Title("Kapılar & Turnuva", "Modellerin ürettiği yamaları doğrular; turnuva modu açıksa adaylar VPS worktree'lerde paralel derlenir.")
        SwitchSetting("Best-of-N Worktree Turnuvası", "Aday yamaları VPS worktree'lerde paralel doğrula", s.tournamentEnabled) {
            s.tournamentEnabled = it; vm.refreshSettings()
        }
        SwitchSetting("Tembel araç şeması yükleme", "İkincil/MCP araçlarını discover_tools ile aç", s.lazyToolSchemas) {
            s.lazyToolSchemas = it; vm.refreshSettings()
        }
        SwitchSetting("Görsel QA", "Önizleme artifact'larını denetler", s.visualQa) { s.visualQa = it }
        SwitchSetting("Karşıt eleştirmen", "Merge öncesi farklı model ailesi", s.adversarialCritic) { s.adversarialCritic = it }
        SwitchSetting("Mağaza Uyumluluk Kapısı", "Merge öncesi Play Store / App Store BLOCKER denetimi", s.storeComplianceGate) {
            s.storeComplianceGate = it; vm.refreshSettings()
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
    val statusLabel = when (unifiedState.status) {
        com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.NOT_DOWNLOADED -> "İndirilmedi"
        com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.DOWNLOADING -> {
            val fileTag = unifiedState.activeFileLabel.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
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
        com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.PAUSED -> "İptal edildi"
        com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.READY -> String.format(
            java.util.Locale.US,
            "Hazır · %s (%.1f MB%s)",
            unifiedState.fileName.ifBlank { "model.onnx" },
            downloadedMb,
            if (unifiedState.tokenizerReady) " · Tokenizer ✓" else " · Tokenizer eksik!",
        )
        com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.ERROR ->
            "Hata: ${unifiedState.errorMessage ?: "bilinmeyen"}"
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
                color = if (unifiedState.status == com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.ERROR) {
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
                label = { Text("Özel ONNX (.onnx) Model URL") },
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
                colors = OutlinedTextFieldDefaults.colors(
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
                        Text("İptal")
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
                        Text("Telefondan Dosya Seç")
                    }
                }
                if (unifiedState.downloadedBytes > 0L ||
                    unifiedState.status == com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.READY
                ) {
                    TextButton(onClick = onDelete) { Text("Sil") }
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
    val statusLabel = when (visionState.status) {
        com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.NOT_DOWNLOADED ->
            "İndirilmedi (yokken metin-only akış sorunsuz sürer)"
        com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.DOWNLOADING -> {
            val fileTag = visionState.activeFileLabel.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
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
        com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.PAUSED -> "İptal edildi"
        com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.READY -> String.format(
            java.util.Locale.US,
            "Hazır · %s (%.1f MB)",
            visionState.fileName.ifBlank { com.suarez.coder.memory.OnDeviceEmbeddingManager.GEMMA2_VISION_FILE_NAME },
            downloadedMb,
        )
        com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.ERROR ->
            "Hata: ${visionState.errorMessage ?: "bilinmeyen"}"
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
                color = if (visionState.status == com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.ERROR) {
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
                label = { Text("Vision Tower (.onnx) URL") },
                singleLine = true,
                textStyle = Mono.small,
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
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
                    OutlinedButton(onClick = onCancel) { Text("İptal") }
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
                    TextButton(onClick = onDelete) { Text("Sil") }
                }
            }
        }
    }
}

@Suppress("unused")
@Composable
private fun Divider() = HorizontalDivider(color = coder.border)
