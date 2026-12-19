package com.suarez.coder.ui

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
import com.suarez.coder.util.runCatchingCancellable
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

/**
 * Evrim triage hakemi için etkin `(provider, model)` çiftini çözer.
 *
 * Sıra:
 * 1. `settings.draftJudgeModel` "provider/model" biçiminde açıkça yazılmışsa o ref kullanılır.
 * 2. Çıplak model id yazılmışsa sağlayıcı, API anahtarı tanımlı ilk geçerli rolden alınır:
 *    `AgentRole.VERIFIER` → `AgentRole.PLANNER` → `settings.provider`.
 * 3. `draftJudgeModel` boşsa aynı rol sırasıyla güvenli fallback yapılır; hiçbir rolün anahtarı
 *    yoksa ana sohbet sağlayıcısı + `currentModel` kullanılır.
 *
 * Kırmızı çizgi: `architectModel` okunmaz/ezilmez; `locked = true` rol bağlamaları
 * [com.suarez.coder.llm.RoleBindingResolver.resolve] üzerinden aynen korunur (yalnızca okunur).
 */
internal fun resolveEvolutionJudgeRef(settings: Settings): ModelRef {
    val explicit = settings.draftJudgeModel.trim()
    ModelRef.parse(explicit)?.let { return it }
    val roleRef =
        listOf(
            com.suarez.coder.data.AgentRole.VERIFIER,
            com.suarez.coder.data.AgentRole.PLANNER,
        ).firstNotNullOfOrNull { role ->
            runCatching {
                com.suarez.coder.llm.RoleBindingResolver
                    .resolve(settings, role)
            }.getOrNull()
                ?.takeIf { it.apiKey.isNotBlank() && it.ref.model.isNotBlank() }
                ?.ref
        }
    if (explicit.isNotBlank()) {
        return ModelRef(roleRef?.provider ?: settings.provider, explicit)
    }
    return roleRef ?: ModelRef(settings.provider, settings.currentModel)
}

class PendingConfirm(
    val title: String,
    val body: String,
    val okText: String,
    val cancelText: String,
    val answer: CompletableDeferred<Boolean>,
)

/**
 * Free Tier havuzunun canlı durumu (Kokpit kartı bunu okur).
 * Kırmızı çizgi: bu modelde API anahtarı alanı YOKTUR; SSE olaylarından yalnızca
 * sağlayıcı etiketi / model / rotasyon sayısı / özet alınır, anahtar asla saklanmaz ya da loglanmaz.
 */
data class FreeTierPoolStatus(
    val enabled: Boolean = false,
    val activeLabel: String = "",
    val activeProvider: String = "",
    val activeModel: String = "",
    val rotationCount: Int = 0,
    val summary: String = "",
)

/** Parallel Swarm DAG canlı fazı (Kokpit `ParallelSwarmCard` bunu okur). */
enum class SwarmPhase {
    IDLE,
    PLANNING,
    RUNNING,
    MERGING,
    INTEGRATED,
    FALLBACK,
}

/** Swarm alt görevi canlı satırı: yalnızca id/branch/status; payload gövdesi saklanmaz. */
data class SwarmSubtaskUi(
    val id: String,
    val branch: String,
    val status: String,
)

/**
 * Parallel Swarm DAG canlı durumu (Kokpit kartı bunu okur).
 * Kırmızı çizgi: bu modelde anahtar/token alanı YOKTUR; SSE olaylarından yalnızca
 * subtask id / branch / status / mergedBranches / kısa özet alınır.
 */
data class SwarmUiStatus(
    val enabled: Boolean = false,
    val maxBranches: Int = 3,
    val phase: SwarmPhase = SwarmPhase.IDLE,
    val subtasks: List<SwarmSubtaskUi> = emptyList(),
    val mergedBranches: List<String> = emptyList(),
    val summary: String = "",
)

/** Mutation Kill Score canlı fazı (Kokpit `MutationGateCard` bunu okur). */
enum class MutationPhase {
    IDLE,
    RUNNING,
    DONE,
    UNAVAILABLE,
}

/**
 * Mutation Kill Score canlı durumu (Kokpit kartı bunu okur).
 * Kırmızı çizgi: bu modelde anahtar/token alanı YOKTUR; SSE olayından yalnızca
 * killScorePercent / killed / survived / compileErrors / timeouts / survived konumları alınır.
 */
data class MutationUiStatus(
    val enabled: Boolean = false,
    val maxMutants: Int = 6,
    val phase: MutationPhase = MutationPhase.IDLE,
    val killScorePercent: Int = 100,
    val killed: Int = 0,
    val survived: Int = 0,
    val compileErrors: Int = 0,
    val timeouts: Int = 0,
    val survivedLocations: List<String> = emptyList(),
    val summary: String = "",
)

/** State of an in-app APK download, keyed by the link it came from. */
sealed class DownloadState {
    data class Running(
        val percent: Int,
    ) : DownloadState()

    data class Ready(
        val path: String,
    ) : DownloadState()

    data class Failed(
        val message: String,
    ) : DownloadState()
}

