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

// Cost dashboard, webhooks, autopilot and session targets. State stays in ChatViewModel; these are its methods, kept in their own file.

suspend fun ChatViewModel.finOpsSummary(): com.suarez.coder.cost.FinOpsReport.Summary = costs.finOpsSummary()

suspend fun ChatViewModel.goldenEvalScorecard(): String = costs.goldenEvalScorecard()

/** OpenRouter / DeepSeek canlı kredi bakiyesi + diğerleri için yerel defter kullanımı (5dk TTL önbellekli). */
fun ChatViewModel.fetchProviderBalances(
    forceRefresh: Boolean = false,
    onResult: (List<com.suarez.coder.cost.ProviderBalanceClient.BalanceInfo>) -> Unit,
) {
    viewModelScope.launch {
        val list = costs.providerBalances(forceRefresh)
        providerBalances = list
        onResult(list)
    }
}

/** Cloud Run GitHub webhook tarafından VPS'e iletilen son tetikleme olaylarını getirir. */
suspend fun ChatViewModel.fetchWebhookEvents(limit: Int = 20): List<String> =
    withContext(Dispatchers.IO) {
        agent.tools.hotBackend().fetchWebhookEvents(limit)
    }

/** Webhook olaylarını VPS'ten çekip sohbet uyarısı ve sistem bildirimi olarak günceller. */
fun ChatViewModel.refreshWebhookEvents(onStatus: ((String) -> Unit)? = null) {
    viewModelScope.launch {
        val events = fetchWebhookEvents(10)
        webhookEvents = events
        val latest = events.lastOrNull()
        if (latest != null && latest != settings.lastWebhookEvent) {
            settings.lastWebhookEvent = latest
            com.suarez.coder.ci.TaskNotifier.done(
                getApplication(),
                "Tessera Otonom",
                repoNow().ifBlank { "GitHub Webhook" },
                latest,
            )
            com.suarez.coder.bots.BotEventTrigger.parseWebhookSummary(latest, repoNow())?.let { trigger ->
                val dispatched =
                    com.suarez.coder.bots.BotEventTrigger.dispatch(
                        event = trigger,
                        bots = botProfileStore.all(),
                        queueStore = botQueueStore,
                        mailbox = botMailbox,
                    )
                if (dispatched.dispatched) {
                    botPool.kick()
                    botsVersion++
                }
            }
        }
        onStatus?.invoke(
            if (events.isEmpty()) "Bekleyen GitHub webhook olayı yok." else "${events.size} webhook olayı bulundu: $latest",
        )
    }
}

/** Hot VPS üzerinde ~/.coder_research_skills/ repolarını tek komutla senkronize eder. */
fun ChatViewModel.syncResearchSkills(onStatus: (String) -> Unit) {
    if (settings.sandboxUrl.isBlank()) {
        onStatus("Önce Sıcak VPS Sandbox adresini girin.")
        return
    }
    viewModelScope.launch {
        val res =
            withContext(Dispatchers.IO) {
                agent.tools.hotBackend().syncResearchSkills()
            }
        if (res.ok) {
            withContext(Dispatchers.IO) { researchSkillLoader.replaceIndex(res.skills) }
            settings.researchSkillsLastSyncAt = System.currentTimeMillis()
            settings.researchSkillsCount = res.count
            refreshSettings()
            onStatus("✓ ${res.count} araştırma becerisi senkronize edildi (lazy indeks hazır).")
        } else {
            onStatus("✗ Araştırma skilleri güncellenemedi: ${res.detail}")
        }
    }
}

