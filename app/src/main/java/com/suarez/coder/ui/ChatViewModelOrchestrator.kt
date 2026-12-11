package com.suarez.coder.ui

import com.suarez.coder.util.runCatchingCancellable
import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.DurationFormatter
import com.suarez.coder.agent.StopException
import com.suarez.coder.agent.WatchdogStagnationException
import com.suarez.coder.apk.ApkDownloader
import com.suarez.coder.apk.ApkTarget
import com.suarez.coder.bots.AgentBotWorker
import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotMissionStatus
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.BotProfileStore
import com.suarez.coder.bots.BotQueueStore
import com.suarez.coder.bots.BotRunnerPool
import com.suarez.coder.bots.CiRadarMission
import com.suarez.coder.bots.FreeModelRateLimiter
import com.suarez.coder.bots.SupervisorDecision
import com.suarez.coder.bots.SupervisorDecisionType
import com.suarez.coder.ci.CiWatchService
import com.suarez.coder.cost.CostBreakdown
import com.suarez.coder.cost.Ledger
import com.suarez.coder.cost.LedgerEntry
import com.suarez.coder.cost.Pricing
import com.suarez.coder.cost.PricingCatalogSync
import com.suarez.coder.council.ChairmanVerdict
import com.suarez.coder.council.ConsensusState
import com.suarez.coder.council.CouncilClientFactory
import com.suarez.coder.council.CouncilPriceLookup
import com.suarez.coder.council.KonseyConfig
import com.suarez.coder.council.KonseyConfigSeeder
import com.suarez.coder.council.KonseyMessageKind
import com.suarez.coder.council.KonseyPhase
import com.suarez.coder.council.KonseyState
import com.suarez.coder.council.KonseyStore
import com.suarez.coder.council.LiveCouncilOrchestrator
import com.suarez.coder.data.CompactionJournal
import com.suarez.coder.data.ProjectProfile
import com.suarez.coder.data.Provider
import com.suarez.coder.data.SessionMeta
import com.suarez.coder.data.SessionStore
import com.suarez.coder.data.Settings
import com.suarez.coder.decision.Route
import com.suarez.coder.evolution.AdaptiveRouting
import com.suarez.coder.evolution.EvoTier
import com.suarez.coder.evolution.EvolutionEngine
import com.suarez.coder.evolution.EvolutionGuard
import com.suarez.coder.evolution.EvolutionLogEntry
import com.suarez.coder.evolution.EvolutionWorker
import com.suarez.coder.evolution.PendingSelfPr
import com.suarez.coder.evolution.PrState
import com.suarez.coder.evolution.SessionTraceRecorder
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.execution.ExecutionModeResolver
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.github.OpenPullRequestWithChecks
import com.suarez.coder.github.PullRequestCiStatus
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.Http
import com.suarez.coder.llm.LlmClient
import com.suarez.coder.llm.LlmException
import com.suarez.coder.llm.LlmResponse
import com.suarez.coder.llm.MessageJson
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.OpenAiCompatClient
import com.suarez.coder.llm.OpenRouterCatalog
import com.suarez.coder.llm.RoleBindingResolver
import com.suarez.coder.llm.ToolSpec
import com.suarez.coder.media.ImagePrep
import com.suarez.coder.notifications.CoderMissionNotification
import com.suarez.coder.notifications.TaskNotificationOutcome
import com.suarez.coder.orchestrator.OrchestratorHooks
import com.suarez.coder.orchestrator.OrchestratorMode
import com.suarez.coder.orchestrator.OrchestratorPlan
import com.suarez.coder.orchestrator.OrchestratorStore
import com.suarez.coder.orchestrator.PlanState
import com.suarez.coder.tools.GitHub
import com.suarez.coder.tools.ToolRegistry
import com.suarez.coder.wheel.NpuImpactTelemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections
import kotlin.coroutines.coroutineContext

// Orchestrator actions of the chat screen. State stays in ChatViewModel; these are its methods, kept in their own file.

fun ChatViewModel.setOrchestratorMode(mode: OrchestratorMode) {
    settings.orchestratorMode = mode.name
    refreshSettings()
}

