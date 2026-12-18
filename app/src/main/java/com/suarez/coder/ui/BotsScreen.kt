@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.bots.AttentionTriageFilter
import com.suarez.coder.bots.BoardTask
import com.suarez.coder.bots.BoardTaskStatus
import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotMissionStatus
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.BotSupervisorEngine
import com.suarez.coder.bots.BotWalletGuard
import com.suarez.coder.bots.MailMessage
import com.suarez.coder.bots.OmniBotProfile
import com.suarez.coder.bots.ProactiveBriefingEngine
import com.suarez.coder.bots.ResearcherBotProfile
import com.suarez.coder.bots.SupervisorDecision
import com.suarez.coder.bots.SupervisorDecisionType
import com.suarez.coder.bots.WorkerModelPolicy
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.llm.RoleBindingResolver
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraFacetSwitch
import com.suarez.coder.ui.components.TesseraLiveStatusPill
import com.suarez.coder.ui.components.TesseraSegmentedControl
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.components.tesseraSpatialCanvas
import com.suarez.coder.ui.motion.TesseraMotion
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.shader.AgslQualityMode
import com.suarez.coder.ui.shader.AuraState
import com.suarez.coder.ui.shader.ShaderTelemetryState
import com.suarez.coder.ui.shader.conicAura
import com.suarez.coder.ui.shader.rememberShaderTelemetryState
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.SapphireShapes
import com.suarez.coder.ui.theme.SapphireType
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun BotsScreen(
    vm: ChatViewModel,
    onOpenChatSession: (String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val ctx = LocalContext.current
    val profileStore = vm.botProfileStore
    val queueStore = vm.botQueueStore
    val engine =
        remember(profileStore, vm.botPlaybookStore, vm.botWalletGuard) {
            BotSupervisorEngine(
                profileStore = profileStore,
                playbookStore = vm.botPlaybookStore,
                walletGuard = vm.botWalletGuard,
                researchSkillLoader = vm.researchSkillLoader,
                researchReportStore = vm.researchReportStore,
            )
        }
    val taskBoard = vm.sharedTaskBoard
    val mailbox = vm.botMailbox

    var bots by remember { mutableStateOf<List<BotProfile>>(emptyList()) }
    var missions by remember { mutableStateOf<List<BotMission>>(emptyList()) }
    val boardTasks by taskBoard.stream.collectAsState()
    val roomMessages by mailbox.stream.collectAsState()
    val researchReports by vm.researchReportStore.stream.collectAsState()
    val dotJobs by vm.ongoingDotStore.stream.collectAsState()
    val ioScope = rememberCoroutineScope()
    var selectedBotId by remember(bots) { mutableStateOf(bots.firstOrNull()?.id.orEmpty()) }
    var ideaText by remember { mutableStateOf("") }
    var editingBot by remember { mutableStateOf<Pair<BotProfile, Boolean>?>(null) }
    var bindingBot by remember { mutableStateOf<BotProfile?>(null) }
    var reassignMission by remember { mutableStateOf<BotMission?>(null) }
    var manualRefresh by remember { mutableStateOf(0) }
    var activeTab by remember { mutableStateOf("BOTS") }

    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val rule = MaterialTheme.colorScheme.outlineVariant
    val isDark = LocalIsDark.current
    val haptic = LocalHapticFeedback.current
    val uriHandler = LocalUriHandler.current
    var inspectingProposal by remember { mutableStateOf<com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal?>(null) }
    val listState = rememberLazyListState()
    var filterMode by remember { mutableStateOf("ALL") }

    val boardSummary = remember(boardTasks) { boardTasks.groupingBy { it.status }.eachCount() }
    val unreadMailCount = remember(roomMessages) { roomMessages.count { !it.acked } }
    val briefingCard =
        remember(missions, researchReports, roomMessages, vm.evoParetoCandidates, vm.evoMetaCandidates, vm.evoAlphaRecords) {
            ProactiveBriefingEngine.buildBriefing(
                missions = missions,
                researchReports = researchReports,
                roomMessages = roomMessages,
                evolutionCandidates = vm.evoParetoCandidates,
                metaEvolutionCandidates = vm.evoMetaCandidates,
                alphaEvolveRecords = vm.evoAlphaRecords,
            )
        }
    val triageResult =
        remember(missions, boardTasks, roomMessages, bots) {
            AttentionTriageFilter.triage(missions, boardTasks, roomMessages, bots)
        }

    fun refreshAll() {
        manualRefresh++
    }

    LaunchedEffect(vm.botsVersion, manualRefresh) {
        val (pList, mList) =
            withContext(Dispatchers.IO) {
                profileStore.all() to queueStore.all()
            }
        bots = pList
        missions = mList
        if (bots.none { it.id == selectedBotId }) {
            selectedBotId = bots.firstOrNull()?.id.orEmpty()
        }
    }

    // Resume any bots left queued (e.g. after process death) whenever this screen appears.
    LaunchedEffect(Unit) {
        vm.botPool.kick()
        vm.refreshEvolution()
    }

    val activeMissions =
        missions
            .filter {
                it.status != BotMissionStatus.COMPLETED && it.status != BotMissionStatus.CANCELLED
            }.reversed()
    val completedMissions =
        missions
            .filter {
                it.status == BotMissionStatus.COMPLETED
            }.reversed()

    val telemetryState = rememberShaderTelemetryState(vm.settings)
    LaunchedEffect(vm.settingsVersion) { telemetryState.qualityMode = vm.settings.agslQualityMode }
    val activeAura =
        when {
            activeMissions.any { it.status == BotMissionStatus.WAITING_ARCHITECT } -> AuraState.ARCHITECT_TAKEOVER

            activeMissions.any {
                it.status == BotMissionStatus.RUNNING || it.status == BotMissionStatus.CONFIGURING
            } -> AuraState.BOTS_ACTIVE

            else -> AuraState.IDLE
        }
    val runningJobsCount =
        activeMissions.count {
            it.status == BotMissionStatus.RUNNING || it.status == BotMissionStatus.CONFIGURING ||
                it.status == BotMissionStatus.WAITING_ARCHITECT
        }
    LaunchedEffect(activeAura, runningJobsCount) {
        telemetryState.syncActiveJobs(
            activeJobs = runningJobsCount,
            running = runningJobsCount > 0,
            architectTakeover = activeAura == AuraState.ARCHITECT_TAKEOVER,
        )
    }
    val scrollOffset by remember {
        derivedStateOf { listState.firstVisibleItemIndex * 0.14f + (listState.firstVisibleItemScrollOffset / 1800f) }
    }

    val shownActiveMissions =
        remember(activeMissions, filterMode) {
            when (filterMode) {
                "APPROVAL" -> activeMissions.filter { it.status == BotMissionStatus.PAUSED_FOR_USER }
                "DONE" -> emptyList()
                else -> activeMissions
            }
        }
    val shownCompletedMissions =
        remember(completedMissions, filterMode) {
            when (filterMode) {
                "ACTIVE", "APPROVAL" -> emptyList()
                else -> completedMissions
            }
        }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .tesseraSpatialCanvas(isDark, telemetryState, scrollOffset = scrollOffset, aura = activeAura),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding(),
        ) {
            BotsReadableHeader(
                telemetry = telemetryState,
                vm = vm,
                onNewBot = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    val fresh =
                        BotProfile(
                            name = "Yeni Bot",
                            roleInstruction = "Fikri teknik göreve çevir, test yaz ve PR aç.",
                            defaultRepo = vm.settings.defaultRepo,
                        )
                    editingBot = fresh to true
                },
                onOpenSettings = onOpenSettings,
                settingsTint = dim,
            )

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().testTag("bots_lazy_list"),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 120.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Tek katmanlı sekme çubuğu: her sekme yalnızca kendi içeriğini gösterir.
                item(key = "bots-primary-segmented") {
                    TesseraSegmentedControl(
                        options =
                            listOf(
                                "BOTS" to "Botlar",
                                "GOREVLER" to "Görevler",
                                "RAPORLAR" to "Raporlar",
                                "EVO" to "Evrim",
                            ),
                        selectedKey = activeTab,
                        onSelect = { activeTab = it },
                        accentColor = TesseraSpatialPalette.BotsFg,
                    )
                }

                if (activeTab == "EVO") {
                    item(key = "evo-briefing") {
                        ProactiveBriefingCard(
                            briefing = briefingCard,
                            onTestNotification = { vm.triggerBriefingNotificationNow() },
                            onApproveEvolutionCandidate = { id -> vm.approveEvolutionCandidate(id) },
                            onRejectEvolutionCandidate = { id -> vm.rejectEvolutionCandidate(id) },
                            activeProposals = vm.evoActiveProposals,
                            showInlineEvolutionCards = false,
                        )
                    }
                    item(key = "evo-judge-header") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "Evrim Adayları (${vm.evoActiveProposals.size})",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = ink,
                                )
                                vm.evoJudgeNote?.takeIf { it.isNotBlank() }?.let { note ->
                                    Text(note, style = Mono.micro, color = dim)
                                }
                            }
                            OutlinedButton(
                                onClick = { vm.runEvolutionTriageJudgeNow(forceRejudge = true) },
                                enabled = !vm.evoJudgeBusy,
                                border = BorderStroke(0.7.dp, TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.45f)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    if (vm.evoJudgeBusy) "Hakem Değerlendiriyor..." else "Adayları Hakeme İncelet",
                                    style = Mono.micro,
                                    color = TesseraSpatialPalette.PrimaryBlue,
                                )
                            }
                        }
                    }
                    if (vm.evoActiveProposals.isNotEmpty()) {
                        items(
                            items = vm.evoActiveProposals,
                            key = { it.proposalId },
                        ) { evo ->
                            EvolutionProposalCard(
                                proposal = evo,
                                darkSapphireSurface = false,
                                onInspectDiff = { inspectingProposal = evo },
                                onApprovePr = { vm.approveEvolutionCandidate(evo.proposalId) },
                                onReject = { vm.rejectEvolutionCandidate(evo.proposalId) },
                            )
                        }
                    } else {
                        item(key = "evo-empty") {
                            TesseraSurfaceCard {
                                Column(
                                    modifier = Modifier.padding(18.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        TesseraDuotoneIcon(
                                            icon = Icons.Outlined.AutoAwesome,
                                            tone = TesseraTone.SETTINGS,
                                        )
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                "Evrim Adayları (Pareto & HyperAgent V3)",
                                                style = MaterialTheme.typography.titleSmall,
                                                color = ink,
                                            )
                                            Text(
                                                "allowAutoMerge = false · İnsan Onayı Zorunlu",
                                                style = Mono.micro,
                                                color = TesseraSpatialPalette.BotsFg,
                                            )
                                        }
                                    }
                                    Text(
                                        "Yeni öz-gelişim adayları ve Selection vs Held-Out doğrulama farkları hazır olduğunda burada Diff İncele / PR Onayla kartları olarak görünür.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = dim,
                                    )
                                }
                            }
                        }
                    }
                    if (vm.evoOpenedPrs.isNotEmpty()) {
                        item(key = "evo-opened-prs-header") {
                            Text(
                                "Açılan Evrim PR'ları (${vm.evoOpenedPrs.size})",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = ink,
                            )
                        }
                        items(
                            items = vm.evoOpenedPrs,
                            key = { "opened-${it.proposalId}-${it.prNumber}" },
                        ) { openedPr ->
                            OpenedEvolutionPrCard(
                                pr = openedPr,
                                onOpenUrl = { url -> uriHandler.openUri(url) },
                            )
                        }
                    }
                    if (vm.evoAutoRejectedProposals.isNotEmpty()) {
                        item(key = "evo-auto-rejected") {
                            AutoRejectedProposalsSection(items = vm.evoAutoRejectedProposals)
                        }
                    }
                } else if (activeTab == "GOREVLER") {
                    item(key = "tab-tasks") {
                        TransparentTasksAndDotsSection(
                            boardTasks = boardTasks,
                            bots = bots,
                            dotJobs = dotJobs,
                            dotStore = vm.ongoingDotStore,
                            defaultRepo = vm.settings.defaultRepo,
                            onRefresh = { refreshAll() },
                        )
                    }
                    item(key = "tab-playbooks") {
                        TransparentPlaybooksSection(
                            bots = bots,
                            playbookStore = vm.botPlaybookStore,
                        )
                    }
                } else if (activeTab == "RAPORLAR") {
                    item(key = "tab-reports") {
                        TransparentResearchReportsSection(
                            reports = researchReports,
                            skillLoader = vm.researchSkillLoader,
                            reportStore = vm.researchReportStore,
                            onSyncSkills = { cb -> vm.syncResearchSkills(cb) },
                            onRefresh = { refreshAll() },
                        )
                    }
                } else {
                    item(key = "pr-ci-radar") {
                        OpenPrCiRadarCard(vm = vm)
                    }
                    // 0a. Proactive Morning/Evening Briefing Card (Claude Duet)
                    item(key = "proactive-briefing") {
                        ProactiveBriefingCard(
                            briefing = briefingCard,
                            onTestNotification = { vm.triggerBriefingNotificationNow() },
                            onApproveEvolutionCandidate = { id -> vm.approveEvolutionCandidate(id) },
                            onRejectEvolutionCandidate = { id -> vm.rejectEvolutionCandidate(id) },
                            activeProposals = vm.evoActiveProposals,
                        )
                    }

                    // 0. 5-Slot Live Telemetry Strip
                    item(key = "parallel-slots") {
                        ParallelSlotsTelemetryStrip(
                            activeMissions = activeMissions,
                            bots = bots,
                            qualityMode = telemetryState.qualityMode,
                            pulseSec = { telemetryState.frameTimeSec.toFloat() },
                            clockRunning = telemetryState.clockRunning,
                        )
                    }

                    // 0b. Scrollable Filter Pills
                    item(key = "filter-pills") {
                        val filterOptions =
                            listOf(
                                "ALL" to "Tümü (${activeMissions.size + completedMissions.size})",
                                "ACTIVE" to "Aktif (${activeMissions.size})",
                                "APPROVAL" to "Onay (${activeMissions.count { it.status == BotMissionStatus.PAUSED_FOR_USER }})",
                                "DONE" to "Tamamlanan (${completedMissions.size})",
                            )
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            filterOptions.forEach { (key, label) ->
                                val selected = filterMode == key
                                val accent = if (selected) TesseraSpatialPalette.BotsFg else MaterialTheme.colorScheme.onSurface
                                Surface(
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        filterMode = key
                                    },
                                    shape = CircleShape,
                                    color =
                                        if (selected) {
                                            TesseraTone.BOTS.containerColor(
                                                isDark,
                                            )
                                        } else {
                                            (if (isDark) SapphirePalette.Panel else Color.White.copy(alpha = 0.86f))
                                        },
                                    border =
                                        BorderStroke(
                                            0.6.dp,
                                            if (selected) TesseraSpatialPalette.BotsFg.copy(alpha = 0.35f) else coder.border,
                                        ),
                                    modifier = Modifier.pressScale(hapticOnPress = false),
                                ) {
                                    Text(
                                        label,
                                        style =
                                            MaterialTheme.typography.labelMedium.copy(
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            ),
                                        color = accent,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                    )
                                }
                            }
                        }
                    }
                    // 1. Mission Launch Box
                    item(key = "launch-box") {
                        Surface(
                            shape = SapphireShapes.CardShape,
                            color = if (isDark) SapphirePalette.Panel else MaterialTheme.colorScheme.surface,
                            border = BorderStroke(0.5.dp, if (isDark) SapphirePalette.SpecularRim else rule),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(
                                    "Yeni Otonom Görev Başlat",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = ink,
                                )
                                OutlinedTextField(
                                    value = ideaText,
                                    onValueChange = { ideaText = it },
                                    placeholder = { Text(stringResource(R.string.ui_fikrini_yaz_or_ayarlara_disa_aktarma_ekl)) },
                                    minLines = 2,
                                    maxLines = 4,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Row(
                                    modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    bots.forEach { bot ->
                                        FilterChip(
                                            selected = bot.id == selectedBotId,
                                            onClick = { selectedBotId = bot.id },
                                            label = { Text(bot.name, style = Mono.tiny) },
                                        )
                                    }
                                }
                                if (selectedBotId == OmniBotProfile.BOT_ID && ideaText.isNotBlank()) {
                                    // Routing reads the bot store from disk: computed on IO while typing, not per keystroke on main.
                                    val omniPreviewState by produceState<com.suarez.coder.omni.OmniRoutingDecision?>(null, ideaText, bots, vm.activeSessionTarget) {
                                        kotlinx.coroutines.delay(150)
                                        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { vm.previewOmniRoute(ideaText) }.getOrNull() }
                                    }
                                    val omniPreview = omniPreviewState
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.12f),
                                        border = BorderStroke(0.6.dp, TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.45f)),
                                        modifier = Modifier.fillMaxWidth().testTag("omni_launch_preview"),
                                    ) {
                                        Text(
                                            "✦ ${omniPreview?.chipSummary() ?: "..."}",
                                            style = Mono.micro,
                                            color = TesseraSpatialPalette.PrimaryBlue,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        )
                                    }
                                }
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                    Button(
                                        enabled = ideaText.isNotBlank() && selectedBotId.isNotBlank(),
                                        onClick = {
                                            val bot = bots.firstOrNull { it.id == selectedBotId } ?: return@Button
                                            val idea = ideaText.trim()
                                            val repo = vm.settings.defaultRepo
                                            ideaText = ""
                                            if (OmniBotProfile.isOmni(bot)) {
                                                vm.launchOmniBotMission(
                                                    idea = idea,
                                                    onOpenChatSession = onOpenChatSession,
                                                )
                                                refreshAll()
                                                return@Button
                                            }
                                            ioScope.launch(Dispatchers.IO) {
                                                val brief = engine.buildWorkerBrief(bot, idea, repo)
                                                val mission =
                                                    BotMission(
                                                        botId = bot.id,
                                                        userIdea = idea,
                                                        status = BotMissionStatus.QUEUED,
                                                        branchName = "${bot.branchPrefix}mission-${System.currentTimeMillis() % 10000}",
                                                        repo = repo,
                                                        decisionLog =
                                                            listOf(
                                                                SupervisorDecision(
                                                                    type = SupervisorDecisionType.CONTINUE,
                                                                    summary = "Görev brifi hazırlandı (${brief.length} karakter).",
                                                                ),
                                                            ),
                                                    )
                                                queueStore.enqueue(mission)
                                                mailbox.post(
                                                    toBotId = bot.id,
                                                    fromBotId = "user",
                                                    body = "Yeni görev atandı: ${idea.take(120)}",
                                                    missionId = mission.missionId,
                                                )
                                                withContext(Dispatchers.Main) {
                                                    vm.createBotChatSession(mission.linkedChatId, mission.userIdea, brief, repo)
                                                    refreshAll()
                                                }
                                                vm.botPool.kick()
                                            }
                                        },
                                        colors =
                                            ButtonDefaults.buttonColors(
                                                containerColor = MaterialTheme.colorScheme.inverseSurface,
                                                contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                                            ),
                                    ) {
                                        Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.ui_baslat))
                                    }
                                }
                            }
                        }
                    }

                    // 2. Bot Profiles
                    item(key = "bots-header") {
                        Text(
                            "Bot Profilleri (${bots.size})",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = ink,
                        )
                    }
                    items(bots, key = { "bot-${it.id}" }) { bot ->
                        BotProfileCard(
                            bot = bot,
                            settings = vm.settings,
                            onEdit = { editingBot = bot to false },
                            onLockApi = { bindingBot = bot },
                            onToggleLock = { checked ->
                                val cur = bot.endpointBinding
                                if (cur == null || cur.modelId.isBlank()) {
                                    bindingBot = bot
                                } else {
                                    ioScope.launch(Dispatchers.IO) {
                                        profileStore.save(
                                            bot.copy(endpointBinding = cur.copy(locked = checked)).sanitized(),
                                        )
                                        withContext(Dispatchers.Main) { refreshAll() }
                                    }
                                }
                            },
                            onDuplicate = {
                                ioScope.launch(Dispatchers.IO) {
                                    profileStore.duplicate(bot.id)
                                    withContext(Dispatchers.Main) { refreshAll() }
                                }
                            },
                            onOpenOmniChat =
                                if (OmniBotProfile.isOmni(bot)) {
                                    {
                                        vm.openOmniChat()
                                        onOpenChatSession(OmniBotProfile.CHAT_SESSION_ID)
                                    }
                                } else {
                                    null
                                },
                        )
                    }

                    // 2b. Live Bot Group Room (Always visible for @mention routing, Attention Triage & inline Wallet Cards)
                    item(key = "board-badges") {
                        BotGroupRoomCard(
                            boardSummary = boardSummary,
                            boardTasks = boardTasks,
                            roomMessages = roomMessages,
                            triageResult = triageResult,
                            unreadMailCount = unreadMailCount,
                            bots = bots,
                            onSendMention = { msg -> vm.sendBotRoomMention(msg) },
                            onShareTranscript = {
                                vm.shareBotRoomTranscript(roomMessages.map { (it.fromBotId.ifBlank { "bot" }) to it.body })
                            },
                            onPickPhotos = { vm.addImages(it) },
                            onPickDocuments = { vm.addDocuments(it) },
                            attachmentCount = vm.attachments.size,
                            docNames = vm.docs.map { it.name },
                            onIncreaseWalletLimit = { botId, missionId -> vm.increaseBotWalletLimit(botId, missionId) },
                            onStopWalletMission = { msg ->
                                ioScope.launch(Dispatchers.IO) {
                                    mailbox.ack(msg.id)
                                    if (msg.missionId.isNotBlank()) queueStore.stop(msg.missionId)
                                    withContext(Dispatchers.Main) { refreshAll() }
                                }
                            },
                            onMarkAllRead = {
                                ioScope.launch(Dispatchers.IO) {
                                    roomMessages.filter { !it.acked }.forEach { mailbox.ack(it.id) }
                                }
                            },
                        )
                    }

                    // 3. Active / Live Missions
                    if (shownActiveMissions.isNotEmpty()) {
                        item(key = "active-header") {
                            Text(
                                "Canlı Görevler (${shownActiveMissions.size})",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = ink,
                            )
                        }
                        items(shownActiveMissions, key = { "live-${it.missionId}" }) { mission ->
                            val bot = bots.firstOrNull { it.id == mission.botId }
                            LiveMissionCard(
                                mission = mission,
                                bot = bot,
                                qualityMode = telemetryState.qualityMode,
                                onPause = {
                                    ioScope.launch(Dispatchers.IO) {
                                        queueStore.pause(mission.missionId)
                                        withContext(Dispatchers.Main) { refreshAll() }
                                    }
                                },
                                onResume = {
                                    ioScope.launch(Dispatchers.IO) {
                                        queueStore.resume(mission.missionId)
                                        vm.botPool.kick()
                                        withContext(Dispatchers.Main) { refreshAll() }
                                    }
                                },
                                onApprove = {
                                    ioScope.launch(Dispatchers.IO) {
                                        if (mission.pauseOptions.contains(BotWalletGuard.OPTION_INCREASE_LIMIT)) {
                                            vm.increaseBotWalletLimit(mission.botId, mission.missionId)
                                        } else {
                                            queueStore.resume(mission.missionId)
                                            mailbox.post(
                                                toBotId = mission.botId,
                                                fromBotId = "user",
                                                body = "Onaylandı: kullanıcı devam izni verdi.",
                                                missionId = mission.missionId,
                                            )
                                            vm.botPool.kick()
                                        }
                                        withContext(Dispatchers.Main) { refreshAll() }
                                    }
                                },
                                onReject = {
                                    ioScope.launch(Dispatchers.IO) {
                                        queueStore.stop(mission.missionId)
                                        mailbox.post(
                                            toBotId = mission.botId,
                                            fromBotId = "user",
                                            body = "Reddedildi: görev kullanıcı tarafından durduruldu.",
                                            missionId = mission.missionId,
                                        )
                                        withContext(Dispatchers.Main) { refreshAll() }
                                    }
                                },
                                onAskArchitect = {
                                    ioScope.launch(Dispatchers.IO) {
                                        val reason = mission.pauseReason ?: mission.userIdea
                                        mailbox.post(
                                            toBotId = "architect",
                                            fromBotId = mission.botId,
                                            body = "Kilitli Mimar sorusu: ${reason.take(180)}",
                                            missionId = mission.missionId,
                                        )
                                        queueStore.update(
                                            mission.copy(
                                                decisionLog =
                                                    mission.decisionLog +
                                                        SupervisorDecision(
                                                            type = SupervisorDecisionType.ASK_LOCKED_ARCHITECT,
                                                            summary = "Satır içi onay kartından kilitli mimara soruldu.",
                                                        ),
                                            ),
                                        )
                                        withContext(Dispatchers.Main) {
                                            refreshAll()
                                            onOpenChatSession(mission.linkedChatId)
                                        }
                                    }
                                },
                                onStop = {
                                    ioScope.launch(Dispatchers.IO) {
                                        queueStore.stop(mission.missionId)
                                        withContext(Dispatchers.Main) { refreshAll() }
                                    }
                                },
                                onReassign = { reassignMission = mission },
                                onOpenChat = { onOpenChatSession(mission.linkedChatId) },
                            )
                        }
                    }

                    // 4. Completed Mission Reports
                    if (shownCompletedMissions.isNotEmpty()) {
                        item(key = "done-header") {
                            Text(
                                "Tamamlanan Raporlar (${shownCompletedMissions.size})",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = ink,
                            )
                        }
                        items(shownCompletedMissions, key = { "done-${it.missionId}" }) { mission ->
                            val bot = bots.firstOrNull { it.id == mission.botId }
                            CompletedMissionCard(
                                mission = mission,
                                bot = bot,
                                onOpenChat = { onOpenChatSession(mission.linkedChatId) },
                                onOpenUrl = { url -> uriHandler.openUri(url) },
                            )
                        }
                    }
                } // activeTab == "BOTS"
            }
        }
    } // Background Spatial Box

    inspectingProposal?.let { card ->
        EvolutionDiffInspectDialog(
            proposal = card,
            onOpenUrl = { url -> uriHandler.openUri(url) },
            onDismiss = { inspectingProposal = null },
        )
    }

    // Bot Editor Bottom Sheet
    editingBot?.let { (bot, isNew) ->
        ModalBottomSheet(
            onDismissRequest = { editingBot = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            SystemBarsEffect()
            BotEditorSheet(
                initial = bot,
                isNew = isNew,
                onSave = { updated ->
                    editingBot = null
                    ioScope.launch(Dispatchers.IO) {
                        profileStore.save(updated)
                        withContext(Dispatchers.Main) { refreshAll() }
                    }
                },
                onDelete =
                    if (!isNew) {
                        {
                            editingBot = null
                            ioScope.launch(Dispatchers.IO) {
                                profileStore.delete(bot.id)
                                withContext(Dispatchers.Main) { refreshAll() }
                            }
                        }
                    } else {
                        null
                    },
                onDismiss = { editingBot = null },
            )
        }
    }

    // API / Model Lock Bottom Sheet
    bindingBot?.let { bot ->
        ModalBottomSheet(
            onDismissRequest = { bindingBot = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            SystemBarsEffect()
            BotEndpointBindingSheet(
                bot = bot,
                vm = vm,
                onSave = { nextBinding ->
                    bindingBot = null
                    ioScope.launch(Dispatchers.IO) {
                        profileStore.save(bot.copy(endpointBinding = nextBinding).sanitized())
                        withContext(Dispatchers.Main) { refreshAll() }
                    }
                },
                onDismiss = { bindingBot = null },
            )
        }
    }

    // Reassign Dialog
    reassignMission?.let { mission ->
        AlertDialog(
            onDismissRequest = { reassignMission = null },
            title = { Text(stringResource(R.string.ui_gorevi_yeniden_ata)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    bots.forEach { bot ->
                        OutlinedButton(
                            onClick = {
                                reassignMission = null
                                ioScope.launch(Dispatchers.IO) {
                                    queueStore.reassign(mission.missionId, bot.id)
                                    vm.botPool.kick()
                                    withContext(Dispatchers.Main) { refreshAll() }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            border = BorderStroke(1.dp, rule),
                        ) {
                            Text(bot.name, style = Mono.small, color = ink)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { reassignMission = null }) { Text(stringResource(R.string.ui_kapat)) }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BotProfileCard(
    bot: BotProfile,
    settings: com.suarez.coder.data.Settings,
    onEdit: () -> Unit,
    onLockApi: () -> Unit,
    onToggleLock: (Boolean) -> Unit,
    onDuplicate: () -> Unit,
    onOpenOmniChat: (() -> Unit)? = null,
) {
    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val rule = MaterialTheme.colorScheme.outlineVariant
    val binding = bot.endpointBinding
    val freeGuardActive = bot.workerModelPolicy == WorkerModelPolicy.FREE_ONLY || settings.freeOnlyMode
    val paidInFreeMode =
        binding != null && binding.modelId.isNotBlank() && freeGuardActive &&
            !RoleBindingResolver.isFreeEndpoint(settings, binding)

    TesseraSurfaceCard(
        borderColor = if (paidInFreeMode) TesseraSpatialPalette.WarningAmber.copy(alpha = 0.55f) else null,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                TesseraDuotoneIcon(
                    icon = Icons.Outlined.SmartToy,
                    tone = TesseraTone.BOTS,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        bot.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // Handle ve salt-okunur rozeti whole-pill olarak sarar; kelime ortasından kırılmaz.
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        WholeWordPill(bot.handle, TesseraSpatialPalette.PrimaryBlue)
                        if (OmniBotProfile.isOmni(bot)) {
                            WholeWordPill("Omni Router", TesseraSpatialPalette.PrimaryBlue)
                        }
                        if (bot.readOnly) {
                            WholeWordPill("Salt-Okunur", TesseraSpatialPalette.SuccessEmerald)
                        }
                    }
                    Text(
                        String.format(
                            Locale.US,
                            "%s · $%.2f (Günlük $%.2f) · %d tur · %s",
                            bot.workerModelPolicy.label,
                            bot.maxBudgetUsd,
                            bot.dailyUsdCap,
                            bot.maxSupervisorTurns,
                            bot.branchPrefix,
                        ),
                        style = Mono.tiny,
                        color = dim,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TesseraFacetSwitch(
                    checked = binding?.locked == true,
                    onCheckedChange = onToggleLock,
                    activeColor = TesseraSpatialPalette.BotsFg,
                    contentDescription = "${bot.name} API Kilidi",
                )
                IconButton(onClick = onDuplicate, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = "Kopyala", tint = dim, modifier = Modifier.size(16.dp))
                }
            }
            // Active Provider + Lock Badge + Paid-in-FreeOnly Warning Badge
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val badgeAccent =
                    when {
                        binding == null || binding.modelId.isBlank() -> dim
                        binding.locked -> SapphirePalette.SapphireAccent
                        else -> Color(0xFF10B981)
                    }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = badgeAccent.copy(alpha = 0.14f),
                    border = BorderStroke(0.8.dp, badgeAccent.copy(alpha = 0.45f)),
                ) {
                    Row(
                        Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            if (binding?.locked == true) Icons.Outlined.Lock else Icons.Outlined.LockOpen,
                            contentDescription = null,
                            tint = badgeAccent,
                            modifier = Modifier.size(12.dp),
                        )
                        Text(
                            if (binding != null && binding.modelId.isNotBlank()) {
                                "${binding.badgeLabel()} · ${shortModel(binding.modelId)}"
                            } else {
                                "Rol Varsayılanı"
                            },
                            style = Mono.micro,
                            color = badgeAccent,
                        )
                    }
                }
                if (paidInFreeMode) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xFFFBBF24).copy(alpha = 0.16f),
                        border = BorderStroke(0.8.dp, Color(0xFFFBBF24).copy(alpha = 0.65f)),
                    ) {
                        Row(
                            Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                Icons.Outlined.WarningAmber,
                                contentDescription = null,
                                tint = Color(0xFFFBBF24),
                                modifier = Modifier.size(12.dp),
                            )
                            Text(stringResource(R.string.ui_ucretsiz_modda_parali_api), style = Mono.micro, color = Color(0xFFFBBF24))
                        }
                    }
                }
            }
            if (bot.roleInstruction.isNotBlank()) {
                Text(
                    bot.roleInstruction,
                    style = MaterialTheme.typography.bodySmall,
                    color = dim,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (onOpenOmniChat != null) {
                    OutlinedButton(
                        onClick = onOpenOmniChat,
                        border = BorderStroke(1.dp, TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.55f)),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("omni_open_chat_button"),
                    ) {
                        Icon(
                            Icons.Outlined.AutoAwesome,
                            contentDescription = null,
                            tint = TesseraSpatialPalette.PrimaryBlue,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.ui_omni_sohbet), style = Mono.micro, color = TesseraSpatialPalette.PrimaryBlue)
                    }
                }
                OutlinedButton(
                    onClick = onLockApi,
                    border = BorderStroke(1.dp, SapphirePalette.SapphireAccent.copy(alpha = 0.55f)),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Icon(
                        Icons.Outlined.Lock,
                        contentDescription = null,
                        tint = SapphirePalette.SapphireAccent,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.ui_api_model_kilitle), style = Mono.micro, color = SapphirePalette.SapphireAccent)
                }
                OutlinedButton(
                    onClick = onEdit,
                    border = BorderStroke(1.dp, rule),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Icon(Icons.Outlined.Tune, contentDescription = null, tint = ink, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.ui_ayarlar_duzenle), style = Mono.micro, color = ink)
                }
            }
        }
    }
}