/** Grup odasında @mention (ör. @arastirmaci ...) mesajını doğrudan ilgili bota yönlendirir. */
fun ChatViewModel.sendBotRoomMention(
    text: String,
    onStatus: ((String) -> Unit)? = null,
) {
    val docBlocks = pendingDocBlocks()
    val clean =
        (text.trim() + if (docBlocks.isNotEmpty()) "\n\n" + docBlocks.joinToString("\n\n") else "")
            .trim()
    if (clean.isBlank()) return
    clearPendingDocs()
    viewModelScope.launch(Dispatchers.IO) {
        val routed = botPool.dispatchMention(clean, repoNow())
        if (routed != null) {
            val (match, mission) = routed
            withContext(Dispatchers.Main) {
                sessions = sessionStore.list()
                botsVersion++
                onStatus?.invoke("${match.bot.handle} uyandırıldı (${mission.missionId}).")
            }
        } else {
            botMailbox.post(toBotId = "all", fromBotId = "user", body = clean)
            withContext(Dispatchers.Main) {
                botsVersion++
                onStatus?.invoke("Mesaj grup odasına bırakıldı.")
            }
        }
    }
}

/** Cüzdan tavanına takılan botun günlük limitini artırıp görevi devam ettirir. */
fun ChatViewModel.increaseBotWalletLimit(
    botId: String,
    missionId: String? = null,
) {
    viewModelScope.launch(Dispatchers.IO) {
        val profile = botProfileStore.get(botId) ?: return@launch
        botWalletGuard.increaseLimit(profile, extraUsd = 1.5, extraTokens = 150_000L)
        botMailbox
            .inbox("user", unackedOnly = true)
            .filter { it.fromBotId == botId && (missionId == null || it.missionId == missionId) }
            .forEach { botMailbox.ack(it.id) }
        missionId?.let { mid -> botQueueStore.resume(mid) }
        botPool.kick()
        withContext(Dispatchers.Main) { botsVersion++ }
    }
}

/** İsteğe bağlı olarak Proaktif Brifing yerel bildirimini hemen tetikler. */
fun ChatViewModel.triggerBriefingNotificationNow() {
    viewModelScope.launch(Dispatchers.IO) {
        val app = getApplication<Application>()
        val consStats =
            com.suarez.coder.memory
                .MemoryConsolidator(
                    com.suarez.coder.memory.MemoryConsolidator
                        .defaultStatsFile(app.filesDir),
                ).stats(
                    com.suarez.coder.memory.MemoryRuntime
                        .multimodal(app),
                )
        val mapStats =
            com.suarez.coder.evolution
                .MapElitesEvolutionArchive(
                    com.suarez.coder.evolution.MapElitesEvolutionArchive
                        .defaultFile(evoStore.dir),
                ).occupancyStats()
        val cacheStats =
            com.suarez.coder.memory.MemoryRuntime
                .semanticDecisionCache(app)
                .stats()
        val metaCtrl =
            com.suarez.coder.evolution.MetaEvolutionController(
                com.suarez.coder.evolution.MetaEvolutionController
                    .defaultFile(evoStore.dir),
            )
        val lineageNodes =
            com.suarez.coder.evolution
                .DarwinLineageArchive(
                    com.suarez.coder.evolution.DarwinLineageArchive
                        .defaultFile(evoStore.dir),
                ).allNodesBlocking()
        val alphaRecords =
            com.suarez.coder.evolution
                .AlphaEvolveKernelRunner(
                    com.suarez.coder.evolution.AlphaEvolveKernelRunner
                        .defaultFile(evoStore.dir),
                ).pendingRecordsBlocking()
        val expCards =
            com.suarez.coder.evolution
                .CrossLineageExperienceHub(
                    com.suarez.coder.evolution.CrossLineageExperienceHub
                        .defaultFile(evoStore.dir),
                ).allCardsBlocking()
        val card =
            com.suarez.coder.bots.ProactiveBriefingEngine.buildBriefing(
                missions = botQueueStore.all(),
                researchReports = researchReportStore.all(),
                roomMessages = botMailbox.inbox("user", unackedOnly = true),
                evolutionCandidates = evoParetoCandidates,
                metaEvolutionCandidates = metaCtrl.pendingMetaCandidates(),
                alphaEvolveRecords = alphaRecords,
                consolidationSummary =
                    consStats.takeIf { it.activePrinciples > 0 || it.supersededItems > 0 }?.let {
                        "Uyku Konsolidasyonu: ${it.activePrinciples} aktif / ${it.supersededItems} superseded (${it.universalPrinciples} evrensel)"
                    },
                mapElitesSummary =
                    mapStats.takeIf { it.filledCells > 0 }?.let {
                        "MAP-Elites: ${it.filledCells}/${it.totalCells} (%${it.occupancyPercent})"
                    },
                velocityHighlight =
                    cacheStats.takeIf { it.totalLookups > 0 }?.let {
                        "0-Token Önbellek: %${it.hitRatePercent} isabet"
                    },
                lineageSummary =
                    lineageNodes.takeIf { it.isNotEmpty() }?.let {
                        "Darwin Soy Ağacı: ${it.size} düğüm · Meta-Tur #${metaCtrl.currentRoundCount()}"
                    },
                crossPollinationCount = expCards.size,
            )
        com.suarez.coder.notifications.CoderMissionNotification.notifyBriefing(
            getApplication(),
            card.title,
            card.compactSummary,
        )
    }
}