fun ChatViewModel.dismissRunError() {
    runError = null
}

/**
 * "Sıkıştır & Tekrar Dene": eski bağlamı budayıp son kullanıcı isteğini yeniden çalıştırır.
 * Takılı kalan isRunning durumunu da temizler; hata kartı kapanır.
 */
fun ChatViewModel.compressAndRetry() {
    val err = runError ?: return
    runError = null
    val lastUser = messages.lastOrNull { it is ChatMessage.User } as? ChatMessage.User
    val retryText =
        lastUser
            ?.text
            ?.take(4_000)
            .orEmpty()
            .ifBlank { "Önceki isteği sürdür." }
    // Takılı çalışma kilidi: aktif job yoksa running mutlaka false olmalı.
    if (job?.isActive != true) running = false
    if (messages.size > 16) {
        val recent = messages.takeLast(12)
        messages.clear()
        messages += ChatMessage.Notice("🗜 Bağlam sıkıştırıldı: eski mesajlar budandı, son 12 mesaj korundu.")
        messages.addAll(recent)
    }
    messages += ChatMessage.Notice("🔁 Sıkıştır & Tekrar Dene: ${err.take(160)}")
    save()
    doSend(retryText)
}

/** "Planı Başlat" / "Devam Et". */
fun ChatViewModel.startPlan() {
    val p = activePlan ?: return
    if ((running || p.state == PlanState.RUNNING) && !hasActiveRunForTest(currentSessionId)) {
        releaseSessionLock(currentSessionId, agent)
    }
    val currentPlan = activePlan ?: p
    if (running || currentPlan.state.finished || currentPlan.state == PlanState.RUNNING) return
    pauseRequested = false
    launchRun { _, work, agentUi -> agent.executePlan(work, agentUi, currentPlan) }
}

/** "Duraklat": finishes the current subtask, then stops cleanly. */
fun ChatViewModel.pausePlan() {
    if (activePlan?.state == PlanState.RUNNING) pauseRequested = true
}

fun ChatViewModel.cancelPlan() {
    val p = activePlan ?: return
    if (p.state == PlanState.RUNNING) stop()
    pauseRequested = false
    val cancelled = p.copy(state = PlanState.CANCELLED, note = "İptal edildi.", staged = emptyMap())
    planStore.save(currentSessionId, cancelled)
    activePlan = cancelled
}

/** Saves the user's edits (skipped subtasks, changed descriptions) before starting. */
fun ChatViewModel.editPlan(updated: OrchestratorPlan) {
    if (running) return
    planStore.save(currentSessionId, updated)
    activePlan = updated
}

/**
 * "Mimar'a Sor": the only way the architect sees an implementation failure, and only when the user asks.
 * The paused plan is closed and a new architect turn starts with the error summary.
 */
fun ChatViewModel.askArchitect() {
    val p = activePlan ?: return
    if (running) return
    val failed = p.tasks.filter { it.status == com.suarez.coder.orchestrator.TaskStatus.FAILED || it.error != null }
    val text =
        "Uygulayıcı şu işi tamamlayamadı; planı düzelt veya daha net talimat ver.\n\n" +
            failed.joinToString("\n\n") { t -> "${t.title} [${t.ownedFiles.joinToString()}]\nHata: ${t.error?.take(800)}" }
    val cancelled = p.copy(state = PlanState.CANCELLED, note = "Mimar'a soruldu.")
    planStore.save(currentSessionId, cancelled)
    activePlan = cancelled
    messages += ChatMessage.User(text)
    save()
    start(Route.COMPLEX_ARCHITECT)
}

fun ChatViewModel.dismissPlan() {
    if (activePlan?.state == PlanState.RUNNING) return
    planStore.delete(currentSessionId)
    activePlan = null
}

fun ChatViewModel.stop() {
    job?.cancel()
    if (activeVpsJobId != null) controlActiveVpsJob(PersistentVpsRunnerClient.JobControlAction.CANCEL)
}