class ChatViewModel(
    app: Application,
) : AndroidViewModel(app) {
    val settings = Settings(app)

    // The evolution champion (values measured on real replays) before any agent is built.
    @Suppress("unused")
    private val evolvedLoaded = runCatching { Agent.applyEvolvedConfig(app.filesDir) }

    /** Measured self-improvement: replay scenarios, champion archive, the curve. */
    val logEvolution by lazy {
        com.suarez.coder.evolution
            .LogEvolutionService(java.io.File(app.filesDir, "evolution"), settings)
    }
    var logEvoStatus by mutableStateOf("")
    var logEvoBusy by mutableStateOf(false)
        private set

    /** Runs one measured evolution round now (VPS replays within the daily evolution budget). */
    fun runLogEvolutionRound() {
        if (logEvoBusy) return
        logEvoBusy = true
        logEvoStatus = "Evrim turu: senaryolar VPS'te yeniden oynatılıyor…"
        viewModelScope.launch {
            try {
                val text = withContext(Dispatchers.IO) { logEvolution.runRound() }
                runCatching { Agent.applyEvolvedConfig(getApplication<Application>().filesDir) }
                logEvoStatus = text
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logEvoStatus = "Evrim turu hatası: ${e.message?.take(160)}"
            } finally {
                logEvoBusy = false
            }
        }
    }

    /** Prompt of each session's running VPS job (a finished job becomes a replay scenario). */
    internal val vpsJobPrompts = java.util.concurrent.ConcurrentHashMap<String, String>()

    val embeddingManager =
        com.suarez.coder.memory.MemoryRuntime.embeddingManager(app).apply {
            setUnifiedEnabled(settings.embeddingGemmaEnabled)
            setVisionTowerEnabled(settings.embeddingGemmaVisionTowerEnabled)
            setTargetDimension(settings.embeddingGemmaTargetDim)
        }

    /** Agent of the chat on screen. A chat that keeps running in the background keeps its own agent. */
    var agent = Agent(settings, app.filesDir)
        internal set

    // Declared early: init code below may reach these before their own sections in this file.
    val skillsCtl by lazy { SkillsController(viewModelScope, { agent }) }
    val costs by lazy { CostController(settings, { ledger }, { evoStore }) }
    val mcp by lazy { McpController(viewModelScope, settings, { agent.tools }, { refreshSettings() }) }
    val edgeModels by lazy { EdgeModelController(getApplication(), viewModelScope, settings) { refreshSettings() } }
    val evals by lazy { EvalController(getApplication(), viewModelScope, settings, evoStore) { evoStatus = it } }
    val catalog by lazy {
        CatalogController(getApplication(), viewModelScope, settings, { agent }, { refreshSettings() }, { checkPrices() })
    }
    val gardener by lazy { GardenerController(viewModelScope, settings, { gardenerClientOrNull() }, { repoNow() }) }

    /** "VPS İşleri" dialog'u: `GET /v2/jobs` listesi + seçili işin canlı SSE akışı ve kontrolü. */
    val vpsJobs by lazy { VpsJobsController(viewModelScope, { autopilotClientOrNull() }, { onDeviceGuards() }) }
    internal val sessionStore = SessionStore(File(app.filesDir, "chats"), legacyChat = File(app.filesDir, "chat.json"))

    /** Yalnızca kilit defteri: sıkıştırmanın başladığı/bittiği yer; sohbet geçmişine dokunmaz. */
    internal val compactionJournal = CompactionJournal(File(app.filesDir, "compaction_journal.jsonl"))
    private val botRateLimiter = FreeModelRateLimiter()
    internal val prefetcher =
        com.suarez.coder.prefetch
            .SpeculativePrefetcher()
    val sharedTaskBoard =
        com.suarez.coder.bots.SharedFileStores
            .get(File(app.filesDir, "bots/taskboard.json")) {
                com.suarez.coder.bots
                    .SharedTaskBoard(it)
            }
    val botMailbox =
        com.suarez.coder.bots.SharedFileStores
            .get(File(app.filesDir, "bots/mailbox.json")) {
                com.suarez.coder.bots
                    .DurableMailbox(it)
            }
    val botProfileStore = BotProfileStore(File(app.filesDir, "bot_profiles.json"))
    val botQueueStore =
        com.suarez.coder.bots.SharedFileStores
            .get(File(app.filesDir, "bot_queue.json"), ::BotQueueStore)
    val botWalletGuard =
        com.suarez.coder.bots
            .BotWalletGuard(File(app.filesDir, "bots/wallets.json"), profileStore = botProfileStore)
    val botPlaybookStore =
        com.suarez.coder.bots
            .BotPlaybookStore(File(app.filesDir, "bots/playbooks"))
    val researchSkillLoader =
        com.suarez.coder.bots
            .ResearchSkillLoader(File(app.filesDir, "bots/research_skills"))
    val researchReportStore =
        com.suarez.coder.bots.SharedFileStores.get(File(app.filesDir, "bots/research_reports.json")) {
            com.suarez.coder.bots
                .ResearchReportStore(it)
        }
    val ongoingDotStore =
        com.suarez.coder.bots.OngoingDotScheduler
            .store(app)
    var botsVersion by mutableStateOf(0)
        internal set
    var lastOmniDecision by mutableStateOf<com.suarez.coder.omni.OmniRoutingDecision?>(null)
        internal set
    /** Cihaz-içi kalkanların oturum sayaçları (NPU ekranında gösterilir). */
    var onDeviceGuardStats by mutableStateOf(com.suarez.coder.edge.OnDeviceGuardStats())
        internal set
    internal var omniReadOnlyAgent: Agent? = null

    /** Live open-PR snapshot for the Kokpit / Botlar CI radar. Read-only; never merged from here. */
    val prRadar by lazy { PrRadarController(viewModelScope, prRadarHost()) }
    val openPrRadar get() = prRadar.openPrRadar
    val openPrRadarLoading get() = prRadar.openPrRadarLoading
    val openPrRadarMessage get() = prRadar.openPrRadarMessage

    fun refreshOpenPullRequestRadar() = prRadar.refresh()

    fun dispatchKodcuCiFix(pr: OpenPullRequestWithChecks) = prRadar.dispatchKodcuCiFix(pr)

    private fun prRadarHost(): PrRadarController.Host =
        object : PrRadarController.Host {
            override fun repo() = repoNow()

            override fun githubToken() = settings.githubToken

            override suspend fun listOpenPullRequests(repo: String) = agent.tools.github.listOpenPullRequestsWithChecks(repo, limit = 8)

            override val botProfileStore get() = this@ChatViewModel.botProfileStore
            override val botQueueStore get() = this@ChatViewModel.botQueueStore
            override val botMailbox get() = this@ChatViewModel.botMailbox
            override val botPool get() = this@ChatViewModel.botPool

            override fun createBotChatSession(
                linkedChatId: String,
                userIdea: String,
                brief: String,
                repo: String,
                branch: String,
            ) {
                this@ChatViewModel.createBotChatSession(
                    linkedChatId = linkedChatId,
                    userIdea = userIdea,
                    brief = brief,
                    repo = repo,
                    branch = branch,
                )
            }

            override fun bumpBots() {
                botsVersion++
            }
        }

    /** Parallel bot pool; normal chat keeps running independently of it. */
    val botPool =
        BotRunnerPool(
            scope = viewModelScope,
            queueStore = botQueueStore,
            profileStore = botProfileStore,
            sessionStore = sessionStore,
            walletGuard = botWalletGuard,
            playbookStore = botPlaybookStore,
            researchSkillLoader = researchSkillLoader,
            researchReportStore = researchReportStore,
            maxConcurrent = { settings.maxConcurrentBots },
            rateLimiter = botRateLimiter,
            onChatUpdated = { sessionId, msgs ->
                if (sessionId == currentSessionId && runs[sessionId] == null) {
                    viewModelScope.launch(Dispatchers.Main.immediate) {
                        if (sessionId == currentSessionId && runs[sessionId] == null) {
                            messages.clear()
                            messages.addAll(msgs)
                        }
                    }
                }
            },
            taskBoard = sharedTaskBoard,
            mailbox = botMailbox,
            settings = settings,
            onMissionChanged = {
                viewModelScope.launch(Dispatchers.Main.immediate) { botsVersion++ }
            },
            architectResponder = { mission, _, question ->
                val silentUi =
                    object : AgentUi {
                        override fun update() = Unit

                        override suspend fun confirm(
                            title: String,
                            body: String,
                            okText: String,
                            cancelText: String,
                        ) = false
                    }
                val archAgent = Agent(settings, app.filesDir)
                val tmpHistory = ArrayList<ChatMessage>()
                val reply =
                    archAgent.callModel(
                        history = tmpHistory,
                        messages = listOf(ChatMessage.User("Görev: ${mission.userIdea}\nRepo: ${mission.repo}\nSoru: $question")),
                        ref = archAgent.architectRef(),
                        role = "architect",
                        system = "Sen kilitli Mimar'sın. En fazla 5 satırlık net teknik çözüm ver; dosya/sembol uydurma.",
                        toolSpecs = emptyList(),
                        ui = silentUi,
                        useCache = false,
                        maxOut = 1_500,
                        thinking = "low",
                    )
                reply.text
            },
            worktreeProvisioner = { repo, branch, worktreeId ->
                if (settings.executionMode != ExecutionMode.ZERO_VPS_ACTIONS && settings.sandboxUrl.isNotBlank()) {
                    Agent(settings, app.filesDir).tools.hotBackend().createWorktree(repo, branch, worktreeId)
                }
            },
            worktreeCleaner = { worktreeId ->
                if (settings.executionMode != ExecutionMode.ZERO_VPS_ACTIONS && settings.sandboxUrl.isNotBlank()) {
                    Agent(settings, app.filesDir).tools.hotBackend().removeWorktree(worktreeId)
                }
            },
            worker = { mission, profile, chat ->
                AgentBotWorker(
                    context = app,
                    rateLimiter = botRateLimiter,
                    walletGuard = botWalletGuard,
                    researchSkillLoader = researchSkillLoader,
                    researchReportStore = researchReportStore,
                    profileStore = botProfileStore,
                ).run(mission, profile, chat)
            },
            projectIdForRepo = { repo ->
                settings
                    .profiles()
                    .firstOrNull { it.repo.equals(repo, ignoreCase = true) }
                    ?.id
                    .orEmpty()
            },
        )
    internal val ledger = Ledger(File(app.filesDir, "ledger.jsonl"))
    internal val loggedKeys = HashSet<String>()
    internal val planStore = OrchestratorStore(File(app.filesDir, "orchestrator"))
    val evoStore = EvolutionEngine.storeFor(app)
    val evoProposalStore =
        com.suarez.coder.evolution
            .EvolutionProposalStore(evoStore.dir)

    /** Self-evolution: state and actions live in [EvolutionController]; these keep the screen API unchanged. */
    val evolution by lazy { EvolutionController(evolutionHost()) }

    private fun evolutionHost(): EvolutionController.Host =
        object : EvolutionController.Host {
            override val scope get() = viewModelScope
            override val app: Application get() = getApplication()
            override val settings get() = this@ChatViewModel.settings
            override val agent get() = this@ChatViewModel.agent
            override val evoStore get() = this@ChatViewModel.evoStore
            override val evoProposalStore get() = this@ChatViewModel.evoProposalStore
            override var botsVersion
                get() = this@ChatViewModel.botsVersion
                set(v) {
                    this@ChatViewModel.botsVersion = v
                }

            override fun refreshSettings() = this@ChatViewModel.refreshSettings()

            override fun refreshSkills() {
                this@ChatViewModel.refreshSkills()
            }
        }

    fun refreshEvolution(autoJudge: Boolean = true) = evolution.refreshEvolution(autoJudge)

    internal fun overlayProposalUiState(
        items: List<com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal>,
        judgeCache: Map<String, com.suarez.coder.evolution.EvolutionProposalStore.JudgeRecommendation>,
    ): List<com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal> =
        evolution.overlayProposalUiState(items, judgeCache)

    internal fun hasConfiguredJudgeKey(): Boolean = evolution.hasConfiguredJudgeKey()

    fun runEvolutionTriageJudgeNow(forceRejudge: Boolean = true) = evolution.runEvolutionTriageJudgeNow(forceRejudge)

    fun approveEvolutionCandidate(candidateId: String) = evolution.approveEvolutionCandidate(candidateId)

    fun rejectEvolutionCandidate(candidateId: String) = evolution.rejectEvolutionCandidate(candidateId)

    internal fun findProposalById(candidateId: String): com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal? =
        evolution.findProposalById(candidateId)

    internal fun loadUnifiedById(candidateId: String): com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal? =
        evolution.loadUnifiedById(candidateId)

    fun evoToggleCompiledGuard(
        id: String,
        enabled: Boolean,
    ) = evolution.evoToggleCompiledGuard(id, enabled)

    fun evoApplyHarnessTune(id: String) = evolution.evoApplyHarnessTune(id)

    fun evoRunDeterministicNow() = evolution.evoRunDeterministicNow()

    fun evoSummary(): Map<String, String> = evolution.evoSummary()

    fun evoRunNow() = evolution.evoRunNow()

    fun evoUndo(entry: EvolutionLogEntry) = evolution.evoUndo(entry)

    suspend fun evoPrFiles(): List<String> = evolution.evoPrFiles()

    fun evoMerge() = evolution.evoMerge()

    fun evoReject() = evolution.evoReject()

    fun evoDismissCluster(key: String) = evolution.evoDismissCluster(key)

    fun evoArchiveRule(id: String) = evolution.evoArchiveRule(id)

    fun evoRestoreRule(id: String) = evolution.evoRestoreRule(id)

    fun evoAddRule(
        globs: String,
        text: String,
    ) = evolution.evoAddRule(globs, text)

    fun evoResetCtg() = evolution.evoResetCtg()

    fun evoPinImplementer(modelId: String) = evolution.evoPinImplementer(modelId)

    fun evoApproveSkill(name: String) = evolution.evoApproveSkill(name)

    fun evoResetAb() = evolution.evoResetAb()

    fun setAbEnabled(on: Boolean) = evolution.setAbEnabled(on)

    fun setSentinelEnabled(on: Boolean) = evolution.setSentinelEnabled(on)

    fun setSentinelHours(hours: Int) = evolution.setSentinelHours(hours)

    fun setSentinelRepos(text: String) = evolution.setSentinelRepos(text)

    fun setSentinelBudget(usd: Double) = evolution.setSentinelBudget(usd)

    fun setSentinelDraft(on: Boolean) = evolution.setSentinelDraft(on)

    fun evoDismiss() = evolution.evoDismiss()

    var evoPending
        get() = evolution.evoPending
        set(v) {
            evolution.evoPending = v
        }
    var evoParetoCandidates
        get() = evolution.evoParetoCandidates
        set(v) {
            evolution.evoParetoCandidates = v
        }
    var evoMetaCandidates
        get() = evolution.evoMetaCandidates
        set(v) {
            evolution.evoMetaCandidates = v
        }
    var evoAlphaRecords
        get() = evolution.evoAlphaRecords
        set(v) {
            evolution.evoAlphaRecords = v
        }
    var evoActiveProposals
        get() = evolution.evoActiveProposals
        set(v) {
            evolution.evoActiveProposals = v
        }
    var evoAutoRejectedProposals
        get() = evolution.evoAutoRejectedProposals
        set(v) {
            evolution.evoAutoRejectedProposals = v
        }
    var evoOpenedPrs
        get() = evolution.evoOpenedPrs
        set(v) {
            evolution.evoOpenedPrs = v
        }
    var evoJudgeBusy
        get() = evolution.evoJudgeBusy
        set(v) {
            evolution.evoJudgeBusy = v
        }
    var evoJudgeNote
        get() = evolution.evoJudgeNote
        set(v) {
            evolution.evoJudgeNote = v
        }
    internal val proposalPrStates get() = evolution.proposalPrStates
    var evoClusters
        get() = evolution.evoClusters
        set(v) {
            evolution.evoClusters = v
        }
    var evoRules
        get() = evolution.evoRules
        set(v) {
            evolution.evoRules = v
        }
    var evoCtg
        get() = evolution.evoCtg
        set(v) {
            evolution.evoCtg = v
        }
    var evoGeneral
        get() = evolution.evoGeneral
        set(v) {
            evolution.evoGeneral = v
        }
    var evoAb
        get() = evolution.evoAb
        set(v) {
            evolution.evoAb = v
        }
    var evoSentinel
        get() = evolution.evoSentinel
        set(v) {
            evolution.evoSentinel = v
        }
    var evoGenomes
        get() = evolution.evoGenomes
        set(v) {
            evolution.evoGenomes = v
        }
    var evoCompiledGuards
        get() = evolution.evoCompiledGuards
        set(v) {
            evolution.evoCompiledGuards = v
        }
    var evoHarnessTunes
        get() = evolution.evoHarnessTunes
        set(v) {
            evolution.evoHarnessTunes = v
        }
    var evoReplayReport
        get() = evolution.evoReplayReport
        set(v) {
            evolution.evoReplayReport = v
        }
    var evoLog
        get() = evolution.evoLog
        set(v) {
            evolution.evoLog = v
        }
    var evoStatus
        get() = evolution.evoStatus
        set(v) {
            evolution.evoStatus = v
        }
    var evoBusy
        get() = evolution.evoBusy
        set(v) {
            evolution.evoBusy = v
        }
    internal var evoSummaryCache
        get() = evolution.evoSummaryCache
        set(v) {
            evolution.evoSummaryCache = v
        }

    /** Last trace of this app run, so a corrective follow-up message or the thumbs can be attached to it. */
    internal var lastTraceId: String? = null

    /** Thumbs on the latest answer (1 / -1 / 0); reset by the next message. */
    var lastRating by mutableStateOf(0)
        internal set

    /** True while the latest finished run has a trace that can be rated. */
    var canRate by mutableStateOf(false)
        internal set
    val manager =
        com.suarez.coder.evolution
            .SelfManager(settings, evoStore)

    /** Orchestrator plan of the chat on screen (shown as a card), or null. */
    var activePlan by mutableStateOf<OrchestratorPlan?>(null)
        internal set

    /** Set by "Duraklat": the run stops after the current subtask. */
    var pauseRequested by mutableStateOf(false)
        internal set

    /** Id of the chat on screen. */
    var currentSessionId by mutableStateOf("")
        internal set
    internal val sessionTargets = ChatSessionTargetRegistry()
    var activeSessionTarget by mutableStateOf(
        ChatSessionTarget(
            repo = settings.contextRepo.ifBlank { settings.defaultRepo },
            branch = settings.contextRef.ifBlank { settings.defaultBranch },
            projectId = settings.activeProfileId,
        ),
    )
        internal set
    internal val vpsRunTargets = java.util.concurrent.ConcurrentHashMap<String, ChatSessionTarget>()

    /** The header follows the immutable run target while that chat is executing. */
    val headerRepo: String get() = runs[currentSessionId]?.target?.repo ?: vpsRunTargets[currentSessionId]?.repo ?: activeSessionTarget.repo
    val headerBranch: String get() =
        runs[currentSessionId]?.target?.branch ?: vpsRunTargets[currentSessionId]?.branch
            ?: activeSessionTarget.branch
    var sessions by mutableStateOf<List<SessionMeta>>(emptyList())
        internal set
    internal var activeBotHeaderTitle by mutableStateOf<String?>(null)
    val headerTitle: String
        get() =
            activeBotHeaderTitle
                ?: sessions.firstOrNull { it.id == currentSessionId }?.title?.takeIf { it.isNotBlank() }
                ?: "Sohbet"
    var profiles by mutableStateOf<List<ProjectProfile>>(emptyList())
        private set

    val messages = mutableStateListOf<ChatMessage>()

    var crashBanner by mutableStateOf<com.suarez.coder.qa.CrashLoopRecorder.Record?>(null)
        internal set
    var pendingSpec by mutableStateOf<com.suarez.coder.session.SpecCardModel?>(null)
        internal set

    /** Prepared (resized JPEG) images waiting to be sent with the next message. */
    val attachments = mutableStateListOf<String>()

    var visualProofEnabled by mutableStateOf(false)
        private set
    var pendingVoiceTranscript by mutableStateOf("")
        private set
    internal var lastVisualProof: PersistentVpsRunnerClient.VisualProofSummary? = null

    fun toggleVisualProof() {
        visualProofEnabled = !visualProofEnabled
    }

    fun captureVoiceTranscript(text: String) {
        pendingVoiceTranscript = text.trim().take(600)
    }

    fun clearPendingVoiceTranscript() {
        pendingVoiceTranscript = ""
    }

    internal fun effectiveVisualProofEnabled(hasImageAttachment: Boolean = attachments.isNotEmpty()): Boolean =
        visualProofEnabled || hasImageAttachment

    /** Set when images would go to a model that cannot see them; the UI asks before sending. */
    var visionWarning by mutableStateOf<String?>(null)
        internal set
    internal var pendingSendText: String? = null

    val downloads = mutableStateMapOf<String, DownloadState>()
    internal val apkDownloader = ApkDownloader({ settings.githubToken }, File(app.cacheDir, "apk"), Http.client)
    var running by mutableStateOf(false)
        internal set
    val isRunning: Boolean get() = running
    var pending by mutableStateOf<PendingConfirm?>(null)
        internal set

    /** Görünür hata kartı: çalışma istisnası asla sessizce yutulmaz; "Sıkıştır & Tekrar Dene" sunar. */
    var runError by mutableStateOf<String?>(null)
        internal set
    var architectOpinion by mutableStateOf<String?>(null)
        internal set
    var askingArchitect by mutableStateOf(false)
        private set
    var vpsTelemetry by mutableStateOf<com.suarez.coder.execution.HotSandboxBackend.SandboxTelemetry?>(null)
        internal set
    var providerBalances by mutableStateOf<List<com.suarez.coder.cost.ProviderBalanceClient.BalanceInfo>>(emptyList())
        internal set

    private val _freeTierPoolStatus = MutableStateFlow(FreeTierPoolStatus())

    /** Free Tier havuzunun canlı durumu; `"free_tier"` / `"free_tier_rotate"` SSE olaylarıyla güncellenir. */
    val freeTierPoolStatus: StateFlow<FreeTierPoolStatus> =
        _freeTierPoolStatus.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), FreeTierPoolStatus())

    /** Kokpit anahtarı: ayarı yazar ve canlı durumu anında yansıtır (anahtar bilgisi içermez). */
    fun setFreeTierModeEnabled(enabled: Boolean) {
        settings.freeTierModeEnabled = enabled
        _freeTierPoolStatus.value =
            _freeTierPoolStatus.value.copy(
                enabled = enabled,
                summary = if (enabled) _freeTierPoolStatus.value.summary else "",
            )
        refreshSettings()
    }

    private val _swarmStatus =
        MutableStateFlow(
            SwarmUiStatus(
                enabled = settings.parallelSwarmEnabled,
                maxBranches = settings.swarmMaxBranches,
            ),
        )

    /** Parallel Swarm DAG canlı durumu; `swarm_*` SSE olaylarıyla güncellenir. */
    val swarmStatus: StateFlow<SwarmUiStatus> = _swarmStatus.asStateFlow()

    /** Kokpit anahtarı: ayarı yazar ve canlı durumu anında yansıtır. Kapatınca faz IDLE'a döner. */
    fun setParallelSwarmEnabled(enabled: Boolean) {
        settings.parallelSwarmEnabled = enabled
        _swarmStatus.value =
            if (enabled) {
                _swarmStatus.value.copy(enabled = true)
            } else {
                _swarmStatus.value.copy(
                    enabled = false,
                    phase = SwarmPhase.IDLE,
                    subtasks = emptyList(),
                    mergedBranches = emptyList(),
                    summary = "",
                )
            }
        refreshSettings()
    }

    /** Kokpit dal seçici: 2..3 clamp'li değeri yazar ve canlı duruma yansıtır. */
    fun setSwarmMaxBranches(count: Int) {
        val clamped = count.coerceIn(2, 3)
        settings.swarmMaxBranches = clamped
        _swarmStatus.value = _swarmStatus.value.copy(maxBranches = clamped)
        refreshSettings()
    }

    private val _mutationStatus =
        MutableStateFlow(
            MutationUiStatus(
                enabled = settings.mutationGateEnabled,
                maxMutants = settings.mutationMaxMutants,
            ),
        )

    /** Mutation Kill Score canlı durumu; `mutation_kill_score` SSE olayıyla güncellenir. */
    val mutationStatus: StateFlow<MutationUiStatus> = _mutationStatus.asStateFlow()

    /** Kokpit anahtarı: ayarı yazar ve canlı durumu anında yansıtır. Kapatınca faz IDLE'a döner. */
    fun setMutationGateEnabled(enabled: Boolean) {
        settings.mutationGateEnabled = enabled
        _mutationStatus.value =
            if (enabled) {
                _mutationStatus.value.copy(enabled = true)
            } else {
                _mutationStatus.value.copy(
                    enabled = false,
                    phase = MutationPhase.IDLE,
                    killScorePercent = 100,
                    killed = 0,
                    survived = 0,
                    compileErrors = 0,
                    timeouts = 0,
                    survivedLocations = emptyList(),
                    summary = "",
                )
            }
        refreshSettings()
    }

    // ---- Sequential chat prompt queue + safe auto-merge / queue-end release ----

    /** Thread-safe observable queue of prompts waiting for the active job to finish cleanly. */
    val pendingChatPrompts = mutableStateListOf<String>()
    var chatQueuePaused by mutableStateOf(false)
        private set
    var chatQueuePauseReason by mutableStateOf("")
        private set
    var lastKnownPrNumber by mutableStateOf(0)
        internal set
    var lastKnownPrUrl by mutableStateOf("")
        private set
    var lastMergeReleaseNotice by mutableStateOf("")
        internal set

    fun setAutoMergeOnGreenCi(enabled: Boolean) {
        settings.autoMergeOnGreenCi = enabled
        refreshSettings()
    }

    fun setAutoReleaseOnQueueEnd(enabled: Boolean) {
        settings.autoReleaseOnQueueEnd = enabled
        refreshSettings()
    }

    /** Appends [prompt] to the queue; returns its 1-based position. */
    fun enqueueChatPrompt(prompt: String): Int {
        val clean = prompt.trim()
        if (clean.isBlank()) return pendingChatPrompts.size
        pendingChatPrompts.add(clean)
        return pendingChatPrompts.size
    }

    fun removeQueuedChatPrompt(index: Int) {
        if (index in pendingChatPrompts.indices) pendingChatPrompts.removeAt(index)
    }

    fun clearChatQueue() {
        pendingChatPrompts.clear()
        chatQueuePaused = false
        chatQueuePauseReason = ""
    }

    fun pauseChatQueue(reason: String) {
        chatQueuePaused = true
        chatQueuePauseReason = reason.trim()
    }

    /** Clears the pause and, when idle, launches the next queued prompt from fresh `main`. */
    fun resumeChatQueue() {
        chatQueuePaused = false
        chatQueuePauseReason = ""
        if (!running && pendingChatPrompts.isNotEmpty()) {
            val next = pendingChatPrompts.removeAt(0)
            doSend(next)
        }
    }

    /** PR opened by each session's job, with the repo it belongs to: a merge never takes another session's number. */
    internal val prBySession = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Int>>()

    internal fun prForSession(sid: String): Pair<String, Int>? = prBySession[sid]

    internal fun notePrFromEvent(
        json: org.json.JSONObject?,
        sid: String = currentSessionId,
        repo: String = "",
    ) {
        if (json == null) return
        var n = json.optInt("prNumber", 0)
        val url = json.optString("prUrl").trim()
        if (url.isNotBlank()) {
            val fromUrl = PersistentVpsRunnerClient.prNumberFromUrl(url)
            if (fromUrl > 0) n = fromUrl
        }
        if (n <= 0) return
        val r =
            repo
                .ifBlank {
                    Regex("github\\.com/([^/]+/[^/]+)/pull/")
                        .find(url)
                        ?.groupValues
                        ?.get(1)
                        .orEmpty()
                }.ifBlank { if (sid == currentSessionId) activeSessionTarget.repo.trim() else "" }
        if (r.isNotBlank()) prBySession[sid] = r to n
        // The visible "last PR" only follows the session on screen.
        if (sid == currentSessionId) {
            lastKnownPrNumber = n
            if (url.isNotBlank()) lastKnownPrUrl = url
        }
    }

    /**
     * Merge and release are irreversible: the chat command shows the repo, PR number and title (or tag and target
     * branch) and acts only after an explicit yes. A PR number is only taken from this session's own job.
     */
    internal fun confirmThen(cmd: ChatDirectCommand) {
        val sid = currentSessionId
        viewModelScope.launch {
            val repo = activeSessionTarget.repo.trim()
            val gh =
                com.suarez.coder.tools
                    .GitHub { settings.githubToken }
            when (cmd) {
                is ChatDirectCommand.Merge -> {
                    val own = prBySession[sid]
                    val n = if (cmd.prNumber > 0) cmd.prNumber else own?.takeIf { it.first.equals(repo, true) }?.second ?: 0
                    if (repo.isBlank() || n <= 0) {
                        messages +=
                            ChatMessage.Notice("Bu oturumda birleştirilecek PR yok; numarayı yazın (ör. \"#12 merge\").", isError = true)
                        return@launch
                    }
                    val title =
                        withContext(Dispatchers.IO) {
                            runCatching {
                                org.json
                                    .JSONObject(
                                        gh.raw("GET", "/repos/$repo/pulls/$n", null).substringAfter('\n'),
                                    ).optString("title")
                            }.getOrDefault("")
                        }
                    val ok =
                        ui.confirm(
                            "PR birleştirilsin mi?",
                            "Depo: $repo\nPR #$n" + (if (title.isNotBlank()) ": $title" else "") + "\n\nBu işlem geri alınamaz.",
                            "Birleştir",
                            "Vazgeç",
                        )
                    if (ok &&
                        sid == currentSessionId
                    ) {
                        mergePrNow(n)
                    } else if (!ok) {
                        messages += ChatMessage.Notice("Birleştirme iptal edildi.")
                    }
                }

                is ChatDirectCommand.Release -> {
                    if (repo.isBlank()) {
                        messages += ChatMessage.Notice("Release için depo seçili değil.", isError = true)
                        return@launch
                    }
                    val target = withContext(Dispatchers.IO) { runCatching { gh.defaultBranch(repo) }.getOrDefault("main") }
                    val ok =
                        ui.confirm(
                            "Release yayınlansın mı?",
                            "Depo: $repo\nDal: $target\nEtiket: ${cmd.tag.ifBlank { "(otomatik)" }}\n\nKullanıcılara yeni sürüm gider.",
                            "Yayınla",
                            "Vazgeç",
                        )
                    if (ok &&
                        sid == currentSessionId
                    ) {
                        publishReleaseNow(cmd.tag, target)
                    } else if (!ok) {
                        messages +=
                            ChatMessage.Notice("Release iptal edildi.")
                    }
                }
            }
            save(now = true)
        }
    }

    /**
     * Queue state machine after a VPS job reaches a terminal event.
     * Order is strict: prompt runs -> PR explicitly merged -> merge verified ->
     * next prompt starts from fresh `main`. On error/cancel, or when auto-merge is
     * on but the job did not merge, the queue pauses and nothing else launches.
     * Release fires only once, after the last queued item merged successfully.
     * Returns the next prompt to launch, or null. Pure w.r.t. launching (testable).
     */
    internal fun advanceChatQueueAfterTerminal(
        terminal: PersistentVpsRunnerClient.JobEvent?,
        mergedVerified: Boolean,
    ): String? {
        if (pendingChatPrompts.isEmpty() && !chatQueuePaused) return null
        val failed = terminal == null || terminal.isFailed || terminal.isCancelled
        if (failed) {
            pauseChatQueue(
                if (terminal?.isCancelled == true) {
                    "İş iptal edildi; kuyruk duraklatıldı."
                } else {
                    "İş hata ile bitti; kuyruk duraklatıldı."
                },
            )
            return null
        }
        if (settings.autoMergeOnGreenCi && !mergedVerified) {
            pauseChatQueue("Otomatik merge doğrulanmadı (CI kırmızı veya merge başarısız); kuyruk duraklatıldı.")
            return null
        }
        if (chatQueuePaused || pendingChatPrompts.isEmpty()) return null
        return pendingChatPrompts.removeAt(0)
    }

    /** True when the queue is drained and the last job merged — the only release trigger point. */
    internal fun shouldPublishReleaseOnQueueEnd(mergedVerified: Boolean): Boolean =
        settings.autoReleaseOnQueueEnd && pendingChatPrompts.isEmpty() && !chatQueuePaused && mergedVerified

    // Direct chat commands: "PR #159'u merge et", "#159 merge et", "merge et", "release yayınla".
    internal sealed interface ChatDirectCommand {
        data class Merge(
            val prNumber: Int,
        ) : ChatDirectCommand

        data class Release(
            val tag: String,
        ) : ChatDirectCommand
    }

    internal fun parseDirectChatCommand(text: String): ChatDirectCommand? {
        val clean = text.trim()
        if (clean.isBlank() || clean.contains('\n') || clean.length > 60) return null
        val lower = clean.lowercase()
        // Narrow anchored patterns only: a coding prompt that merely mentions
        // "merge et" mid-sentence must never be hijacked as a direct command.
        val mergeMatch =
            Regex("""^(?:pr\s*)?#?(\d+)(?:'?(?:u|ü|i|ı|a|e))?\s+(?:merge\s+et|mergele|merge)$""")
                .matchEntire(lower)
        if (mergeMatch != null) {
            val n = mergeMatch.groupValues[1].toIntOrNull() ?: 0
            return ChatDirectCommand.Merge(n.coerceAtLeast(0))
        }
        if (lower == "merge et" || lower == "mergele" || lower == "merge") {
            // 0 = "this session's PR", resolved (and confirmed) in confirmThen.
            return ChatDirectCommand.Merge(0)
        }
        val releaseMatch =
            Regex("""^release\s+(?:yayınla|yayinla|publish)(?:\s+(\S+))?$""").matchEntire(lower)
        if (releaseMatch != null) {
            val rawTag = releaseMatch.groupValues[1]
            val tag =
                Regex("""v?\d+\.\d+\.\d+(?:[-+][0-9a-z.\-]+)?""").find(rawTag)?.value.orEmpty()
            return ChatDirectCommand.Release(tag)
        }
        if (lower == "release") return ChatDirectCommand.Release("")
        return null
    }

    /** Kokpit mutant seçici: 1..12 clamp'li değeri yazar ve canlı duruma yansıtır. */
    fun setMutationMaxMutants(count: Int) {
        val clamped = count.coerceIn(1, 12)
        settings.mutationMaxMutants = clamped
        _mutationStatus.value = _mutationStatus.value.copy(maxMutants = clamped)
        refreshSettings()
    }

    /**
     * VPS `mutation_kill_score` olayını canlı duruma çevirir.
     * Yalnızca killScorePercent / killed / survived / compileErrors / timeouts /
     * survived `file:line` konumları / kısa özet okunur; olay gövdesinin tamamı saklanmaz.
     */
    internal fun applyMutationEvent(
        kind: String,
        json: org.json.JSONObject,
    ) {
        val message = json.optString("message").trim()
        val status = json.optString("status").trim()
        val outcomes = json.optJSONArray("outcomes")
        val survivedLocations =
            if (outcomes != null && outcomes.length() > 0) {
                (0 until outcomes.length()).mapNotNull { i ->
                    val o = outcomes.optJSONObject(i) ?: return@mapNotNull null
                    if (!o.optString("status").equals("SURVIVED", ignoreCase = true)) return@mapNotNull null
                    val path = o.optString("filePath").trim()
                    val line = o.optInt("lineNumber", 0)
                    if (path.isBlank() || line <= 0) null else "$path:$line"
                }
            } else {
                _mutationStatus.value.survivedLocations
            }
        _mutationStatus.value =
            _mutationStatus.value.copy(
                enabled = true,
                phase =
                    if (status.equals("UNAVAILABLE", ignoreCase = true)) {
                        MutationPhase.UNAVAILABLE
                    } else {
                        MutationPhase.DONE
                    },
                killScorePercent = json.optInt("killScorePercent", _mutationStatus.value.killScorePercent),
                killed = json.optInt("killed", _mutationStatus.value.killed),
                survived = json.optInt("survived", _mutationStatus.value.survived),
                compileErrors = json.optInt("compileErrors", _mutationStatus.value.compileErrors),
                timeouts = json.optInt("timeouts", _mutationStatus.value.timeouts),
                survivedLocations = survivedLocations,
                summary = message.ifBlank { _mutationStatus.value.summary },
            )
    }

    /**
     * VPS `swarm_plan` / `swarm_subtask` / `swarm_subtask_done` / `swarm_merge` /
     * `swarm_integrated` / `swarm_fallback` olayını canlı duruma çevirir.
     * Yalnızca subtask id / branch / status / mergedBranches / kısa özet okunur;
     * olay gövdesinin tamamı saklanmaz ya da loglanmaz.
     */
    internal fun applySwarmEvent(
        kind: String,
        json: org.json.JSONObject,
    ) {
        val message = json.optString("message").trim()
        val summary = message.ifBlank { _swarmStatus.value.summary }
        when (kind.lowercase()) {
            "swarm_plan" -> {
                val order = json.optJSONArray("order")
                val subtasks =
                    if (order != null && order.length() > 0) {
                        (0 until order.length()).map { i ->
                            SwarmSubtaskUi(
                                id = order.optString(i).trim().ifBlank { "subtask-${i + 1}" },
                                branch = "",
                                status = "planned",
                            )
                        }
                    } else {
                        val count = json.optInt("subtasks", 0)
                        (1..count.coerceIn(0, 3)).map { n ->
                            SwarmSubtaskUi(id = "subtask-$n", branch = "", status = "planned")
                        }
                    }
                _swarmStatus.value =
                    _swarmStatus.value.copy(
                        enabled = true,
                        phase = SwarmPhase.PLANNING,
                        subtasks = subtasks,
                        mergedBranches = emptyList(),
                        summary = summary,
                    )
            }

            "swarm_subtask", "swarm_subtask_done" -> {
                val id =
                    json.optString("subtaskId").trim().ifBlank { json.optString("id").trim() }
                if (id.isBlank()) return
                val branch = json.optString("branch").trim()
                val status =
                    json.optString("status").trim().ifBlank {
                        if (kind.equals("swarm_subtask_done", ignoreCase = true)) "done" else "running"
                    }
                val current = _swarmStatus.value.subtasks
                val next =
                    if (current.any { it.id == id }) {
                        current.map { if (it.id == id) SwarmSubtaskUi(id, branch.ifBlank { it.branch }, status) else it }
                    } else {
                        current + SwarmSubtaskUi(id, branch, status)
                    }
                _swarmStatus.value =
                    _swarmStatus.value.copy(
                        enabled = true,
                        phase = SwarmPhase.RUNNING,
                        subtasks = next,
                        summary = summary,
                    )
            }

            "swarm_merge" -> {
                val merged = json.optJSONArray("mergedBranches")
                val branches =
                    if (merged != null && merged.length() > 0) {
                        (0 until merged.length()).mapNotNull { merged.optString(it).trim().takeIf { b -> b.isNotBlank() } }
                    } else {
                        _swarmStatus.value.mergedBranches
                    }
                _swarmStatus.value =
                    _swarmStatus.value.copy(
                        enabled = true,
                        phase = SwarmPhase.MERGING,
                        mergedBranches = branches,
                        summary = summary,
                    )
            }

            "swarm_integrated" -> {
                val merged = json.optJSONArray("mergedBranches")
                val branches =
                    if (merged != null && merged.length() > 0) {
                        (0 until merged.length()).mapNotNull { merged.optString(it).trim().takeIf { b -> b.isNotBlank() } }
                    } else {
                        _swarmStatus.value.mergedBranches
                    }
                _swarmStatus.value =
                    _swarmStatus.value.copy(
                        enabled = true,
                        phase = SwarmPhase.INTEGRATED,
                        mergedBranches = branches,
                        summary = summary,
                    )
            }

            "swarm_fallback" -> {
                val reason =
                    json.optString("reason").trim().ifBlank { json.optString("fallbackReason").trim() }
                _swarmStatus.value =
                    _swarmStatus.value.copy(
                        enabled = true,
                        phase = SwarmPhase.FALLBACK,
                        summary = reason.ifBlank { summary },
                    )
            }

            else -> {
                Unit
            }
        }
    }

    /**
     * VPS `free_tier` / `free_tier_rotate` olayını canlı duruma çevirir.
     * Yalnızca etiket/sağlayıcı/model/rotasyon/özet okunur; olayda anahtar alanı olsa bile yok sayılır.
     */
    internal fun applyFreeTierEvent(
        kind: String,
        json: org.json.JSONObject?,
    ) {
        if (json == null) return
        val label = json.optString("activeLabel").ifBlank { json.optString("active") }
        val provider = json.optString("provider")
        val model = json.optString("model")
        val rotations = json.optInt("rotationCount", _freeTierPoolStatus.value.rotationCount)
        val message = json.optString("message")
        val status = json.optString("status")
        val reason = json.optString("reason")
        val summary =
            listOf(message, status, reason.takeIf { it.isNotBlank() }?.let { "neden: $it" })
                .filterNotNull()
                .filter { it.isNotBlank() }
                .joinToString(" · ")
                .ifBlank { _freeTierPoolStatus.value.summary }
        _freeTierPoolStatus.value =
            FreeTierPoolStatus(
                enabled = true,
                activeLabel = label.ifBlank { _freeTierPoolStatus.value.activeLabel },
                activeProvider = provider.ifBlank { _freeTierPoolStatus.value.activeProvider },
                activeModel = model.ifBlank { _freeTierPoolStatus.value.activeModel },
                rotationCount =
                    if (kind ==
                        "free_tier_rotate"
                    ) {
                        maxOf(rotations, _freeTierPoolStatus.value.rotationCount + 1)
                    } else {
                        rotations
                    },
                summary = summary,
            )
    }

    var harnessTelemetry by mutableStateOf<com.suarez.coder.mesh.DeterministicTrajectoryRecorder.TelemetrySummary?>(null)
        internal set
    var evolutionVelocity by mutableStateOf(EvolutionVelocitySnapshot())
        internal set
    var wheelTelemetry by mutableStateOf(
        com.suarez.coder.wheel
            .WheelTelemetrySnapshot(),
    )
        private set

    /** Son çark telemetri güncellemesi VPS Persistent SSE akışından geldiyse true (NPU Wheel v2 rozeti). */
    var wheelTelemetryFromVps by mutableStateOf(false)
        private set

    /** Aktif/son VPS işinin `job_summary` olayından gelen yapılandırılmış Türkçe başarısızlık özeti. */
    var lastVpsFailureSummary by mutableStateOf<VpsFailureSummary?>(null)
        internal set

    // ---- Overnight Red-Team & Repo Gardener (Killer #5 Part 2) ----
    val gardenerStatus: PersistentVpsRunnerClient.GardenerStatusSnapshot? get() = gardener.status
    val gardenerReports: List<PersistentVpsRunnerClient.GardenerReportSnapshot> get() = gardener.reports
    val gardenerBusy: Boolean get() = gardener.busy
    val gardenerNotice: String get() = gardener.notice
    var gardenerMode: String
        get() = gardener.mode
        set(value) {
            gardener.mode = value
        }

    /** Bu VPS işine ait kümülatif KV-cache sayaçları; yeni VPS işi başlarken sıfırlanır. */
    internal var vpsCacheInputTokens: Long = 0L
        private set
    internal var vpsCacheHitTokens: Long = 0L
        private set

    /**
     * VPS `prefix` / `cache` / `failure_chord` / `swarm_*` olayını canlı çark telemetrisine çevirir.
     * Yalnızca hash ve sayısal alanlar okunur; ham olay gövdesi saklanmaz ya da loglanmaz.
     * Saf indirgeme [reduceVpsWheelEvent] içindedir (bkz. VpsWheelReducer.kt).
     */
    internal fun applyVpsWheelEvent(
        kind: String,
        json: org.json.JSONObject,
    ) {
        val normalized = kind.trim().lowercase()
        val delta =
            when (normalized) {
                "prefix" -> {
                    VpsWheelDelta(activePrefixHash = json.optString("prefixSha256").trim())
                }

                "cache" -> {
                    VpsWheelDelta(
                        cacheInputTokens = json.optLong("inputTokens", 0L).coerceAtLeast(0L),
                        cacheHitTokens = json.optLong("cachedTokens", 0L).coerceAtLeast(0L),
                        cachePctFallback = json.optInt("cachePct", 0),
                    )
                }

                "swarm_plan" -> {
                    val order = json.optJSONArray("order")
                    val planned =
                        if (order != null && order.length() > 0) {
                            order.length()
                        } else {
                            json.optInt("subtasks", 0)
                        }
                    VpsWheelDelta(parallelWorkerCount = planned.coerceIn(1, 3))
                }

                "swarm_subtask", "swarm_subtask_done" -> {
                    val active =
                        maxOf(
                            _swarmStatus.value.subtasks.size,
                            wheelTelemetry.parallelWorkerCount,
                        )
                    VpsWheelDelta(parallelWorkerCount = active.coerceIn(1, 3))
                }

                "job_summary" -> {
                    VpsWheelDelta(
                        failureSummary = PersistentVpsRunnerClient.parseFailureSummary(json)?.toVpsFailureSummary(),
                    )
                }

                else -> {
                    VpsWheelDelta()
                }
            }
        val result =
            reduceVpsWheelEvent(
                current = wheelTelemetry,
                cacheInputTokens = vpsCacheInputTokens,
                cacheHitTokens = vpsCacheHitTokens,
                kind = normalized,
                delta = delta,
                previousFailureSummary = lastVpsFailureSummary,
            )
        wheelTelemetry = result.state
        vpsCacheInputTokens = result.cacheInputTokens
        vpsCacheHitTokens = result.cacheHitTokens
        lastVpsFailureSummary = result.failureSummary
        if (result.fromVps) wheelTelemetryFromVps = true
        if (result.failureChord) {
            agent.npuImpact.recordFailureChordEpisodicHit()
        }
    }

    /** Yeni VPS işi başlarken kümülatif VPS cache sayaçlarını sıfırlar. */
    internal fun resetVpsWheelCacheAccumulators() {
        vpsCacheInputTokens = 0L
        vpsCacheHitTokens = 0L
        lastVpsFailureSummary = null
    }

    /**
     * VPS işi terminale ulaştığında kümülatif VPS KV-cache yüzdesini NPU etki defterine yazar.
     * Açık tur yoksa önce [NpuImpactTelemetry.beginRun] ile boş bir tur açılır; defter zaten
     * açık bir turu kapatıyorsa (Hibrit köprüsü) o tur VPS yüzdesiyle mühürlenir.
     */
    internal fun recordVpsWheelCacheOnCompletion() {
        if (vpsCacheInputTokens <= 0L) return
        val kvCachePercent =
            ((vpsCacheHitTokens.coerceIn(0L, vpsCacheInputTokens) * 100.0) / vpsCacheInputTokens.toDouble())
                .toInt()
                .coerceIn(0, 100)
        if (agent.npuImpact.liveSnapshot().openRun == null) {
            agent.npuImpact.beginRun()
        }
        agent.npuImpact.endRun(kvCachePercent = kvCachePercent)
        npuImpact = agent.npuImpact.liveSnapshot()
    }

    /**
     * Session Benchmark & Savings Ledger: VPS `benchmark_summary` olaylarının yerel JSON defteri
     * (app files dir, son 50 koşu). Kokpit "Benchmark & A/B" bölümü bu listeyi okur.
     */
    val benchmarkStore =
        com.suarez.coder.data.SessionBenchmarkStore(
            File(app.filesDir, "benchmarks/session-benchmarks.json"),
        )
    var benchmarkRuns by mutableStateOf<List<com.suarez.coder.benchmark.SessionBenchmarkRecord>>(emptyList())
        internal set

    // ---- Pinned Live LLM Council ("Konsey"): KonseyController ----
    val konsey by lazy { KonseyController(app, viewModelScope, settings, konseyHost()) }
    val konseyStore: KonseyStore get() = konsey.konseyStore
    val konseyConfig: KonseyConfig get() = konsey.konseyConfig
    val konseyState: KonseyState get() = konsey.konseyState
    val konseyOpen: Boolean get() = konsey.konseyOpen
    val konseyRevisionTargetVerdictId: String? get() = konsey.konseyRevisionTargetVerdictId
    internal var konseyClientFactoryOverride: CouncilClientFactory?
        get() = konsey.konseyClientFactoryOverride
        set(value) {
            konsey.konseyClientFactoryOverride = value
        }

    /** Kümülatif NPU tasarruf kartı. Açık tur tahmini [NpuImpactTelemetry.Snapshot.liveInputTokensSaved] içindedir. */
    var npuImpact by mutableStateOf(NpuImpactTelemetry.Snapshot())
        private set
    var preview by mutableStateOf<String?>(null)
        internal set

    /** What the agent is waiting for and since when (for the live timer). */
    var status by mutableStateOf<String?>(null)
        internal set
    var statusSince by mutableStateOf(0L)
        private set
    var runStartedAtMs by mutableStateOf(0L)
        internal set
    var lastMeaningfulProgressMs by mutableStateOf(0L)
        internal set
    var liveStepCount by mutableStateOf(0)
        internal set
    var liveToolName by mutableStateOf<String?>(null)
        internal set
    internal var clockMs: () -> Long = { System.currentTimeMillis() }
    var streamingText by mutableStateOf<String?>(null)
        internal set

    /** Pending GitHub webhook events received by Cloud Run while idle/awake. */
    var webhookEvents by mutableStateOf<List<String>>(emptyList())
        internal set

    /** Bumped whenever settings shown on the chat screen change. */
    var settingsVersion by mutableStateOf(0)
        internal set

    init {
        // Every saved setting (from any screen, worker or the agent) refreshes the UI state; screens no longer
        // depend on remembering to call refreshSettings() after a write.
        viewModelScope.launch {
            var last = settings.changes.value
            settings.changes.collect { v ->
                if (v == last) return@collect
                last = v
                kotlinx.coroutines.delay(SETTINGS_REFRESH_COALESCE_MS)
                if (settings.changes.value == v) refreshSettings()
            }
        }
    }

    var effectiveExecutionMode by mutableStateOf(settings.executionMode)
        internal set
    var executionModeNotice by mutableStateOf<String?>(null)
        internal set
    var activeVpsJobId by mutableStateOf<String?>(null)
        internal set
    var activeVpsJobPaused by mutableStateOf(false)
        internal set
    internal var modeOverriddenByFallback = false
    internal val vpsJobStreams = java.util.concurrent.ConcurrentHashMap<String, Job>()
    internal val lastVpsJobStreams = java.util.concurrent.ConcurrentHashMap<String, Job>()
    internal var persistentRunnerClientFactory: ((baseUrl: String, token: String) -> PersistentVpsRunnerClient)? = null

    /** A run and the chat it belongs to; it keeps going when the user switches chats (background task). */
    internal class Run(
        val sid: String,
        val agent: Agent,
        val work: MutableList<ChatMessage>,
        val target: ChatSessionTarget,
    ) {
        var job: Job? = null
        var base: Pair<String, String>? = null
    }

    internal val runs = java.util.concurrent.ConcurrentHashMap<String, Run>()

    /** Chats whose run continues in the background. */
    var backgroundRuns by mutableStateOf<Set<String>>(emptySet())
        private set
    internal val job: Job? get() = runs[currentSessionId]?.job
    internal val maxRuns = 3

    /** Kalıcı FIFO bekleyen görev kuyruğu (kapasite doluyken ret yerine sıra). */
    internal val pendingRunStore =
        com.suarez.coder.data.PendingRunQueueStore(
            java.io.File(app.filesDir, "pending_runs.json"),
        )
    var pendingRuns by mutableStateOf<List<com.suarez.coder.data.PendingRunRecord>>(emptyList())
        internal set
    internal val pendingRunBlocks =
        java.util.concurrent.ConcurrentHashMap<
            String,
            suspend (
                ChatSessionTarget,
                MutableList<ChatMessage>,
                AgentUi,
            ) -> Unit,
        >()
    internal val pendingRunAgents = java.util.concurrent.ConcurrentHashMap<String, Agent>()
    internal val pendingRunWork = java.util.concurrent.ConcurrentHashMap<String, List<ChatMessage>>()

    init {
        viewModelScope.launch {
            pendingRunStore.updates.collect { pendingRuns = it }
        }
    }

    /** Bu sohbete ait bekleyen görevler (yalnızca gönderildiği sohbette gösterilir). */
    val pendingRunsForCurrentSession: List<com.suarez.coder.data.PendingRunRecord>
        get() = pendingRuns.filter { it.sessionId == currentSessionId }

    fun pendingRunPosition(queueId: String): Int = pendingRunStore.positionOf(queueId)

    internal fun refreshBackground() {
        backgroundRuns = runs.keys.filter { it != currentSessionId }.toSet()
    }

    internal var previewJob: Job? = null

    /** Set when the first CI wait starts and notifications are not allowed yet; the UI asks once. */
    var askNotificationPermission by mutableStateOf(false)
        internal set
    private var askedNotificationPermission = false

    fun notificationPermissionAsked() {
        askNotificationPermission = false
    }

    init {
        // Yarım kalan sıkıştırma (orphan START) kurtarma dahil başlatma IO'su Dispatchers.IO üzerinde çalışır.
        currentSessionId = sessionStore.newId()
        wire(agent)
        com.suarez.coder.qa.CrashLoopRecorder.screen = { "sohbet" }
        com.suarez.coder.qa.CrashLoopRecorder.repo = { repoNow() }
        com.suarez.coder.qa.CrashLoopRecorder.version = {
            runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull().orEmpty()
        }
        com.suarez.coder.notifications.MissionBus.stop = { stop() }
        viewModelScope.launch(Dispatchers.IO) {
            val allSessions = sessionStore.list()
            val latest = allSessions.firstOrNull()
            val loadedMsgs = if (latest != null) sessionStore.load(latest.id) else emptyList()
            val dangling =
                com.suarez.coder.security.Guard
                    .closeDangling(loadedMsgs)
            val recovered = runCatching { compactionJournal.recoverOrphans() }.getOrDefault(emptySet())
            val recoveryMsg = compactionJournal.recoveryNotice(recovered)?.let { ChatMessage.Notice(it) }
            val loadedProfiles = settings.profiles()
            val targetSid = latest?.id ?: currentSessionId
            val initialTarget = targetForSession(targetSid)
            val recoveredPlan = planStore.recover(targetSid)
            val loadedKonsey = konseyStore.load()
            com.suarez.coder.qa.CrashLoopRecorder
                .install(app.filesDir)
            val crashRec =
                com.suarez.coder.qa.CrashLoopRecorder
                    .pending(app.filesDir)
            if (settings.evoEnabled) {
                com.suarez.coder.evolution.WeeklyWorker
                    .schedule(app, settings.evoWifiOnly)
                com.suarez.coder.evolution.LogEvolutionWorker
                    .schedule(app)
            }
            if (settings.sentinelEnabled) {
                com.suarez.coder.evolution.RepoSentinelWorker
                    .schedule(app, settings.sentinelHours)
            }
            com.suarez.coder.bots.OngoingDotScheduler
                .scheduleAll(app)
            val (dueBriefing, briefKey) =
                com.suarez.coder.bots.ProactiveBriefingEngine.shouldSendScheduledNotification(
                    enabled = settings.proactiveBriefingEnabled,
                    configuredHour = settings.proactiveBriefingHour,
                    lastNotifiedDayHourKey = settings.proactiveBriefingLastKey,
                )
            val paretoGate =
                com.suarez.coder.evolution
                    .ParetoEvolutionGate(java.io.File(evoStore.dir, "pareto_candidates.json"))
            val pendingEvoWinners = paretoGate.pendingWinnerCandidates()
            val pendingMeta =
                com.suarez.coder.evolution
                    .MetaEvolutionController(
                        com.suarez.coder.evolution.MetaEvolutionController
                            .defaultFile(evoStore.dir),
                    ).pendingMetaCandidates()
            val alphaRecs =
                com.suarez.coder.evolution
                    .AlphaEvolveKernelRunner(
                        com.suarez.coder.evolution.AlphaEvolveKernelRunner
                            .defaultFile(evoStore.dir),
                    ).pendingRecordsBlocking()
            com.suarez.coder.evolution
                .ToolAndSkillSynthesizer(
                    com.suarez.coder.evolution.ToolAndSkillSynthesizer
                        .defaultFile(evoStore.dir),
                ).installActiveRulesIntoPreFlight()
            if (dueBriefing) {
                settings.proactiveBriefingLastKey = briefKey
                val card =
                    com.suarez.coder.bots.ProactiveBriefingEngine.buildBriefing(
                        missions = botQueueStore.all(),
                        researchReports = researchReportStore.all(),
                        roomMessages = botMailbox.inbox("user", unackedOnly = true),
                        evolutionCandidates = pendingEvoWinners,
                        metaEvolutionCandidates = pendingMeta,
                        alphaEvolveRecords = alphaRecs,
                    )
                com.suarez.coder.notifications.CoderMissionNotification
                    .notifyBriefing(app, card.title, card.compactSummary)
            }
            withContext(Dispatchers.Main) {
                sessions = allSessions
                profiles = loadedProfiles
                crashBanner = crashRec
                currentSessionId = targetSid
                sessionTargets[targetSid] = initialTarget
                activeSessionTarget = initialTarget
                configureAgentTarget(agent, initialTarget)
                if (!running && messages.isEmpty()) {
                    messages.addAll(loadedMsgs)
                    messages.addAll(dangling)
                    if (recoveryMsg != null) messages += recoveryMsg
                    activePlan = recoveredPlan
                }
                konsey.restoreLoaded(loadedKonsey)
                if (!running && crashRec != null && settings.autoCrashRepair &&
                    com.suarez.coder.qa.CrashLoopRecorder
                        .shouldAutoRepair(app.filesDir, crashRec)
                ) {
                    fixLastCrash(autoTriggered = true)
                }
            }
            initLedger()
            // Açılışta ücretli hakem çağrısı yapılmaz; hakem kullanıcı Evrim ekranını açınca / elle çalışır.
            refreshEvolution(autoJudge = false)
            if (settings.openrouterMeta.isNotBlank()) {
                val cachedOr = OpenRouterCatalog.fromMeta(settings.openrouterMeta)
                if (cachedOr.isNotEmpty()) {
                    Pricing.registerDynamicPrices(cachedOr.mapValues { it.value.price })
                }
            }
            if (!isRobolectricRuntime()) {
                PricingCatalogSync.launchBackgroundSync(
                    scope = viewModelScope,
                    cacheFile = File(app.filesDir, "pricing_catalog_cache.json"),
                )
            }
            // New crashes and, after a self-update, a crash spike (rolled back at level 3).
            val cycle =
                com.suarez.coder.evolution
                    .WeeklyCycle(app, settings, evoStore)
            cycle.watchCrashes()
            val msg = runCatching { cycle.rollbackIfNeeded() }.getOrNull()
            withContext(Dispatchers.Main) { crashNotice = msg }
            triggerAutoNpuIndexIfNeeded()
            // Every chat still waiting for a VPS job, not just the latest: otherwise the other tasks never report back.
            reconnectAllPendingVpsJobs()
            withContext(Dispatchers.Main) { drainPendingRuns() }
        }
        // refreshEvolution() yukarıdaki başlangıç işinde bir kez çalışır; ikinci çağrı kaldırıldı.
        // Keep the model lists fresh in the background (once a day), so nobody has to press "Modelleri getir".
        if (System.currentTimeMillis() - settings.catalogAt > 24 * 3_600_000L) refreshCatalog(quiet = true)
    }

    /** Connects an agent to the app: memory, learned choices, plans, CI notifications, similar tasks. */
    internal fun wire(a: Agent): Agent {
        a.memoryStore =
            com.suarez.coder.memory.MemoryRuntime
                .store(getApplication())
        val vpsBridge =
            if (settings.executionMode != ExecutionMode.ZERO_VPS_ACTIONS && settings.sandboxUrl.isNotBlank()) {
                a.tools.hotBackend().asVpsMemoryBridge()
            } else {
                null
            }
        com.suarez.coder.memory.MemoryRuntime
            .attachVpsBridge(vpsBridge)
        a.multimodalMemory =
            com.suarez.coder.memory.MemoryRuntime
                .multimodal(getApplication())
        a.semanticDecisionCache =
            com.suarez.coder.memory.MemoryRuntime
                .semanticDecisionCache(getApplication())
        a.hybridCodeRetriever =
            com.suarez.coder.memory.MemoryRuntime
                .codeRetriever(getApplication())
        a.semanticRouter =
            com.suarez.coder.memory.MemoryRuntime
                .semanticRouter(getApplication())
        a.visionEmbedder =
            com.suarez.coder.memory.MemoryRuntime
                .visionEmbedder(getApplication())
        a.npuVisualCodeMatcher =
            com.suarez.coder.context.NpuVisualCodeMatcher(
                embeddingManager =
                    com.suarez.coder.memory.MemoryRuntime
                        .embeddingManager(getApplication()),
                retrieverProvider = { a.hybridCodeRetriever },
            )
        a.semanticMemoryHub =
            com.suarez.coder.memory.MemoryRuntime
                .semanticMemoryHub(getApplication())
        val sharedEmb =
            com.suarez.coder.memory.MemoryRuntime
                .embeddingManager(getApplication())
        a.wheelBus =
            com.suarez.coder.wheel
                .SemanticWheelBus(embeddingManager = sharedEmb)
        a.tools.memoryMmu =
            com.suarez.coder.wheel
                .NpuVirtualMemoryMmu(embeddingManager = sharedEmb)
        a.wheelBus.memoryMmu = a.tools.memoryMmu
        a.attachNpuImpact()
        a.npuImpact.onChanged = { snap ->
            viewModelScope.launch(Dispatchers.Main.immediate) { npuImpact = snap }
        }
        if (a === agent) npuImpact = a.npuImpact.liveSnapshot()
        a.onWheelTelemetry = { snap ->
            val sid = runs.values.firstOrNull { it.agent === a }?.sid ?: currentSessionId
            viewModelScope.launch(Dispatchers.Main.immediate) {
                if (sid == currentSessionId) wheelTelemetry = snap
            }
        }
        if (a === agent) wheelTelemetry = a.wheelTelemetrySnapshot()
        a.lessonsFor = { repo -> if (settings.evoEnabled && settings.evoMemory) evoStore.lessons(repo) else null }
        a.context.ruleStore = evoStore.scopedRules
        a.context.rulesEnabled = { settings.evoEnabled && settings.evoMemory }
        a.context.generalRules = {
            com.suarez.coder.evolution
                .CrossRepoKnowledge(java.io.File(evoStore.dir, "general_rules.json"))
                .all()
        }
        a.ciLessons =
            com.suarez.coder.evolution
                .CiLessonLearner(evoStore.scopedRules)
        a.tools.attachNotes = { repo, branch, files ->
            if (!settings.syncProjectNotes || a.isEvolutionSession) {
                files
            } else {
                com.suarez.coder.evolution.NotesSync.attachFromGitHub(
                    a.tools.github,
                    a.context.ruleStore,
                    repo,
                    branch,
                    files,
                    enabled = true,
                )
            }
        }
        a.modelPicker = { route, ctx, paths, intent -> manager.pick(route, ctx, paths, intent) }
        a.promptOverrides = { if (settings.evoEnabled) evoStore.promptOverrides() else emptyMap() }
        a.policyText = { manager.policyText() }
        a.tools.docsCacheDir = java.io.File(getApplication<Application>().filesDir, "live-docs")
        a.adaptiveRouting = { if (settings.evoEnabled && settings.evoRouting) evoStore.routing.current() else AdaptiveRouting() }
        a.similarFor = { repo, request ->
            com.suarez.coder.agent.SimilarTasks.hint(
                com.suarez.coder.agent.SimilarTasks.pick(
                    runCatching {
                        evoStore.traces()
                    }.getOrDefault(emptyList()),
                    request,
                    repo,
                ),
            )
        }
        a.onSpan = { span ->
            val sid = runs.values.firstOrNull { it.agent === a }?.sid ?: currentSessionId
            viewModelScope.launch(Dispatchers.IO) {
                spanStore.add(sid, span)
                withContext(Dispatchers.Main) { if (sid == currentSessionId) timeline = timeline + span }
            }
        }
        a.orchestratorHooks =
            object : OrchestratorHooks {
                override fun save(plan: OrchestratorPlan) {
                    val session = runs.values.firstOrNull { it.agent === a }?.sid ?: currentSessionId
                    viewModelScope.launch(Dispatchers.IO) { planStore.save(session, plan) }
                    viewModelScope.launch(Dispatchers.Main.immediate) {
                        if (session == currentSessionId) {
                            val live = hasActiveRunForTest(session)
                            activePlan =
                                if (!live && plan.state == PlanState.RUNNING) {
                                    plan.copy(state = PlanState.PAUSED)
                                } else {
                                    plan
                                }
                        }
                    }
                }

                override fun pauseRequested() = pauseRequested

                override fun clearPause() {
                    pauseRequested = false
                }

                override fun notificationContext(): android.content.Context = getApplication<Application>()
            }
        a.tools.ciListener =
            object : ToolRegistry.CiListener {
                override fun started(
                    repo: String,
                    label: String,
                ) {
                    runBackend.value = if (label.contains("VPS")) "VPS" else "GH"
                    val ctx = getApplication<Application>()
                    if (!CiWatchService.canNotify(ctx) && !askedNotificationPermission) {
                        askedNotificationPermission = true
                        viewModelScope.launch { askNotificationPermission = true }
                    }
                    CiWatchService.start(ctx, repo, label)
                }

                override fun finished(
                    repo: String,
                    success: Boolean,
                    summary: String,
                    apkUrl: String?,
                ) {
                    CiWatchService.finish(getApplication(), repo, success, summary, apkUrl)
                    runBackend.value = null
                }
            }
        return a
    }

    /** Aktif çalışma ortamı rozeti: "VPS" (sıcak sandbox) veya "GH" (GitHub Actions); çalışma yokken null. */
    var runBackend = androidx.compose.runtime.mutableStateOf<String?>(null)
        private set

    /** The chat on screen loses its agent to a background run: it gets a fresh one. */
    internal fun releaseForegroundAgent() {
        if (runs.values.any { it.agent === agent }) {
            agent = wire(Agent(settings, getApplication<Application>().filesDir))
        } else {
            agent.resetSession()
        }
    }

    fun refreshNpuImpact() {
        npuImpact = agent.npuImpact.liveSnapshot()
    }

    fun refreshSettings() {
        settingsVersion++
        profiles = settings.profiles()
        konsey.reseedConfigIfBlank()
        if (!modeOverriddenByFallback || !running) {
            effectiveExecutionMode = settings.executionMode
        }
    }

    fun setExecutionMode(mode: ExecutionMode) {
        settings.executionMode = mode
        modeOverriddenByFallback = false
        effectiveExecutionMode = mode
        executionModeNotice = null
        agent.context.invalidate()
        agent.invalidateSnapshot()
        refreshSettings()
    }

    /** Repo, branch or instructions changed in Settings: the next request must not reuse the old project context. */
    fun projectSettingsChanged() {
        agent.context.invalidate()
        agent.invalidateSnapshot()
        refreshSettings()
        triggerAutoNpuIndexIfNeeded()
    }

    val sessionCostText: String
        get() {
            val c = agent.sessionCost(messages)
            val calls = messages.filterIsInstance<ChatMessage.UsageRecord>().filter { it.role != "cache" && it.role != "decision" }
            val hit = agent.cacheHitRate(calls)?.let { " · önbellek %${(it * 100).toInt()}" } ?: ""
            return "Oturum ${Pricing.formatUsd(c)} (${Pricing.formatTry(c * settings.usdTry)})$hit"
        }

    // ---- Model choices ----

    fun modelOptions(): List<ModelRef> {
        val keys = LinkedHashSet<String>()
        keys += settings.modelCatalog
        keys +=
            listOf(
                "gemini/gemini-4-neon",
                "gemini/gemini-2.5-pro",
                "gemini/gemini-2.5-flash",
                "gemini/gemini-2.5-flash-lite",
                "deepseek/deepseek-chat",
                "deepseek/deepseek-reasoner",
            )
        if (settings.openrouterKey.isNotBlank()) keys += "openrouter/" + settings.openrouterModel
        if (settings.anthropicKey.isNotBlank()) {
            keys +=
                listOf(
                    "anthropic/claude-sonnet-4-6",
                    "anthropic/claude-opus-4-6",
                    "anthropic/claude-sonnet-4-5-20250929",
                    "anthropic/claude-opus-4-5-20251101",
                    "anthropic/claude-haiku-4-5-20251001",
                )
        }
        if (settings.qwenKey.isNotBlank()) {
            keys +=
                listOf(
                    "qwen/qwen3-coder-plus",
                    "qwen/qwen3-coder-flash",
                    "qwen/qwen3-max",
                )
        }
        if (settings.nvidiaNimKey.isNotBlank() || settings.nvidiaNimCatalog.isNotEmpty()) {
            keys +=
                (settings.nvidiaNimCatalog + com.suarez.coder.llm.NvidiaNimProvider.CURATED_MODELS)
                    .distinct()
                    .map { "nvidia_nim/$it" }
        }
        if (settings.amdTokenLabKey.isNotBlank() || settings.amdTokenLabCatalog.isNotEmpty()) {
            keys +=
                (settings.amdTokenLabCatalog + com.suarez.coder.llm.AmdTokenLabProvider.CURATED_MODELS)
                    .distinct()
                    .map { "amd_tokenlab/$it" }
        }
        if (settings.awsBedrockKey.isNotBlank() || settings.awsBedrockCatalog.isNotEmpty()) {
            keys +=
                (settings.awsBedrockCatalog + com.suarez.coder.llm.ModelPresetRegistry.BEDROCK_CURATED_MODELS)
                    .distinct()
                    .map { "aws_bedrock/$it" }
        }
        if (settings.azureAiKey.isNotBlank() || settings.azureAiCatalog.isNotEmpty()) {
            keys +=
                (settings.azureAiCatalog + com.suarez.coder.llm.ModelPresetRegistry.AZURE_AI_CURATED_MODELS)
                    .distinct()
                    .map { "azure_ai/$it" }
        }
        settings.roleRoutingMatrix.bindings.values.forEach { b ->
            b.toModelRef()?.let { keys += it.key }
        }
        keys +=
            listOf(
                agent.singleRef(Provider.GEMINI).key,
                agent.singleRef(Provider.DEEPSEEK).key,
                agent.singleRef(Provider.ANTHROPIC).key,
                agent.singleRef(Provider.QWEN).key,
                agent.singleRef(Provider.NVIDIA_NIM).key,
                agent.singleRef(Provider.AMD_TOKENLAB).key,
                agent.singleRef(Provider.AWS_BEDROCK).key,
                agent.singleRef(Provider.AZURE_AI).key,
                settings.architectModel,
                settings.editorModel,
            )
        return keys.mapNotNull { ModelRef.parse(it) }.sortedWith(compareBy({ it.provider.ordinal }, { it.model }))
    }

    fun modelOptionsFor(provider: Provider): List<String> {
        val fromOptions = modelOptions().filter { it.provider == provider }.map { it.model }
        val extra =
            when (provider) {
                Provider.NVIDIA_NIM -> settings.nvidiaNimCatalog + com.suarez.coder.llm.NvidiaNimProvider.CURATED_MODELS
                Provider.AMD_TOKENLAB -> settings.amdTokenLabCatalog + com.suarez.coder.llm.AmdTokenLabProvider.CURATED_MODELS
                Provider.ANTHROPIC -> listOf("claude-sonnet-4-6", "claude-opus-4-6", "claude-haiku-4-5-20251001")
                Provider.QWEN -> listOf("qwen3-coder-plus", "qwen3-coder-flash", "qwen3-max")
                Provider.DEEPSEEK -> listOf("deepseek-chat", "deepseek-reasoner")
                Provider.GEMINI -> listOf("gemini-4-neon", "gemini-2.5-pro", "gemini-2.5-flash", "gemini-2.5-flash-lite")
                Provider.OPENROUTER -> listOf(settings.openrouterModel)
                Provider.AWS_BEDROCK -> settings.awsBedrockCatalog + com.suarez.coder.llm.ModelPresetRegistry.BEDROCK_CURATED_MODELS
                Provider.AZURE_AI -> settings.azureAiCatalog + com.suarez.coder.llm.ModelPresetRegistry.AZURE_AI_CURATED_MODELS
            }
        return (listOf(settings.modelFor(provider)) + fromOptions + extra)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
    }

    fun selectSingle(ref: ModelRef) {
        settings.provider = ref.provider
        settings.setModelFor(ref.provider, ref.model)
        settings.roleBindingFor(com.suarez.coder.data.AgentRole.AGENT)?.let { existing ->
            settings.setRoleBinding(
                com.suarez.coder.data.AgentRole.AGENT,
                existing.copy(provider = ref.provider, modelId = ref.model),
            )
        }
        refreshSettings()
    }

    fun priceLabel(ref: ModelRef): String {
        val p = if (ref.provider == Provider.AMD_TOKENLAB && agent.isFreeModel(ref)) {
            com.suarez.coder.cost.Price(0.0, 0.0, 0.0)
        } else {
            agent.price(ref.model)
        }
        return String.format(java.util.Locale.US, "$%.2f / $%.2f 1M", p.input, p.output) + if (agent.supportsVision(ref)) " · 🖼" else ""
    }

    fun selectArchitect(ref: ModelRef) {
        settings.architectModel = ref.key
        settings.roleBindingFor(com.suarez.coder.data.AgentRole.ARCHITECT)?.let { existing ->
            settings.setRoleBinding(
                com.suarez.coder.data.AgentRole.ARCHITECT,
                existing.copy(provider = ref.provider, modelId = ref.model),
            )
        }
        refreshSettings()
    }

    fun selectEditor(ref: ModelRef) {
        settings.editorModel = ref.key
        settings.roleBindingFor(com.suarez.coder.data.AgentRole.IMPLEMENTER)?.let { existing ->
            settings.setRoleBinding(
                com.suarez.coder.data.AgentRole.IMPLEMENTER,
                existing.copy(provider = ref.provider, modelId = ref.model),
            )
        }
        refreshSettings()
    }

    fun setArchitectMode(on: Boolean) {
        settings.architectMode = on
        refreshSettings()
    }

    fun setThinking(level: String) {
        settings.thinkingLevel = level
        refreshSettings()
    }

    fun setSmartRouting(on: Boolean) {
        settings.smartRouting = on
        refreshSettings()
    }

    fun setEconomy(on: Boolean) {
        settings.economyMode = on
        refreshSettings()
    }

    /** Deletes the active Gemini cache; the result is shown as a notice. */
    fun clearCache() {
        if (running) return
        viewModelScope.launch {
            val msg = runCatching { agent.clearCache() }.getOrElse { "Önbellek silinemedi: ${it.message}" }
            messages += ChatMessage.Notice("🧹 $msg")
            save()
        }
    }

    // ---- Sending ----
    // Functions of this section: ChatViewModelSending.kt

    internal val ui =
        object : AgentUi {
            override fun update() {}

            override fun status(text: String?) {
                status = text
                statusSince = System.currentTimeMillis()
                if (!text.isNullOrBlank()) publishMission(text)
            }

            override suspend fun confirm(
                title: String,
                body: String,
                okText: String,
                cancelText: String,
            ): Boolean {
                val p = PendingConfirm(title, body, okText, cancelText, CompletableDeferred())
                pending = p
                return try {
                    p.answer.await()
                } finally {
                    pending = null
                }
            }
        }

    /** Message held back until the user accepts the data-sharing notice (first send only). */
    var consentPendingText by mutableStateOf<String?>(null)
        internal set

    /** A document attached to the next message: read on the phone, or converted by markitdown in the cloud. */
    data class DocAttachment(
        val id: Long,
        val name: String,
        val text: String? = null,
        val busy: String? = null,
        val error: String? = null,
    )

    val docs = mutableStateListOf<DocAttachment>()
    var docStatus by mutableStateOf<String?>(null)

    /** Puts the input box text through a cheap model that turns it into a precise request (shown for editing, not sent). */
    var enhancing by mutableStateOf(false)
        internal set

    /** MCP tool discovery (McpController). */
    val mcpDiscoveryStatus: String? get() = mcp.status

    /** Tier-0 local model import (EdgeModelController). */
    val tier0ImportNotice: String? get() = edgeModels.notice

    var hybridSearchTestResult by mutableStateOf("")
        internal set

    var hybridSearchTesting by mutableStateOf(false)
        internal set

    data class OnDeviceIntelligenceTelemetry(
        val activeModelLabel: String,
        val targetDim: Int,
        val indexedFilesCount: Int,
        val indexedChunksCount: Int,
        val offlineDecisionCount: Int,
        val offlinePrCount: Int,
        val offlineRecoveryCount: Int,
        val deduplicatedProposalsCount: Int,
        val visionTowerReady: Boolean,
        val visionTowerFileName: String,
        val visionTowerBytes: Long,
        val signatureKey: String,
        val wheelActiveRingLabel: String = "Tek Hat · Vites 1",
        val wheelParallelWorkers: Int = 1,
        val wheelFailureChords: Int = 0,
        val wheelPrefixHash: String = "",
        val wheelPrefixReusePercent: Int = 0,
    )

    /** Repo paths for @-suggestions, loaded once per repo when the user types "@". */
    var repoPaths by mutableStateOf<List<String>>(emptyList())
        internal set
    internal var pathsRepo = ""

    // ---- Custom modes ----

    fun customModes() =
        com.suarez.coder.agent.CustomMode
            .list(settings.customModes)

    fun saveModes(list: List<com.suarez.coder.agent.CustomMode>) {
        settings.customModes =
            com.suarez.coder.agent.CustomMode
                .toJson(list)
        if (list.none { it.name == settings.activeMode }) settings.activeMode = ""
        refreshSettings()
    }

    fun setActiveMode(name: String) {
        settings.activeMode = name
        refreshSettings()
    }

    // ---- Skills & cloud tools (SkillsController) ----

    val skills get() = skillsCtl.skills
    val cloudInstalls get() = skillsCtl.cloudInstalls
    val skillsStatus get() = skillsCtl.skillsStatus
    val starred get() = skillsCtl.starred
    val candidates get() = skillsCtl.candidates
    val importBusy get() = skillsCtl.importBusy
    val importStatus get() = skillsCtl.importStatus

    init {
        skillsCtl.refreshSkills()
    }

    fun loadStarred() = skillsCtl.loadStarred()

    fun scanForSkills(input: String) = skillsCtl.scanForSkills(input)

    fun clearCandidates() = skillsCtl.clearCandidates()

    fun importSkills(selected: List<com.suarez.coder.skills.SkillImporter.Candidate>) = skillsCtl.importSkills(selected)

    fun updateSkill(name: String) = skillsCtl.updateSkill(name)

    fun refreshSkills(fetchRepo: Boolean = false) = skillsCtl.refreshSkills(fetchRepo)

    fun setSkillEnabled(
        name: String,
        on: Boolean,
    ) = skillsCtl.setSkillEnabled(name, on)

    fun saveSkill(
        markdown: String,
        fallbackName: String,
    ): String? = skillsCtl.saveSkill(markdown, fallbackName)

    fun deleteSkill(name: String) = skillsCtl.deleteSkill(name)

    fun refreshCloudTools() = skillsCtl.refreshCloudTools()

    fun installCloudTool(t: com.suarez.coder.cloudtools.CloudWorkflowTemplates.CloudTool) = skillsCtl.installCloudTool(t)

    /** "Revize Et": the rendered preview goes into the image attachments, ready for a short instruction. */
    fun attachPreview(file: File) {
        if (attachments.size >= ImagePrep.MAX_IMAGES) return
        viewModelScope.launch(Dispatchers.IO) {
            val path = runCatching { ImagePrep.prepare(getApplication(), android.net.Uri.fromFile(file)) }.getOrNull() ?: return@launch
            withContext(Dispatchers.Main) { attachments += path }
        }
    }

    /** Saves a cloud output to Downloads/Coder (Android 10+), else opens the share sheet. Returns a message. */
    fun saveAsset(file: File): String {
        val ctx = getApplication<Application>()
        return try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val values =
                    android.content.ContentValues().apply {
                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                        put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/Coder")
                    }
                val uri =
                    ctx.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: return shareAsset(file)
                ctx.contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                "İndirilenler/Coder klasörüne kaydedildi: ${file.name}"
            } else {
                shareAsset(file)
            }
        } catch (e: Exception) {
            "Kaydedilemedi: ${e.message}"
        }
    }

    fun shareAsset(file: File): String {
        val ctx = getApplication<Application>()
        val uri =
            androidx.core.content.FileProvider
                .getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
        val send =
            android.content
                .Intent(android.content.Intent.ACTION_SEND)
                .setType("application/octet-stream")
                .putExtra(android.content.Intent.EXTRA_STREAM, uri)
                .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(
            android.content.Intent
                .createChooser(send, file.name)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        return "Paylaşım menüsü açıldı."
    }

    /** "/blender-3d rest": tells the agent to load that skill first. */
    internal fun expandSkillCommand(text: String): String {
        val m = Regex("^/([a-z0-9][a-z0-9-]*)\\b\\s*(.*)$", RegexOption.DOT_MATCHES_ALL).find(text.trim()) ?: return text
        val name = m.groupValues[1]
        val skill = skills.firstOrNull { it.name == name && it.enabled } ?: return text
        return m.groupValues[2].ifBlank { skill.description } +
            "\n\n(Önce load_skill(\"$name\") ile \"$name\" yeteneğini yükle ve talimatlarına uy.)"
    }

    // ---- Self-improvement manager ----

    var crashNotice by mutableStateOf<String?>(null)
        private set
    var experiments by mutableStateOf<List<com.suarez.coder.evolution.Experiment>>(emptyList())
        private set
    var weekly by mutableStateOf<com.suarez.coder.evolution.WeeklyReport?>(null)

    /** Last weekly project health check (report only). */
    var health by mutableStateOf<List<String>>(emptyList())
        private set
    var goalPlan by mutableStateOf<com.suarez.coder.evolution.GoalPlan?>(null)
        private set
    var draftJudgeReport by mutableStateOf<com.suarez.coder.evolution.DraftJudgeReport?>(null)
        private set
    var draftJudgeBusy by mutableStateOf(false)
        private set

    fun judgeDrafts() {
        if (draftJudgeBusy) return
        draftJudgeBusy = true
        viewModelScope.launch {
            val report =
                runCatching {
                    withContext(Dispatchers.IO) {
                        val repo = settings.defaultRepo.trim()
                        val store =
                            com.suarez.coder.evolution.ScopedRuleStore(
                                java.io.File(getApplication<Application>().filesDir, "evolution/scoped_rules.json"),
                            )
                        val allRules = store.all().filter { repo.isBlank() || it.repo.equals(repo, true) }
                        val drafts =
                            allRules
                                .filter { it.source == com.suarez.coder.evolution.RuleSource.REFLECTOR }
                                .map {
                                    com.suarez.coder.evolution.DraftItem(
                                        id = it.id,
                                        kind = com.suarez.coder.evolution.DraftKind.RULE,
                                        text = it.ruleText,
                                        scope = it.scopeGlobs.joinToString(", ").ifBlank { "*" },
                                        source = it.source.name,
                                    )
                                }
                        val activeRules =
                            allRules
                                .filter {
                                    !it.archived && it.source != com.suarez.coder.evolution.RuleSource.REFLECTOR
                                }.map { it.ruleText }
                        val judgeModel =
                            com.suarez.coder.evolution.DraftJudge.resolveJudgeModel(
                                settings.draftJudgeModel,
                                settings.currentModel,
                            )
                        val provider = settings.provider
                        val silentUi =
                            object : com.suarez.coder.agent.AgentUi {
                                override fun update() {}

                                override suspend fun confirm(
                                    title: String,
                                    body: String,
                                    okText: String,
                                    cancelText: String,
                                ) = false
                            }
                        val completer =
                            com.suarez.coder.evolution.EvolutionCompleter { sys, user, _ ->
                                val judgeHistory = mutableListOf<ChatMessage>()
                                val resp =
                                    agent.callModel(
                                        history = judgeHistory,
                                        messages =
                                            listOf(
                                                com.suarez.coder.llm.ChatMessage
                                                    .User(user),
                                            ),
                                        ref =
                                            com.suarez.coder.llm
                                                .ModelRef(provider, judgeModel),
                                        role = "draft-judge",
                                        system = sys,
                                        toolSpecs = emptyList(),
                                        ui = silentUi,
                                        useCache = false,
                                        maxOut = 2048,
                                    )
                                resp.text.takeIf { it.isNotBlank() }?.let {
                                    com.suarez.coder.evolution.EvolutionCompletion(
                                        text = it,
                                        costUsd = judgeHistory.filterIsInstance<ChatMessage.UsageRecord>().sumOf { agent.costOf(it) },
                                        modelId = judgeModel,
                                        provider =
                                            if (provider == com.suarez.coder.data.Provider.GEMINI) {
                                                com.suarez.coder.evolution.EvolutionProvider.GEMINI
                                            } else {
                                                com.suarez.coder.evolution.EvolutionProvider.OPENROUTER
                                            },
                                    )
                                }
                            }
                        val res =
                            com.suarez.coder.evolution.DraftJudge
                                .evaluateDrafts(drafts, activeRules, judgeModel, completer)
                        com.suarez.coder.evolution.DraftJudge
                            .applyDecisions(res.decisions, store)
                        res
                    }
                }.getOrElse { e ->
                    com.suarez.coder.evolution.DraftJudgeReport(
                        judgeModel =
                            com.suarez.coder.evolution.DraftJudge
                                .resolveJudgeModel(settings.draftJudgeModel, settings.currentModel),
                        decisions = emptyList(),
                        promoted = 0,
                        keptFreeOnly = 0,
                        rejected = 0,
                        summary = "Hakem hatası: ${e.message?.take(140) ?: "bilinmeyen hata"}",
                    )
                }
            draftJudgeReport = report
            draftJudgeBusy = false
        }
    }

    /** Thumbs on the latest answer: the strongest learning signal (changes the model statistics at once). */
    fun rate(value: Int) {
        val id = lastTraceId ?: return
        lastRating = if (lastRating == value) 0 else value
        val v = lastRating
        viewModelScope.launch(Dispatchers.IO) {
            evoStore.traces().firstOrNull { it.id == id }?.let { before ->
                val after = before.copy(rating = v, processed = before.processed && v == before.rating)
                evoStore.updateTrace(id) { after }
                manager.relearn(before, after)
            }
        }
    }

    // ---- Model report card, cache hits, price watch (InsightsController) ----

    val insights = InsightsController(viewModelScope, settings, evoStore, ledger, { agent }, { modelOptions() }, { refreshSettings() })
    val modelRows get() = insights.modelRows
    val cacheRows get() = insights.cacheRows
    val suggestedChain get() = insights.suggestedChain
    val priceAlerts get() = insights.priceAlerts

    fun refreshReport() = insights.refreshReport()

    fun applySuggestedChain() = insights.applySuggestedChain()

    fun checkPrices() = insights.checkPrices()

    fun dismissPriceAlert(text: String) = insights.dismissPriceAlert(text)

    // Kotlin runs initializers in source order: this must come after the controller above.
    init {
        refreshReport()
        checkPrices()
    }

    // ---- Release evaluation (EvalController) ----

    val evalRuns: List<com.suarez.coder.evolution.EvalRun> get() = evals.runs
    val evalSuiteSize: Int get() = evals.suiteSize

    fun refreshEval() = evals.refresh()

    fun runEvalNow() = evals.runNow()

    fun rebuildEvalSuite() = evals.rebuildSuite()

    /** Off-policy comparison of model-choice rules on the logged decisions (empty until there are enough). */
    var policyRows by mutableStateOf<List<String>>(emptyList())
        private set

    fun refreshManager() {
        refreshReport()
        refreshEval()
        viewModelScope.launch(Dispatchers.IO) {
            val r = runCatching { manager.policyReport() }.getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                policyRows =
                    r
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val exps = evoStore.experiments().asReversed()
            val best =
                listOf("SIMPLE_EDIT", "COMPLEX_ARCHITECT", "QUESTION_ONLY")
                    .mapNotNull { r ->
                        com.suarez.coder.evolution.ModelBandit
                            .rolesFor(r)
                            .mapNotNull { role ->
                                manager.bandit.best(r, role, settings.costWeight)?.let {
                                    "${r.substringBefore(
                                        '_',
                                    ).lowercase()}/${if (role == "architect") "mimar" else "uyg"}: ${it.substringAfterLast('/')}"
                                }
                            }.takeIf { it.isNotEmpty() }
                            ?.joinToString(", ")
                    }.joinToString(" · ")
            val since = System.currentTimeMillis() - com.suarez.coder.evolution.WeeklyReport.WEEK_MS
            val report =
                com.suarez.coder.evolution.WeeklyReport.compute(
                    evoStore.traces(),
                    evoStore.log(),
                    exps,
                    com.suarez.coder.evolution.CrashRecorder
                        .recent(getApplication(), since),
                    best,
                )
            val h =
                runCatching {
                    val a = org.json.JSONArray(java.io.File(evoStore.dir, "health.json").readText())
                    (0 until a.length()).map {
                        com.suarez.coder.evolution.ProjectHealth
                            .lineFromJson(a.getJSONObject(it))
                    }
                }.getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                experiments = exps
                weekly = report
                health = h
            }
        }
    }

    /** "Haftalık döngüyü şimdi çalıştır": crash watch, GitHub scout, exams (within the weekly exam budget). */
    fun runWeeklyNow() {
        if (evoBusy) return
        evoBusy = true
        viewModelScope.launch {
            evoStatus =
                runCatching {
                    withContext(Dispatchers.IO) {
                        com.suarez.coder.evolution
                            .WeeklyCycle(getApplication(), settings, evoStore) { s ->
                                viewModelScope.launch {
                                    evoStatus =
                                        s
                                }
                            }.run()
                    }
                }.getOrElse { "Hata: ${it.message?.take(160)}" }
            evoBusy = false
            refreshEvolution()
            refreshManager()
            refreshSkills()
        }
    }

    /** A PROPOSED experiment (autonomy level 1): the user applies or rejects it. */
    fun decideExperiment(
        e: com.suarez.coder.evolution.Experiment,
        apply: Boolean,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val skills =
                com.suarez.coder.skills.SkillRepository(
                    File(getApplication<Application>().filesDir, "skills"),
                    { null },
                    { _, _ -> null },
                )
            if (apply) {
                com.suarez.coder.evolution
                    .ExperimentApplier(settings, evoStore, skills)
                    .apply(e)
            }
            evoStore.saveExperiment(
                e.copy(
                    state =
                        if (apply) {
                            com.suarez.coder.evolution.Experiment.State.ADOPTED
                        } else {
                            com.suarez.coder.evolution.Experiment.State.REJECTED
                        },
                    decidedAt = System.currentTimeMillis(),
                ),
            )
            refreshEvolution()
            refreshManager()
            refreshSkills()
            withContext(Dispatchers.Main) { refreshSettings() }
        }
    }

    /** The goal in the user's words → bounded settings (shown before applying). Uses the evolution model, else the editor. */
    fun planGoal(goal: String) {
        if (goal.isBlank() || evoBusy) return
        settings.managerGoal = goal
        evoBusy = true
        viewModelScope.launch {
            val available =
                (
                    settings.modelCatalog +
                        listOf(
                            settings.architectModel,
                            settings.editorModel,
                        )
                ).filter { it.isNotBlank() }.distinct()
            val plan =
                runCatching {
                    withContext(Dispatchers.IO) {
                        val a =
                            com.suarez.coder.agent.Agent(settings).apply {
                                isEvolutionSession = true
                                budgetDeferred = true
                                val evoRef =
                                    com.suarez.coder.evolution.EvolutionModel
                                        .refOf(settings)
                                if (settings.keyFor(evoRef.provider).isNotBlank()) modelOverride = evoRef
                            }
                        val silent =
                            object : com.suarez.coder.agent.AgentUi {
                                override fun update() {}

                                override suspend fun confirm(
                                    title: String,
                                    body: String,
                                    okText: String,
                                    cancelText: String,
                                ) = false
                            }
                        val local = ArrayList<ChatMessage>()
                        val reply =
                            a.callModel(
                                local,
                                listOf(
                                    ChatMessage.User(
                                        com.suarez.coder.evolution.GoalPlan
                                            .prompt(goal, available, settings),
                                    ),
                                ),
                                a.editorRef(),
                                "reflector",
                                com.suarez.coder.evolution.GoalPlan.SYSTEM,
                                emptyList(),
                                silent,
                                useCache = false,
                                maxOut = 1_500,
                                jsonMode = true,
                            )
                        val cost = local.filterIsInstance<ChatMessage.UsageRecord>().sumOf { a.costOf(it) }
                        if (cost > 0) evoStore.addLog(EvoTier.POLICY, "Hedef yorumlandı: ${goal.take(80)}", cost)
                        com.suarez.coder.evolution.GoalPlan
                            .parse(reply.text, available)
                    }
                }.getOrNull()
            goalPlan = plan
            evoStatus = if (plan == null) "Hedef ayarlara çevrilemedi; daha açık yazmayı deneyin." else null
            evoBusy = false
        }
    }

    fun applyGoal() {
        val plan = goalPlan ?: return
        val before =
            org.json
                .JSONObject()
                .put("cw", settings.costWeight)
                .put("al", settings.autonomyLevel)
                .put("eb", settings.examWeeklyBudget)
                .put(
                    "db",
                    settings.evoDailyBudget,
                ).put("pool", settings.modelPool.joinToString("\n"))
                .put("lr", settings.learnedRouting)
                .put("sc", settings.scoutEnabled)
        plan.apply(settings)
        evoStore.addLog(
            EvoTier.POLICY,
            "Hedef uygulandı: " + plan.summary,
            undo =
                org.json
                    .JSONObject()
                    .put("kind", "GOAL")
                    .put("before", before)
                    .toString(),
        )
        goalPlan = null
        refreshSettings()
        refreshEvolution()
        if (settings.evoEnabled) {
            com.suarez.coder.evolution.WeeklyWorker
                .schedule(getApplication(), settings.evoWifiOnly)
        }
    }

    fun dismissGoal() {
        goalPlan = null
    }

    fun rollbackLastMerge() {
        if (evoBusy) return
        evoBusy = true
        viewModelScope.launch {
            evoStatus =
                runCatching {
                    withContext(Dispatchers.IO) {
                        val cycle =
                            com.suarez.coder.evolution
                                .WeeklyCycle(getApplication(), settings, evoStore)
                        val m = cycle.actions.lastMerge() ?: return@withContext "Geri alınacak merge yok."
                        cycle.actions.revert(m, "kullanıcı geri aldı")
                    }
                }.getOrElse { "Geri alınamadı: ${it.message?.take(160)}" }
            crashNotice = null
            evoBusy = false
            refreshEvolution()
        }
    }

    // ---- Self-evolution ----

    /** Saves a trace of the finished run (never for evolution runs) and queues the background evolution worker. */
    internal fun recordTrace(
        work: List<ChatMessage>,
        runStart: Int,
        sid: String,
        a: Agent,
        base: Pair<String, String>?,
        target: ChatSessionTarget,
    ) {
        val run = work.drop(runStart)
        val request = (work.take(runStart).lastOrNull { it is ChatMessage.User } as? ChatMessage.User)?.text.orEmpty()
        val trace =
            SessionTraceRecorder
                .record(
                    run,
                    request,
                    sid,
                    a.tools.normalizeRepo(target.repo),
                    a.isEvolutionSession,
                    a::costOf,
                    oscillationEscalations = a.tools.oscillation.escalations,
                )?.copy(
                    arm = a.lastArm,
                    route = a.lastRoute,
                    ctx = a.lastCtx?.toList(),
                    prop = a.lastProp,
                    baseSha = base?.first,
                    branch = base?.second?.ifBlank { null },
                ) ?: return
        if (sid == currentSessionId) canRate = true
        viewModelScope.launch(Dispatchers.IO) {
            evoStore.addTrace(trace)
            if (settings.evoV2Enabled) {
                runCatching {
                    val (newGuards, newTunes, nextOverrides) =
                        evoStore.runDeterministicV2(
                            compiledGuardsOn = settings.compiledGuardsEnabled,
                            adaptiveHarnessOn = settings.adaptiveHarnessEnabled,
                            autoApplyHarness = settings.autonomyLevel >= 2,
                            currentOverridesJson = settings.modelPresetOverrides,
                        )
                    if (nextOverrides != settings.modelPresetOverrides) settings.modelPresetOverrides = nextOverrides
                    newGuards.forEach { g ->
                        evoStore.addLog(EvoTier.GUARD, "Derlenmiş kural eklendi (\$0): ${g.id} — ${g.message.take(120)}")
                    }
                    newTunes.forEach { tp ->
                        val tag = if (tp.applied) "uygulandı" else "önerildi"
                        evoStore.addLog(
                            EvoTier.HARNESS,
                            "Koşum ayarı $tag (\$0): ${tp.modelId} · ${tp.parameter} ${tp.oldValue} → ${tp.newValue}",
                        )
                    }
                }
            }
            if (settings.abEnabled) {
                runCatching {
                    val ab =
                        com.suarez.coder.evolution
                            .StrategyAbOptimizer(java.io.File(evoStore.dir, "ab.json"), settings.architectModel)
                    ab.record(sid, trace.totalCostUsd, trace.success)
                    val report = ab.evaluate()
                    if (report.rolledBack) {
                        evoStore.addLog(
                            com.suarez.coder.evolution.EvoTier.INFO,
                            "Strateji A/B geri alındı: ${report.note}",
                        )
                    }
                    if (report.promoted) evoStore.addLog(com.suarez.coder.evolution.EvoTier.INFO, "Strateji A/B terfi etti: ${report.note}")
                }
            }
            manager.learn(trace)
            if (!a.isEvolutionSession && trace.repo.isNotBlank()) {
                runCatching {
                    val turns =
                        run.mapNotNull { m ->
                            when (m) {
                                is ChatMessage.User -> {
                                    if (m.isHarnessInternal) {
                                        null
                                    } else {
                                        com.suarez.coder.memory.SessionMemoryCrystallizer
                                            .Turn(
                                                "user",
                                                m.text,
                                            )
                                    }
                                }

                                is ChatMessage.Assistant -> {
                                    com.suarez.coder.memory.SessionMemoryCrystallizer
                                        .Turn("assistant", m.text)
                                }

                                else -> {
                                    null
                                }
                            }
                        }
                    val edited =
                        run
                            .filterIsInstance<ChatMessage.Assistant>()
                            .flatMap { it.toolCalls }
                            .mapNotNull { it.args.optString("path").takeIf { p -> p.isNotBlank() } }
                            .distinct()
                            .take(4)
                    val crystallized =
                        com.suarez.coder.memory
                            .SessionMemoryCrystallizer(
                                com.suarez.coder.memory.MemoryRuntime
                                    .store(getApplication()),
                            ).crystallize(
                                com.suarez.coder.memory.SessionMemoryCrystallizer.Session(
                                    sessionId = sid,
                                    repoKey = trace.repo,
                                    task = request,
                                    messages = turns,
                                    files = edited,
                                    rootCause = trace.ciSignatures.firstOrNull()?.takeIf { trace.success },
                                    succeeded = trace.success,
                                ),
                            )
                    if (crystallized.isNotEmpty()) {
                        val hub =
                            com.suarez.coder.memory.MemoryRuntime
                                .semanticMemoryHub(getApplication())
                        crystallized.filter { it.kind == com.suarez.coder.memory.MemoryKind.ARCHITECTURAL_DECISION }.forEach { entry ->
                            hub.archiveArchitecturalDecision(
                                repoKey = trace.repo,
                                title = entry.title,
                                summary = entry.summary,
                                relatedFiles = entry.relatedFiles,
                                id = entry.id,
                            )
                        }
                    }
                }
            }
            lastTraceId = trace.id
            if (settings.evoEnabled) EvolutionWorker.schedule(getApplication(), settings.evoWifiOnly)
        }
    }

    // Self-evolution state and actions: EvolutionController.kt

    internal fun sync(work: List<ChatMessage>) {
        if (messages.size <= work.size && messages.indices.all { messages[it] === work[it] }) {
            for (i in messages.size until work.size) messages += work[i]
        } else {
            messages.clear()
            messages.addAll(work)
        }
    }

    fun answer(ok: Boolean) {
        architectOpinion = null
        askingArchitect = false
        pending?.answer?.complete(ok)
    }

    /** Satır içi cam onay kartında "Mimara Sor" tetiklendiğinde kilitli Mimar modeline danışır. */
    fun askLockedArchitectOnPending() {
        val p = pending ?: return
        if (askingArchitect) return
        askingArchitect = true
        architectOpinion = null
        viewModelScope.launch {
            val reply =
                withContext(Dispatchers.IO) {
                    runCatching {
                        val silentUi =
                            object : AgentUi {
                                override fun update() = Unit

                                override suspend fun confirm(
                                    title: String,
                                    body: String,
                                    okText: String,
                                    cancelText: String,
                                ) = false
                            }
                        val lockedRef = agent.architectRef()
                        val r =
                            agent.callModel(
                                history = ArrayList(),
                                messages =
                                    listOf(
                                        ChatMessage.User(
                                            "Onay Bekleyen İşlem: ${p.title}\nDetay:\n${p.body.take(
                                                3500,
                                            )}\n\nKilitli Mimar olarak güvenlik/ProofCarryingPatchGate açısından 3 kısa maddede önerini ver (onayla veya reddet).",
                                        ),
                                    ),
                                ref = lockedRef,
                                role = "architect",
                                system = "Sen kilitli Mimar'sın. Yalnızca kısa teknik onay önerisi ver.",
                                toolSpecs = emptyList(),
                                ui = silentUi,
                                useCache = false,
                                maxOut = 1_500,
                                thinking = "low",
                            )
                        r.text.ifBlank { "Kilitli Mimar yanıt döndürmedi." }
                    }.getOrElse { e -> "Mimar sorgu hatası: ${e.message ?: "Bilinmeyen"}" }
                }
            askingArchitect = false
            if (pending === p) architectOpinion = reply
        }
    }

    // ---- Orchestrator ----
    // Functions of this section: ChatViewModelOrchestrator.kt

    // ---- Project profiles ----

    fun activateProfile(id: String) {
        settings.activateProfile(id)
        // Yeni profil/repo: eski projeden kalan dal/commit referansı taşınamaz.
        settings.contextRef = ""
        val target = currentDefaultTarget().copy()
        setSessionTarget(currentSessionId, target)
        if (runs[currentSessionId] == null) configureAgentTarget(agent, target)
        afterProfileChange()
    }

    /**
     * Repo + dal seçimi (ProfileSheet): eşleşen profil varsa dalı güncellenir, yoksa yeni profil
     * oluşturulur; profil etkinleştirilir ve eski projeden kalan `contextRef` mutlaka sıfırlanır.
     */
    fun selectRepoAndBranch(
        repo: String,
        branch: String,
    ) {
        val cleanRepo = repo.trim()
        if (cleanRepo.isBlank()) return
        val cleanBranch = branch.trim()
        val existing = settings.profiles().firstOrNull { it.repo.equals(cleanRepo, ignoreCase = true) }
        val profile = existing?.copy(branch = cleanBranch) ?: ProjectProfile(repo = cleanRepo, branch = cleanBranch)
        settings.upsertProfile(profile)
        settings.contextRef = ""
        activateProfile(profile.id)
        // activateProfile sonrası da garanti: bağlam referansı boş kalmalı.
        settings.contextRef = ""
        agent.context.invalidate()
        agent.invalidateSnapshot()
        refreshSettings()
    }

    fun saveProfile(p: ProjectProfile) {
        settings.upsertProfile(p)
        afterProfileChange()
    }

    fun deleteProfile(id: String) {
        settings.deleteProfile(id)
        afterProfileChange()
    }

    private fun afterProfileChange() {
        profiles = settings.profiles()
        agent.context.invalidate()
        agent.invalidateSnapshot()
        refreshSettings()
        triggerAutoNpuIndexIfNeeded()
    }

    // ---- Cost dashboard ----
    // Functions of this section: ChatViewModelOps.kt

    data class DailyFinOpsPoint(
        val dayLabel: String,
        val costUsd: Double,
        val cacheHitRate: Float,
    )

    // ---- Model catalog and connection tests (CatalogController) ----
    val catalogStatus: String? get() = catalog.status

    internal fun isRobolectricRuntime(): Boolean = "robolectric".equals(android.os.Build.FINGERPRINT, ignoreCase = true)

    suspend fun fetchModels(provider: Provider): List<String> = catalog.fetchModels(provider)

    fun mergeCatalog(
        p: Provider,
        models: List<String>,
    ) = catalog.merge(p, models)

    fun refreshCatalog(quiet: Boolean = false) = catalog.refresh(quiet)

    suspend fun testProviderConnection(provider: Provider): String = catalog.testProvider(provider)

    suspend fun testConnections(): String = catalog.testAll()

    suspend fun loadTree(
        repo: String,
        ref: String?,
    ): List<String> = agent.tools.filteredTree(agent.tools.normalizeRepo(repo), ref?.ifBlank { null }).map { it.path }

    private var autoNpuIndexJob: Job? = null

    @Volatile
    private var autoNpuIndexingRepo: String? = null
    internal var autoNpuFileLoaderOverride: (
        suspend (repo: String, ref: String?, limit: Int) -> List<com.suarez.coder.context.HybridCodeRetriever.CodeFile>
    )? = null

    internal fun autoNpuIndexJobForTest(): Job? = autoNpuIndexJob

    fun cancelAutoNpuIndex() {
        autoNpuIndexJob?.cancel()
        autoNpuIndexJob = null
        autoNpuIndexingRepo = null
    }

    /**
     * Aktif repo seçildiğinde veya açıldığında, cihaz-içi ONNX modeli hazırsa ve o reponun indeksi boşsa (0 dosya),
     * UI'yi bloklamadan Dispatchers.IO üzerinde ilk 40 çekirdek dosyayı artımlı olarak indeksler.
     */
    fun triggerAutoNpuIndexIfNeeded(
        explicitRepo: String? = null,
        explicitRef: String? = null,
    ): Job? {
        val repo = agent.tools.normalizeRepo((explicitRepo ?: repoNow()).trim())
        if (repo.isBlank() || '/' !in repo) return null
        val ref = (explicitRef ?: settings.contextRef.ifBlank { settings.defaultBranch }).trim().ifBlank { null }
        val emb = embeddingManager.state.value.unifiedModel
        if (emb.status != com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.READY || !emb.enabled) {
            return null
        }
        if (autoNpuFileLoaderOverride == null && settings.githubToken.isBlank() && !agent.tools.vpsSelected()) {
            return null
        }
        val active = autoNpuIndexJob
        if (active?.isActive == true) {
            if (autoNpuIndexingRepo.equals(repo, ignoreCase = true)) return active
            active.cancel()
        }
        val app = getApplication<Application>()
        autoNpuIndexingRepo = repo
        val job =
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val retriever =
                        com.suarez.coder.memory.MemoryRuntime
                            .codeRetriever(app)
                    if (retriever.stats(repo).totalIndexedFiles > 0) return@launch
                    currentCoroutineContext().ensureActive()
                    val codeFiles =
                        autoNpuFileLoaderOverride
                            ?.invoke(repo, ref, AUTO_NPU_MAX_FILES)
                            ?.take(AUTO_NPU_MAX_FILES)
                            ?: loadCoreFilesForAutoNpu(repo, ref, AUTO_NPU_MAX_FILES)
                    currentCoroutineContext().ensureActive()
                    if (codeFiles.isEmpty()) return@launch
                    val stats = retriever.indexFilesIncremental(repoKey = repo, files = codeFiles, pruneMissing = false)
                    if (stats.totalIndexedFiles > 0) {
                        viewModelScope.launch(Dispatchers.Main.immediate) { settingsVersion++ }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Sessiz arka plan indeksleme hatası UI'yi etkilemez.
                } finally {
                    if (autoNpuIndexingRepo.equals(repo, ignoreCase = true)) {
                        autoNpuIndexingRepo = null
                    }
                }
            }
        autoNpuIndexJob = job
        return job
    }

    private suspend fun loadCoreFilesForAutoNpu(
        repo: String,
        ref: String?,
        limit: Int,
    ): List<com.suarez.coder.context.HybridCodeRetriever.CodeFile> {
        val tree = runCatchingCancellable { agent.tools.filteredTree(repo, ref) }.getOrDefault(emptyList())
        val selectedPaths = selectCoreFilesForNpuIndex(tree, limit)
        if (selectedPaths.isEmpty()) return emptyList()
        currentCoroutineContext().ensureActive()
        val out = ArrayList<com.suarez.coder.context.HybridCodeRetriever.CodeFile>(selectedPaths.size)
        val vpsFiles =
            if (agent.tools.vpsSelected()) {
                runCatchingCancellable { agent.tools.hotBackend().readRepoFiles(repo, ref.orEmpty(), selectedPaths) }.getOrNull()
            } else {
                null
            }
        if (vpsFiles != null) {
            for (path in selectedPaths) {
                currentCoroutineContext().ensureActive()
                val content = vpsFiles[path] ?: continue
                if (content.isNotBlank()) {
                    out +=
                        com.suarez.coder.context.HybridCodeRetriever
                            .CodeFile(path, content)
                }
            }
            if (out.isNotEmpty()) return out
        }
        for (path in selectedPaths) {
            currentCoroutineContext().ensureActive()
            val content = runCatchingCancellable { agent.tools.github.readFileRaw(repo, path, ref) }.getOrNull() ?: continue
            if (content.isNotBlank()) {
                out +=
                    com.suarez.coder.context.HybridCodeRetriever
                        .CodeFile(path, content)
            }
        }
        return out
    }

    fun saveContext(
        repo: String,
        ref: String,
        files: List<String>,
    ) {
        settings.contextRepo = repo
        settings.contextRef = ref
        settings.contextFiles = files
        agent.context.invalidate()
        agent.invalidateSnapshot()
        refreshSettings()
        triggerAutoNpuIndexIfNeeded(explicitRepo = repo, explicitRef = ref)
    }

    // ---- Timeline: where a task's time and money went ----

    internal val spanStore =
        com.suarez.coder.agent
            .SpanStore(File(app.filesDir, "chats/spans"))
    var timeline by mutableStateOf<List<com.suarez.coder.agent.Span>>(emptyList())
        internal set

    // Kotlin runs initializers in source order: after the timeline state.
    init {
        viewModelScope.launch(Dispatchers.IO) {
            val t = spanStore.load(currentSessionId)
            withContext(Dispatchers.Main) { timeline = t }
        }
        if (settings.executionMode != ExecutionMode.ZERO_VPS_ACTIONS && settings.sandboxUrl.isNotBlank()) {
            refreshWebhookEvents()
        }
    }

    // ---- Saving (SessionSaver) ----

    private val saver =
        SessionSaver(
            viewModelScope,
            sessionStore,
            ledger,
            File(app.filesDir, "ledger.jsonl"),
            loggedKeys,
            { id, repo, r -> entryFor(id, repo, r) },
            { agent.sessionCost(it) },
            { repoNow() },
            { list -> withContext(Dispatchers.Main) { sessions = list } },
            targetFor = ::targetForSession,
        )

    internal fun save(
        now: Boolean = false,
        target: ChatSessionTarget? = null,
    ) = saver.save(currentSessionId, messages, now, target)

    internal fun saveSession(
        sid: String,
        work: List<ChatMessage>,
        now: Boolean = false,
        target: ChatSessionTarget? = null,
    ) = saver.save(sid, work, now, target)

    // ---- Task queue (QueueController) ----

    val queueCtl = QueueController(app, viewModelScope) { agent }
    val queue get() = queueCtl.queue

    fun refreshQueue() = queueCtl.refresh()

    fun enqueue(
        text: String,
        repo: String,
    ) = queueCtl.enqueue(text, repo)

    fun runQueueNow() = queueCtl.runNow()

    fun removeQueued(id: String) = queueCtl.remove(id)

    fun requeue(id: String) = queueCtl.requeue(id)

    fun queueSettingsChanged() = queueCtl.settingsChanged()

    /** Called when the app goes to the background: nothing typed or generated may wait in memory. */
    fun flushSaves() = saver.flush()

    // ---- Pinned Live LLM Council ("Konsey") Actions (KonseyController) ----

    /** A function, not a property: init code builds [konsey] before this part of the file is initialized. */
    private fun konseyHost(): KonseyController.Host =
        object : KonseyController.Host {
            override fun repo() = repoNow()

            override fun pendingDocBlocks() = this@ChatViewModel.pendingDocBlocks()

            override fun clearPendingDocs() = this@ChatViewModel.clearPendingDocs()

            override fun councilGitHub() = runCatching { this@ChatViewModel.agent.tools.github }.getOrNull()

            override fun modelOptions() = this@ChatViewModel.modelOptions()

            override val botRateLimiter get() = this@ChatViewModel.botRateLimiter
            override val ledger get() = this@ChatViewModel.ledger
            override val botQueueStore get() = this@ChatViewModel.botQueueStore
            override val botMailbox get() = this@ChatViewModel.botMailbox
            override val botProfileStore get() = this@ChatViewModel.botProfileStore
            override val botPool get() = this@ChatViewModel.botPool

            override fun createBotChatSession(
                linkedChatId: String,
                userIdea: String,
                brief: String,
                repo: String,
                branch: String,
            ) = this@ChatViewModel.createBotChatSession(
                linkedChatId = linkedChatId,
                userIdea = userIdea,
                brief = brief,
                repo = repo,
                branch = branch,
            )

            override fun bumpBots() {
                botsVersion++
            }
        }

    fun konseyModelOptions(): List<ModelRef> = konsey.konseyModelOptions()

    fun konseyProviderConfigured(provider: Provider): Boolean = konsey.konseyProviderConfigured(provider)

    fun konseyListPreview(): String = konsey.konseyListPreview()

    fun openKonsey() = konsey.openKonsey()

    fun closeKonsey() = konsey.closeKonsey()

    fun updateKonseyConfig(next: KonseyConfig) = konsey.updateKonseyConfig(next)

    fun resetKonseyConfigAutoSeed() = konsey.resetKonseyConfigAutoSeed()

    fun sendKonseyMessage(text: String) = konsey.sendKonseyMessage(text)

    fun toggleKonseyPause() = konsey.toggleKonseyPause()

    fun requestKonseyChairmanNow() = konsey.requestKonseyChairmanNow()

    fun extendKonseyByOneRound() = konsey.extendKonseyByOneRound()

    fun stopKonseyDebate() = konsey.stopKonseyDebate()

    fun clearKonseyAgenda() = konsey.clearKonseyAgenda()

    fun approveKonseyVerdict(verdictId: String): ChairmanVerdict? = konsey.approveKonseyVerdict(verdictId)

    fun startKonseyRevision(verdictId: String) = konsey.startKonseyRevision(verdictId)

    fun cancelKonseyRevision() = konsey.cancelKonseyRevision()

    fun sendKonseyVerdictToKodcu(
        verdictId: String,
        onDispatched: ((BotMission) -> Unit)? = null,
    ) = konsey.sendKonseyVerdictToKodcu(verdictId, onDispatched)

    /** Activity onStop: gecikmeli (debounce) kayıtları beklemeden diske yazar. */
    fun flushPendingSaves() {
        saver.flushOnTeardown()
    }

    override fun onCleared() {
        cancelAutoNpuIndex()
        konsey.cancelJobs()
        // Yalnızca yerel SSE okuyucu işlerini durdur; VPS üzerindeki kalıcı iş arka planda yaşamaya devam eder.
        vpsJobStreams.values.forEach { it.cancel() }
        vpsJobStreams.clear()
        saver.flushOnTeardown()
        super.onCleared()
    }

    companion object {
        internal var testPersistentRunnerFactoryOverride: ((baseUrl: String, token: String) -> PersistentVpsRunnerClient)? = null

        /** Test kancası: NPU-Guided Hybrid Bridge ipucu üretimini deterministik olarak değiştirir. */
        internal var testNpuSemanticHintsOverride: (
            suspend (repo: String, prompt: String) -> com.suarez.coder.context.NpuSemanticBriefBuilder.NpuSemanticHints?
        )? = null
        internal val VPS_STEP_REGEX = Regex("""(?:^|\b)(?:ad[ıi]m|step|tur)(?=\s|#)\s*#?\s*(\d+)\b""", RegexOption.IGNORE_CASE)
        const val AUTO_NPU_MAX_FILES = 40
        private const val SETTINGS_REFRESH_COALESCE_MS = 120L
        private val CORE_CODE_EXTENSIONS =
            setOf(
                "kt",
                "kts",
                "java",
                "py",
                "ts",
                "tsx",
                "js",
                "jsx",
                "go",
                "rs",
                "gd",
                "cpp",
                "c",
                "h",
                "swift",
                "dart",
                "rb",
                "cs",
            )

        internal fun selectCoreFilesForNpuIndex(
            entries: List<GitHub.TreeEntry>,
            limit: Int = AUTO_NPU_MAX_FILES,
        ): List<String> {
            if (limit <= 0) return emptyList()
            return entries
                .asSequence()
                .map { it.path.trim().removePrefix("./") to it.size }
                .filter { (path, size) ->
                    val ext = path.substringAfterLast('.', "").lowercase()
                    path.isNotBlank() && ext in CORE_CODE_EXTENSIONS && size in 0L..250_000L
                }.map { it.first }
                .distinct()
                .sortedWith(
                    compareBy<String>(
                        { p ->
                            com.suarez.coder.context.Turn0ContextPacker
                                .isTestPath(p)
                        },
                        { p ->
                            val low = p.lowercase()
                            when {
                                low.startsWith("app/src/main/") || low.startsWith("src/main/") -> 0
                                low.startsWith("src/") || low.startsWith("lib/") || low.startsWith("core/") -> 1
                                else -> 2
                            }
                        },
                        { p -> p.count { it == '/' } },
                        { p -> p.length },
                        { p -> p },
                    ),
                ).take(limit)
                .toList()
        }

        /** 0..messageIndex (dahil) mesajların saf kopyası; geçersiz indekste null. */
        internal fun forkSlice(
            all: List<ChatMessage>,
            messageIndex: Int,
        ): List<ChatMessage>? = if (messageIndex < 0 || messageIndex >= all.size) null else all.take(messageIndex + 1).toList()
    }
}
