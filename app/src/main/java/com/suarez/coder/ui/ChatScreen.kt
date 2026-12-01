package com.suarez.coder.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.BitmapFactory
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import com.suarez.coder.ui.shader.AgslQualityMode
import com.suarez.coder.ui.shader.AuraState
import com.suarez.coder.ui.shader.LiquidGlassRefraction.liquidGlass
import com.suarez.coder.ui.shader.ObsidianNebulaMesh.obsidianNebula
import com.suarez.coder.ui.shader.ShaderTelemetryState
import com.suarez.coder.ui.shader.touchCaustic
import com.suarez.coder.ui.shader.conicAura
import com.suarez.coder.ui.shader.rememberShaderTelemetryState
import com.suarez.coder.ui.shader.streamingTypeReveal
import com.suarez.coder.ui.theme.SapphireMotion
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.SapphireShapes
import com.suarez.coder.ui.theme.SapphireType
import com.suarez.coder.apk.ApkInstaller
import com.suarez.coder.apk.ApkLinks
import com.suarez.coder.media.ImagePrep
import java.io.File
import java.util.Locale
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Report
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.Difference
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.RemoveCircleOutline
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.rememberDrawerState
import kotlinx.coroutines.launch
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.cost.Pricing
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.ToolCall

// ---- Display model: consecutive tool calls are grouped into one collapsible card ----

private sealed class DItem {
    abstract val key: String

    data class Msg(val m: ChatMessage, override val key: String) : DItem()

    data class Tools(val calls: List<Pair<ToolCall, ChatMessage.ToolResult?>>, override val key: String) : DItem()
}

private fun buildItems(messages: List<ChatMessage>): List<DItem> {
    val results = messages.filterIsInstance<ChatMessage.ToolResult>().associateBy { it.callId }
    val out = ArrayList<DItem>()
    var group: MutableList<Pair<ToolCall, ChatMessage.ToolResult?>>? = null
    fun close() {
        group?.let { g -> if (g.isNotEmpty()) out += DItem.Tools(g.toList(), "g" + g.first().first.id) }
        group = null
    }
    messages.forEachIndexed { i, m ->
        when (m) {
            is ChatMessage.ToolResult, is ChatMessage.UsageRecord, ChatMessage.CompactMark -> Unit // hidden; do not break a group
            is ChatMessage.Assistant -> {
                if (m.text.isNotBlank()) {
                    close()
                    out += DItem.Msg(m.copy(toolCalls = emptyList()), "a$i")
                }
                if (m.toolCalls.isNotEmpty()) {
                    val g = group ?: ArrayList<Pair<ToolCall, ChatMessage.ToolResult?>>().also { group = it }
                    m.toolCalls.forEach { c -> g += c to results[c.id] }
                }
            }
            else -> {
                close()
                out += DItem.Msg(m, "m$i")
            }
        }
    }
    close()
    return out
}