/** Starts a fresh chat; the current one stays in the history. */
fun ChatViewModel.newChat() {
    timeline = emptyList()
    save(now = true)
    releaseForegroundAgent()
    running = false
    status = null
    streamingText = null
    activeVpsJobId = null
    activeVpsJobPaused = false
    runStartedAtMs = 0L
    lastMeaningfulProgressMs = 0L
    liveStepCount = 0
    liveToolName = null
    currentSessionId = sessionStore.newId()
    val target = currentDefaultTarget().copy()
    sessionTargets[currentSessionId] = target
    activeSessionTarget = target
    configureAgentTarget(agent, target)
    messages.clear()
    refreshBackground()
    preview = null
    activePlan = null
    pauseRequested = false
}

/** Reloads open PRs and their GitHub Actions check status for the active repo. */
fun ChatViewModel.refreshOpenPullRequestRadar() {
    val repo = repoNow().trim()
    if (repo.isBlank() || settings.githubToken.isBlank()) {
        openPrRadar = emptyList()
        openPrRadarLoading = false
        openPrRadarMessage =
            if (settings.githubToken.isBlank()) {
                "GitHub token'ı Ayarlar'dan ekle."
            } else {
                "Aktif repo seçili değil."
            }
        return
    }
    openPrRadarLoading = true
    viewModelScope.launch(Dispatchers.IO) {
        var next: List<OpenPullRequestWithChecks>? = null
        val message =
            try {
                val list = agent.tools.github.listOpenPullRequestsWithChecks(repo, limit = 8)
                next = list
                if (list.isEmpty()) "Açık PR yok." else ""
            } catch (ce: CancellationException) {
                withContext(Dispatchers.Main) { openPrRadarLoading = false }
                throw ce
            } catch (t: Throwable) {
                "PR radarı alınamadı: ${(t.message ?: "hata").take(160)}"
            }
        val published = next
        withContext(Dispatchers.Main) {
            if (published != null) openPrRadar = published
            openPrRadarMessage = message
            openPrRadarLoading = false
        }
    }
}

/**
 * Queues @kodcu on the PR head branch with the failing check summary.
 * Does not merge. allowAutoMerge stays false; the human opens the PR in GitHub.
 */
fun ChatViewModel.dispatchKodcuCiFix(pr: OpenPullRequestWithChecks) {
    if (pr.ciStatus != PullRequestCiStatus.FAILURE) {
        openPrRadarMessage = "Yalnızca kırmızı CI için @kodcu kuyruğa alınır."
        return
    }
    val repo = repoNow().trim()
    if (repo.isBlank()) {
        openPrRadarMessage = "Aktif repo seçili değil."
        return
    }
    viewModelScope.launch(Dispatchers.IO) {
        val result = CiRadarMission.queue(repo, pr, botProfileStore.all(), botQueueStore)
        val mission = result.mission
        if (result.dispatched && mission != null) {
            botMailbox.post(
                toBotId = mission.botId,
                fromBotId = "user",
                body = "CI radarı: PR #${pr.number} ${pr.headBranch} · ${pr.failingChecks.joinToString(", ")}",
                missionId = mission.missionId,
            )
            withContext(Dispatchers.Main) {
                createBotChatSession(mission.linkedChatId, mission.userIdea, mission.userIdea, repo, mission.branchName)
                botsVersion++
                openPrRadarMessage = result.reason
            }
            botPool.kick()
        } else {
            withContext(Dispatchers.Main) { openPrRadarMessage = result.reason }
        }
    }
}

fun ChatViewModel.isOmniModeActive(): Boolean =
    settings.omniRouterEnabled ||
        currentSessionId == com.suarez.coder.bots.OmniBotProfile.CHAT_SESSION_ID ||
        activeBotHeaderTitle == com.suarez.coder.bots.OmniBotProfile.DISPLAY_NAME

fun ChatViewModel.setOmniRouterEnabled(enabled: Boolean) {
    settings.omniRouterEnabled = enabled
    settingsVersion++
}