/** VPS'de arka plan otonom teşhis / Auto-Fix PR işçisini tetikler. */
fun ChatViewModel.triggerAutofixNow(onStatus: (String) -> Unit) {
    val repo = settings.contextRepo.ifBlank { settings.defaultRepo }
    val branch = settings.contextRef.ifBlank { settings.defaultBranch }
    if (settings.sandboxUrl.isBlank()) {
        onStatus("Önce Sandbox adresi girin.")
        return
    }
    if (repo.isBlank()) {
        onStatus("Önce varsayılan repo belirleyin.")
        return
    }
    viewModelScope.launch {
        val id =
            withContext(Dispatchers.IO) {
                runCatching {
                    agent.tools.hotBackend().triggerAutonomousFix(repo, branch, "Mobil tetiklemeli otonom teşhis ($repo@$branch)")
                }.getOrNull()
            }
        onStatus(if (id != null) "✓ Otonom teşhis/PR işçisi başlatıldı (#$id)" else "✗ Otonom işçi başlatılamadı")
    }
}

fun ChatViewModel.dismissWebhookEvents() {
    webhookEvents = emptyList()
}

fun ChatViewModel.resolveWebhookEvent(summary: String) {
    webhookEvents = webhookEvents.filterNot { it == summary }
    send("Şu GitHub webhook olayını teşhis et ve çöz:\n$summary")
}

suspend fun ChatViewModel.costBreakdown(): CostBreakdown = costs.costBreakdown()

suspend fun ChatViewModel.dailyFinOpsHistory(days: Int = 7): List<ChatViewModel.DailyFinOpsPoint> = costs.dailyFinOpsHistory(days)

internal fun ChatViewModel.currentDefaultTarget(): ChatSessionTarget {
    val profile = runCatching { settings.activeProfile() }.getOrNull()
    return ChatSessionTarget(
        repo = settings.contextRepo.ifBlank { settings.defaultRepo }.ifBlank { profile?.repo.orEmpty() },
        branch = settings.contextRef.ifBlank { settings.defaultBranch }.ifBlank { profile?.branch.orEmpty() },
        projectId = profile?.id?.ifBlank { null } ?: settings.activeProfileId,
    )
}