// ---- Screen ----

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(vm: ChatViewModel, onOpenSettings: () -> Unit) {
    var input by rememberSaveable { mutableStateOf("") }
    var showContext by remember { mutableStateOf(false) }
    var showSheet by remember { mutableStateOf(false) }
    var showProfiles by remember { mutableStateOf(false) }
    var showDashboard by remember { mutableStateOf(false) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val isDark = LocalIsDark.current
    @Suppress("UNUSED_VARIABLE") val version = vm.settingsVersion // recompose when settings change

    val telemetry = rememberShaderTelemetryState(vm.settings)
    LaunchedEffect(vm.settingsVersion) {
        telemetry.qualityMode = vm.settings.agslQualityMode
    }
    LaunchedEffect(vm.settings.sandboxUrl) {
        if (vm.settings.sandboxUrl.isNotBlank() && vm.vpsTelemetry == null) {
            vm.fetchSandboxTelemetry {}
        }
    }
    val activeAura = when {
        vm.pending != null || vm.crashBanner != null -> AuraState.ALERT
        vm.running && vm.settings.architectMode &&
            (vm.status?.contains("Mimar", ignoreCase = true) == true || vm.agent.isEvolutionSession) -> AuraState.ARCHITECT_TAKEOVER
        vm.running -> AuraState.STREAMING
        else -> AuraState.IDLE
    }
    LaunchedEffect(activeAura) { telemetry.phase = activeAura.name }

    val scrollOffset by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex * 0.14f + (listState.firstVisibleItemScrollOffset / 1800f)
        }
    }
    val topScrolled by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 12
        }
    }

    val items by remember(vm.messages) { derivedStateOf { buildItems(vm.messages) } }
    val userTurnByMsg by remember(vm.messages) {
        derivedStateOf {
            val map = java.util.IdentityHashMap<ChatMessage, Int>()
            var turn = 0
            for (msg in vm.messages) {
                if (msg is ChatMessage.User) map[msg] = turn++
            }
            map
        }
    }
    val lastRoute by remember(vm.messages) { derivedStateOf { vm.messages.lastOrNull { it is ChatMessage.RouteInfo } } }
    val lastToolsKey = items.lastOrNull { it is DItem.Tools }?.key
    // APK links already shown on an assistant bubble; the tool-output card must not repeat them.
    val shownApkUrls = remember(items) {
        items.filterIsInstance<DItem.Msg>().mapNotNull { (it.m as? ChatMessage.Assistant)?.text }
            .flatMap { ApkLinks.find(it) }.map { it.first }.toSet()
    }

    val hasLiveStream = vm.running && !vm.streamingText.isNullOrBlank()
    LaunchedEffect(vm.messages.size, vm.running, hasLiveStream) {
        val count = items.size + (if (hasLiveStream) 1 else 0) + if (vm.running) 1 else 0
        if (count > 0) listState.animateScrollToItem(count - 1)
    }

    Box(
        Modifier
            .fillMaxSize()
            .then(
                if (isDark) Modifier.obsidianNebula(telemetry, scrollOffset = scrollOffset, aura = activeAura)
                else Modifier.background(MaterialTheme.colorScheme.background),
            ),
    ) {
    ModalNavigationDrawer(
        drawerState = drawer,
        gesturesEnabled = drawer.isOpen,
        drawerContent = {
            HistoryDrawer(vm,
                onOpen = { id -> vm.openSession(id); scope.launch { drawer.close() } },
                onNewChat = { vm.newChat(); scope.launch { drawer.close() } },
                onDashboard = { showDashboard = true; scope.launch { drawer.close() } })
        },
    ) {
    Scaffold(
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        topBar = {
            ChatTopBar(
                vm = vm,
                telemetry = telemetry,
                aura = activeAura,
                scrolled = topScrolled,
                onOpenSettings = onOpenSettings,
                onMenu = { scope.launch { drawer.open() } },
                onRepo = { showProfiles = true },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().imePadding()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (items.isEmpty() && vm.crashBanner == null && vm.webhookEvents.isEmpty() && vm.pendingSpec == null) {
                    item {
                        EmptyState(onPickPrompt = { p -> input = p; vm.onInputChanged(p) })
                    }
                }
                vm.crashBanner?.let { item(key = "crash-banner") { CrashRecoveryBanner { vm.fixLastCrash() } } }
                if (vm.webhookEvents.isNotEmpty()) {
                    item(key = "webhook-banner") {
                        WebhookEventsBanner(vm.webhookEvents, onFix = vm::resolveWebhookEvent, onDismiss = vm::dismissWebhookEvents)
                    }
                }
                vm.pendingSpec?.let { card -> item(key = "spec-card") { SpecCard(card, vm::approveSpec, vm::cancelSpec) } }
                items(items, key = { it.key }) { item ->
                    when (item) {
                        is DItem.Tools -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            ToolGroupCard(item, active = vm.running && item.key == lastToolsKey)
                            ApkActions(vm, item.calls.mapNotNull { it.second?.content }.joinToString("\n"), skipUrls = shownApkUrls)
                        }
                        is DItem.Msg -> when (val m = item.m) {
                            is ChatMessage.User -> {
                                val turn = userTurnByMsg[m] ?: 0
                                UserBubble(m.text, m.images, { vm.rewindToTurn(turn) }, { vm.forkFromTurn(turn) })
                            }
                            is ChatMessage.Assistant -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                MarkdownText(m.text)
                                ApkActions(vm, m.text)
                            }
                            is ChatMessage.Notice -> NoticeItem(m.text, m.detail, m.isError)
                            is ChatMessage.Summary -> NoticeItem("Eski mesajlar özetlendi", m.text, false)
                            is ChatMessage.RouteInfo -> RouteBar(m, isLatest = m === lastRoute) { vm.rerunAsArchitect() }
                            is ChatMessage.ContextBlock -> NoticeItem("Bağlam: ${m.label}", m.text.take(20_000), false)
                            else -> Unit
                        }
                    }
                }
                vm.activePlan?.let { plan -> item(key = "plan-${plan.id}") { PlanCard(vm, plan) } }
                val liveStream = vm.streamingText
                if (vm.running && !liveStream.isNullOrBlank()) {
                    item(key = "streaming-assistant") {
                        StreamingAssistantCard(
                            text = liveStream,
                            aura = if (activeAura == AuraState.IDLE) AuraState.STREAMING else activeAura,
                            qualityMode = telemetry.qualityMode,
                        )
                    }
                }
                if (vm.running) item(key = "running") { RunningRow(vm) }
            }
            vm.pending?.let { p ->
                Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)) {
                    GlassApprovalCard(
                        pending = p,
                        architectShort = shortModel(vm.agent.architectRef().model),
                        architectOpinion = vm.architectOpinion,
                        askingArchitect = vm.askingArchitect,
                        onApprove = { vm.answer(true) },
                        onAskArchitect = { vm.askLockedArchitectOnPending() },
                        onReject = { vm.answer(false) },
                    )
                }
            }
            val composerElevation by animateDpAsState(
                targetValue = if (vm.running || input.isNotBlank()) 10.dp else 4.dp,
                animationSpec = spring(dampingRatio = 0.82f, stiffness = 420f),
                label = "composerLift",
            )
            val glowAlpha by animateFloatAsState(
                targetValue = if (vm.running || input.isNotBlank()) 0.36f else 0.16f,
                animationSpec = SapphireMotion.snappy,
                label = "composerGlow",
            )
            val context = LocalContext.current
            val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(ImagePrep.MAX_IMAGES)) { uris ->
                vm.addImages(uris)
            }
            // System speech recognizer: no API cost, no microphone permission needed by this app.
            val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
                r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { spoken ->
                    val polished = vm.polishVoice(spoken)
                    input = (input.trimEnd() + " " + polished).trim()
                    vm.onInputChanged(input)
                }
            }
            val composerShape = RoundedCornerShape(topStart = SapphireShapes.LargeCorner, topEnd = SapphireShapes.LargeCorner)
            Surface(
                shape = composerShape,
                color = if (isDark) SapphirePalette.Glass.copy(alpha = 0.84f) else MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                border = BorderStroke(1.dp, SapphirePalette.SapphireAccent.copy(alpha = glowAlpha)),
                shadowElevation = composerElevation,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(composerShape)
                    .let { if (isDark) it.liquidGlass(blurRadius = 22.dp, refractionPx = 1.2f) else it }
                    .let { if (vm.running && telemetry.qualityMode != AgslQualityMode.POWER_SAVE_0FPS) it.conicAura(state = activeAura, cornerRadius = SapphireShapes.LargeCorner, borderWidth = 1.1.dp) else it }
                    .navigationBarsPadding(),
            ) {
                Column(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp)) {
                    vm.preview?.let {
                        Text(
                            it,
                            style = Mono.tiny,
                            color = coder.muted,
                            maxLines = 2,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                        )
                    }
                    ControlBar(vm) { showSheet = true }
                    if (vm.attachments.isNotEmpty()) AttachmentRow(vm.attachments) { vm.removeImage(it) }
                    SlashSuggestions(input, vm.settings.promptTemplates) { text -> input = text; vm.onInputChanged(text) }
                    InputRow(
                        text = input,
                        running = vm.running,
                        hasAttachments = vm.attachments.isNotEmpty(),
                        onChange = { input = it; vm.onInputChanged(it) },
                        onSend = { vm.send(input); if (vm.visionWarning == null) input = "" },
                        onStop = { vm.stop() },
                        onPick = {
                            if (vm.attachments.size >= ImagePrep.MAX_IMAGES) Toast.makeText(context, "En fazla ${ImagePrep.MAX_IMAGES} görsel", Toast.LENGTH_SHORT).show()
                            else picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                        onMic = {
                            val lang = if (Locale.getDefault().language == "tr") "tr-TR" else Locale.getDefault().toLanguageTag()
                            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                                .putExtra(RecognizerIntent.EXTRA_PROMPT, "Görevini söyle")
                            try { speech.launch(intent) } catch (e: ActivityNotFoundException) {
                                Toast.makeText(context, "Bu cihazda ses tanıma bulunamadı", Toast.LENGTH_SHORT).show()
                            }
                        },
                    )
                }
            }
        }
    }
    }
    }

    if (showProfiles) {
        ModalBottomSheet(
            onDismissRequest = { showProfiles = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            SystemBarsEffect()
            ProfileSheet(vm, onDone = { showProfiles = false })
        }
    }
    if (showDashboard) CostDashboard(vm, onDismiss = { showDashboard = false })
    if (showSheet) {
        ModalBottomSheet(
            onDismissRequest = { showSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            SystemBarsEffect()
            ControlSheet(vm, onOpenContext = { showSheet = false; showContext = true })
        }
    }
    // Android 13+: notification permission for the live CI notification, asked once when the first CI wait starts.
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(vm.askNotificationPermission) {
        if (vm.askNotificationPermission) {
            vm.notificationPermissionAsked()
            if (android.os.Build.VERSION.SDK_INT >= 33) notifPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    vm.visionWarning?.let { w ->
        AlertDialog(
            onDismissRequest = { vm.answerVisionWarning(false) },
            title = { Text("Model görselleri göremiyor") },
            text = { Text(w) },
            confirmButton = { TextButton(onClick = { vm.answerVisionWarning(true); input = "" }) { Text("Yine de gönder") } },
            dismissButton = { TextButton(onClick = { vm.answerVisionWarning(false) }) { Text("Vazgeç") } },
        )
    }
    if (showContext) ContextDialog(vm, onDismiss = { showContext = false })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatTopBar(
    vm: ChatViewModel,
    telemetry: ShaderTelemetryState,
    aura: AuraState,
    scrolled: Boolean,
    onOpenSettings: () -> Unit,
    onMenu: () -> Unit = {},
    onRepo: () -> Unit = {},
) {
    val s = vm.settings
    val isDark = LocalIsDark.current
    val repo = s.contextRepo.ifBlank { s.defaultRepo }.substringAfterLast('/').ifBlank { null }
    val cost = vm.agent.sessionCost(vm.messages)
    val calls = vm.messages.filterIsInstance<ChatMessage.UsageRecord>().filter { it.role != "cache" && it.role != "decision" }
    val hit = vm.agent.cacheHitRate(calls)
    val warm = vm.agent.cacheWarmLabel(hit?.let { (it * 100).toInt() })
    val latencyMs = vm.vpsTelemetry?.elapsedMs?.takeIf { it > 0 }
    val subtitle = buildString {
        append(Pricing.formatUsd(cost))
        if (warm != null) append(" · ").append(warm)
        else if (hit != null) append(" · Önbellek %").append((hit * 100).toInt())
        latencyMs?.let { append(" · ").append(it).append(" ms") }
        vm.runBackend.value?.let { append(" · ").append(it) }
    }
    val isVps = s.executionBackend == "sandbox" && s.sandboxUrl.isNotBlank()
    val ledPulse = if (telemetry.clockRunning) {
        (0.55f + 0.45f * kotlin.math.sin(telemetry.frameTimeSec * 4.5).toFloat()).coerceIn(0.45f, 1f)
    } else {
        1f
    }
    val barBorderColor = when {
        aura != AuraState.IDLE -> aura.colorA.copy(alpha = 0.42f)
        scrolled -> SapphirePalette.SapphireAccent.copy(alpha = 0.34f)
        else -> coder.border
    }
    Column(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 8.dp, vertical = 4.dp)) {
        Surface(
            shape = SapphireShapes.RowShape,
            color = if (isDark) SapphirePalette.Glass.copy(alpha = if (scrolled) 0.90f else 0.78f) else MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
            border = BorderStroke(1.dp, barBorderColor),
            shadowElevation = if (scrolled) 8.dp else 2.dp,
            modifier = Modifier
                .fillMaxWidth()
                .clip(SapphireShapes.RowShape)
                .let { if (isDark) it.liquidGlass(blurRadius = 22.dp, refractionPx = 1.2f) else it },
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Surface(
                    onClick = onMenu,
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f),
                    border = BorderStroke(1.dp, coder.border),
                    modifier = Modifier.size(36.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.Menu, "Sohbetler", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                    }
                }
                Surface(
                    onClick = onRepo,
                    shape = SapphireShapes.CardShape,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
                    border = BorderStroke(0.8.dp, coder.border),
                    modifier = Modifier.weight(1f),
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                (repo ?: "Repo seç") + " ▾",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = if (repo != null) MaterialTheme.colorScheme.onSurface else coder.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Spacer(Modifier.width(8.dp))
                            val badgeColor = when {
                                aura != AuraState.IDLE -> aura.colorA
                                isVps -> coder.cacheGood
                                else -> coder.muted
                            }
                            Surface(
                                shape = CircleShape,
                                color = badgeColor.copy(alpha = 0.14f),
                                border = BorderStroke(0.8.dp, badgeColor.copy(alpha = 0.45f)),
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Box(Modifier.size(6.dp).alpha(ledPulse).clip(CircleShape).background(badgeColor))
                                    Text(
                                        if (isVps) "VPS" else "GH",
                                        style = SapphireType.numericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                                        color = badgeColor,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                        Text(
                            subtitle,
                            style = SapphireType.numericStyle.copy(fontSize = 10.sp),
                            color = coder.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Surface(
                    onClick = { vm.newChat() },
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f),
                    border = BorderStroke(1.dp, coder.border),
                    modifier = Modifier.size(36.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Add, "Yeni sohbet", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(19.dp))
                    }
                }
                Surface(
                    onClick = onOpenSettings,
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f),
                    border = BorderStroke(1.dp, coder.border),
                    modifier = Modifier.size(36.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Outlined.Settings, "Ayarlar", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun StreamingAssistantCard(
    text: String,
    aura: AuraState,
    qualityMode: AgslQualityMode,
) {
    val isDark = LocalIsDark.current
    val lastBreak = text.lastIndexOf('\n')
    val settled = if (lastBreak > 0) text.substring(0, lastBreak) else ""
    val tail = if (lastBreak > 0) text.substring(lastBreak + 1) else text
    val revealTarget = if (tail.isEmpty() || text.endsWith('\n')) 1f else 0.90f
    val revealProgress by animateFloatAsState(
        targetValue = revealTarget,
        animationSpec = SapphireMotion.soft,
        label = "streamReveal",
    )
    Surface(
        shape = SapphireShapes.CardShape,
        color = if (isDark) SapphirePalette.Glass.copy(alpha = 0.80f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, aura.colorA.copy(alpha = 0.35f)),
        modifier = Modifier
            .fillMaxWidth()
            .let {
                if (qualityMode != AgslQualityMode.POWER_SAVE_0FPS) {
                    it.conicAura(state = aura, cornerRadius = SapphireShapes.MediumCorner, borderWidth = 1.4.dp)
                } else it
            },
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (settled.isNotBlank()) {
                MarkdownText(settled)
            }
            if (tail.isNotBlank()) {
                Box(Modifier.fillMaxWidth().streamingTypeReveal(progress = revealProgress, glow = aura.colorA)) {
                    MarkdownText(tail)
                }
            }
        }
    }
}

@Composable
private fun GlassApprovalCard(
    pending: PendingConfirm,
    architectShort: String,
    architectOpinion: String?,
    askingArchitect: Boolean,
    onApprove: () -> Unit,
    onAskArchitect: () -> Unit,
    onReject: () -> Unit,
) {
    val isDark = LocalIsDark.current
    val haptic = LocalHapticFeedback.current
    val emerald = Color(0xFF10B981)
    val gold = Color(0xFFFBBF24)
    val coral = Color(0xFFFB7185)
    Surface(
        shape = SapphireShapes.CardShape,
        color = if (isDark) SapphirePalette.Glass.copy(alpha = 0.90f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, gold.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .clip(SapphireShapes.CardShape)
            .let { if (isDark) it.liquidGlass(blurRadius = 20.dp, refractionPx = 1.2f) else it }
            .conicAura(state = AuraState.ARCHITECT_TAKEOVER, cornerRadius = SapphireShapes.MediumCorner, borderWidth = 1.3.dp),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(pending.title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Box(Modifier.heightIn(max = 150.dp)) {
                CodeBox(pending.body)
            }
            if (askingArchitect) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CircularProgressIndicator(Modifier.size(13.dp), strokeWidth = 2.dp, color = gold)
                    Text("Kilitli Mimar ($architectShort) inceliyor…", style = Mono.tiny, color = gold)
                }
            } else if (!architectOpinion.isNullOrBlank()) {
                Surface(
                    shape = SapphireShapes.ChipShape,
                    color = gold.copy(alpha = 0.10f),
                    border = BorderStroke(0.8.dp, gold.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "Mimar ($architectShort): $architectOpinion",
                        style = Mono.tiny,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onApprove()
                    },
                    border = BorderStroke(1.dp, emerald.copy(alpha = 0.65f)),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.touchCaustic(colorA = emerald, colorB = Color(0xFF2DD4BF)),
                ) {
                    Text(pending.okText.ifBlank { "Onayla" }, style = Mono.small, color = emerald)
                }
                OutlinedButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onAskArchitect()
                    },
                    enabled = !askingArchitect,
                    border = BorderStroke(1.dp, gold.copy(alpha = 0.65f)),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.touchCaustic(colorA = gold, colorB = Color(0xFFF97316)),
                ) {
                    Text("Mimara Sor", style = Mono.small, color = gold)
                }
                OutlinedButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onReject()
                    },
                    border = BorderStroke(1.dp, coral.copy(alpha = 0.65f)),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.touchCaustic(colorA = coral, colorB = Color(0xFFF43F5E)),
                ) {
                    Text(pending.cancelText.ifBlank { "Reddet" }, style = Mono.small, color = coral)
                }
            }
        }
    }
}

@Composable
private fun cacheColor(rate: Double): Color = when {
    rate >= 0.6 -> coder.cacheGood
    rate >= 0.3 -> coder.cacheMid
    else -> coder.muted
}

@Composable
fun Badge(text: String, color: Color) {
    Text(
        text,
        style = Mono.tiny,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .border(1.dp, coder.border, RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

// ---- Bottom: compact control bar + input ----

private fun thinkingShort(level: String) = when (level) {
    "minimal" -> "Min"; "low" -> "Low"; "medium" -> "Med"; "high" -> "High"; else -> level
}

@Composable
private fun ControlBar(vm: ChatViewModel, onOpen: () -> Unit) {
    val s = vm.settings
    val orch = com.suarez.coder.orchestrator.OrchestratorMode.of(s.orchestratorMode)
    val chips = buildList<Pair<String, Color>> {
        if (s.architectMode) {
            add("Mimar · ${shortModel(vm.agent.architectRef().model)}" to coder.architect)
            add("Uyg · ${shortModel(vm.agent.editorRef().model)}" to coder.editor)
        } else {
            add(shortModel(vm.agent.singleRef().model) to coder.architect)
        }
        add(thinkingShort(s.thinkingLevel) to coder.muted)
        add("Bağlam: ${s.contextFiles.size}" to coder.muted)
        if (s.tournamentEnabled) add("Turnuva" to coder.accentCyan)
        if (s.smartRouting) add("Akıllı" to coder.cacheGood)
        if (s.economyMode) add("Flex" to coder.cacheMid)
        if (orch != com.suarez.coder.orchestrator.OrchestratorMode.OFF) add("Ork: ${orch.short}" to coder.architect)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            chips.forEach { (label, accent) ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = coder.pillBg.copy(alpha = 0.7f),
                    border = BorderStroke(0.8.dp, coder.border),
                ) {
                    Text(
                        label,
                        style = Mono.micro,
                        color = accent,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        }
        Spacer(Modifier.width(6.dp))
        Icon(Icons.Default.KeyboardArrowUp, "Kontroller", tint = coder.muted, modifier = Modifier.size(16.dp))
    }
}

@Composable
private fun InputRow(
    text: String,
    running: Boolean,
    hasAttachments: Boolean,
    onChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onPick: () -> Unit,
    onMic: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f))
            .border(1.dp, if (running || text.isNotBlank()) SapphirePalette.SapphireAccent.copy(alpha = 0.45f) else coder.border, RoundedCornerShape(24.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onPick, enabled = !running, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Outlined.Image, "Görsel ekle", tint = coder.muted, modifier = Modifier.size(20.dp))
        }
        OutlinedTextField(
            value = text,
            onValueChange = onChange,
            modifier = Modifier.weight(1f).heightIn(max = 160.dp),
            placeholder = { Text("Ne yapmamı istersin?", style = MaterialTheme.typography.bodyMedium, color = coder.muted) },
            textStyle = MaterialTheme.typography.bodyMedium,
            maxLines = 6,
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Color.Transparent,
                unfocusedBorderColor = Color.Transparent,
                disabledBorderColor = Color.Transparent,
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
                disabledContainerColor = Color.Transparent,
            ),
        )
        IconButton(onClick = onMic, enabled = !running, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Outlined.Mic, "Sesle yaz", tint = coder.muted, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(4.dp))
        if (running) {
            if (text.isNotBlank()) {
                FilledIconButton(onClick = onSend, shape = CircleShape, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.ArrowUpward, "Canlı yönlendir", modifier = Modifier.size(19.dp))
                }
                Spacer(Modifier.width(4.dp))
            }
            FilledIconButton(onClick = onStop, shape = CircleShape, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Rounded.Stop, "Durdur", modifier = Modifier.size(19.dp))
            }
        } else {
            FilledIconButton(
                onClick = onSend,
                enabled = text.isNotBlank() || hasAttachments,
                shape = CircleShape,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(Icons.Rounded.ArrowUpward, "Gönder", modifier = Modifier.size(19.dp))
            }
        }
    }
}