fun ChatViewModel.openOmniChat() {
    val bots = runCatching { botProfileStore.all() }.getOrDefault(emptyList())
    val omni =
        bots.firstOrNull {
            com.suarez.coder.bots.OmniBotProfile
                .isOmni(it)
        }
            ?: com.suarez.coder.bots.OmniBotProfile
                .create(repoNow())
    openBotChat(omni, null)
}

fun ChatViewModel.previewOmniRoute(prompt: String): com.suarez.coder.omni.OmniRoutingDecision {
    val bots = runCatching { botProfileStore.all() }.getOrDefault(emptyList())
    return com.suarez.coder.bots.OmniBotDispatcher
        .route(
            prompt = prompt,
            settings = settings,
            bots = bots,
            repo = activeSessionTarget.repo,
            branch = activeSessionTarget.branch,
            hasAttachments = attachments.isNotEmpty(),
            previousCapability = lastOmniDecision?.primaryCapability,
        ).decision
}

fun ChatViewModel.launchOmniBotMission(
    idea: String,
    onOpenChatSession: (String) -> Unit,
    onOpenKonsey: () -> Unit = { openKonsey() },
) {
    val clean = idea.trim()
    if (clean.isBlank()) return
    val repo = repoNow()
    val bots = runCatching { botProfileStore.all() }.getOrDefault(emptyList())
    val dispatch =
        com.suarez.coder.bots.OmniBotDispatcher.route(
            prompt = clean,
            settings = settings,
            bots = bots,
            repo = repo,
            branch = activeSessionTarget.branch,
            hasAttachments = attachments.isNotEmpty(),
            previousCapability = lastOmniDecision?.primaryCapability,
        )
    lastOmniDecision = dispatch.decision
    if (dispatch.useKonsey) {
        openKonsey()
        onOpenKonsey()
        sendKonseyMessage(dispatch.cleanPrompt)
        return
    }
    if (dispatch.decision.primaryCapability == com.suarez.coder.omni.OmniCapability.DIRECT_CHAT) {
        openOmniChat()
        onOpenChatSession(com.suarez.coder.bots.OmniBotProfile.CHAT_SESSION_ID)
        send(dispatch.cleanPrompt)
        return
    }
    val target =
        (
            dispatch.targetBot ?: com.suarez.coder.bots.ResearcherBotProfile
                .create(repo)
        ).let { bot ->
            if (dispatch.effectiveReadOnly) {
                bot
                    .copy(
                        readOnly = true,
                        enableShellTool = false,
                        preferVpsPersistent = false,
                        allowAutoMerge = false,
                    ).sanitized()
            } else {
                bot.copy(allowAutoMerge = false).sanitized()
            }
        }
    val engine =
        com.suarez.coder.bots.BotSupervisorEngine(
            profileStore = botProfileStore,
            playbookStore = botPlaybookStore,
            walletGuard = botWalletGuard,
            researchSkillLoader = researchSkillLoader,
            researchReportStore = researchReportStore,
        )
    viewModelScope.launch(Dispatchers.IO) {
        val brief = engine.buildWorkerBrief(target, dispatch.cleanPrompt, repo)
        val mission =
            BotMission(
                botId = target.id,
                userIdea = dispatch.cleanPrompt,
                status = BotMissionStatus.QUEUED,
                branchName = "${target.branchPrefix}omni-${System.currentTimeMillis() % 10000}",
                repo = repo,
                decisionLog =
                    listOf(
                        SupervisorDecision(
                            type = SupervisorDecisionType.CONTINUE,
                            summary = "${dispatch.decision.chipSummary()} · allowAutoMerge=false",
                        ),
                    ),
            )
        botQueueStore.enqueue(mission)
        botMailbox.post(
            toBotId = target.id,
            fromBotId = "user",
            body = "Omni-Bot (@tessera) yönlendirdi [${dispatch.decision.primaryCapability.badgeTarget}]: ${dispatch.cleanPrompt.take(
                120,
            )}",
            missionId = mission.missionId,
        )
        withContext(Dispatchers.Main) {
            createBotChatSession(
                linkedChatId = mission.linkedChatId,
                userIdea = dispatch.cleanPrompt,
                brief = brief,
                repo = repo,
                branch = mission.branchName,
                routeInfo = dispatch.routeInfo,
            )
            botsVersion++
        }
        botPool.kick()
    }
}