/** Loads an older session's repo from its index and fills missing branch/profile fields compatibly. */
internal fun ChatViewModel.targetForSession(sessionId: String): ChatSessionTarget {
    sessionTargets.snapshot(sessionId)?.let { return it }
    val meta = sessionStore.getMeta(sessionId)
    val defaults = currentDefaultTarget()
    val allProfiles = runCatching { settings.profiles() }.getOrDefault(emptyList())
    val repo = meta?.repo?.takeIf { it.isNotBlank() } ?: defaults.repo
    val profile =
        meta
            ?.projectId
            ?.takeIf { id -> id.isNotBlank() }
            ?.let { id -> allProfiles.firstOrNull { it.id == id } }
            ?: allProfiles.firstOrNull { it.repo.equals(repo, ignoreCase = true) }
    val sameDefaultRepo = repo.equals(defaults.repo, ignoreCase = true)
    val target =
        ChatSessionTarget(
            repo = repo,
            branch =
                meta?.branch?.takeIf { it.isNotBlank() }
                    ?: profile?.branch?.takeIf { it.isNotBlank() }
                    ?: defaults.branch.takeIf { sameDefaultRepo }.orEmpty(),
            projectId =
                meta?.projectId?.takeIf { it.isNotBlank() }
                    ?: profile?.id
                    ?: defaults.projectId.takeIf { sameDefaultRepo }.orEmpty(),
        )
    sessionTargets[sessionId] = target
    if (meta != null && (meta.repo != target.repo || meta.branch != target.branch || meta.projectId != target.projectId)) {
        viewModelScope.launch(Dispatchers.IO) {
            sessionStore.updateTarget(sessionId, target.repo, target.branch, target.projectId)
            val updated = sessionStore.list()
            withContext(Dispatchers.Main.immediate) { sessions = updated }
        }
    }
    return target
}

internal fun ChatViewModel.setSessionTarget(
    sessionId: String,
    target: ChatSessionTarget,
    persist: Boolean = true,
) {
    sessionTargets[sessionId] = target
    if (sessionId == currentSessionId) activeSessionTarget = target
    if (persist) {
        viewModelScope.launch(Dispatchers.IO) {
            sessionStore.updateTarget(sessionId, target.repo, target.branch, target.projectId)
            val updated = sessionStore.list()
            withContext(Dispatchers.Main.immediate) { sessions = updated }
        }
    }
}

internal fun ChatViewModel.configureAgentTarget(
    a: Agent,
    target: ChatSessionTarget,
) {
    a.tools.repoOverride = target.repo.takeIf { it.isNotBlank() }
    a.tools.branchOverride = target.branch.takeIf { it.isNotBlank() }
    a.context.repoOverride = target.repo.takeIf { it.isNotBlank() }
    a.context.refOverride = target.branch.takeIf { it.isNotBlank() }
    a.context.invalidate()
    a.invalidateSnapshot()
}

internal fun ChatViewModel.repoNow() = activeSessionTarget.repo.ifBlank { settings.contextRepo.ifBlank { settings.defaultRepo } }

/** Aktif repo (Autopilot kartı / CI heal hook'u için). */
fun ChatViewModel.autopilotRepoNow(): String = repoNow().trim()

/** Autopilot heal target: the selected ref, else the repository's real default branch. */
suspend fun ChatViewModel.autopilotBaseBranch(repo: String): String = resolveVpsBaseBranch(agent, repo, settings.contextRef)

/** VPS yapılandırılmış mı? (sandboxUrl dolu ve ZERO_VPS_ACTIONS değil). */
fun ChatViewModel.isVpsConfiguredForAutopilot(): Boolean =
    settings.executionMode != ExecutionMode.ZERO_VPS_ACTIONS && settings.sandboxUrl.isNotBlank()

/** Autopilot istemcisi; yapılandırılmamışsa null. Token yalnızca istemci içinde kalır. */
fun ChatViewModel.autopilotClientOrNull(): PersistentVpsRunnerClient? =
    if (isVpsConfiguredForAutopilot()) buildPersistentRunnerClient(settings.sandboxUrl.trim()) else null

/**
 * Builds an autopilot heal request carrying the user's live credentials, mirroring how
 * [buildVpsCreateJobRequest] populates `/v2/jobs` payloads: `githubToken` from settings,
 * the active single-model endpoint (or the implementer binding) as `apiKey`/`baseUrl`/`model`,
 * and every resolved role binding (locked flags preserved) as `bindings`.
 * Secrets live only in the returned in-memory request; they are never logged or shown in UI.
 */