/** Template list shown while the input is "/" or "/name…" (one word, no spaces yet). */
@Composable
private fun SlashSuggestions(input: String, templates: List<Pair<String, String>>, onPick: (String) -> Unit) {
    if (!input.startsWith("/") || input.contains(' ') || input.contains('\n')) return
    val query = input.removePrefix("/").lowercase()
    val matches = templates.filter { it.first.lowercase().startsWith(query) }
    if (matches.isEmpty()) return
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, coder.border),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Column(Modifier.padding(vertical = 4.dp)) {
            matches.forEach { (name, text) ->
                Row(Modifier.fillMaxWidth().clickable { onPick(text) }.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("/$name", style = Mono.small, color = coder.architect, modifier = Modifier.width(96.dp))
                    Text(text, style = MaterialTheme.typography.bodySmall, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** Small, memory-friendly preview of a prepared image file. */
@Composable
private fun Thumb(path: String, size: Int, modifier: Modifier = Modifier) {
    val bmp = remember(path) {
        runCatching {
            val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
            BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
        }.getOrNull()
    }
    if (bmp != null) {
        Image(bmp, null, contentScale = ContentScale.Crop,
            modifier = modifier.size(size.dp).clip(RoundedCornerShape(8.dp)).border(1.dp, coder.border, RoundedCornerShape(8.dp)))
    } else {
        Box(modifier.size(size.dp).border(1.dp, coder.border, RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Image, null, tint = coder.muted, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun AttachmentRow(paths: List<String>, onRemove: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        paths.forEach { p ->
            Box {
                Thumb(p, 56)
                Text(
                    "×",
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.align(Alignment.TopEnd)
                        .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(10.dp))
                        .clickable { onRemove(p) }
                        .padding(horizontal = 6.dp),
                )
            }
        }
        Text("${paths.size}/${ImagePrep.MAX_IMAGES}", style = Mono.tiny, color = coder.muted, modifier = Modifier.align(Alignment.CenterVertically))
    }
}

/** "Download & install" buttons for APK links found in [text]. */
@Composable
fun ApkActions(vm: ChatViewModel, text: String, skipUrls: Set<String> = emptySet()) {
    if (!text.contains("http")) return
    val links = remember(text, skipUrls) { ApkLinks.find(text).filter { it.first !in skipUrls } }
    if (links.isEmpty()) return
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        links.forEach { (url, target) ->
            val state = vm.downloads[url]
            val label = when (state) {
                null -> "İndir ve Kur"
                is DownloadState.Running -> "İndiriliyor %${state.percent}"
                is DownloadState.Ready -> "Kur"
                is DownloadState.Failed -> "Tekrar dene"
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = {
                        when (state) {
                            is DownloadState.Ready -> {
                                val started = runCatching { ApkInstaller.install(context, File(state.path)) }.getOrElse { false }
                                if (!started) Toast.makeText(context, "Coder'a uygulama yükleme izni verin, sonra tekrar dokunun", Toast.LENGTH_LONG).show()
                            }
                            is DownloadState.Running -> Unit
                            else -> vm.downloadApk(url, target)
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    border = BorderStroke(1.dp, coder.editor.copy(alpha = 0.6f)),
                ) {
                    if (state is DownloadState.Running) {
                        CircularProgressIndicator(progress = { state.percent / 100f }, modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = coder.editor)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(label, style = Mono.small, color = coder.editor)
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    (state as? DownloadState.Failed)?.message ?: url.substringAfter("github.com/").take(48),
                    style = Mono.tiny, color = if (state is DownloadState.Failed) coder.warn else coder.muted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// ---- Bottom sheet: every control within thumb reach ----

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ControlSheet(vm: ChatViewModel, onOpenContext: () -> Unit) {
    val s = vm.settings
    @Suppress("UNUSED_VARIABLE") val version = vm.settingsVersion
    val options = vm.modelOptions()
    val priceOf: (ModelRef) -> String = { ref ->
        val p = vm.agent.price(ref.model)
        String.format(Locale.US, "$%.2f / $%.2f 1M", p.input, p.output) + if (vm.agent.supportsVision(ref)) " · görsel" else ""
    }
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).navigationBarsPadding()
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Çalışma ayarları", style = MaterialTheme.typography.titleMedium)
        SheetSwitch("Mimar Modu", "Planı güçlü model, kodu ucuz model yazar", s.architectMode) { vm.setArchitectMode(it) }
        SheetSwitch("Akıllı Yönlendirme", "Yerel kural → Decision 1 → ucuz model", s.smartRouting) { vm.setSmartRouting(it) }
        SheetSwitch("Ekonomi (Flex %50)", "Yarı fiyat; yanıtlar dakikalar sürebilir", s.economyMode) { vm.setEconomy(it) }

        HorizontalDivider(color = coder.border)
        if (s.architectMode) {
            ModelSelect("Mimar", vm.agent.architectRef(), coder.architect, options, priceOf) { vm.selectArchitect(it) }
            ModelSelect("Uygulayıcı", vm.agent.editorRef(), coder.editor, options, priceOf) { vm.selectEditor(it) }
        } else {
            ModelSelect("Model", vm.agent.singleRef(), coder.architect, options, priceOf) { vm.selectSingle(it) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { vm.refreshCatalog() }) { Text("Model listesini güncelle") }
            vm.catalogStatus?.let { Text(it, style = Mono.tiny, color = coder.muted) }
        }

        Text("Orkestratör", style = MaterialTheme.typography.labelLarge, color = coder.muted)
        val modes = com.suarez.coder.orchestrator.OrchestratorMode.entries
        val orch = com.suarez.coder.orchestrator.OrchestratorMode.of(s.orchestratorMode)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            modes.forEachIndexed { i, m ->
                SegmentedButton(
                    selected = orch == m,
                    onClick = { vm.setOrchestratorMode(m) },
                    shape = SegmentedButtonDefaults.itemShape(i, modes.size),
                    colors = SegmentedButtonDefaults.colors(
                        activeContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        activeContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        inactiveContainerColor = MaterialTheme.colorScheme.surface,
                        activeBorderColor = coder.border, inactiveBorderColor = coder.border,
                    ),
                ) { Text("Ork: " + m.short) }
            }
        }
        Text(when (orch) {
            com.suarez.coder.orchestrator.OrchestratorMode.OFF -> "Normal akış; ek çağrı yok."
            com.suarez.coder.orchestrator.OrchestratorMode.LIGHT_SEQUENTIAL -> "Mimar'a giden işler alt görevlere bölünür, sırayla ve ayrı commit'lerle yapılır."
            com.suarez.coder.orchestrator.OrchestratorMode.FULL_MULTI_AGENT -> "Tam mod daha pahalıdır: Planlayıcı + paralel işçiler + İnceleyici ayrı çağrılar yapar."
            com.suarez.coder.orchestrator.OrchestratorMode.CONTRACT_DAG -> "Kontratlı DAG: kilitli Mimar tek kontrat yazar, kesişmeyen alt görevler paralel yürür, tek commit atılır."
        }, style = MaterialTheme.typography.bodySmall,
            color = if (orch == com.suarez.coder.orchestrator.OrchestratorMode.FULL_MULTI_AGENT) coder.cost else coder.muted)

        Text("Düşünme", style = MaterialTheme.typography.labelLarge, color = coder.muted)
        val levels = listOf("low", "medium", "high")
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            levels.forEachIndexed { i, lv ->
                SegmentedButton(
                    selected = s.thinkingLevel == lv,
                    onClick = { vm.setThinking(lv) },
                    shape = SegmentedButtonDefaults.itemShape(i, levels.size),
                    colors = SegmentedButtonDefaults.colors(
                        activeContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        activeContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        inactiveContainerColor = MaterialTheme.colorScheme.surface,
                        activeBorderColor = coder.border, inactiveBorderColor = coder.border,
                    ),
                ) { Text(lv) }
            }
        }

        HorizontalDivider(color = coder.border)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Bağlam dosyaları", style = MaterialTheme.typography.bodyLarge)
                Text(if (s.contextFiles.isEmpty()) "Seçili dosya yok" else "${s.contextFiles.size} dosya sabitlendi",
                    style = MaterialTheme.typography.bodySmall, color = coder.muted)
            }
            OutlinedButton(onClick = onOpenContext) { Text("Bağlamı düzenle") }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Önbellek", style = MaterialTheme.typography.bodyLarge)
                Text(vm.agent.cacheStatus, style = Mono.tiny, color = coder.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(onClick = { vm.clearCache() }, enabled = !vm.running) { Text("Temizle") }
        }
    }
}

@Composable
private fun SheetSwitch(title: String, subtitle: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!value) }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Switch(value, onChange)
    }
}

@Composable
private fun ModelSelect(label: String, current: ModelRef, accent: Color, options: List<ModelRef>, priceOf: (ModelRef) -> String, onPick: (ModelRef) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth()
            .border(1.dp, coder.border, RoundedCornerShape(10.dp))
            .clickable { open = true }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = coder.muted, modifier = Modifier.width(92.dp))
        Text(current.model, style = Mono.body, color = accent, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(current.provider.label, style = Mono.tiny, color = coder.muted)
        Text(" ▾", color = coder.muted)
    }
    if (open) {
        var q by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text("$label modeli") },
            text = {
                Column {
                    if (options.size > 12) {
                        OutlinedTextField(q, { q = it }, singleLine = true, placeholder = { Text("Ara: claude, flash, openrouter…") },
                            textStyle = Mono.small, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.size(8.dp))
                    }
                    val shown = options.filter { q.isBlank() || it.key.contains(q.trim(), ignoreCase = true) || it.provider.label.contains(q.trim(), true) }
                    LazyColumn(Modifier.heightIn(max = 420.dp)) {
                        items(shown, key = { it.key }) { ref ->
                            val selected = ref.key == current.key
                            Column(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                    .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                                    .clickable { onPick(ref); open = false }
                                    .padding(horizontal = 8.dp, vertical = 7.dp),
                            ) {
                                Text(ref.model, style = Mono.small, color = if (selected) accent else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${ref.provider.label} · ${priceOf(ref)}", style = Mono.tiny, color = coder.muted)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text("Kapat") } },
        )
    }
}

// ---- Message items ----

@Composable
private fun EmptyState(onPickPrompt: (String) -> Unit = {}) {
    val starters = listOf(
        "Repolarımı listele" to "GitHub hesap özetini ve aktif repoları getir",
        "Son CI hatasını incele" to "Son başarısız derlemeyi analiz edip kök nedeni bul",
        "Mimari özet çıkar" to "Projenin dosya yapısını ve ana akışını özetle",
    )
    Column(
        Modifier.fillMaxWidth().padding(top = 42.dp, start = 16.dp, end = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(68.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(
                    Brush.linearGradient(
                        listOf(
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.22f),
                            coder.accentCyan.copy(alpha = 0.14f),
                        ),
                    ),
                )
                .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f), RoundedCornerShape(22.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Text("</>", style = Mono.body.copy(fontSize = 26.sp, fontWeight = FontWeight.Bold), color = coder.architect)
        }
        Spacer(Modifier.size(16.dp))
        Text("Mobilden Otonom Kodlama", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.size(6.dp))
        Text(
            "LSP zekâsı · Paralel Alt-Ajan · Worktree Turnuvası",
            style = Mono.tiny,
            color = coder.muted,
        )
        Spacer(Modifier.size(22.dp))
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            starters.forEach { (title, desc) ->
                Surface(
                    onClick = { onPickPrompt(title) },
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, coder.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            Modifier.size(8.dp).clip(CircleShape).background(coder.architect),
                        )
                        Column(Modifier.weight(1f)) {
                            Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
                            Text(desc, style = MaterialTheme.typography.bodySmall, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text("→", style = Mono.small, color = coder.architect)
                    }
                }
            }
        }
    }
}

@Composable
private fun CrashRecoveryBanner(onFix: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = coder.warn.copy(alpha = 0.08f),
        border = BorderStroke(1.dp, coder.warn.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Report, null, tint = coder.warn, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(com.suarez.coder.qa.CrashLoopRecorder.BANNER, style = Mono.tiny, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            TextButton(onClick = onFix, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)) {
                Text(com.suarez.coder.qa.CrashLoopRecorder.FIX, style = MaterialTheme.typography.labelMedium, color = coder.warn)
            }
        }
    }
}

@Composable
private fun WebhookEventsBanner(events: List<String>, onFix: (String) -> Unit, onDismiss: () -> Unit) {
    val latest = events.firstOrNull() ?: return
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = coder.accentCyan.copy(alpha = 0.08f),
        border = BorderStroke(1.dp, coder.accentCyan.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Notifications, null, tint = coder.accentCyan, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Webhook (${events.size}): $latest", style = Mono.tiny, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            TextButton(onClick = { onFix(latest) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                Text("Çöz", style = MaterialTheme.typography.labelMedium, color = coder.accentCyan)
            }
            TextButton(onClick = onDismiss, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                Text("Kapat", style = Mono.tiny, color = coder.muted)
            }
        }
    }
}

@Composable
private fun UserBubble(text: String, images: List<String> = emptyList(), onRewind: () -> Unit = {}, onFork: () -> Unit = {}) {
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        if (images.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 4.dp)) {
                images.forEach { Thumb(it, 72) }
            }
        }
        Box {
            Surface(
                shape = RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
                modifier = Modifier.padding(start = 36.dp).pointerInput(text) {
                    detectTapGestures(onLongPress = { menu = true })
                },
            ) {
                SelectionContainer {
                    Text(
                        text,
                        Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text("Buraya Geri Sar", style = Mono.small) },
                    leadingIcon = { Icon(Icons.Outlined.History, "Geri sar") },
                    onClick = { menu = false; onRewind() },
                )
                DropdownMenuItem(
                    text = { Text("Buradan Çatalla (Fork)", style = Mono.small) },
                    leadingIcon = { Icon(Icons.Outlined.AccountTree, "Çatalla") },
                    onClick = { menu = false; onFork() },
                )
            }
        }
    }
}