/** Seeds (or reuses) the linked chat session of a bot mission; safe to call repeatedly. */
fun ChatViewModel.createBotChatSession(
    linkedChatId: String,
    userIdea: String,
    brief: String,
    repo: String,
    branch: String = "",
    projectId: String = "",
    routeInfo: ChatMessage.RouteInfo? = null,
) {
    val targetRepo = repo.ifBlank { currentDefaultTarget().repo }
    val project = settings.profiles().firstOrNull { it.repo.equals(targetRepo, ignoreCase = true) }
    val target =
        ChatSessionTarget(
            repo = targetRepo,
            branch = branch.ifBlank { project?.branch.orEmpty() },
            projectId = projectId.ifBlank { project?.id.orEmpty() },
        )
    val existing = runCatching { sessionStore.load(linkedChatId) }.getOrDefault(emptyList())
    if (existing.isEmpty()) {
        val seed =
            buildList {
                add(ChatMessage.User(userIdea))
                if (routeInfo != null) add(routeInfo)
                add(ChatMessage.Assistant(brief))
            }
        sessionStore.save(
            linkedChatId,
            seed,
            target.repo,
            0.0,
            target.branch,
            target.projectId,
        )
    } else if (sessionStore.getMeta(linkedChatId) == null) {
        sessionStore.save(linkedChatId, existing, target.repo, 0.0, target.branch, target.projectId)
    } else {
        sessionStore.updateTarget(linkedChatId, target.repo, target.branch, target.projectId)
    }
    sessionTargets[linkedChatId] = target
    if (linkedChatId == currentSessionId) {
        activeSessionTarget = target
        if (runs[linkedChatId] == null) configureAgentTarget(agent, target)
    }
    sessions = sessionStore.list()
}

/** Opens a bot profile's latest mission thread, or creates a dedicated welcome thread if it has none. */
fun ChatViewModel.openBotChat(
    profile: BotProfile,
    mission: BotMission? = null,
) {
    val repo = (mission?.repo?.takeIf { it.isNotBlank() } ?: profile.defaultRepo).ifBlank { currentDefaultTarget().repo }
    val project = settings.profiles().firstOrNull { it.repo.equals(repo, ignoreCase = true) }
    val target =
        ChatSessionTarget(
            repo = repo,
            branch = mission?.branchName?.takeIf { it.isNotBlank() } ?: project?.branch.orEmpty(),
            projectId = project?.id.orEmpty(),
        )
    val chatId = mission?.linkedChatId?.takeIf { it.isNotBlank() } ?: "bot-profile-${profile.id}"
    val existing = runCatching { sessionStore.load(chatId) }.getOrDefault(emptyList())
    if (existing.isEmpty()) {
        val seed =
            if (mission != null) {
                listOf(
                    ChatMessage.User(mission.userIdea),
                    ChatMessage.Assistant(
                        "${profile.name} görevi · ${target.repo.ifBlank {
                            "repo seçilmedi"
                        }}${target.branch.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()}\n\nGörev sohbeti burada sürdürülür.",
                    ),
                )
            } else if (com.suarez.coder.bots.OmniBotProfile
                    .isOmni(profile)
            ) {
                listOf(
                    ChatMessage.Assistant(
                        "Tessera Omni-Bot (@tessera) hazır. İsteklerini sıfır ağ gecikmesiyle analiz edip " +
                            "en uygun yeteneğe yönlendirir " +
                            "(Araştırma @arastirmaci, Kod & VPS @kodcu, UI Doğrulama @testci, İnceleme, " +
                            "Konsey @konsey veya Doğrudan Sohbet).\n\n" +
                            "Açık etiketle yönlendirmeyi her zaman ezebilirsin: ör. `@kodcu`, `@arastirmaci`, `@konsey`, `@playwright`, `@review`.",
                    ),
                )
            } else {
                listOf(ChatMessage.Assistant("${profile.name} için bot sohbeti. Görev geçmişi ve mesajlar burada görüntülenir."))
            }
        sessionStore.save(chatId, seed, target.repo, 0.0, target.branch, target.projectId)
    } else if (sessionStore.getMeta(chatId) == null) {
        sessionStore.save(chatId, existing, target.repo, 0.0, target.branch, target.projectId)
    } else {
        sessionStore.updateTarget(chatId, target.repo, target.branch, target.projectId)
    }
    sessionTargets[chatId] = target
    if (chatId == currentSessionId) activeSessionTarget = target
    sessions = sessionStore.list()
    openSession(chatId, botTitle = profile.name)
}