fun ChatViewModel.buildAutopilotHealRequest(
    repo: String,
    baseBranch: String = "main",
    log: String = "",
    commitSha: String = "",
    source: String = "CI_RUN",
): PersistentVpsRunnerClient.AutopilotHealRequest {
    val singleOverride = activeSingleModelOverride()
    val bindings =
        PersistentVpsRunnerClient.collectModelBindings(
            settings = settings,
            singleModelOverride = singleOverride,
        )
    val primary =
        bindings.firstOrNull { it.role == com.suarez.coder.data.AgentRole.IMPLEMENTER.id }
            ?: bindings.firstOrNull { it.role == com.suarez.coder.data.AgentRole.AGENT.id }
            ?: bindings.firstOrNull()
    return PersistentVpsRunnerClient.AutopilotHealRequest(
        repo = repo.trim(),
        baseBranch = baseBranch.trim().ifBlank { "main" },
        log = log,
        commitSha = commitSha.trim(),
        source = source.trim().ifBlank { "CI_RUN" },
        githubToken = settings.githubToken.trim(),
        apiKey = primary?.apiKey.orEmpty(),
        baseUrl = primary?.baseUrl.orEmpty(),
        model = primary?.model.orEmpty(),
        bindings = bindings.map { it.toJson() },
    )
}

/**
 * Kırmızı CI'lı açık PR için tek dokunuşluk otopilot iyileştirme.
 * `log = ""` (boş) + `commitSha = pr.headSha` + `source = PR_CHECK` gönderir; böylece
 * `VpsAutopilotHealer`, `VpsGitHubCiWatcher` ile gerçek başarısız check-run loglarını çeker
 * (sentetik tek satırlık başlık `UNKNOWN` olarak sınıflandırılmaz). VPS Taslak PR açar,
 * oto-merge asla yapılmaz.
 */
fun ChatViewModel.triggerAutopilotHealForPr(
    pr: OpenPullRequestWithChecks,
    onResult: (PersistentVpsRunnerClient.AutopilotHealUiResult) -> Unit,
) {
    val client = autopilotClientOrNull()
    if (client == null) {
        onResult(
            PersistentVpsRunnerClient.AutopilotHealUiResult.Failed(0, "VPS bağlı değil."),
        )
        return
    }
    val repo = autopilotRepoNow()
    if (repo.isBlank()) {
        onResult(
            PersistentVpsRunnerClient.AutopilotHealUiResult.Failed(0, "Aktif repo seçili değil."),
        )
        return
    }
    viewModelScope.launch(Dispatchers.IO) {
        val request =
            buildAutopilotHealRequest(
                repo = repo,
                baseBranch = autopilotBaseBranch(repo),
                log = "",
                commitSha = pr.headSha,
                source = "PR_CHECK",
            )
        val result = client.triggerAutopilotHeal(request)
        withContext(Dispatchers.Main) { onResult(result) }
    }
}

/** Gardener istemcisi; VPS yapılandırılmamışsa null. Token yalnızca istemci içinde kalır. */
fun ChatViewModel.gardenerClientOrNull(): PersistentVpsRunnerClient? = autopilotClientOrNull()

fun ChatViewModel.refreshGardener() = gardener.refresh()

fun ChatViewModel.runGardenerNow() = gardener.runNow()

fun ChatViewModel.pauseGardenerNow(reason: String = "Kokpit kill-switch") = gardener.pause(reason)

fun ChatViewModel.resumeGardenerNow() = gardener.resume()