@Composable
private fun RunningRow(vm: ChatViewModel) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = coder.architect)
        Spacer(Modifier.width(8.dp))
        var now by remember { mutableStateOf(System.currentTimeMillis()) }
        LaunchedEffect(vm.status) { while (true) { now = System.currentTimeMillis(); kotlinx.coroutines.delay(1000) } }
        val secs = ((now - vm.statusSince) / 1000).coerceAtLeast(0)
        Text(
            when {
                vm.pending != null -> "Onay bekleniyor…"
                vm.status != null -> "${vm.status} · ${secs} sn"
                else -> "Çalışıyor…"
            },
            style = Mono.tiny,
            color = coder.muted,
        )
    }
}

@Composable
private fun RouteBar(m: ChatMessage.RouteInfo, isLatest: Boolean, onOverride: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth()
            .border(1.dp, coder.architect.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
            .background(coder.architect.copy(alpha = 0.07f), RoundedCornerShape(10.dp))
            .clickable(enabled = m.detail != null) { open = !open }
            .padding(horizontal = 10.dp, vertical = 7.dp)
            .animateContentSize(),
    ) {
        Text(stripLeadingEmoji(m.text) + if (m.detail != null) (if (open) "  ▴" else "  ▾") else "", style = Mono.small, color = MaterialTheme.colorScheme.onSurface)
        if (open && m.detail != null) {
            Spacer(Modifier.size(4.dp))
            Text(m.detail, style = Mono.tiny, color = coder.muted)
        }
        if (isLatest && m.canOverride) {
            TextButton(onClick = onOverride, contentPadding = PaddingValues(0.dp)) {
                Text("↻ Mimar Modu'nda yeniden çalıştır", style = MaterialTheme.typography.labelMedium, color = coder.architect)
            }
        }
    }
}