fun ChatViewModel.openSession(
    id: String,
    botTitle: String? = null,
) {
    if (id == currentSessionId) {
        activeBotHeaderTitle = botTitle?.takeIf { it.isNotBlank() }
        return
    }
    val target = targetForSession(id)
    viewModelScope.launch(Dispatchers.IO) {
        val t = spanStore.load(id)
        withContext(Dispatchers.Main) {
            if (currentSessionId ==
                id
            ) {
                timeline = t
            }
        }
    }
    save(now = true)
    releaseForegroundAgent()
    currentSessionId = id
    activeBotHeaderTitle = botTitle?.takeIf { it.isNotBlank() }
    activeSessionTarget = target
    messages.clear()
    streamingText = null
    activeVpsJobPaused = false
    val live = runs[id]
    if (live != null) {
        // Back to a chat that is still running: show its live messages and give it back its agent.
        agent = live.agent
        messages.addAll(live.work)
        running = true
        activeVpsJobId = sessionStore.getMeta(id)?.vpsJobId
        viewModelScope.launch(Dispatchers.IO) {
            val p = planStore.recover(id)
            withContext(Dispatchers.Main) { if (currentSessionId == id) activePlan = p }
        }
    } else {
        configureAgentTarget(agent, target)
        running = false
        status = null
        runStartedAtMs = 0L
        lastMeaningfulProgressMs = 0L
        liveStepCount = 0
        liveToolName = null
        activePlan = null
        activeVpsJobId = null
        viewModelScope.launch(Dispatchers.IO) {
            val loaded = sessionStore.load(id)
            val closed =
                com.suarez.coder.security.Guard
                    .closeDangling(loaded)
            val p = planStore.recover(id)
            val meta = sessionStore.getMeta(id)
            withContext(Dispatchers.Main) {
                if (currentSessionId == id && runs[id] == null) {
                    messages.clear()
                    messages.addAll(loaded)
                    messages.addAll(closed)
                    activePlan = p
                    activeVpsJobId = meta?.vpsJobId
                }
            }
            if (meta != null && !meta.vpsJobId.isNullOrBlank() &&
                settings.executionMode != ExecutionMode.ZERO_VPS_ACTIONS &&
                settings.sandboxUrl.isNotBlank()
            ) {
                reconnectActiveVpsJob(id, meta.vpsJobId, meta.lastVpsEventId)
            }
        }
    }
    refreshBackground()
    preview = null
    pauseRequested = false
    triggerAutoNpuIndexIfNeeded()
}

fun ChatViewModel.deleteSession(id: String) {
    vpsJobStreams.remove(id)?.cancel()
    viewModelScope.launch(Dispatchers.IO) {
        sessionStore.delete(id)
        planStore.delete(id)
        withContext(Dispatchers.Main) {
            sessions = sessionStore.list()
            sessionTargets.remove(id)
            runs[id]?.job?.cancel()
            if (id == currentSessionId) {
                currentSessionId = sessionStore.newId()
                val target = currentDefaultTarget().copy()
                sessionTargets[currentSessionId] = target
                activeSessionTarget = target
                messages.clear()
                releaseForegroundAgent()
                configureAgentTarget(agent, target)
                running = false
                activePlan = null
                activeVpsJobId = null
                activeVpsJobPaused = false
            }
        }
    }
}

suspend fun ChatViewModel.searchSessions(query: String): List<SessionMeta> = withContext(Dispatchers.IO) { sessionStore.search(query) }