/** Loads the logged keys; on first use imports the costs of the existing chats once. */
internal fun ChatViewModel.initLedger() {
    val fresh = !File(getApplication<Application>().filesDir, "ledger.jsonl").exists()
    if (fresh) {
        val imported =
            sessionStore.list().flatMap { meta ->
                sessionStore.load(meta.id).filterIsInstance<ChatMessage.UsageRecord>().map { r -> entryFor(meta.id, meta.repo, r) }
            }
        ledger.append(imported)
    }
    synchronized(loggedKeys) { loggedKeys.addAll(ledger.keys()) }
}

internal fun ChatViewModel.entryFor(
    session: String,
    repo: String,
    r: ChatMessage.UsageRecord,
) = LedgerEntry(
    at = r.at,
    session = session,
    repo = repo,
    role = r.role,
    model = r.model,
    input = r.usage.input,
    cached = r.usage.cached,
    output = r.usage.output + r.usage.thoughts,
    usd = agent.costOf(r),
)

internal fun ChatViewModel.isMeteredNetwork(): Boolean =
    runCatching {
        val cm =
            getApplication<Application>().getSystemService(
                android.content.Context.CONNECTIVITY_SERVICE,
            ) as? android.net.ConnectivityManager
        cm?.isActiveNetworkMetered == true
    }.getOrDefault(false)

internal fun ChatViewModel.isPowerSaveMode(): Boolean =
    runCatching {
        val pm = getApplication<Application>().getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
        pm?.isPowerSaveMode == true
    }.getOrDefault(false)

/** Gets ready for the message that is being written. On the phone that includes a free, debounced preview of what it would cost. */
fun ChatViewModel.onInputChanged(text: String) {
    previewJob?.cancel()
    if (talksOnRunner()) {
        // The worker there finds its files itself, and only the runner knows how long the conversation is.
        preview = null
        prefetcher.clear()
        if (settings.speculativePrefetchEnabled && text.isNotBlank() && !running) getRunnerReady()
        return
    }
    if (text.isBlank() || running) {
        preview = null
        prefetcher.clear()
        return
    }
    if (settings.speculativePrefetchEnabled) {
        val env =
            com.suarez.coder.prefetch.SpeculativePrefetcher.EnvironmentState(
                enabled = true,
                isMetered = isMeteredNetwork(),
                isPowerSaveMode = isPowerSaveMode(),
            )
        val canWarmVps = settings.executionMode != ExecutionMode.ZERO_VPS_ACTIONS && settings.sandboxUrl.isNotBlank()
        val warmFn: (suspend () -> Boolean)? =
            if (canWarmVps) {
                suspend {
                    val hot =
                        com.suarez.coder.execution.HotSandboxBackend(
                            settings.sandboxUrl,
                            settings.sandboxToken,
                            com.suarez.coder.execution
                                .defaultSandboxHttp(),
                            com.suarez.coder.execution
                                .GitHubActionsBackend(),
                            wakeUrl = settings.sandboxWakeUrl,
                        )
                    hot.warm(agent.tools.activeRepo())
                }
            } else {
                null
            }
        prefetcher.onDraftChanged(
            scope = viewModelScope,
            draftText = text,
            env = env,
            resolveLocalCandidates = { draft ->
                com.suarez.coder.decision.RouterLogic
                    .rank(
                        draft,
                        agent.tools.dependencyGraph
                            .sources()
                            .keys
                            .toList(),
                    ).take(5)
            },
            remoteWarm = warmFn,
        )
    }
    if (!settings.tokenPreview) {
        preview = null
        return
    }
    previewJob =
        viewModelScope.launch {
            delay(1200)
            preview =
                try {
                    val p = agent.preview(messages.toList(), text)
                    val c = p.costUsd
                    (if (p.exact) "≈ " else "~ ") + "${Pricing.formatTokens(p.tokens)} giriş token · ${Pricing.formatUsd(c)} " +
                        "(${Pricing.formatTry(c * settings.usdTry)}) · ${p.model}"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    "Token önizlemesi yok: ${e.message?.take(80)}"
                }
        }
}