private fun stripLeadingEmoji(s: String): String {
    var i = 0
    while (i < s.length) {
        val cp = s.codePointAt(i)
        val isEmoji = cp >= 0x1F000 || cp in 0x2600..0x27BF || cp in 0x2190..0x21FF ||
            cp == 0xFE0F || cp == 0x200D || cp == 0x20E3
        if (isEmoji) i += Character.charCount(cp) else break
    }
    return s.substring(i).trimStart()
}

@Composable
private fun NoticeItem(text: String, detail: String?, isError: Boolean) {
    var open by remember { mutableStateOf(false) }
    val clean = remember(text) { stripLeadingEmoji(text) }
    val isCost = text.startsWith("\uD83D\uDCB0") || clean.startsWith("Maliyet", ignoreCase = true)
    val diff = rememberDiffFiles(detail)
    var showDiff by remember { mutableStateOf(false) }
    if (showDiff && diff != null) DiffViewer(diff) { showDiff = false }
    Column(Modifier.fillMaxWidth().animateContentSize().clickable(enabled = detail != null) { open = !open }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val icon = when {
                isError -> Icons.Rounded.ErrorOutline
                isCost -> Icons.Outlined.AccountBalanceWallet
                text.startsWith("\uD83D\uDDFA") -> Icons.Outlined.Layers
                else -> Icons.Outlined.Info
            }
            Icon(
                icon, null,
                tint = when {
                    isError -> coder.warn
                    isCost -> coder.cost
                    else -> coder.muted
                },
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                clean + if (detail != null) (if (open) "  ▴" else "  ▾") else "",
                style = if (isCost) Mono.tiny else MaterialTheme.typography.bodySmall,
                color = when {
                    isError -> coder.warn
                    isCost -> coder.cost
                    else -> coder.muted
                },
            )
        }
        if (diff != null) {
            TextButton(onClick = { showDiff = true }, contentPadding = PaddingValues(0.dp)) {
                Text("Diff'i görüntüle", style = MaterialTheme.typography.labelMedium, color = coder.editor)
            }
        }
        if (open && detail != null) {
            Spacer(Modifier.size(4.dp))
            CodeBox(detail.take(30_000))
        }
    }
}