@Composable
private fun BotEndpointBindingSheet(
    bot: BotProfile,
    vm: ChatViewModel,
    onSave: (RoleEndpointBinding?) -> Unit,
    onDismiss: () -> Unit,
) {
    val s = vm.settings
    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val rule = MaterialTheme.colorScheme.outlineVariant

    val initialBinding = bot.endpointBinding
    var selectedProvider by remember(bot.id, initialBinding) {
        mutableStateOf(initialBinding?.provider ?: s.provider)
    }
    var modelId by remember(bot.id, initialBinding) {
        mutableStateOf(initialBinding?.modelId ?: s.modelFor(initialBinding?.provider ?: s.provider))
    }
    var locked by remember(bot.id, initialBinding) {
        mutableStateOf(initialBinding?.locked ?: true)
    }
    var effort by remember(bot.id, initialBinding) {
        mutableStateOf(initialBinding?.effortOverride ?: "auto")
    }
    var modelSearch by remember(bot.id, selectedProvider) { mutableStateOf("") }

    val botFreeOnly = bot.workerModelPolicy == WorkerModelPolicy.FREE_ONLY
    val globalFreeOnly = s.freeOnlyMode
    val freeGuard = botFreeOnly || globalFreeOnly
    val isPaidChoice = modelId.isNotBlank() && !RoleBindingResolver.isFreeEndpoint(s, selectedProvider, modelId)
    val allCandidates = remember(selectedProvider, vm.settingsVersion) { vm.modelOptionsFor(selectedProvider) }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.ui_api_model_kilitle), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = ink)
                Text("${bot.name} (${bot.handle})", style = Mono.tiny, color = SapphirePalette.SapphireAccent)
            }
            IconButton(onClick = onDismiss) {
                Icon(Icons.Outlined.Close, contentDescription = "Kapat", tint = dim)
            }
        }

        if (bot.readOnly) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = TesseraSpatialPalette.SuccessEmerald.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, TesseraSpatialPalette.SuccessEmerald.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    Modifier.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        Icons.Outlined.Lock,
                        contentDescription = null,
                        tint = TesseraSpatialPalette.SuccessEmerald,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        "ResearcherBot salt-okunur (readOnly=true) araç yasağı seçilen API'den bağımsız olarak korunur.",
                        style = Mono.tiny,
                        color = TesseraSpatialPalette.SuccessEmerald,
                    )
                }
            }
        }

        if (freeGuard) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = (if (isPaidChoice) Color(0xFFFBBF24) else SapphirePalette.SapphireAccent).copy(alpha = 0.14f),
                border = BorderStroke(1.dp, (if (isPaidChoice) Color(0xFFFBBF24) else SapphirePalette.SapphireAccent).copy(alpha = 0.55f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    Modifier.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        if (isPaidChoice) Icons.Outlined.WarningAmber else Icons.Outlined.Lock,
                        contentDescription = null,
                        tint = if (isPaidChoice) Color(0xFFFBBF24) else SapphirePalette.SapphireAccent,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        if (isPaidChoice) {
                            "Uyarı: Bu bot FREE_ONLY modunda ancak paralı bir API/model seçtiniz. Kilitlerseniz bütçe harcayabilir (global Free-Only açıksa engellenir)."
                        } else {
                            "Ücretsiz Mod aktif: yalnızca OpenRouter :free, NVIDIA NIM, AMD Token Lab ücretsiz katman veya \$0 modeller önerilir."
                        },
                        style = Mono.tiny,
                        color = if (isPaidChoice) Color(0xFFFBBF24) else ink,
                    )
                }
            }
        }

        Text(stringResource(R.string.ui_saglayici_api), style = MaterialTheme.typography.labelMedium, color = dim)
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
                        val pool = vm.modelOptionsFor(p)
                        modelId =
                            if (freeGuard) {
                                pool.firstOrNull { RoleBindingResolver.isFreeEndpoint(s, p, it) } ?: s.modelFor(p)
                            } else {
                                s.modelFor(p)
                            }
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

        if (s.keyFor(selectedProvider).isBlank()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = coder.warn, modifier = Modifier.size(14.dp))
                Text(stringResource(R.string.uif_api_anahtari_ayarlar_da_girilmemis, selectedProvider.label), style = Mono.tiny, color = coder.warn)
            }
        }

        OutlinedTextField(
            value = modelId,
            onValueChange = { modelId = it },
            label = { Text(stringResource(R.string.uif_model_kimligi, selectedProvider.label)) },
            singleLine = true,
            textStyle = Mono.small,
            modifier = Modifier.fillMaxWidth(),
        )

        if (allCandidates.size > 5) {
            OutlinedTextField(
                value = modelSearch,
                onValueChange = { modelSearch = it },
                placeholder = { Text(stringResource(R.string.ui_katalogda_model_ara)) },
                singleLine = true,
                textStyle = Mono.tiny,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        val shownCandidates =
            allCandidates
                .filter { modelSearch.isBlank() || it.contains(modelSearch.trim(), ignoreCase = true) }
                .sortedByDescending { RoleBindingResolver.isFreeEndpoint(s, selectedProvider, it) }
                .take(24)

        if (shownCandidates.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                shownCandidates.forEach { m ->
                    val isFreeM = RoleBindingResolver.isFreeEndpoint(s, selectedProvider, m)
                    FilterChip(
                        selected = modelId == m,
                        onClick = { modelId = m },
                        label = {
                            Text(
                                if (isFreeM && freeGuard) "$m (Ücretsiz)" else m,
                                style = Mono.micro,
                            )
                        },
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.ui_bu_api_modeli_kilitle), style = MaterialTheme.typography.bodyMedium, color = ink)
                Text(stringResource(R.string.ui_kilitliyken_yonlendirici_veya_rol_varsay), style = Mono.tiny, color = dim)
            }
            TesseraFacetSwitch(
                checked = locked,
                onCheckedChange = { locked = it },
                activeColor = TesseraSpatialPalette.BotsFg,
                contentDescription = "Bu API & Modeli Kilitle",
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.ui_efor), style = Mono.tiny, color = dim)
            listOf("auto" to "Oto", "minimal" to "minimal", "low" to "low", "medium" to "medium", "high" to "high").forEach { (k, lbl) ->
                FilterChip(
                    selected = effort == k,
                    onClick = { effort = k },
                    label = { Text(lbl, style = Mono.micro) },
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (initialBinding != null) {
                OutlinedButton(
                    onClick = { onSave(null) },
                    border = BorderStroke(1.dp, rule),
                ) {
                    Text(stringResource(R.string.ui_varsayilana_don), style = Mono.micro, color = dim)
                }
            }
            Spacer(Modifier.weight(1f))
            OutlinedButton(onClick = onDismiss, border = BorderStroke(1.dp, rule)) {
                Text(stringResource(R.string.ui_vazgec), color = ink)
            }
            Button(
                enabled = modelId.isNotBlank(),
                onClick = {
                    onSave(
                        RoleEndpointBinding(
                            provider = selectedProvider,
                            modelId = modelId.trim(),
                            effortOverride = effort.takeIf { it != "auto" },
                            locked = locked,
                        ).normalized(),
                    )
                },
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.inverseSurface,
                        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                    ),
            ) {
                Text(stringResource(R.string.ui_kaydet))
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun WholeWordPill(
    text: String,
    accent: Color,
) {
    Surface(shape = RoundedCornerShape(50), color = accent.copy(alpha = 0.14f)) {
        Text(
            text,
            style = Mono.micro,
            color = accent,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun MissionStatusPill(status: BotMissionStatus) {
    val (label, accent) =
        when (status) {
            BotMissionStatus.RUNNING, BotMissionStatus.CONFIGURING -> status.label to TesseraSpatialPalette.SuccessEmerald
            BotMissionStatus.WAITING_ARCHITECT, BotMissionStatus.PAUSED_FOR_USER -> status.label to TesseraSpatialPalette.WarningAmber
            BotMissionStatus.FAILED -> status.label to TesseraSpatialPalette.AlertCoral
            BotMissionStatus.COMPLETED -> status.label to TesseraSpatialPalette.PrimaryBlue
            BotMissionStatus.CANCELLED -> status.label to MaterialTheme.colorScheme.onSurfaceVariant
            BotMissionStatus.QUEUED -> status.label to TesseraSpatialPalette.AccentAzure
        }
    Surface(shape = RoundedCornerShape(50), color = accent.copy(alpha = 0.16f)) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = accent,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun BotsReadableHeader(
    vm: ChatViewModel,
    telemetry: ShaderTelemetryState,
    onNewBot: () -> Unit,
    onOpenSettings: () -> Unit,
    settingsTint: Color,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TesseraDuotoneIcon(icon = Icons.Outlined.SmartToy, tone = TesseraTone.BOTS)
            Text(
                "Botlar",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
                modifier = Modifier.widthIn(min = 84.dp),
            )
            Spacer(Modifier.weight(1f))
            TesseraLiveStatusPill(
                vm = vm,
                telemetry = telemetry,
                modifier = Modifier.widthIn(max = 112.dp),
            )
            IconButton(onClick = onNewBot, modifier = Modifier.size(36.dp).pressScale(hapticOnPress = false)) {
                Icon(
                    Icons.Outlined.Add,
                    contentDescription = "Yeni Bot",
                    tint = TesseraSpatialPalette.BotsFg,
                    modifier = Modifier.size(20.dp),
                )
            }
            IconButton(onClick = onOpenSettings, modifier = Modifier.size(36.dp).pressScale(hapticOnPress = false)) {
                Icon(Icons.Outlined.Settings, contentDescription = "Ayarlar", tint = settingsTint, modifier = Modifier.size(20.dp))
            }
        }
        Text(
            "5 Paralel Slot · Otonom Supervisor Kuyruğu",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ParallelSlotsTelemetryStrip(
    activeMissions: List<BotMission>,
    bots: List<BotProfile>,
    qualityMode: AgslQualityMode,
    pulseSec: () -> Float,
    clockRunning: Boolean,
) {
    val isDark = LocalIsDark.current
    // Nabız yalnızca grafik katmanında okunur (kare başına yeniden oluşturma yok).
    val pulseAlpha: () -> Float = {
        if (clockRunning) {
            (0.50f + 0.50f * kotlin.math.sin(pulseSec() * 4.2f)).coerceIn(0.45f, 1f)
        } else {
            1f
        }
    }
    TesseraSurfaceCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.ui_t_5_paralel_bot_telemetrisi), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    "${activeMissions.count { it.status == BotMissionStatus.RUNNING }}/5 aktif",
                    style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                    color = TesseraSpatialPalette.BotsFg,
                )
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (slot in 0 until 5) {
                    val m = activeMissions.getOrNull(slot)
                    val bot = m?.let { mm -> bots.firstOrNull { it.id == mm.botId } }
                    val slotAura =
                        when (m?.status) {
                            BotMissionStatus.RUNNING, BotMissionStatus.CONFIGURING -> AuraState.BOTS_ACTIVE
                            BotMissionStatus.WAITING_ARCHITECT -> AuraState.ARCHITECT_TAKEOVER
                            else -> AuraState.IDLE
                        }
                    val slotBot = bot ?: bots.getOrNull(slot)
                    val roleBadge =
                        when {
                            slotBot?.readOnly == true || slotBot?.id == ResearcherBotProfile.BOT_ID -> {
                                "Araştırma"
                            }

                            slotBot?.endpointBinding != null && slotBot.endpointBinding.modelId.isNotBlank() -> {
                                "${slotBot.endpointBinding.provider.label}${if (slotBot.endpointBinding.locked) " · Kilit" else ""}"
                            }

                            slotBot?.workerModelPolicy == WorkerModelPolicy.FREE_ONLY -> {
                                "FREE"
                            }

                            slotBot?.workerModelPolicy == WorkerModelPolicy.FRONTIER -> {
                                "Mimar"
                            }

                            slotBot?.workerModelPolicy == WorkerModelPolicy.BALANCED && m != null -> {
                                "Qwen 4"
                            }

                            slotBot != null -> {
                                slotBot.handle
                            }

                            else -> {
                                "Boşta"
                            }
                        }
                    val turns = m?.decisionLog?.size ?: 0
                    val maxTurns = (bot?.maxSupervisorTurns ?: 15).coerceAtLeast(1)
                    val progress = if (m == null) 0f else (turns.toFloat() / maxTurns.toFloat()).coerceIn(0.08f, 1f)

                    Surface(
                        shape = SapphireShapes.ChipShape,
                        color = if (isDark) SapphirePalette.Interactive else Color.White,
                        border =
                            BorderStroke(
                                0.8.dp,
                                if (slotAura == AuraState.IDLE) {
                                    if (isDark) Color.White.copy(alpha = 0.16f) else TesseraSpatialPalette.TextPrimary.copy(alpha = 0.12f)
                                } else {
                                    slotAura.colorA.copy(alpha = 0.55f)
                                },
                            ),
                        modifier =
                            Modifier
                                .width(148.dp)
                                .let {
                                    if (slotAura != AuraState.IDLE && qualityMode != AgslQualityMode.POWER_SAVE_0FPS) {
                                        it.conicAura(state = slotAura, cornerRadius = SapphireShapes.SmallCorner, borderWidth = 1.dp)
                                    } else {
                                        it
                                    }
                                },
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(
                                    Modifier
                                        .size(8.dp)
                                        .graphicsLayer { alpha = if (slotAura != AuraState.IDLE) pulseAlpha() else 1f }
                                        .clip(CircleShape)
                                        .background(
                                            if (slotAura == AuraState.IDLE) {
                                                if (isDark) {
                                                    Color.White.copy(
                                                        alpha = 0.72f,
                                                    )
                                                } else {
                                                    TesseraSpatialPalette.TextPrimary.copy(alpha = 0.55f)
                                                }
                                            } else {
                                                slotAura.colorA
                                            },
                                        ),
                                )
                                Text(
                                    "Slot ${slot + 1}",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                            Text(
                                roleBadge,
                                style = Mono.tiny,
                                color = if (slotAura == AuraState.IDLE) MaterialTheme.colorScheme.onSurface else slotAura.colorA,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                cleanBotText(m?.userIdea ?: "Hazır"),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (m == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth().height(3.dp).clip(CircleShape),
                                color = if (slotAura == AuraState.IDLE) coder.border else slotAura.colorA,
                                trackColor = coder.border.copy(alpha = 0.35f),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BotGroupRoomCard(
    boardSummary: Map<BoardTaskStatus, Int>,
    boardTasks: List<BoardTask>,
    roomMessages: List<MailMessage>,
    triageResult: AttentionTriageFilter.TriageResult,
    unreadMailCount: Int,
    bots: List<BotProfile>,
    onSendMention: (String) -> Unit,
    onIncreaseWalletLimit: (botId: String, missionId: String?) -> Unit,
    onStopWalletMission: (MailMessage) -> Unit,
    onMarkAllRead: () -> Unit,
    onShareTranscript: () -> Unit = {},
    onPickPhotos: (List<android.net.Uri>) -> Unit = {},
    onPickDocuments: (List<android.net.Uri>) -> Unit = {},
    attachmentCount: Int = 0,
    docNames: List<String> = emptyList(),
) {
    val isDark = LocalIsDark.current
    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val rule = MaterialTheme.colorScheme.outlineVariant
    val openCount = boardSummary[BoardTaskStatus.OPEN] ?: 0
    val workingCount =
        (boardSummary[BoardTaskStatus.CLAIMED] ?: 0) +
            (boardSummary[BoardTaskStatus.IN_PROGRESS] ?: 0)
    val doneCount = boardSummary[BoardTaskStatus.DONE] ?: 0
    val blockedCount = boardSummary[BoardTaskStatus.BLOCKED] ?: 0
    var mentionDraft by remember { mutableStateOf("") }
    var showRoutineLogs by remember { mutableStateOf(false) }

    fun botLabel(id: String?): String =
        when (id) {
            null, "" -> "atanmadı"
            "user" -> "Kullanıcı"
            "architect" -> "Kilitli Mimar"
            "supervisor" -> "Supervisor"
            "sentry" -> "Nöbetçi"
            else -> bots.firstOrNull { it.id == id }?.let { "${it.handle} (${it.name})" } ?: id.take(10)
        }

    Surface(
        shape = SapphireShapes.CardShape,
        color = if (isDark) SapphirePalette.Panel else MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.5.dp, if (isDark) SapphirePalette.SpecularRim else rule),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Bot Grup Odası (@Mention & Triage)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = ink,
                )
                if (unreadMailCount > 0) {
                    TextButton(onClick = onMarkAllRead, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                        Text(stringResource(R.string.uif_okundu, unreadMailCount), style = Mono.micro)
                    }
                }
            }
            Text(
                "Pano: Açık $openCount · Çalışıyor $workingCount · Bitti $doneCount · Blokeli $blockedCount · Posta ${roomMessages.size}",
                style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                color = dim,
            )

            // Attention Triage: HIGH items pinned on top (Approval Card, Wallet Warning, Architectural Conflict)
            if (triageResult.pinnedHigh.isNotEmpty()) {
                HorizontalDivider(color = rule)
                Text(
                    "HIGH · Dikkat Gerektirenler (${triageResult.pinnedHigh.size})",
                    style = Mono.tiny,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFFBBF24),
                )
                triageResult.pinnedHigh.take(4).forEach { item ->
                    Surface(
                        shape = SapphireShapes.ChipShape,
                        color =
                            if (isDark) {
                                SapphirePalette.Panel.copy(
                                    alpha = 0.88f,
                                )
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                            },
                        border = BorderStroke(1.dp, Color(0xFFFBBF24).copy(alpha = 0.55f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                "[${item.tag}] ${item.title}",
                                style = Mono.micro,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFFFBBF24),
                            )
                            Text(item.body, style = Mono.micro, color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (item.isWalletCard && item.botId != null) {
                                val matchingMsg =
                                    roomMessages.firstOrNull {
                                        !it.acked && it.fromBotId == item.botId &&
                                            it.body.contains(BotWalletGuard.WALLET_CARD_PREFIX)
                                    }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    ActionChipButton(
                                        icon = Icons.Outlined.Check,
                                        label = BotWalletGuard.OPTION_INCREASE_LIMIT,
                                        accent = Color(0xFF10B981),
                                        onClick = { onIncreaseWalletLimit(item.botId, item.missionId ?: matchingMsg?.missionId) },
                                    )
                                    if (matchingMsg != null) {
                                        ActionChipButton(
                                            icon = Icons.Outlined.Stop,
                                            label = BotWalletGuard.OPTION_STOP,
                                            accent = Color(0xFFFB7185),
                                            onClick = { onStopWalletMission(matchingMsg) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // @Mention Routing Composer
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                bots.forEach { b ->
                    FilterChip(
                        selected = mentionDraft.startsWith(b.handle, ignoreCase = true),
                        onClick = {
                            val rest = mentionDraft.replaceFirst(Regex("^@\\S+\\s*"), "")
                            mentionDraft = "${b.handle} $rest"
                        },
                        label = { Text(b.handle, style = Mono.micro, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }
            if (docNames.isNotEmpty()) {
                ChatDocChips(docNames) { }
            }
            ChatAttachmentBar(
                photoCount = attachmentCount,
                hasTranscript = roomMessages.isNotEmpty(),
                onPhotos = onPickPhotos,
                onDocuments = onPickDocuments,
                onShareTranscript = onShareTranscript,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = mentionDraft,
                    onValueChange = { mentionDraft = it },
                    placeholder = { Text(stringResource(R.string.ui_arastirmaci_son_30_gunun_android_agsl_ye), style = Mono.micro) },
                    singleLine = true,
                    textStyle = Mono.tiny,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    enabled = mentionDraft.isNotBlank() || docNames.isNotEmpty(),
                    onClick = {
                        val txt = mentionDraft.trim()
                        mentionDraft = ""
                        onSendMention(txt)
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Text(stringResource(R.string.ui_gonder), style = Mono.micro)
                }
            }

            val recentTasks = boardTasks.sortedByDescending { it.updatedAt }.take(4)
            if (recentTasks.isNotEmpty()) {
                HorizontalDivider(color = rule)
                recentTasks.forEach { task ->
                    Text(
                        "[${task.status.name}] ${botLabel(task.ownerBotId)}: ${task.title}",
                        style = Mono.micro,
                        color = if (task.status == BoardTaskStatus.BLOCKED) MaterialTheme.colorScheme.error else ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            val routineMail = (triageResult.normal + if (showRoutineLogs) triageResult.low else emptyList()).take(5)
            if (triageResult.low.isNotEmpty()) {
                TextButton(
                    onClick = { showRoutineLogs = !showRoutineLogs },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Text(
                        if (showRoutineLogs) "Rutin logları gizle" else "Rutin logları göster (${triageResult.low.size})",
                        style = Mono.micro,
                        color = dim,
                    )
                }
            }
            if (routineMail.isNotEmpty()) {
                HorizontalDivider(color = rule)
                routineMail.forEach { item ->
                    Text(
                        "${item.title}: ${item.body}",
                        style = Mono.micro,
                        color = if (item.priority == AttentionTriageFilter.Priority.LOW) dim else ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LiveMissionCard(
    mission: BotMission,
    bot: BotProfile?,
    qualityMode: AgslQualityMode,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onApprove: () -> Unit,
    onReject: () -> Unit,
    onAskArchitect: () -> Unit,
    onStop: () -> Unit,
    onReassign: () -> Unit,
    onOpenChat: () -> Unit,
) {
    val isDark = LocalIsDark.current
    val haptic = LocalHapticFeedback.current
    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val rule = MaterialTheme.colorScheme.outlineVariant
    val maxBudget = bot?.maxBudgetUsd ?: 2.0
    val isPausedForUser = mission.status == BotMissionStatus.PAUSED_FOR_USER
    val missionAura =
        when (mission.status) {
            BotMissionStatus.RUNNING, BotMissionStatus.CONFIGURING -> AuraState.BOTS_ACTIVE
            BotMissionStatus.WAITING_ARCHITECT, BotMissionStatus.PAUSED_FOR_USER -> AuraState.ARCHITECT_TAKEOVER
            BotMissionStatus.FAILED -> AuraState.ALERT
            else -> AuraState.IDLE
        }

    Surface(
        shape = SapphireShapes.CardShape,
        color = if (isDark) SapphirePalette.Panel else MaterialTheme.colorScheme.surface,
        border =
            BorderStroke(
                0.5.dp,
                if (isPausedForUser) Color(0xFFFBBF24).copy(alpha = 0.45f) else (if (isDark) SapphirePalette.SpecularRim else rule),
            ),
        modifier =
            Modifier
                .fillMaxWidth()
                .animateContentSize(animationSpec = TesseraMotion.expandSpring)
                .let {
                    if ((missionAura == AuraState.BOTS_ACTIVE || missionAura == AuraState.ARCHITECT_TAKEOVER) &&
                        qualityMode != AgslQualityMode.POWER_SAVE_0FPS
                    ) {
                        it.conicAura(state = missionAura, cornerRadius = SapphireShapes.MediumCorner, borderWidth = 1.1.dp)
                    } else {
                        it
                    }
                },
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    bot?.name ?: mission.botId,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    String.format(Locale.US, "$%.2f / $%.2f", mission.spentUsd, maxBudget),
                    style = SapphireType.numericStyle.copy(fontSize = 12.sp),
                    color = ink,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            MissionStatusPill(mission.status)
            Text(
                cleanBotText(mission.userIdea),
                style = MaterialTheme.typography.bodyMedium,
                color = ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            mission.decisionLog.lastOrNull()?.let { last ->
                Text(
                    "Son karar [${last.type.name}]: ${last.summary}",
                    style = Mono.micro,
                    color = dim,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (isPausedForUser) {
                val emerald = Color(0xFF10B981)
                val gold = Color(0xFFFBBF24)
                val coral = Color(0xFFFB7185)
                Surface(
                    shape = SapphireShapes.ChipShape,
                    color =
                        if (isDark) {
                            SapphirePalette.Panel.copy(
                                alpha = 0.82f,
                            )
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                        },
                    border = BorderStroke(1.dp, gold.copy(alpha = 0.6f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "Satır İçi Onay Gerekli",
                            style = Mono.tiny,
                            fontWeight = FontWeight.SemiBold,
                            color = gold,
                        )
                        Text(
                            mission.pauseReason ?: "Devam etmeden önce kullanıcı onayı veya kilitli mimar yönlendirmesi gerekiyor.",
                            style = MaterialTheme.typography.bodySmall,
                            color = ink,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ActionChipButton(
                                icon = Icons.Outlined.Check,
                                label =
                                    if (mission.pauseOptions.contains(
                                            BotWalletGuard.OPTION_INCREASE_LIMIT,
                                        )
                                    ) {
                                        BotWalletGuard.OPTION_INCREASE_LIMIT
                                    } else {
                                        "Onayla"
                                    },
                                accent = emerald,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onApprove()
                                },
                            )
                            ActionChipButton(
                                icon = Icons.Outlined.Psychology,
                                label = "Mimara Sor",
                                accent = gold,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onAskArchitect()
                                },
                            )
                            ActionChipButton(
                                icon = Icons.Outlined.Close,
                                label = "Reddet",
                                accent = coral,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onReject()
                                },
                            )
                        }
                    }
                }
            }
            // Aksiyonlar taşmak yerine alt satıra sarar; "Sohbeti Aç" asla kesilmez.
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (isPausedForUser) {
                    ActionChipButton(Icons.Outlined.PlayArrow, "Devam", onClick = onResume)
                } else {
                    ActionChipButton(Icons.Outlined.Pause, "Duraklat", onClick = onPause)
                }
                ActionChipButton(Icons.Outlined.Stop, "Durdur", onClick = onStop)
                ActionChipButton(Icons.Outlined.SwapHoriz, "Yeniden Ata", onClick = onReassign)
                ActionChipButton(Icons.Outlined.ChatBubbleOutline, "Sohbeti Aç", onClick = onOpenChat)
            }
        }
    }
}

@Composable
private fun CompletedMissionCard(
    mission: BotMission,
    bot: BotProfile?,
    onOpenChat: () -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    val report = mission.finalReport
    val metadata =
        buildList {
            add(bot?.name ?: mission.botId)
            add(String.format(Locale.US, "$%.2f", report?.spentUsd ?: mission.spentUsd))
            mission.repo.takeIf { it.isNotBlank() }?.let { add(it) }
            report?.artifactInfo?.takeIf { it.isNotBlank() }?.let { add("Artifact: $it") }
        }
    val findings =
        buildList {
            report?.testResult?.takeIf { it.isNotBlank() }?.let { add("Test: ${cleanBotText(it)}") }
            report?.learnedFacts?.take(2)?.forEach { add(cleanBotText(it)) }
        }
    MessengerReportCard(
        title = "Görev tamamlandı",
        icon = Icons.Rounded.CheckCircle,
        metadata = metadata,
        summary = cleanBotText(report?.summary ?: mission.userIdea),
        findings = findings,
        links =
            report
                ?.prUrl
                ?.takeIf { it.isNotBlank() }
                ?.let { pr ->
                    listOf(MessengerReportLink("PR bağlantısı", onClick = { onOpenUrl(pr) }))
                }.orEmpty(),
        actions =
            listOf(
                MessengerReportAction(
                    label = "Sohbeti Aç",
                    icon = Icons.Outlined.ChatBubbleOutline,
                    onClick = onOpenChat,
                    primary = true,
                ),
            ),
    )
}

@Composable
private fun ActionChipButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    accent: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color =
            if (accent == MaterialTheme.colorScheme.onSurface) {
                if (LocalIsDark.current) SapphirePalette.Interactive else MaterialTheme.colorScheme.surfaceVariant
            } else {
                accent.copy(alpha = 0.14f)
            },
        modifier =
            Modifier
                .heightIn(min = 32.dp)
                .pressScale(hapticOnPress = false),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(5.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = accent, maxLines = 1, softWrap = false)
        }
    }
}