// ---- Collapsible tool-call group ----

private fun summarize(call: ToolCall): String {
    val a = call.args
    return listOf("path", "query", "url", "method", "title", "branch", "commit_message", "workflow")
        .mapNotNull { k -> a.optString(k).takeIf { a.has(k) && it.isNotBlank() } }
        .joinToString("  ")
        .ifBlank {
            a.optJSONArray("paths")?.let { p -> (0 until p.length()).joinToString(", ") { p.optString(it) } } ?: ""
        }
}

@Composable
private fun ToolGroupCard(item: DItem.Tools, active: Boolean) {
    val total = item.calls.size
    val errors = item.calls.count { it.second?.isError == true }
    val pending = item.calls.firstOrNull { it.second == null }
    val inProgress = active && pending != null
    var userOpen by remember(item.key) { mutableStateOf<Boolean?>(null) }
    val expanded = userOpen ?: inProgress
    val repo = item.calls.firstNotNullOfOrNull { it.first.args.optString("repo").takeIf { r -> r.isNotBlank() } }
    val headline = when {
        inProgress -> "${pending!!.first.name} çalışıyor (${total - item.calls.count { it.second == null } + 1}/$total)"
        pending != null -> "${item.calls.count { it.second != null }}/$total işlem · durduruldu"
        else -> "$total işlem tamamlandı" + if (errors > 0) " · $errors hata" else ""
    }
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, if (inProgress) coder.architect.copy(alpha = 0.4f) else coder.border, RoundedCornerShape(16.dp))
            .animateContentSize(),
    ) {
        Row(
            Modifier.fillMaxWidth().clickable { userOpen = !expanded }.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when {
                inProgress -> CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = coder.editor)
                errors > 0 -> Icon(Icons.Rounded.ErrorOutline, null, tint = coder.warn, modifier = Modifier.size(14.dp))
                pending != null -> Icon(Icons.Rounded.RemoveCircleOutline, null, tint = coder.muted, modifier = Modifier.size(14.dp))
                else -> Icon(Icons.Rounded.CheckCircleOutline, null, tint = coder.cacheGood, modifier = Modifier.size(14.dp))
            }
            Spacer(Modifier.width(8.dp))
            Text(
                headline + (repo?.let { " · $it" } ?: ""),
                style = Mono.small,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (errors > 0 && !inProgress) coder.warn else MaterialTheme.colorScheme.onSurface,
            )
            Icon(
                if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                null, tint = coder.muted, modifier = Modifier.size(16.dp),
            )
        }
        if (expanded) {
            Row(
                Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(start = 18.dp, end = 12.dp, bottom = 10.dp),
            ) {
                Box(Modifier.width(1.dp).fillMaxHeight().background(coder.border))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    item.calls.forEach { (call, result) ->
                        ToolRow(call, result, isActive = inProgress && call === pending?.first)
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolRow(call: ToolCall, result: ChatMessage.ToolResult?, isActive: Boolean) {
    var open by remember(call.id) { mutableStateOf(false) }
    val diff = remember(call.id) { diffFilesFor(call.name, call.args) }
    var showDiff by remember(call.id) { mutableStateOf(false) }
    if (showDiff && diff != null) DiffViewer(diff) { showDiff = false }
    val failed = result?.isError == true
    val stepIcon = when {
        failed -> Icons.Rounded.ErrorOutline
        result != null -> Icons.Rounded.CheckCircleOutline
        isActive -> Icons.Rounded.PlayCircleOutline
        else -> Icons.Rounded.AccountTree
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Row(
            Modifier.fillMaxWidth().clickable { if (diff != null) showDiff = true else open = !open },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isActive) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = coder.architect)
            } else {
                Icon(
                    stepIcon, null,
                    tint = when {
                        failed -> coder.warn
                        result != null -> coder.cacheGood
                        isActive -> coder.architect
                        else -> coder.muted
                    },
                    modifier = Modifier.size(14.dp),
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(call.name, style = Mono.small, color = coder.editor)
            Spacer(Modifier.width(8.dp))
            Text(summarize(call), style = Mono.tiny, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (diff != null) {
                TextButton(onClick = { showDiff = true }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                    Icon(Icons.Rounded.Difference, null, tint = coder.editor, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Diff'i görüntüle", style = MaterialTheme.typography.labelSmall, color = coder.editor)
                }
            }
        }
        if (diff != null && failed) Text(result!!.content.take(300), style = Mono.tiny, color = coder.warn)
        if (open) {
            Spacer(Modifier.size(4.dp))
            Text("Parametreler", style = MaterialTheme.typography.labelSmall, color = coder.muted)
            CodeBox(call.args.toString(2).take(6000))
            if (result != null) {
                Spacer(Modifier.size(4.dp))
                Text(if (result.isError) "Hata" else "Sonuç", style = MaterialTheme.typography.labelSmall,
                    color = if (result.isError) coder.warn else coder.muted)
                CodeBox(result.content.take(8000))
            }
        }
    }
}

@Composable
fun CodeBox(text: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = coder.codeBg,
        border = BorderStroke(1.dp, coder.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        SelectionContainer {
            Text(text, style = Mono.tiny,
                modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())
                    .horizontalScroll(rememberScrollState()).padding(8.dp))
        }
    }
}
