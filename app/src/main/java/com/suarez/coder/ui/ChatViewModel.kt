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
    @Suppress("unused") private val evolvedLoaded = runCatching { Agent.applyEvolvedConfig(app.filesDir) }

    /** Measured self-improvement: replay scenarios, champion archive, the curve. */
    val logEvolution by lazy {
        com.suarez.coder.evolution.LogEvolutionService(java.io.File(app.filesDir, "evolution"), settings)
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
    private val vpsJobPrompts = java.util.concurrent.ConcurrentHashMap<String, String>()

    val embeddingManager =
        com.suarez.coder.memory.MemoryRuntime.embeddingManager(app).apply {
            setUnifiedEnabled(settings.embeddingGemmaEnabled)
            setVisionTowerEnabled(settings.embeddingGemmaVisionTowerEnabled)
            setTargetDimension(settings.embeddingGemmaTargetDim)
        }

    /** Agent of the chat on screen. A chat that keeps running in the background keeps its own agent. */
    var agent = Agent(settings, app.filesDir)
        private set
    private val sessionStore = SessionStore(File(app.filesDir, "chats"), legacyChat = File(app.filesDir, "chat.json"))

    /** Yalnızca kilit defteri: sıkıştırmanın başladığı/bittiği yer; sohbet geçmişine dokunmaz. */
    private val compactionJournal = CompactionJournal(File(app.filesDir, "compaction_journal.jsonl"))
    private val botRateLimiter = FreeModelRateLimiter()
    private val prefetcher =
        com.suarez.coder.prefetch
            .SpeculativePrefetcher()
    val sharedTaskBoard =
        com.suarez.coder.bots.SharedFileStores.get(File(app.filesDir, "bots/taskboard.json")) { com.suarez.coder.bots.SharedTaskBoard(it) }
    val botMailbox =
        com.suarez.coder.bots.SharedFileStores.get(File(app.filesDir, "bots/mailbox.json")) { com.suarez.coder.bots.DurableMailbox(it) }
    val botProfileStore = BotProfileStore(File(app.filesDir, "bot_profiles.json"))
    val botQueueStore = com.suarez.coder.bots.SharedFileStores.get(File(app.filesDir, "bot_queue.json"), ::BotQueueStore)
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
        com.suarez.coder.bots.SharedFileStores.get(File(app.filesDir, "bots/research_reports.json")) { com.suarez.coder.bots.ResearchReportStore(it) }
    val ongoingDotStore =
        com.suarez.coder.bots.OngoingDotScheduler
            .store(app)
    var botsVersion by mutableStateOf(0)
        private set
    var lastOmniDecision by mutableStateOf<com.suarez.coder.omni.OmniRoutingDecision?>(null)
        private set
    private var omniReadOnlyAgent: Agent? = null

    /** Live open-PR snapshot for the Kokpit / Botlar CI radar. Read-only; never merged from here. */
    var openPrRadar by mutableStateOf<List<OpenPullRequestWithChecks>>(emptyList())
        private set
    var openPrRadarLoading by mutableStateOf(false)
        private set
    var openPrRadarMessage by mutableStateOf("")
        private set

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
    private val ledger = Ledger(File(app.filesDir, "ledger.jsonl"))
    private val loggedKeys = HashSet<String>()
    private val planStore = OrchestratorStore(File(app.filesDir, "orchestrator"))
    val evoStore = EvolutionEngine.storeFor(app)
    val evoProposalStore =
        com.suarez.coder.evolution
            .EvolutionProposalStore(evoStore.dir)

    /** Self-evolution screen state. */
    var evoPending by mutableStateOf<PendingSelfPr?>(null)
    var evoParetoCandidates by mutableStateOf<List<com.suarez.coder.evolution.ParetoEvolutionGate.CandidateEvaluation>>(emptyList())
        private set
    var evoMetaCandidates by mutableStateOf<List<com.suarez.coder.evolution.MetaEvolutionController.MetaCandidateRecord>>(emptyList())
        private set
    var evoAlphaRecords by mutableStateOf<List<com.suarez.coder.evolution.AlphaEvolveKernelRunner.KernelRecord>>(emptyList())
        private set
    var evoActiveProposals by mutableStateOf<List<com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal>>(emptyList())
        private set
    var evoAutoRejectedProposals by mutableStateOf<List<com.suarez.coder.evolution.EvolutionAutoTriageJudge.AutoRejectedProposal>>(
        emptyList(),
    )
        private set
    var evoOpenedPrs by mutableStateOf<List<com.suarez.coder.evolution.EvolutionProposalStore.OpenedEvolutionPr>>(emptyList())
        private set
    var evoJudgeBusy by mutableStateOf(false)
        private set
    var evoJudgeNote by mutableStateOf<String?>(null)
        private set
    private val proposalPrStates =
        LinkedHashMap<String, Pair<com.suarez.coder.evolution.EvolutionProposalStore.PrSubmissionStatus, String?>>()
    var evoClusters by mutableStateOf<List<com.suarez.coder.evolution.ErrorCluster>>(emptyList())
    var evoRules by mutableStateOf<List<com.suarez.coder.evolution.ScopedRule>>(emptyList())
    var evoCtg by mutableStateOf<List<com.suarez.coder.evolution.CostToGreenScorer.Score>>(emptyList())
        private set
    var evoGeneral by mutableStateOf<List<com.suarez.coder.evolution.GeneralRule>>(emptyList())
        private set
    var evoAb by mutableStateOf<com.suarez.coder.evolution.StrategyAbOptimizer.Report?>(null)
        private set
    var evoSentinel by mutableStateOf<List<com.suarez.coder.evolution.SentinelReport>>(emptyList())
        private set
    var evoGenomes by mutableStateOf<List<com.suarez.coder.evolution.FailureGenomeRecord>>(emptyList())
        private set
    var evoCompiledGuards by mutableStateOf<List<com.suarez.coder.evolution.CompiledGuard>>(emptyList())
        private set
    var evoHarnessTunes by mutableStateOf<List<com.suarez.coder.evolution.HarnessTuneProposal>>(emptyList())
        private set
    var evoReplayReport by mutableStateOf<com.suarez.coder.evolution.ReplayBenchmarkReport?>(null)
        private set
    var evoLog by mutableStateOf<List<EvolutionLogEntry>>(emptyList())
        private set
    var evoStatus by mutableStateOf<String?>(null)
        private set
    var evoBusy by mutableStateOf(false)
        private set

    /** Last trace of this app run, so a corrective follow-up message or the thumbs can be attached to it. */
    private var lastTraceId: String? = null

    /** Thumbs on the latest answer (1 / -1 / 0); reset by the next message. */
    var lastRating by mutableStateOf(0)
        private set

    /** True while the latest finished run has a trace that can be rated. */
    var canRate by mutableStateOf(false)
        private set
    val manager =
        com.suarez.coder.evolution
            .SelfManager(settings, evoStore)

    /** Orchestrator plan of the chat on screen (shown as a card), or null. */
    var activePlan by mutableStateOf<OrchestratorPlan?>(null)
        private set

    /** Set by "Duraklat": the run stops after the current subtask. */
    var pauseRequested by mutableStateOf(false)
        private set

    /** Id of the chat on screen. */
    var currentSessionId by mutableStateOf("")
        private set
    private val sessionTargets = ChatSessionTargetRegistry()
    var activeSessionTarget by mutableStateOf(
        ChatSessionTarget(
            repo = settings.contextRepo.ifBlank { settings.defaultRepo },
            branch = settings.contextRef.ifBlank { settings.defaultBranch },
            projectId = settings.activeProfileId,
        ),
    )
        private set
    private val vpsRunTargets = java.util.concurrent.ConcurrentHashMap<String, ChatSessionTarget>()

    /** The header follows the immutable run target while that chat is executing. */
    val headerRepo: String get() = runs[currentSessionId]?.target?.repo ?: vpsRunTargets[currentSessionId]?.repo ?: activeSessionTarget.repo
    val headerBranch: String get() =
        runs[currentSessionId]?.target?.branch ?: vpsRunTargets[currentSessionId]?.branch
            ?: activeSessionTarget.branch
    var sessions by mutableStateOf<List<SessionMeta>>(emptyList())
        private set
    private var activeBotHeaderTitle by mutableStateOf<String?>(null)
    val headerTitle: String
        get() =
            activeBotHeaderTitle
                ?: sessions.firstOrNull { it.id == currentSessionId }?.title?.takeIf { it.isNotBlank() }
                ?: "Sohbet"
    var profiles by mutableStateOf<List<ProjectProfile>>(emptyList())
        private set

    val messages = mutableStateListOf<ChatMessage>()

    var crashBanner by mutableStateOf<com.suarez.coder.qa.CrashLoopRecorder.Record?>(null)
        private set
    var pendingSpec by mutableStateOf<com.suarez.coder.session.SpecCardModel?>(null)
        private set

    /** Prepared (resized JPEG) images waiting to be sent with the next message. */
    val attachments = mutableStateListOf<String>()

    var visualProofEnabled by mutableStateOf(false)
        private set
    var pendingVoiceTranscript by mutableStateOf("")
        private set
    private var lastVisualProof: PersistentVpsRunnerClient.VisualProofSummary? = null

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
        private set
    private var pendingSendText: String? = null

    val downloads = mutableStateMapOf<String, DownloadState>()
    private val apkDownloader = ApkDownloader({ settings.githubToken }, File(app.cacheDir, "apk"), Http.client)
    var running by mutableStateOf(false)
        private set
    val isRunning: Boolean get() = running
    var pending by mutableStateOf<PendingConfirm?>(null)
        private set

    /** Görünür hata kartı: çalışma istisnası asla sessizce yutulmaz; "Sıkıştır & Tekrar Dene" sunar. */
    var runError by mutableStateOf<String?>(null)
        private set
    var architectOpinion by mutableStateOf<String?>(null)
        private set
    var askingArchitect by mutableStateOf(false)
        private set
    var vpsTelemetry by mutableStateOf<com.suarez.coder.execution.HotSandboxBackend.SandboxTelemetry?>(null)
        private set
    var providerBalances by mutableStateOf<List<com.suarez.coder.cost.ProviderBalanceClient.BalanceInfo>>(emptyList())
        private set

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
        private set
    var lastKnownPrUrl by mutableStateOf("")
        private set
    var lastMergeReleaseNotice by mutableStateOf("")
        private set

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
    private val prBySession = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Int>>()

    internal fun prForSession(sid: String): Pair<String, Int>? = prBySession[sid]

    internal fun notePrFromEvent(json: org.json.JSONObject?, sid: String = currentSessionId, repo: String = "") {
        if (json == null) return
        var n = json.optInt("prNumber", 0)
        val url = json.optString("prUrl").trim()
        if (url.isNotBlank()) {
            val fromUrl = PersistentVpsRunnerClient.prNumberFromUrl(url)
            if (fromUrl > 0) n = fromUrl
        }
        if (n <= 0) return
        val r = repo.ifBlank { Regex("github\\.com/([^/]+/[^/]+)/pull/").find(url)?.groupValues?.get(1).orEmpty() }
            .ifBlank { if (sid == currentSessionId) activeSessionTarget.repo.trim() else "" }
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
    private fun confirmThen(cmd: ChatDirectCommand) {
        val sid = currentSessionId
        viewModelScope.launch {
            val repo = activeSessionTarget.repo.trim()
            val gh = com.suarez.coder.tools.GitHub { settings.githubToken }
            when (cmd) {
                is ChatDirectCommand.Merge -> {
                    val own = prBySession[sid]
                    val n = if (cmd.prNumber > 0) cmd.prNumber else own?.takeIf { it.first.equals(repo, true) }?.second ?: 0
                    if (repo.isBlank() || n <= 0) {
                        messages += ChatMessage.Notice("Bu oturumda birleştirilecek PR yok; numarayı yazın (ör. \"#12 merge\").", isError = true)
                        return@launch
                    }
                    val title = withContext(Dispatchers.IO) {
                        runCatching { org.json.JSONObject(gh.raw("GET", "/repos/$repo/pulls/$n", null).substringAfter('\n')).optString("title") }.getOrDefault("")
                    }
                    val ok = ui.confirm("PR birleştirilsin mi?",
                        "Depo: $repo\nPR #$n" + (if (title.isNotBlank()) ": $title" else "") + "\n\nBu işlem geri alınamaz.", "Birleştir", "Vazgeç")
                    if (ok && sid == currentSessionId) mergePrNow(n) else if (!ok) messages += ChatMessage.Notice("Birleştirme iptal edildi.")
                }
                is ChatDirectCommand.Release -> {
                    if (repo.isBlank()) { messages += ChatMessage.Notice("Release için depo seçili değil.", isError = true); return@launch }
                    val target = withContext(Dispatchers.IO) { runCatching { gh.defaultBranch(repo) }.getOrDefault("main") }
                    val ok = ui.confirm("Release yayınlansın mı?",
                        "Depo: $repo\nDal: $target\nEtiket: ${cmd.tag.ifBlank { "(otomatik)" }}\n\nKullanıcılara yeni sürüm gider.", "Yayınla", "Vazgeç")
                    if (ok && sid == currentSessionId) publishReleaseNow(cmd.tag, target) else if (!ok) messages += ChatMessage.Notice("Release iptal edildi.")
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
        private set
    var evolutionVelocity by mutableStateOf(EvolutionVelocitySnapshot())
        private set
    var wheelTelemetry by mutableStateOf(
        com.suarez.coder.wheel
            .WheelTelemetrySnapshot(),
    )
        private set

    /** Son çark telemetri güncellemesi VPS Persistent SSE akışından geldiyse true (NPU Wheel v2 rozeti). */
    var wheelTelemetryFromVps by mutableStateOf(false)
        private set

    // ---- Overnight Red-Team & Repo Gardener (Killer #5 Part 2) ----
    var gardenerStatus by mutableStateOf<PersistentVpsRunnerClient.GardenerStatusSnapshot?>(null)
        private set
    var gardenerReports by mutableStateOf<List<PersistentVpsRunnerClient.GardenerReportSnapshot>>(emptyList())
        private set
    var gardenerBusy by mutableStateOf(false)
        private set
    var gardenerNotice by mutableStateOf("")
        private set
    var gardenerMode by mutableStateOf("FULL_OVERNIGHT")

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
            )
        wheelTelemetry = result.state
        vpsCacheInputTokens = result.cacheInputTokens
        vpsCacheHitTokens = result.cacheHitTokens
        if (result.fromVps) wheelTelemetryFromVps = true
        if (result.failureChord) {
            agent.npuImpact.recordFailureChordEpisodicHit()
        }
    }

    /** Yeni VPS işi başlarken kümülatif VPS cache sayaçlarını sıfırlar. */
    internal fun resetVpsWheelCacheAccumulators() {
        vpsCacheInputTokens = 0L
        vpsCacheHitTokens = 0L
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
        private set

    // ---- Pinned Live LLM Council ("Konsey") state ----
    val konseyStore = KonseyStore(File(app.filesDir, "konsey/session.json"))
    var konseyConfig by mutableStateOf(KonseyConfigSeeder.resolveOrSeed(settings))
        private set
    var konseyState by mutableStateOf(KonseyState())
        private set
    var konseyOpen by mutableStateOf(false)
        private set
    var konseyRevisionTargetVerdictId by mutableStateOf<String?>(null)
        private set
    internal var konseyClientFactoryOverride: CouncilClientFactory? = null
    private var konseyOrchestrator: LiveCouncilOrchestrator? = null
    private var konseyCollectJob: Job? = null
    private var konseyRunJob: Job? = null
    private var lastSeenKonseyMsgCount: Int = 0

    /** Kümülatif NPU tasarruf kartı. Açık tur tahmini [NpuImpactTelemetry.Snapshot.liveInputTokensSaved] içindedir. */
    var npuImpact by mutableStateOf(NpuImpactTelemetry.Snapshot())
        private set
    var preview by mutableStateOf<String?>(null)
        private set

    /** What the agent is waiting for and since when (for the live timer). */
    var status by mutableStateOf<String?>(null)
        private set
    var statusSince by mutableStateOf(0L)
        private set
    var runStartedAtMs by mutableStateOf(0L)
        private set
    var lastMeaningfulProgressMs by mutableStateOf(0L)
        private set
    var liveStepCount by mutableStateOf(0)
        private set
    var liveToolName by mutableStateOf<String?>(null)
        private set
    internal var clockMs: () -> Long = { System.currentTimeMillis() }
    var streamingText by mutableStateOf<String?>(null)
        private set

    /** Pending GitHub webhook events received by Cloud Run while idle/awake. */
    var webhookEvents by mutableStateOf<List<String>>(emptyList())
        private set

    /** Bumped whenever settings shown on the chat screen change. */
    var settingsVersion by mutableStateOf(0)
        private set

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
        private set
    var executionModeNotice by mutableStateOf<String?>(null)
        private set
    var activeVpsJobId by mutableStateOf<String?>(null)
        private set
    var activeVpsJobPaused by mutableStateOf(false)
        private set
    private var modeOverriddenByFallback = false
    private val vpsJobStreams = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val lastVpsJobStreams = java.util.concurrent.ConcurrentHashMap<String, Job>()
    internal var persistentRunnerClientFactory: ((baseUrl: String, token: String) -> PersistentVpsRunnerClient)? = null

    /** A run and the chat it belongs to; it keeps going when the user switches chats (background task). */
    private class Run(
        val sid: String,
        val agent: Agent,
        val work: MutableList<ChatMessage>,
        val target: ChatSessionTarget,
    ) {
        var job: Job? = null
        var base: Pair<String, String>? = null
    }

    private val runs = java.util.concurrent.ConcurrentHashMap<String, Run>()

    /** Chats whose run continues in the background. */
    var backgroundRuns by mutableStateOf<Set<String>>(emptySet())
        private set
    private val job: Job? get() = runs[currentSessionId]?.job
    private val maxRuns = 3

    private fun refreshBackground() {
        backgroundRuns = runs.keys.filter { it != currentSessionId }.toSet()
    }

    private var previewJob: Job? = null

    /** Set when the first CI wait starts and notifications are not allowed yet; the UI asks once. */
    var askNotificationPermission by mutableStateOf(false)
        private set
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
                com.suarez.coder.evolution.LogEvolutionWorker.schedule(app)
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
                if (konseyRunJob?.isActive != true && konseyState.messages.isEmpty() &&
                    (loadedKonsey.messages.isNotEmpty() || loadedKonsey.unreadCount > 0 || loadedKonsey.latestVerdict != null)
                ) {
                    konseyState = loadedKonsey
                    lastSeenKonseyMsgCount = loadedKonsey.messages.size
                    konseyOrchestrator?.replaceState(loadedKonsey)
                }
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
            if (settings.executionMode != ExecutionMode.ZERO_VPS_ACTIONS && settings.sandboxUrl.isNotBlank()) {
                val activeTarget =
                    latest?.takeIf { !it.vpsJobId.isNullOrBlank() }
                        ?: allSessions.firstOrNull { !it.vpsJobId.isNullOrBlank() }
                val jobId = activeTarget?.vpsJobId
                if (activeTarget != null && !jobId.isNullOrBlank()) {
                    reconnectActiveVpsJob(
                        sid = activeTarget.id,
                        jobId = jobId,
                        lastEventId = activeTarget.lastVpsEventId,
                    )
                }
            }
        }
        // refreshEvolution() yukarıdaki başlangıç işinde bir kez çalışır; ikinci çağrı kaldırıldı.
        // Keep the model lists fresh in the background (once a day), so nobody has to press "Modelleri getir".
        if (System.currentTimeMillis() - settings.catalogAt > 24 * 3_600_000L) refreshCatalog(quiet = true)
    }

    /** Connects an agent to the app: memory, learned choices, plans, CI notifications, similar tasks. */
    private fun wire(a: Agent): Agent {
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
    private fun releaseForegroundAgent() {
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
        if (settings.konseyConfigJson.isBlank()) {
            konseyConfig = KonseyConfigSeeder.resolveOrSeed(settings)
        }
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
        val p = agent.price(ref.model)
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

    private val ui =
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
        private set

    fun acceptDataConsent() {
        settings.dataConsentAccepted = true
        val pending = consentPendingText
        consentPendingText = null
        pending?.let { send(it) }
    }

    fun declineDataConsent() {
        consentPendingText = null
    }

    /** Where data goes, named for the consent dialog: configured providers plus the VPS and GitHub. */
    fun dataDestinations(): List<String> = buildList {
        com.suarez.coder.data.Provider.entries.forEach { p -> if (settings.keyFor(p).isNotBlank()) add(p.label) }
        if (settings.sandboxUrl.isNotBlank()) add("Kendi VPS'in (${settings.sandboxUrl.substringAfter("://").substringBefore('/')})")
        if (settings.githubToken.isNotBlank()) add("GitHub")
    }

    fun send(text: String) {
        // First message: nothing leaves the device before the user has seen where it goes (Robolectric tests skip it).
        if (!settings.dataConsentAccepted && !isRobolectricRuntime()) {
            consentPendingText = text
            return
        }
        // Direct merge/release commands are intercepted before any coding job starts.
        when (val cmd = parseDirectChatCommand(text)) {
            is ChatDirectCommand.Merge, is ChatDirectCommand.Release -> {
                messages += ChatMessage.User(text.trim())
                save()
                confirmThen(cmd)
                return
            }

            null -> {
                Unit
            }
        }
        if (running) {
            val hasLiveRun = runs[currentSessionId]?.job?.isActive == true
            val hasLiveVps = vpsJobStreams[currentSessionId]?.isActive == true
            if (hasLiveRun || hasLiveVps) {
                if (text.isNotBlank()) {
                    val pos = enqueueChatPrompt(text)
                    messages += ChatMessage.Notice("Sıraya eklendi (#$pos)", text.trim().take(120))
                    save(now = true)
                }
                return
            }
            // Aktif job kalmadıysa takılı kalan running kilidini temizle ve yeni mesajı normal gönder.
            releaseSessionLock(currentSessionId, agent)
        }
        if (text.isBlank() && attachments.isEmpty() && docs.none { it.text != null }) return
        if (docs.any { it.busy != null }) {
            docStatus = "Belge hâlâ okunuyor; bitince gönder."
            return
        }
        if (attachments.isNotEmpty() && !visionSupported()) {
            pendingSendText = text
            visionWarning = "Seçili model(ler)den biri görselleri göremiyor. Görseller bu modellere gönderilmez; " +
                "yalnızca bir not eklenir. Yine de gönderilsin mi? Görsel için Gemini veya görsel destekli bir OpenRouter modeli seçin."
            return
        }
        // Yeni görev başlarken önceki çalışmadan kalan bayat hata kartını temizle.
        runError = null
        doSend(text)
    }

    fun steerRun(text: String) {
        val clean = text.trim()
        if (clean.isBlank() || !running) return
        agent.steer(clean)
        messages += ChatMessage.Notice("↪️ Canlı yönlendirme sıraya alındı", clean)
        save(now = true)
    }

    fun answerVisionWarning(send: Boolean) {
        visionWarning = null
        val t = pendingSendText
        pendingSendText = null
        if (send && t != null) doSend(t)
    }

    /** Models that may read the user's message: the main one, and the editor when routing can pick it. */
    private fun visionSupported(): Boolean {
        val refs =
            buildList {
                add(agent.mainRef())
                if (settings.smartRouting) add(agent.editorRef())
            }
        return refs.all { agent.supportsVision(it) }
    }

    private fun doSend(text: String) {
        previewJob?.cancel()
        preview = null
        agent.prefetchedPaths =
            if (settings.speculativePrefetchEnabled) {
                prefetcher.consumeIfFresh()?.candidatePaths.orEmpty()
            } else {
                emptyList()
            }
        prefetcher.clear()
        val images = attachments.toList()
        attachments.clear()
        val docBlocks =
            docs.mapNotNull { d ->
                d.text?.let {
                    com.suarez.coder.docs.DocumentReader
                        .block(d.name, it)
                }
            }
        docs.clear()
        docStatus = null
        val body =
            expandSkillCommand(
                text.trim(),
            ).ifBlank { if (docBlocks.isNotEmpty()) "Ekteki belgeyi oku." else "(Ekran görüntüsüne bak.)" }
        val masked = if (settings.tier0Redact) tier0().redact(body).masked else body
        if (settings.tier0Classify && offline() && tier0().classify(body) != com.suarez.coder.edge.Tier0Class.COMPLEX) {
            messages += ChatMessage.User(if (docBlocks.isEmpty()) masked else masked + "\n\n" + docBlocks.joinToString("\n\n"), images)
            com.suarez.coder.edge
                .PrepQueue(
                    java.io.File(getApplication<Application>().filesDir, "tier0-queue.txt"),
                ).enqueue(tier0().classify(body).name, masked)
            messages += ChatMessage.Notice("Çevrimdışı ön-sınıflandırma kuyruğuna alındı")
            save()
            return
        }
        recordCheckpoint()
        messages += ChatMessage.User(if (docBlocks.isEmpty()) masked else masked + "\n\n" + docBlocks.joinToString("\n\n"), images)
        if (com.suarez.coder.qa.CrashLoopRecorder
                .looksLikeCrash(body)
        ) {
            val frames =
                com.suarez.coder.qa.CrashLoopRecorder
                    .parseCrashTrace(body)
            if (frames.isNotEmpty()) {
                messages +=
                    ChatMessage.ContextBlock(frames.take(20).joinToString("\n") { "${it.file}:${it.line} ${it.symbol}" }, "çökme izi")
            }
        }
        val isOmniTurn =
            isOmniModeActive() ||
                com.suarez.coder.omni.OmniCapabilityRouter
                    .hasOmniTrigger(masked)
        val omniDispatch =
            if (isOmniTurn) {
                val bots = runCatching { botProfileStore.all() }.getOrDefault(emptyList())
                com.suarez.coder.bots.OmniBotDispatcher
                    .route(
                        prompt = masked,
                        settings = settings,
                        bots = bots,
                        repo = activeSessionTarget.repo,
                        branch = activeSessionTarget.branch,
                        hasAttachments = images.isNotEmpty(),
                        previousCapability = lastOmniDecision?.primaryCapability,
                    ).also { dispatch ->
                        lastOmniDecision = dispatch.decision
                        messages += dispatch.routeInfo
                    }
            } else {
                null
            }
        save()
        // "Hayır, olmadı" right after a run is a correction signal for the previous trace.
        lastTraceId?.takeIf { SessionTraceRecorder.isCorrection(text) }?.let { id ->
            viewModelScope.launch(Dispatchers.IO) {
                evoStore.traces().firstOrNull { it.id == id }?.let { before ->
                    val after = before.copy(userCorrection = true)
                    evoStore.updateTrace(id) { after }
                    manager.relearn(before, after)
                }
            }
        }
        lastTraceId = null
        if (omniDispatch?.useKonsey == true) {
            openKonsey()
            sendKonseyMessage(omniDispatch.cleanPrompt)
            return
        }
        val mode =
            com.suarez.coder.orchestrator.OrchestratorMode
                .of(settings.orchestratorMode)
        val skipSpecForOmni =
            omniDispatch != null && (
                omniDispatch.effectiveReadOnly ||
                    omniDispatch.decision.primaryCapability == com.suarez.coder.omni.OmniCapability.DIRECT_CHAT
            )
        if (!skipSpecForOmni &&
            com.suarez.coder.session.SpecApprovalGate
                .needsApproval(settings.specApproval, body, mode)
        ) {
            holdSpec(body)
            return
        }
        val omniRouteOverride =
            when {
                omniDispatch == null -> null
                omniDispatch.effectiveReadOnly -> Route.QUESTION_ONLY
                omniDispatch.decision.primaryCapability == com.suarez.coder.omni.OmniCapability.DIRECT_CHAT -> Route.QUESTION_ONLY
                else -> null
            }
        start(omniRouteOverride, omniDispatch)
    }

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

    fun addDocuments(uris: List<Uri>) {
        val app = getApplication<Application>()
        for (uri in uris.take(com.suarez.coder.docs.DocumentReader.MAX_DOCS - docs.size)) {
            val name =
                runCatching {
                    app.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "belge"
            val id = System.nanoTime()
            docs += DocAttachment(id, name, busy = "okunuyor")

            fun update(f: (DocAttachment) -> DocAttachment) {
                val i = docs.indexOfFirst { it.id == id }
                if (i >= 0) docs[i] = f(docs[i])
            }
            viewModelScope.launch {
                val result =
                    runCatching {
                        withContext(Dispatchers.IO) {
                            val bytes =
                                app.contentResolver.openInputStream(uri)?.use { s ->
                                    val b = s.readBytes()
                                    if (b.size >
                                        com.suarez.coder.docs.DocumentReader.MAX_BYTES
                                    ) {
                                        throw IllegalStateException("Belge 15 MB'tan büyük.")
                                    }
                                    b
                                } ?: throw IllegalStateException("Belge açılamadı.")
                            com.suarez.coder.docs.DocumentReader
                                .extract(name, bytes) ?: run {
                                withContext(Dispatchers.Main) { update { it.copy(busy = "bulutta dönüştürülüyor (markitdown)") } }
                                val runner = agent.tools.cloud ?: throw IllegalStateException("Bulut araçları için GitHub token gerekli.")
                                com.suarez.coder.docs
                                    .DocsConverter(agent.tools.github, runner)
                                    .convert(agent.tools.activeRepo(), name, bytes)
                            }
                        }
                    }
                result
                    .onSuccess { t -> update { it.copy(text = t, busy = null) } }
                    .onFailure { e -> update { it.copy(busy = null, error = e.message?.take(240) ?: "Okunamadı") } }
            }
        }
    }

    fun removeDocument(id: Long) {
        docs.removeAll { it.id == id }
        docStatus = null
    }

    /** Konsey/Bot bestecileri için: eklenen belgelerin okunmuş metin blokları (henüz gönderilmedi). */
    fun pendingDocBlocks(): List<String> =
        docs.mapNotNull { d ->
            d.text?.let {
                com.suarez.coder.docs.DocumentReader
                    .block(d.name, it)
            }
        }

    /** Konsey/Bot gönderiminde belgeler tüketildikten sonra çağrılır. */
    fun clearPendingDocs() {
        docs.clear()
        docStatus = null
    }

    /** Ana sohbet transcript'ini Markdown dosyası olarak paylaşır (FileProvider + ACTION_SEND). */
    fun shareChatTranscript(): String {
        val markdown = ChatTranscriptExporter.formatMarkdown(headerTitle, messages.toList())
        return ChatTranscriptExporter.shareTextFile(
            getApplication(),
            ChatTranscriptExporter.timestampedFileName("tessera-sohbet"),
            markdown,
        )
    }

    /** Konsey transcript'ini Markdown dosyası olarak paylaşır. */
    fun shareKonseyTranscript(): String {
        val lines = konseyState.messages.map { it.senderName to it.text }
        val markdown = ChatTranscriptExporter.formatKonseyMarkdown(konseyState.topic, lines)
        return ChatTranscriptExporter.shareTextFile(
            getApplication(),
            ChatTranscriptExporter.timestampedFileName("tessera-konsey"),
            markdown,
        )
    }

    /** Bot grup odası transcript'ini Markdown dosyası olarak paylaşır. */
    fun shareBotRoomTranscript(lines: List<Pair<String, String>>): String {
        val markdown = ChatTranscriptExporter.formatBotRoomMarkdown(lines)
        return ChatTranscriptExporter.shareTextFile(
            getApplication(),
            ChatTranscriptExporter.timestampedFileName("tessera-bot-odasi"),
            markdown,
        )
    }

    /** Resizes picked images on a background thread (long edge ≤ 1568 px, JPEG 80%). */
    fun addImages(uris: List<Uri>) {
        val room = ImagePrep.MAX_IMAGES - attachments.size
        if (room <= 0) return
        viewModelScope.launch(Dispatchers.IO) {
            for (uri in uris.take(room)) {
                val path = runCatching { ImagePrep.prepare(getApplication(), uri) }.getOrNull() ?: continue
                withContext(Dispatchers.Main) { if (attachments.size < ImagePrep.MAX_IMAGES) attachments += path }
            }
        }
    }

    fun removeImage(path: String) {
        attachments.remove(path)
        runCatching { File(path).delete() }
    }

    /** Downloads an APK found in the chat; progress and result are exposed in [downloads]. */
    fun downloadApk(
        url: String,
        target: ApkTarget,
    ) {
        if (downloads[url] is DownloadState.Running) return
        viewModelScope.launch { fetchApk(url, target) }
    }

    /** Downloads (or reuses) the APK and returns its file, or null on failure. */
    suspend fun fetchApk(
        url: String,
        target: ApkTarget,
    ): File? {
        (downloads[url] as? DownloadState.Ready)?.let { r -> File(r.path).takeIf { it.isFile }?.let { return it } }
        downloads[url] = DownloadState.Running(0)
        val result =
            try {
                val file =
                    apkDownloader.download(target) { pct ->
                        viewModelScope.launch {
                            if (downloads[url] is DownloadState.Running) {
                                downloads[url] =
                                    DownloadState.Running(pct)
                            }
                        }
                    }
                DownloadState.Ready(file.absolutePath)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DownloadState.Failed(e.message ?: e.toString())
            }
        downloads[url] = result
        return (result as? DownloadState.Ready)?.let { File(it.path) }
    }

    /** Stops the current run if any and repeats the last request in Architect mode. Spent cost stays recorded. */
    fun rerunAsArchitect() {
        val previous = job
        previous?.cancel()
        viewModelScope.launch {
            previous?.join()
            val idx = messages.indexOfLast { it is ChatMessage.User }
            if (idx < 0) return@launch
            val keep = messages.take(idx + 1) + messages.drop(idx + 1).filterIsInstance<ChatMessage.UsageRecord>()
            messages.clear()
            messages.addAll(keep)
            save()
            start(Route.COMPLEX_ARCHITECT)
        }
    }

    /**
     * Sıkıştırma kilidi: START yazılır, özet başarılıysa SUMMARY, her yolda (hata/durdurma dahil) END.
     * Kilidin kendisi state değiştirmez; yalnızca defteri tutar.
     */
    private suspend fun withCompactionLock(
        sessionId: String,
        block: suspend () -> Unit,
    ) {
        runCatching { compactionJournal.begin(sessionId) }
        try {
            block()
            runCatching { compactionJournal.summary(sessionId, "özet üretildi") }
        } finally {
            // Hata, iptal veya durdurma: kilit her yolda END ile kapanır; orphan START kalmaz.
            runCatching { compactionJournal.end(sessionId) }
        }
    }

    private fun start(
        override: Route?,
        omniDispatch: com.suarez.coder.bots.OmniBotDispatcher.ResolvedOmniDispatch? = null,
    ) {
        val capturedSid = currentSessionId
        val capturedAgent = agent
        launchRun { target, work, agentUi ->
            if (omniDispatch != null && omniDispatch.effectiveReadOnly) {
                val roBot =
                    omniDispatch.targetBot ?: com.suarez.coder.bots.ResearcherBotProfile
                        .create(target.repo)
                com.suarez.coder.bots.OmniBotDispatcher
                    .enforceReadOnlyOnAgent(capturedAgent, roBot)
                omniReadOnlyAgent = capturedAgent
                withCompactionLock(capturedSid) { capturedAgent.run(work, agentUi, Route.QUESTION_ONLY) }
            } else if (omniDispatch != null &&
                omniDispatch.decision.primaryCapability == com.suarez.coder.omni.OmniCapability.DIRECT_CHAT
            ) {
                if (omniReadOnlyAgent === capturedAgent) {
                    com.suarez.coder.bots.OmniBotDispatcher
                        .clearReadOnlyOverrideOnAgent(capturedAgent)
                    omniReadOnlyAgent = null
                }
                withCompactionLock(capturedSid) { capturedAgent.run(work, agentUi, Route.QUESTION_ONLY) }
            } else {
                if (omniDispatch != null || omniReadOnlyAgent === capturedAgent) {
                    com.suarez.coder.bots.OmniBotDispatcher
                        .clearReadOnlyOverrideOnAgent(capturedAgent)
                    if (omniReadOnlyAgent === capturedAgent) omniReadOnlyAgent = null
                }
                when {
                    override == null && settings.executionMode == ExecutionMode.VPS_PERSISTENT -> {
                        runVpsPersistentOrFallback(capturedSid, capturedAgent, target, work, agentUi, override)
                    }

                    override == null && settings.executionMode == ExecutionMode.HYBRID_PHONE_VPS && settings.npuGuidedVpsExecution -> {
                        runNpuGuidedHybridVpsOrFallback(capturedSid, capturedAgent, target, work, agentUi, override)
                    }

                    else -> {
                        withCompactionLock(capturedSid) { capturedAgent.run(work, agentUi, override) }
                    }
                }
            }
        }
    }

    internal fun activeSingleModelOverride(a: Agent = agent): ModelRef? =
        when {
            a.modelOverride != null -> a.singleRef()
            !settings.architectMode -> a.singleRef()
            else -> null
        }

    internal fun buildVpsCreateJobRequest(
        a: Agent,
        repo: String,
        baseBranch: String,
        prompt: String,
        npuSemanticHints: org.json.JSONObject? = null,
    ): PersistentVpsRunnerClient.CreateJobRequest {
        val singleOverride = activeSingleModelOverride(a)
        return PersistentVpsRunnerClient.CreateJobRequest(
            repo = repo,
            baseBranch = baseBranch,
            prompt = prompt,
            modelBindings =
                PersistentVpsRunnerClient.collectModelBindings(
                    settings = settings,
                    singleModelOverride = singleOverride,
                ),
            redLines =
                PersistentVpsRunnerClient.RedLines(
                    allowAutoMerge = false,
                    blockMain = true,
                    lockedArchitectModel =
                        PersistentVpsRunnerClient.resolveLockedArchitectModel(
                            settings = settings,
                            singleModelOverride = singleOverride,
                        ),
                ),
            npuSemanticHints = npuSemanticHints,
            freeTierMode = settings.freeTierModeEnabled,
            freeTierPool = PersistentVpsRunnerClient.freeTierPoolPayloads(settings),
            // Read-only jobs never run the swarm DAG; the runner also enforces this server-side.
            parallelSwarmEnabled =
                settings.parallelSwarmEnabled &&
                    !a.forcedReadOnly &&
                    a.botProfile?.sanitized()?.readOnly != true,
            swarmMaxBranches = settings.swarmMaxBranches,
            // Read-only jobs never run the mutation gate; the runner also enforces this server-side.
            mutationGateEnabled =
                settings.mutationGateEnabled &&
                    !a.forcedReadOnly &&
                    a.botProfile?.sanitized()?.readOnly != true,
            mutationMaxMutants = settings.mutationMaxMutants,
            voiceTranscript = pendingVoiceTranscript.trim().take(600),
            visualProofEnabled = effectiveVisualProofEnabled(),
            // Locked red line: allowAutoMerge stays false (never forwarded as true);
            // autoRelease only fires when the prompt queue is drained.
            allowAutoMerge = false,
            autoRelease = settings.autoReleaseOnQueueEnd && pendingChatPrompts.isEmpty(),
        )
    }

    private fun buildPersistentRunnerClient(baseUrl: String): PersistentVpsRunnerClient {
        val factory = testPersistentRunnerFactoryOverride ?: persistentRunnerClientFactory
        return factory?.invoke(baseUrl, settings.sandboxToken)
            ?: PersistentVpsRunnerClient(baseUrl = baseUrl, token = settings.sandboxToken)
    }

    private fun updateEffectiveModeUi(
        mode: ExecutionMode,
        notice: String?,
        fellBack: Boolean,
    ) {
        viewModelScope.launch(Dispatchers.Main.immediate) {
            modeOverriddenByFallback = fellBack
            effectiveExecutionMode = mode
            executionModeNotice = notice
            settingsVersion++
        }
    }

    /**
     * Uses the configured ref when it is a real branch name. A blank ref asks GitHub for
     * `default_branch` instead of assuming `main` (repos whose default is `develop` or `trunk`).
     */
    private suspend fun resolveVpsBaseBranch(
        a: Agent,
        repo: String,
        branch: String,
    ): String {
        VpsBaseBranchResolver.configured(branch, "")?.let { return it }
        if (repo.isBlank() || settings.githubToken.isBlank()) return "main"
        val remote = runCatchingCancellable { withContext(Dispatchers.IO) { a.tools.github.defaultBranch(repo) } }.getOrNull()
        return VpsBaseBranchResolver.resolve(branch, "", remote)
    }

    private suspend fun runVpsPersistentOrFallback(
        sid: String,
        a: Agent,
        target: ChatSessionTarget,
        work: MutableList<ChatMessage>,
        agentUi: AgentUi,
        override: Route?,
    ) {
        // Yeni VPS Persistent görevi başlarken bayat runError'u temizle.
        viewModelScope.launch(Dispatchers.Main.immediate) {
            if (sid == currentSessionId) runError = null
        }
        val resolution =
            withContext(Dispatchers.IO) {
                ExecutionModeResolver.resolve(
                    requested = settings.executionMode,
                    sandboxUrl = settings.sandboxUrl,
                    sandboxWakeUrl = settings.sandboxWakeUrl,
                    hotBackend = a.tools.hotBackend(),
                )
            }
        val banner =
            listOfNotNull(resolution.urlUpdateNotice, resolution.notice)
                .joinToString("\n")
                .ifBlank { null }
        updateEffectiveModeUi(resolution.effective, banner, resolution.fellBack)
        resolution.urlUpdateNotice?.let {
            work += ChatMessage.Notice(it)
            agentUi.update()
        }
        if (resolution.effective != ExecutionMode.VPS_PERSISTENT) {
            resolution.notice?.let { work += ChatMessage.Notice(it) }
            agentUi.update()
            withCompactionLock(sid) { a.run(work, agentUi, override) }
            return
        }

        val targetUrl =
            resolution.resolvedSandboxUrl.trim().trimEnd('/').ifBlank {
                settings.sandboxUrl.trim().trimEnd('/')
            }
        if (targetUrl.isNotBlank() && targetUrl != settings.sandboxUrl.trim().trimEnd('/')) {
            settings.sandboxUrl = targetUrl
        }
        val repo =
            a.tools
                .normalizeRepo(
                    target.repo,
                ).ifBlank { target.repo.ifBlank { settings.contextRepo.ifBlank { settings.defaultRepo } } }
        val baseBranch = resolveVpsBaseBranch(a, repo, target.branch)
        val promptText =
            (work.lastOrNull { it is ChatMessage.User && !it.isHarnessInternal } as? ChatMessage.User)
                ?.text
                .orEmpty()
        a.wheelController.selectGear(
            com.suarez.coder.wheel.WheelGearAndThinkingController.GearSelectionInput(
                estimatedFileCount = settings.contextFiles.size,
                requestText = promptText,
                orchestratorMode =
                    com.suarez.coder.orchestrator.OrchestratorMode
                        .of(settings.orchestratorMode),
            ),
        )
        runCatching {
            a.wheelBus.publishToHub(
                node = com.suarez.coder.wheel.WheelNode.ROUTER,
                kind = com.suarez.coder.wheel.SemanticWheelBus.HubArtifactKind.INTENT,
                title = "VPS Persistent Niyet",
                content = promptText.take(240),
                files = settings.contextFiles,
            )
        }
        a.notifyWheelTelemetry()
        val client = buildPersistentRunnerClient(targetUrl)
        try {
            withContext(Dispatchers.IO) { client.refreshInstalledTools() }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
        }
        val req =
            buildVpsCreateJobRequest(
                a = a,
                repo = repo,
                baseBranch = baseBranch,
                prompt = promptText,
            )
        val created =
            try {
                withContext(Dispatchers.IO) { client.createJob(req) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val fallback =
                    withContext(Dispatchers.IO) {
                        if (settings.sandboxUrl.isNotBlank() &&
                            a.tools
                                .hotBackend()
                                .health(com.suarez.coder.execution.HotSandboxBackend.RESOLVER_HEALTH_TIMEOUT_MS)
                                .ok
                        ) {
                            ExecutionMode.HYBRID_PHONE_VPS
                        } else {
                            ExecutionMode.ZERO_VPS_ACTIONS
                        }
                    }
                val msg = "VPS Persistent (/v2/jobs) başlatılamadı (${t.message?.take(
                    80,
                ) ?: "hata"}); ${fallback.badgeLabel} moduna düşüldü."
                updateEffectiveModeUi(fallback, msg, fellBack = true)
                work += ChatMessage.Notice(msg)
                agentUi.update()
                withCompactionLock(sid) { a.run(work, agentUi, override) }
                return
            }

        clearPendingVoiceTranscript()
        work += ChatMessage.Notice("VPS Persistent görev başlatıldı (${created.jobId})")
        agentUi.update()
        streamCreatedVpsJob(sid, a, target, work, agentUi, repo, client, created)
    }

    /**
     * NPU-Guided Hybrid Bridge: Hibrit modda VPS sağlıklı ve erişilebilirken telefondaki gerçek NPU
     * (EmbeddingGemma 2 + HybridCodeRetriever + SemanticWheelBus) ile `npu_semantic_hints` üretip
     * yürütmeyi bu ipuçlarıyla VPS'e devreder. VPS ulaşılamazsa mevcut telefon-içi Hibrit akışına
     * sessizce geri düşer (hiçbir mevcut Hibrit özelliği değişmez).
     */
    private suspend fun runNpuGuidedHybridVpsOrFallback(
        sid: String,
        a: Agent,
        target: ChatSessionTarget,
        work: MutableList<ChatMessage>,
        agentUi: AgentUi,
        override: Route?,
    ) {
        val targetUrl = settings.sandboxUrl.trim().trimEnd('/')
        val vpsHealthy =
            targetUrl.isNotBlank() &&
                withContext(Dispatchers.IO) {
                    runCatching {
                        a.tools
                            .hotBackend()
                            .health(com.suarez.coder.execution.HotSandboxBackend.RESOLVER_HEALTH_TIMEOUT_MS)
                            .ok
                    }.getOrDefault(false)
                }
        if (!vpsHealthy) {
            // Sessiz geri düşüş: mevcut telefon-içi Hibrit akışı aynen koşar.
            withCompactionLock(sid) { a.run(work, agentUi, override) }
            return
        }
        val npuMark = work.size
        a.npuImpact.beginRun()
        try {
            val repo =
                a.tools
                    .normalizeRepo(
                        target.repo,
                    ).ifBlank { target.repo.ifBlank { settings.contextRepo.ifBlank { settings.defaultRepo } } }
            val baseBranch = resolveVpsBaseBranch(a, repo, target.branch)
            val lastUser = work.lastOrNull { it is ChatMessage.User && !it.isHarnessInternal } as? ChatMessage.User
            val promptText = lastUser?.text.orEmpty()
            val hints = buildNpuSemanticHintsForVps(a, repo, promptText, lastUser?.images.orEmpty())
            val client = buildPersistentRunnerClient(targetUrl)
            try {
                withContext(Dispatchers.IO) { client.refreshInstalledTools() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            }
            val req =
                buildVpsCreateJobRequest(
                    a = a,
                    repo = repo,
                    baseBranch = baseBranch,
                    prompt = promptText,
                    npuSemanticHints = hints?.toJson(),
                ).also { vpsJobPrompts[sid] = promptText }
            val created =
                try {
                    withContext(Dispatchers.IO) { client.createJob(req) }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    // VPS ulaşılamadı: sessizce telefon-içi Hibrit akışına geri düş.
                    withCompactionLock(sid) { a.run(work, agentUi, override) }
                    return
                }
            clearPendingVoiceTranscript()
            val hintCount = hints?.topFiles?.size ?: 0
            work +=
                ChatMessage.Notice(
                    "NPU-guided VPS görev başlatıldı (${created.jobId})" +
                        if (hintCount > 0) " · $hintCount dosya NPU ipucu" else "",
                )
            agentUi.update()
            streamCreatedVpsJob(sid, a, target, work, agentUi, repo, client, created)
        } finally {
            val seal =
                a.npuImpact.endRun(
                    NpuImpactTelemetry.kvCachePercent(
                        work.drop(npuMark).filterIsInstance<ChatMessage.UsageRecord>(),
                    ),
                )
            if (seal.freshlySealed) {
                seal.run?.badgeLine?.let { line ->
                    work += ChatMessage.Notice(NpuImpactTelemetry.badgeNotice(line))
                    agentUi.update()
                }
            }
        }
    }

    /** Telefon NPU'sundan VPS görevi için kompakt semantik ipucu paketi üretir; hazır değilse null. */
    internal suspend fun buildNpuSemanticHintsForVps(
        a: Agent,
        repo: String,
        prompt: String,
        imagePaths: List<String> = emptyList(),
    ): com.suarez.coder.context.NpuSemanticBriefBuilder.NpuSemanticHints? {
        testNpuSemanticHintsOverride?.let { return runCatching { it(repo, prompt) }.getOrNull() }
        val images =
            withContext(Dispatchers.IO) {
                imagePaths.mapNotNull { path ->
                    runCatching {
                        java.io
                            .File(path)
                            .takeIf { it.isFile }
                            ?.readBytes()
                    }.getOrNull()
                }
            }
        val visual =
            if (images.isEmpty()) {
                emptyList()
            } else {
                val matcher =
                    a.npuVisualCodeMatcher ?: com.suarez.coder.context.NpuVisualCodeMatcher(
                        embeddingManager = embeddingManager,
                        retrieverProvider = { a.hybridCodeRetriever },
                    )
                try {
                    matcher.match(repo, images, prompt).matches
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    emptyList()
                }
            }
        if (prompt.isBlank() && visual.isEmpty()) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                com.suarez.coder.context
                    .NpuSemanticBriefBuilder(
                        retriever = a.hybridCodeRetriever,
                        wheelBus = a.wheelBus,
                        similarTasksHint = { a.similarFor?.invoke(repo, prompt) },
                        impactTelemetry = a.npuImpact,
                    ).build(repoKey = repo, request = prompt, visualMatches = visual)
            }.getOrNull()
        }
    }

    /** Oluşturulmuş VPS görevinin oturum kaydını yazar ve SSE akışını sonuna kadar izler. */
    private suspend fun streamCreatedVpsJob(
        sid: String,
        a: Agent,
        target: ChatSessionTarget,
        work: MutableList<ChatMessage>,
        agentUi: AgentUi,
        repo: String,
        client: PersistentVpsRunnerClient,
        created: PersistentVpsRunnerClient.CreatedJob,
    ) {
        withContext(Dispatchers.IO) {
            sessionStore.save(sid, work.toList(), repo, a.sessionCost(work), target.branch, target.projectId)
            sessionStore.updateVpsJob(sid, created.jobId, null, repo)
            val updated = sessionStore.list()
            viewModelScope.launch(Dispatchers.Main.immediate) { sessions = updated }
        }
        viewModelScope.launch(Dispatchers.Main.immediate) {
            if (sid == currentSessionId) {
                activeVpsJobId = created.jobId
                activeVpsJobPaused = false
            }
        }
        val currentJob = coroutineContext[Job]
        if (currentJob != null) {
            vpsJobStreams[sid] = currentJob
            lastVpsJobStreams[sid] = currentJob
        }
        resetVpsWheelCacheAccumulators()
        try {
            val usageMark = synchronized(work) { work.size }
            val terminal =
                streamVpsJobEvents(
                    sid = sid,
                    jobId = created.jobId,
                    initialLastEventId = null,
                    client = client,
                    work = work,
                    agentUi = agentUi,
                    repo = repo,
                    onObservedTool = { name -> a.npuImpact.noteToolCall(name) },
                )
            applyVpsTerminalOutcome(sid, terminal, work, usageMark)
            onVpsTerminalForQueue(sid, terminal, repo)
            agentUi.update()
            if (terminal != null) {
                withContext(Dispatchers.IO) {
                    sessionStore.clearVpsJob(sid)
                    val updated = sessionStore.list()
                    viewModelScope.launch(Dispatchers.Main.immediate) { sessions = updated }
                }
            }
        } finally {
            if (currentJob != null) vpsJobStreams.remove(sid, currentJob)
            viewModelScope.launch(Dispatchers.Main.immediate) {
                if (sid == currentSessionId) {
                    activeVpsJobId = null
                    activeVpsJobPaused = false
                }
            }
        }
    }

    internal fun activeVpsJobStreamForTest(sid: String = currentSessionId): Job? = vpsJobStreams[sid] ?: lastVpsJobStreams[sid]

    internal fun reconnectActiveVpsJob(
        sid: String,
        jobId: String,
        lastEventId: String?,
        baseUrlOverride: String? = null,
    ): Job? {
        val cleanJobId = jobId.trim()
        if (sid.isBlank() || cleanJobId.isBlank()) return null
        if (settings.executionMode == ExecutionMode.ZERO_VPS_ACTIONS) return null
        val targetUrl = (baseUrlOverride ?: settings.sandboxUrl).trim()
        if (targetUrl.isBlank()) return null
        val existing = vpsJobStreams[sid]
        if (existing?.isActive == true) return existing
        val targetSnapshot = targetForSession(sid).copy()
        vpsRunTargets[sid] = targetSnapshot

        val launched =
            viewModelScope.launch(Dispatchers.IO) {
                val meta = sessionStore.getMeta(sid)
                val target = targetSnapshot
                val repo =
                    target.repo.ifBlank {
                        meta?.repo?.takeIf { it.isNotBlank() } ?: settings.contextRepo.ifBlank { settings.defaultRepo }
                    }
                val reqTitle = meta?.title.orEmpty().ifBlank { repo }
                val loaded = sessionStore.load(sid)
                val work = Collections.synchronizedList(ArrayList<ChatMessage>(loaded))
                val priorObservedStep = maxObservedStepInMessages(loaded)
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    if (sid == currentSessionId) {
                        val reconnectT0 = clockMs()
                        activeVpsJobId = cleanJobId
                        running = true
                        status = "VPS görevine bağlanılıyor ($cleanJobId)…"
                        if (runStartedAtMs <= 0L) runStartedAtMs = reconnectT0
                        lastMeaningfulProgressMs = maxOf(lastMeaningfulProgressMs, reconnectT0)
                        liveStepCount = maxOf(liveStepCount, priorObservedStep, 1)
                        if (messages.isEmpty()) {
                            messages.addAll(loaded)
                        }
                    }
                }
                val agentUi =
                    object : AgentUi {
                        override fun update() {
                            val snap = synchronized(work) { work.toList() }
                            if (sid == currentSessionId) {
                                viewModelScope.launch(Dispatchers.Main.immediate) {
                                    if (sid == currentSessionId) sync(snap)
                                }
                            }
                            saveSession(sid, snap, now = false, target = target)
                        }

                        override fun status(text: String?) {
                            viewModelScope.launch(Dispatchers.Main.immediate) {
                                if (sid == currentSessionId) status = text
                            }
                        }

                        override fun streamText(text: String?) {
                            viewModelScope.launch(Dispatchers.Main.immediate) {
                                if (sid == currentSessionId) streamingText = text
                            }
                        }

                        override fun step(
                            stepNumber: Int,
                            toolName: String?,
                        ) {
                            viewModelScope.launch(Dispatchers.Main.immediate) {
                                if (sid == currentSessionId) {
                                    liveStepCount = maxOf(liveStepCount, stepNumber)
                                    if (!toolName.isNullOrBlank()) liveToolName = toolName
                                }
                            }
                        }

                        override fun meaningfulProgress(atMs: Long) {
                            viewModelScope.launch(Dispatchers.Main.immediate) {
                                if (sid == currentSessionId) {
                                    lastMeaningfulProgressMs = maxOf(lastMeaningfulProgressMs, atMs)
                                }
                            }
                        }

                        override suspend fun confirm(
                            title: String,
                            body: String,
                            okText: String,
                            cancelText: String,
                        ) = false
                    }

                val client = buildPersistentRunnerClient(targetUrl)
                resetVpsWheelCacheAccumulators()
                var terminal: PersistentVpsRunnerClient.JobEvent? = null
                try {
                    val usageMark = synchronized(work) { work.size }
                    terminal =
                        streamVpsJobEvents(
                            sid = sid,
                            jobId = cleanJobId,
                            initialLastEventId = lastEventId,
                            client = client,
                            work = work,
                            agentUi = agentUi,
                            repo = repo,
                            initialObservedStep = priorObservedStep,
                            onObservedTool = { name -> agent.npuImpact.noteToolCall(name) },
                        )
                    applyVpsTerminalOutcome(sid, terminal, work, usageMark)
                    onVpsTerminalForQueue(sid, terminal, repo)
                    if (terminal != null) {
                        val finalSnap = synchronized(work) { work.toList() }
                        saveSession(sid, finalSnap, now = true, target = target)
                        sessionStore.save(sid, finalSnap, repo, agent.sessionCost(finalSnap), target.branch, target.projectId)
                        sessionStore.clearVpsJob(sid)
                        val updatedList = sessionStore.list()
                        viewModelScope.launch(Dispatchers.Main.immediate) {
                            sessions = updatedList
                            if (sid == currentSessionId) sync(finalSnap)
                        }
                        notifyVpsOutcome(terminal, reqTitle, repo)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    val errNotice =
                        ChatMessage.Notice(
                            "VPS Persistent yeniden bağlanma hatası ($cleanJobId): ${e.message ?: e::class.java.simpleName}",
                            isError = true,
                        )
                    work += errNotice
                    val snap = synchronized(work) { work.toList() }
                    saveSession(sid, snap, now = true, target = target)
                    viewModelScope.launch(Dispatchers.Main.immediate) {
                        if (sid == currentSessionId) {
                            sync(snap)
                            runError = e.message?.take(300)
                        }
                    }
                } finally {
                    vpsJobStreams.remove(sid)
                    vpsRunTargets.remove(sid)
                    viewModelScope.launch(Dispatchers.Main.immediate) {
                        if (sid == currentSessionId) {
                            activeVpsJobId = null
                            activeVpsJobPaused = false
                            liveToolName = null
                            status = null
                            streamingText = null
                            running = false
                        }
                    }
                }
            }
        vpsJobStreams[sid] = launched
        lastVpsJobStreams[sid] = launched
        return launched
    }

    internal fun extractVpsEventStep(evt: PersistentVpsRunnerClient.JobEvent): Int? {
        val j = evt.json
        if (j != null) {
            for (key in listOf("step", "stepNumber", "stepCount", "turn", "round")) {
                val n = j.optInt(key, -1)
                if (n > 0) return n
            }
        }
        val msgMatch = VPS_STEP_REGEX.find(evt.message)
        return msgMatch
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
    }

    internal fun maxObservedStepInMessages(msgs: List<ChatMessage>): Int {
        var best = 0
        for (msg in msgs) {
            val text = (msg as? ChatMessage.Notice)?.text ?: continue
            for (m in VPS_STEP_REGEX.findAll(text)) {
                val n = m.groupValues.getOrNull(1)?.toIntOrNull() ?: continue
                if (n > best) best = n
            }
        }
        return best
    }

    private fun upsertVpsUsageRecord(
        work: MutableList<ChatMessage>,
        existingIndex: Int,
        snap: PersistentVpsRunnerClient.TelemetrySnapshot,
        fallbackModel: String,
    ): Int {
        val record =
            ChatMessage.UsageRecord(
                model = snap.model.ifBlank { fallbackModel },
                role = "vps",
                usage =
                    com.suarez.coder.llm.Usage(
                        input = snap.inputTokens,
                        output = snap.outputTokens,
                        cached = snap.cachedTokens,
                    ),
                actualUsd = if (snap.hasEstimatedUsd) snap.estimatedUsd else null,
                label = "VPS Persistent",
            )
        return synchronized(work) {
            if (existingIndex in work.indices && (work[existingIndex] as? ChatMessage.UsageRecord)?.role == "vps") {
                work[existingIndex] = record
                existingIndex
            } else {
                work += record
                work.lastIndex
            }
        }
    }

    private suspend fun streamVpsJobEvents(
        sid: String,
        jobId: String,
        initialLastEventId: String?,
        client: PersistentVpsRunnerClient,
        work: MutableList<ChatMessage>,
        agentUi: AgentUi,
        repo: String,
        initialObservedStep: Int = 0,
        onObservedTool: ((String) -> Unit)? = null,
    ): PersistentVpsRunnerClient.JobEvent? {
        val streamBuf = StringBuilder()
        lastVisualProof = null
        var currentStatus = ""
        var activeUsageIndex = -1
        var observedStepCount =
            maxOf(
                initialObservedStep,
                if (sid == currentSessionId) liveStepCount.coerceAtLeast(0) else 0,
            )
        var lastToolLabel: String? = null
        return client.streamEvents(
            jobId = jobId,
            initialLastEventId = initialLastEventId,
            onEvent = { evt ->
                // The stream is read on IO; everything below touches Compose state and the shared work list, which
                // must only change on the main thread (concurrent modification, lost or doubled messages).
                withContext(Dispatchers.Main.immediate) mainCtx@{
                    val toolLabel = evt.json?.optString("tool")?.takeIf { it.isNotBlank() }
                    toolLabel?.let {
                        lastToolLabel = it
                        onObservedTool?.invoke(it)
                    }
                    if (!evt.id.isNullOrBlank()) {
                        withContext(Dispatchers.IO) { sessionStore.updateVpsJob(sid, jobId, evt.id, repo) }
                    }
                    val kind = evt.type.lowercase()
                    val text = evt.message
                    val incomingStep = extractVpsEventStep(evt)
                    val now = clockMs()
                    when (kind) {
                        "status", "progress", "phase", "step" -> {
                            if (incomingStep != null || kind == "step" || kind == "progress") {
                                observedStepCount =
                                    maxOf(
                                        observedStepCount,
                                        incomingStep ?: (observedStepCount + 1).coerceAtLeast(1),
                                    )
                                agentUi.step(observedStepCount, toolLabel ?: lastToolLabel)
                            }
                            // LLM keepalive: refresh the live clock without a chat row or a status rewrite.
                            if (evt.json?.optBoolean("keepalive") == true) {
                                agentUi.meaningfulProgress(now)
                                return@mainCtx
                            }
                            val clean = text.take(80)
                            if (clean.isNotBlank() && clean != currentStatus) {
                                currentStatus = clean
                                agentUi.status(clean)
                            }
                            agentUi.meaningfulProgress(now)
                        }

                        "tool" -> {
                            observedStepCount =
                                maxOf(
                                    observedStepCount,
                                    incomingStep ?: (observedStepCount + 1).coerceAtLeast(1),
                                )
                            val activeLabel = toolLabel ?: text.take(60).takeIf { it.isNotBlank() } ?: lastToolLabel
                            if (!activeLabel.isNullOrBlank()) lastToolLabel = activeLabel
                            agentUi.step(observedStepCount, activeLabel)
                            val clean = text.take(80)
                            if (clean.isNotBlank() && clean != currentStatus) {
                                currentStatus = clean
                                agentUi.status(clean)
                            }
                            agentUi.meaningfulProgress(now)
                            if (!evt.isTerminal && text.isNotBlank()) {
                                work += ChatMessage.Notice(text)
                                agentUi.update()
                            }
                        }

                        "paused" -> {
                            viewModelScope.launch(Dispatchers.Main.immediate) {
                                if (sid == currentSessionId) activeVpsJobPaused = true
                            }
                            work += ChatMessage.Notice(text.ifBlank { "VPS görevi duraklatıldı." })
                            agentUi.update()
                        }

                        "resumed" -> {
                            viewModelScope.launch(Dispatchers.Main.immediate) {
                                if (sid == currentSessionId) activeVpsJobPaused = false
                            }
                            agentUi.meaningfulProgress(now)
                            work += ChatMessage.Notice(text.ifBlank { "VPS görevi sürdürüldü." })
                            agentUi.update()
                        }

                        "delta", "token", "stream" -> {
                            streamBuf.append(evt.data)
                            agentUi.streamText(streamBuf.toString())
                            agentUi.meaningfulProgress(now)
                        }

                        "assistant", "message" -> {
                            streamBuf.setLength(0)
                            agentUi.streamText(null)
                            agentUi.meaningfulProgress(now)
                            if (text.isNotBlank()) {
                                work += ChatMessage.Assistant(text)
                                agentUi.update()
                            }
                        }

                        "notice", "warning" -> {
                            if (incomingStep != null) {
                                observedStepCount = maxOf(observedStepCount, incomingStep)
                                agentUi.step(observedStepCount, toolLabel ?: lastToolLabel)
                            }
                            agentUi.meaningfulProgress(now)
                            if (text.isNotBlank()) {
                                work += ChatMessage.Notice(text)
                                agentUi.update()
                            }
                        }

                        "benchmark_summary" -> {
                            // Yapılandırılmış koşu karnesi: yerel deftere yazılır, Kokpit A/B bunu okur.
                            recordBenchmarkSummary(evt.json)
                            agentUi.meaningfulProgress(now)
                        }

                        "free_tier", "free_tier_rotate" -> {
                            // Canlı Free Tier havuz durumu (Kokpit kartı). Anahtar alanı asla okunmaz/saklanmaz.
                            applyFreeTierEvent(kind, evt.json)
                            agentUi.meaningfulProgress(now)
                        }

                        "swarm_plan", "swarm_subtask", "swarm_subtask_done", "swarm_merge", "swarm_integrated", "swarm_fallback" -> {
                            // Canlı Swarm DAG durumu (Kokpit kartı). Yalnızca id/branch/status/özet okunur.
                            evt.json?.let {
                                applySwarmEvent(kind, it)
                                applyVpsWheelEvent(kind, it)
                            }
                            agentUi.meaningfulProgress(now)
                            if (text.isNotBlank()) {
                                work += ChatMessage.Notice(text)
                                agentUi.update()
                            }
                        }

                        "prefix", "cache", "failure_chord" -> {
                            // Canlı VPS çark telemetrisi (NPU Wheel v2 kartı). Ham gövde saklanmaz.
                            evt.json?.let { applyVpsWheelEvent(kind, it) }
                            agentUi.meaningfulProgress(now)
                            if (text.isNotBlank()) {
                                work += ChatMessage.Notice(text)
                                agentUi.update()
                            }
                        }

                        "visual_proof" -> {
                            PersistentVpsRunnerClient.parseVisualProof(evt.json)?.let { lastVisualProof = it }
                            agentUi.meaningfulProgress(now)
                        }

                        "mutation_kill_score" -> {
                            // Canlı Mutation Kill Score durumu (Kokpit kartı). Yalnızca sayılar + survived konumları okunur.
                            evt.json?.let { applyMutationEvent(kind, it) }
                            agentUi.meaningfulProgress(now)
                            if (text.isNotBlank()) {
                                work += ChatMessage.Notice(text)
                                agentUi.update()
                            }
                        }

                        "auto_merge", "release_published" -> {
                            notePrFromEvent(evt.json, sid, repo)
                            evt.mergeRelease?.let { snap ->
                                val parts =
                                    buildList {
                                        if (snap.merged) add("merge edildi · PR #${snap.prNumber} · ${snap.mergeSha.take(12)}")
                                        if (snap.releaseUrl.isNotBlank()) add("release · ${snap.releaseTag} · ${snap.releaseUrl}")
                                    }
                                if (parts.isNotEmpty()) {
                                    lastMergeReleaseNotice = parts.joinToString(" · ")
                                    work += ChatMessage.Notice("Otomatik merge/release: $lastMergeReleaseNotice")
                                    agentUi.update()
                                }
                            }
                            agentUi.meaningfulProgress(now)
                        }

                        "telemetry", "usage" -> {
                            val snap = evt.telemetry ?: return@mainCtx
                            if (snap.hasUsage) {
                                val fallbackModel = activeSingleModelOverride()?.model ?: settings.modelFor(settings.provider)
                                activeUsageIndex = upsertVpsUsageRecord(work, activeUsageIndex, snap, fallbackModel)
                                withContext(Dispatchers.Main.immediate) {
                                    agentUi.update()
                                }
                            }
                            if (evt.isTerminal) recordVpsWheelCacheOnCompletion()
                        }

                        "done", "completed", "failed", "error", "cancelled", "canceled", "hard_stop", "stalled", "watchdog_stagnation" -> {
                            if (evt.isTerminal) recordVpsWheelCacheOnCompletion()
                            if (!evt.isTerminal) {
                                if (text.isNotBlank()) {
                                    work += ChatMessage.Notice(text)
                                    agentUi.update()
                                }
                            }
                        }

                        else -> {
                            if (!evt.isTerminal) {
                                if (incomingStep != null) {
                                    observedStepCount = maxOf(observedStepCount, incomingStep)
                                    agentUi.step(observedStepCount, toolLabel ?: lastToolLabel)
                                }
                                val clean = text.take(80)
                                if (clean.isNotBlank() && clean != currentStatus) {
                                    currentStatus = clean
                                    agentUi.status(clean)
                                }
                                agentUi.meaningfulProgress(now)
                                if (text.isNotBlank()) {
                                    work += ChatMessage.Notice(text)
                                    agentUi.update()
                                }
                            }
                        }
                    }
                }
            },
            onReconnect = { attempt, lastId, _ ->
                agentUi.status("VPS yeniden bağlanılıyor (#$attempt · ${lastId ?: "-"})")
            },
            onReconnected = { _ ->
                currentStatus = ""
                agentUi.step(observedStepCount.coerceAtLeast(1), lastToolLabel)
                agentUi.status("VPS'e yeniden bağlandı · çalışıyor")
                agentUi.meaningfulProgress(clockMs())
            },
        )
    }

    /** Explicit merge via VPS `/v2/pulls/merge`; token never surfaces in messages. */
    fun mergePrNow(prNumber: Int) {
        val repo = activeSessionTarget.repo.trim()
        val n = if (prNumber > 0) prNumber else lastKnownPrNumber
        if (repo.isBlank() || n <= 0 || settings.githubToken.isBlank()) {
            val err = "Merge için repo, PR numarası ve GitHub token gerekli."
            lastMergeReleaseNotice = err
            messages += ChatMessage.Notice(err, isError = true)
            save(now = true)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val result =
                runCatching {
                    buildPersistentRunnerClient(settings.sandboxUrl).mergePullRequest(
                        repo = repo,
                        prNumber = n,
                        commitTitle = "",
                        githubToken = settings.githubToken,
                    )
                }.getOrElse { e ->
                    PersistentVpsRunnerClient.MergePullRequestResult(
                        ok = false,
                        merged = false,
                        prNumber = n,
                        code = 0,
                        message = PersistentVpsRunnerClient.redactSecret(e.message.orEmpty(), settings.githubToken),
                    )
                }
            val text =
                if (result.merged) {
                    "PR #$n merge edildi · ${result.mergeSha.take(12)}"
                } else {
                    "PR #$n merge edilemedi: ${result.message}"
                }
            viewModelScope.launch(Dispatchers.Main.immediate) {
                lastMergeReleaseNotice = text
                if (result.merged) lastKnownPrNumber = n
                messages += ChatMessage.Notice(text, isError = !result.merged)
                save(now = true)
            }
        }
    }

    /** Explicit release via VPS `/v2/releases/publish`; only after a verified merge. */
    fun publishReleaseNow(tag: String = "", targetBranch: String = "main") {
        val repo = activeSessionTarget.repo.trim()
        val cleanTag = tag.trim()
        if (repo.isBlank() || settings.githubToken.isBlank()) {
            val err = "Release için repo ve GitHub token gerekli."
            lastMergeReleaseNotice = err
            messages += ChatMessage.Notice(err, isError = true)
            save(now = true)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val result =
                runCatching {
                    buildPersistentRunnerClient(settings.sandboxUrl).publishRelease(
                        repo = repo,
                        targetBranch = targetBranch.ifBlank { "main" },
                        tagName = cleanTag,
                        name = cleanTag,
                        body = "",
                        githubToken = settings.githubToken,
                    )
                }.getOrElse { e ->
                    PersistentVpsRunnerClient.PublishReleaseResult(
                        ok = false,
                        published = false,
                        code = 0,
                        message = PersistentVpsRunnerClient.redactSecret(e.message.orEmpty(), settings.githubToken),
                    )
                }
            val text =
                if (result.published) {
                    "Release yayınlandı · ${result.releaseTag} · ${result.releaseUrl}"
                } else {
                    "Release yayınlanamadı: ${result.message}"
                }
            viewModelScope.launch(Dispatchers.Main.immediate) {
                lastMergeReleaseNotice = text
                messages += ChatMessage.Notice(text, isError = !result.published)
                save(now = true)
            }
        }
    }

    /**
     * After a terminal VPS event: verify merge (explicit merge when auto-merge is on and
     * the runner did not already merge), then advance the queue or publish the queue-end
     * release exactly once. Runs on IO; launching the next prompt hops back to Main.
     */
    internal fun onVpsTerminalForQueue(
        sid: String,
        terminal: PersistentVpsRunnerClient.JobEvent?,
        repo: String,
    ) {
        if (sid != currentSessionId) return
        notePrFromEvent(terminal?.json, sid, repo)
        // Every finished real task feeds the measured evolution (scenario pool + regression watch of the champion).
        run {
            val ok = terminal != null && !terminal.isFailed && !terminal.isCancelled && !terminal.isStalled
            val pr = terminal?.telemetry?.prNumber?.takeIf { it > 0 } ?: prBySession[sid]?.second ?: 0
            val prompt = vpsJobPrompts.remove(sid).orEmpty()
            viewModelScope.launch(Dispatchers.IO) {
                runCatching {
                    logEvolution.onRealTaskFinished(agent.tools.github, repo, prompt, pr, ok, "$sid-${System.currentTimeMillis()}")
                }.getOrNull()?.let { note ->
                    runCatching { Agent.applyEvolvedConfig(getApplication<Application>().filesDir) }
                    withContext(Dispatchers.Main) { messages += ChatMessage.Notice(note) }
                }
            }
        }
        val snap = terminal?.telemetry
        val alreadyMerged = snap?.merged == true || terminal?.json?.optBoolean("merged", false) == true
        val failed = terminal == null || terminal.isFailed || terminal.isCancelled || terminal.isStalled
        viewModelScope.launch(Dispatchers.IO) {
            var mergedVerified = alreadyMerged
            if (!failed && settings.autoMergeOnGreenCi && !mergedVerified) {
                // Only this job's own PR in this repo (never a number left over from another session).
                val n = snap?.prNumber?.takeIf { it > 0 } ?: prBySession[sid]?.takeIf { it.first.equals(repo, true) }?.second ?: 0
                if (n > 0 && repo.isNotBlank() && settings.githubToken.isNotBlank()) {
                    mergedVerified =
                        runCatching {
                            buildPersistentRunnerClient(settings.sandboxUrl)
                                .mergePullRequest(repo, n, "", settings.githubToken)
                                .merged
                        }.getOrDefault(false)
                }
            }
            val next = advanceChatQueueAfterTerminal(terminal, mergedVerified)
            val releaseDue = !failed && shouldPublishReleaseOnQueueEnd(mergedVerified)
            viewModelScope.launch(Dispatchers.Main.immediate) {
                if (releaseDue) publishReleaseNow(snap?.releaseTag.orEmpty())
                if (next != null) doSend(next)
            }
        }
    }

    private fun applyVpsTerminalOutcome(
        sid: String,
        terminal: PersistentVpsRunnerClient.JobEvent?,
        work: MutableList<ChatMessage>,
        usageMark: Int = 0,
    ) {
        if (terminal == null) return
        val snap =
            terminal.telemetry?.let { base ->
                if (base.visualProof == null && lastVisualProof != null) base.copy(visualProof = lastVisualProof) else base
            } ?: lastVisualProof?.let { PersistentVpsRunnerClient.TelemetrySnapshot(visualProof = it) }
        if (snap != null && snap.hasUsage) {
            val existingIdx =
                synchronized(work) {
                    (usageMark.coerceAtLeast(0) until work.size).lastOrNull { idx ->
                        (work[idx] as? ChatMessage.UsageRecord)?.role == "vps"
                    } ?: -1
                }
            val fallbackModel = activeSingleModelOverride()?.model ?: settings.modelFor(settings.provider)
            upsertVpsUsageRecord(work, existingIdx, snap, fallbackModel)
        }
        val msgText = terminal.message
        val footer = snap?.let { PersistentVpsRunnerClient.formatTelemetryFooter(it) }?.takeIf { it.isNotBlank() }
        when {
            terminal.isStalled -> {
                val base = "Watchdog Seviye 3 (VPS durduruldu): $msgText"
                val text = if (footer != null && !base.contains(footer)) "$base\n$footer" else base
                work += ChatMessage.Notice(text, isError = true, code = com.suarez.coder.llm.NoticeCode.WATCHDOG_L3)
            }

            terminal.isFailed -> {
                val prefix = if (msgText.contains("HARD_STOP", ignoreCase = true)) "" else "HARD_STOP: "
                val base = "$prefix$msgText"
                val text = if (footer != null && !base.contains(footer)) "$base\n$footer" else base
                work += ChatMessage.Notice(text, isError = true, code = com.suarez.coder.llm.NoticeCode.HARD_STOP)
            }

            terminal.isCancelled -> {
                work += ChatMessage.Notice(msgText.ifBlank { "VPS görevi iptal edildi." })
            }

            else -> {
                val answer = msgText.ifBlank { "VPS Persistent görevi tamamlandı." }
                val alreadyAdded = (work.lastOrNull() as? ChatMessage.Assistant)?.text == answer
                if (!alreadyAdded) {
                    val report = snap?.let { deliveryReportFromSnapshot(it) }
                    val model = snap?.model?.ifBlank { null }
                    work +=
                        ChatMessage.Assistant(
                            text = answer,
                            model = model.orEmpty(),
                            deliveryReport = report,
                        )
                }
                // completed/done terminal akışı: bayat runError'u temizle; gerçek hata akışı bozulmaz.
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    if (sid == currentSessionId) runError = null
                }
            }
        }
    }

    /** VPS telemetri anlık görüntüsünden kart raporunu kurar; alan yoksa null döner. */
    internal fun deliveryReportFromSnapshot(snap: PersistentVpsRunnerClient.TelemetrySnapshot): VpsDeliveryReport? {
        if (snap.whatWasDone.isBlank() && snap.modelBreakdown.isEmpty() && snap.effectiveElapsedMs <= 0L &&
            snap.visualProof == null
        ) {
            return null
        }
        return VpsDeliveryReport(
            whatWasDone = snap.whatWasDone,
            modelBreakdown =
                snap.modelBreakdown.map { e ->
                    VpsModelUsageLine(
                        role = e.role,
                        model = e.model,
                        calls = e.calls,
                        inputTokens = e.inputTokens,
                        cachedTokens = e.cachedTokens,
                        outputTokens = e.outputTokens,
                        cachePct = e.cachePct,
                        estimatedUsd = e.estimatedUsd,
                    )
                },
            elapsedMs = snap.effectiveElapsedMs,
            visualProof =
                snap.visualProof?.let {
                    VpsVisualProofSummary(
                        artifactCount = it.artifactCount,
                        passed = it.passed,
                        pixelDiffPct = it.pixelDiffPct,
                        dimensionMismatch = it.dimensionMismatch,
                    )
                },
        )
    }

    private fun notifyVpsOutcome(
        terminal: PersistentVpsRunnerClient.JobEvent,
        reqTitle: String,
        repo: String,
    ) {
        val outcome =
            when {
                terminal.isStalled -> TaskNotificationOutcome.WATCHDOG_STAGNATION
                terminal.isFailed -> TaskNotificationOutcome.HARD_STOP
                terminal.isCancelled -> return
                else -> TaskNotificationOutcome.COMPLETED
            }
        CoderMissionNotification.notifyTaskOutcome(
            getApplication(),
            outcome,
            reqTitle.ifBlank { repo },
            terminal.message,
        )
    }

    fun controlActiveVpsJob(action: PersistentVpsRunnerClient.JobControlAction) {
        val sid = currentSessionId
        val targetJobId = activeVpsJobId ?: sessionStore.getMeta(sid)?.vpsJobId ?: return
        val targetUrl = settings.sandboxUrl
        if (targetUrl.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val client = buildPersistentRunnerClient(targetUrl)
            val res = runCatching { client.control(targetJobId, action) }.getOrNull()
            if (action == PersistentVpsRunnerClient.JobControlAction.CANCEL) {
                sessionStore.clearVpsJob(sid)
                vpsJobStreams.remove(sid)?.cancel()
            }
            viewModelScope.launch(Dispatchers.Main.immediate) {
                when (action) {
                    PersistentVpsRunnerClient.JobControlAction.PAUSE -> {
                        if (res?.ok == true) activeVpsJobPaused = true
                    }

                    PersistentVpsRunnerClient.JobControlAction.RESUME -> {
                        if (res?.ok == true) activeVpsJobPaused = false
                    }

                    PersistentVpsRunnerClient.JobControlAction.CANCEL -> {
                        if (sid == currentSessionId) {
                            activeVpsJobId = null
                            activeVpsJobPaused = false
                            running = false
                            status = null
                        }
                    }
                }
            }
        }
    }

    internal fun hasActiveRunForTest(sid: String = currentSessionId): Boolean =
        runs[sid]?.job?.isActive == true || vpsJobStreams[sid]?.isActive == true

    internal fun releaseSessionLock(
        sid: String,
        agentToReset: Agent? = null,
        watchdogReason: String? = null,
        cancelActiveJob: Boolean = false,
    ) {
        agentToReset?.activeWatchdog = null
        if (sid == currentSessionId) agent.activeWatchdog = null
        val removedRun = runs.remove(sid)
        if (cancelActiveJob) {
            removedRun?.job?.cancel()
            vpsJobStreams.remove(sid)?.cancel()
        } else {
            val vpsJob = vpsJobStreams[sid]
            if (vpsJob != null && !vpsJob.isActive) vpsJobStreams.remove(sid, vpsJob)
        }
        if (sid == currentSessionId) {
            pending?.answer?.let { if (!it.isCompleted) it.complete(false) }
            pending = null
            status = null
            streamingText = null
            runStartedAtMs = 0L
            lastMeaningfulProgressMs = 0L
            liveStepCount = 0
            liveToolName = null
            activeVpsJobId = null
            activeVpsJobPaused = false
            pauseRequested = false
            running = false
            activePlan?.takeIf { it.state == PlanState.RUNNING }?.let { plan ->
                val paused =
                    plan.copy(
                        state = PlanState.PAUSED,
                        note = watchdogReason?.take(260) ?: plan.note,
                    )
                activePlan = paused
                runCatching { planStore.save(sid, paused) }
            }
        }
    }

    internal fun launchRunForTest(block: suspend (MutableList<ChatMessage>, AgentUi) -> Unit): Job? =
        launchRun { _, work, agentUi -> block(work, agentUi) }

    private fun launchRun(block: suspend (ChatSessionTarget, MutableList<ChatMessage>, AgentUi) -> Unit): Job? {
        if (runs.size >= maxRuns) {
            messages +=
                ChatMessage.Notice(
                    "Aynı anda en fazla $maxRuns görev çalışabilir; arka plandakilerden biri bitince tekrar gönder.",
                    isError = true,
                )
            save()
            return null
        }
        running = true
        runError = null
        canRate = false
        lastRating = 0
        val sid = currentSessionId
        val a = agent
        val target = targetForSession(sid).copy()
        configureAgentTarget(a, target)
        runCatching {
            val ab =
                com.suarez.coder.evolution
                    .StrategyAbOptimizer(java.io.File(evoStore.dir, "ab.json"), settings.architectModel)
            if (settings.abEnabled) {
                ab.ensureActive()
                a.implementerTactic = ab.pin(sid).hint
            } else {
                a.implementerTactic = null
            }
        }
        val run = Run(sid, a, messages.toMutableList(), target)
        runs[sid] = run
        val baseRepo = a.tools.normalizeRepo(target.repo)
        if (baseRepo.isNotBlank() && settings.githubToken.isNotBlank()) {
            viewModelScope.launch(Dispatchers.IO) {
                val branch = target.branch.ifBlank { null }
                runCatching { a.tools.github.headSha(baseRepo, branch) }.getOrNull()?.let { run.base = it to (branch ?: "") }
            }
        }
        val runT0 = clockMs()
        runStartedAtMs = runT0
        lastMeaningfulProgressMs = runT0
        liveStepCount = 1
        liveToolName = null
        val launched =
            viewModelScope.launch {
                val work = run.work
                val runStart = work.size
                val reqTitle =
                    (work.lastOrNull { it is ChatMessage.User && !it.isHarnessInternal } as? ChatMessage.User)
                        ?.text
                        ?.lineSequence()
                        ?.firstOrNull()
                        .orEmpty()
                        .take(60)
                var notifyOutcome: TaskNotificationOutcome? = null
                var notifyDetail = ""
                val agentUi =
                    object : AgentUi {
                        override fun update() {
                            if (sid ==
                                currentSessionId
                            ) {
                                sync(work)
                                save(target = target)
                            } else {
                                saveSession(sid, work, target = target)
                            }
                        }

                        override fun status(text: String?) {
                            if (sid == currentSessionId) ui.status(text)
                        }

                        override fun streamText(text: String?) {
                            viewModelScope.launch(Dispatchers.Main.immediate) {
                                if (sid == currentSessionId) streamingText = text
                            }
                        }

                        override fun step(
                            stepNumber: Int,
                            toolName: String?,
                        ) {
                            viewModelScope.launch(Dispatchers.Main.immediate) {
                                if (sid == currentSessionId) {
                                    liveStepCount = maxOf(liveStepCount, stepNumber)
                                    if (!toolName.isNullOrBlank()) liveToolName = toolName
                                }
                            }
                        }

                        override fun meaningfulProgress(atMs: Long) {
                            viewModelScope.launch(Dispatchers.Main.immediate) {
                                if (sid == currentSessionId) lastMeaningfulProgressMs = maxOf(lastMeaningfulProgressMs, atMs)
                            }
                        }

                        override suspend fun confirm(
                            title: String,
                            body: String,
                            okText: String,
                            cancelText: String,
                        ) = ui.confirm(if (sid == currentSessionId) title else "[Arka plan] $title", body, okText, cancelText)

                        override suspend fun confirmKind(
                            kind: com.suarez.coder.agent.ConfirmKind,
                            title: String,
                            body: String,
                            okText: String,
                            cancelText: String,
                        ) = ui.confirmKind(kind, if (sid == currentSessionId) title else "[Arka plan] $title", body, okText, cancelText)
                    }
                try {
                    block(target, work, agentUi)
                    val watchdogNotice =
                        work
                            .drop(runStart)
                            .filterIsInstance<ChatMessage.Notice>()
                            .lastOrNull { com.suarez.coder.llm.NoticeCode.of(it) == com.suarez.coder.llm.NoticeCode.WATCHDOG_L3 }
                    val watchdogPlan = activePlan?.note?.takeIf { it.contains("Watchdog Durdurdu", ignoreCase = true) }
                    val hardStoppedNotice =
                        work
                            .drop(runStart)
                            .filterIsInstance<ChatMessage.Notice>()
                            .lastOrNull { com.suarez.coder.llm.NoticeCode.of(it) == com.suarez.coder.llm.NoticeCode.HARD_STOP }
                    val hardStoppedPlan = activePlan?.note?.takeIf { it.contains("HARD_STOP", ignoreCase = true) }
                    if (watchdogNotice != null || watchdogPlan != null) {
                        notifyOutcome = TaskNotificationOutcome.WATCHDOG_STAGNATION
                        notifyDetail = watchdogPlan ?: watchdogNotice?.text.orEmpty()
                        if (sid == currentSessionId && runError == null) runError = notifyDetail.take(300)
                    } else if (hardStoppedNotice != null || hardStoppedPlan != null) {
                        notifyOutcome = TaskNotificationOutcome.HARD_STOP
                        notifyDetail = hardStoppedPlan
                            ?: "${hardStoppedNotice?.text.orEmpty()}\n${hardStoppedNotice?.detail.orEmpty()}".trim()
                        if (sid == currentSessionId && runError == null) runError = notifyDetail.take(300)
                    } else {
                        // Başarılı tamamlanma: önceki çalışmadan kalan bayat hata kartı ekranda kalmasın.
                        if (sid == currentSessionId) runError = null
                        val elapsedTr = DurationFormatter.formatDurationTr((System.currentTimeMillis() - runT0).coerceAtLeast(0L))
                        val answer =
                            (
                                work
                                    .drop(
                                        runStart,
                                    ).lastOrNull { it is ChatMessage.Assistant && it.text.isNotBlank() } as? ChatMessage.Assistant
                            )?.text
                                .orEmpty()
                                .take(280)
                        notifyOutcome = TaskNotificationOutcome.COMPLETED
                        notifyDetail = if (answer.isBlank()) "Süre: $elapsedTr" else "Süre: $elapsedTr\n$answer"
                    }
                } catch (e: WatchdogStagnationException) {
                    if (work.drop(runStart).none { it is ChatMessage.Notice && com.suarez.coder.llm.NoticeCode.of(it) == com.suarez.coder.llm.NoticeCode.WATCHDOG_L3 }) {
                        work +=
                            ChatMessage.Notice(
                                "🛑 Watchdog Seviye 3 (6 dk ilerlemesiz kesin durdurma)\n${e.summary3Lines}",
                                isError = true,
                                code = com.suarez.coder.llm.NoticeCode.WATCHDOG_L3,
                            )
                    }
                    if (sid == currentSessionId) runError = e.summary3Lines.take(300)
                    // Watchdog durdurması sonrası sohbet kilidini ve aktif job referanslarını hemen temizle.
                    releaseSessionLock(sid, a, watchdogReason = e.summary3Lines, cancelActiveJob = true)
                    notifyOutcome = TaskNotificationOutcome.WATCHDOG_STAGNATION
                    notifyDetail = e.summary3Lines
                } catch (e: CancellationException) {
                    work += ChatMessage.Notice("Durduruldu.", code = com.suarez.coder.llm.NoticeCode.STOPPED)
                } catch (e: StopException) {
                    val msg = e.message ?: "Durduruldu."
                    work += ChatMessage.Notice(
                        msg,
                        code = e.code ?: if (msg.contains("HARD_STOP", ignoreCase = true)) com.suarez.coder.llm.NoticeCode.HARD_STOP else com.suarez.coder.llm.NoticeCode.STOPPED,
                    )
                    if (msg.contains("HARD_STOP", ignoreCase = true)) {
                        notifyOutcome = TaskNotificationOutcome.HARD_STOP
                        notifyDetail = msg
                    }
                } catch (e: Exception) {
                    val msg = e.message ?: e.toString()
                    work += ChatMessage.Notice("Hata: $msg", isError = true, code = if (msg.contains("HARD_STOP", ignoreCase = true)) com.suarez.coder.llm.NoticeCode.HARD_STOP else com.suarez.coder.llm.NoticeCode.ERROR)
                    // Sessiz yutma yok: görünür hata kartı + "Sıkıştır & Tekrar Dene" butonu.
                    if (sid == currentSessionId) runError = msg.take(300)
                    if (msg.contains("HARD_STOP", ignoreCase = true)) {
                        notifyOutcome = TaskNotificationOutcome.HARD_STOP
                        notifyDetail = msg
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    val msg = t.message ?: t.toString()
                    work += ChatMessage.Notice("Hata: $msg", isError = true, code = if (msg.contains("HARD_STOP", ignoreCase = true)) com.suarez.coder.llm.NoticeCode.HARD_STOP else com.suarez.coder.llm.NoticeCode.ERROR)
                    if (sid == currentSessionId) runError = msg.take(300)
                    if (msg.contains("HARD_STOP", ignoreCase = true)) {
                        notifyOutcome = TaskNotificationOutcome.HARD_STOP
                        notifyDetail = msg
                    }
                } finally {
                    val stagnationNote = if (notifyOutcome == TaskNotificationOutcome.WATCHDOG_STAGNATION) notifyDetail else null
                    releaseSessionLock(sid, a, watchdogReason = stagnationNote, cancelActiveJob = false)
                    runCatching {
                        (
                            work.drop(runStart).firstOrNull { it is ChatMessage.User } as? ChatMessage.User
                                ?: work.take(runStart).lastOrNull { it is ChatMessage.User } as? ChatMessage.User
                        )?.let { u ->
                            a.onSpan?.invoke(
                                com.suarez.coder.agent.Span(
                                    com.suarez.coder.agent.Span.RUN,
                                    u.text
                                        .lineSequence()
                                        .first()
                                        .take(60),
                                    runT0,
                                    System.currentTimeMillis(),
                                ),
                            )
                        }
                    }
                    if (sid == currentSessionId) {
                        runCatching { sync(work) }
                        runCatching { save(now = true, target = target) }
                        runCatching {
                            com.suarez.coder.notifications.CoderMissionService
                                .stop(getApplication())
                        }
                    } else {
                        runCatching { saveSession(sid, work, now = true, target = target) }
                        runCatching { notifyBackgroundDone(work) }
                    }
                    notifyOutcome?.let { outKind ->
                        runCatching { CoderMissionNotification.notifyTaskOutcome(getApplication(), outKind, reqTitle, notifyDetail) }
                    }
                    runCatching { refreshBackground() }
                    runCatching { recordTrace(work, runStart, sid, a, run.base, target) }
                    if (sid == currentSessionId && activeSessionTarget != target) configureAgentTarget(a, activeSessionTarget)
                }
            }
        run.job = launched
        return launched
    }

    private fun notifyBackgroundDone(work: List<ChatMessage>) {
        val ctx = getApplication<Application>()
        val request = (work.lastOrNull { it is ChatMessage.User } as? ChatMessage.User)?.text.orEmpty()
        val answer =
            (work.lastOrNull { it is ChatMessage.Assistant && it.text.isNotBlank() } as? ChatMessage.Assistant)?.text
                ?: (work.lastOrNull { it is ChatMessage.Notice } as? ChatMessage.Notice)?.text ?: ""
        com.suarez.coder.ci.TaskNotifier.done(
            ctx,
            "Arka plan görevi bitti",
            com.suarez.coder.docs.DocumentReader
                .collapse(request)
                .take(80),
            answer.take(400),
        )
    }

    /** Puts the input box text through a cheap model that turns it into a precise request (shown for editing, not sent). */
    var enhancing by mutableStateOf(false)
        private set

    fun enhancePrompt(
        text: String,
        onResult: (String) -> Unit,
    ) {
        if (text.isBlank() || enhancing) return
        enhancing = true
        viewModelScope.launch {
            val a = agent
            val tmp = ArrayList<ChatMessage>()
            val system =
                "Rewrite the user's request to a coding agent as a precise task, in the user's language, as plain text (no " +
                    "markdown headings). Keep their intent and every detail they gave; do not invent features. " +
                    "Structure: one goal sentence; " +
                    "then short lines for: where (files/screens, only if known or obvious), behavior, acceptance criteria, out of scope. " +
                    "Keep @mentions and /commands unchanged. At most 12 lines. Output only the rewritten request."
            val recent =
                messages
                    .takeLast(6)
                    .joinToString("\n") { m ->
                        when (m) {
                            is ChatMessage.User -> {
                                "User: " + m.text.take(300)
                            }

                            is ChatMessage.Assistant -> {
                                "Assistant: " +
                                    m.text.take(300)
                            }

                            else -> {
                                ""
                            }
                        }
                    }.trim()
            val r =
                runCatching {
                    a.callModel(
                        tmp,
                        listOf(ChatMessage.User(text.take(4_000) + (if (recent.isNotBlank()) "\n\nRecent chat:\n$recent" else ""))),
                        a.routerRef() ?: a.editorRef(),
                        "agent",
                        system,
                        emptyList(),
                        ui,
                        useCache = false,
                        maxOut = 2_048,
                        thinking = "low",
                    )
                }
            enhancing = false
            r
                .onSuccess { reply ->
                    messages += tmp.filterIsInstance<ChatMessage.UsageRecord>()
                    save()
                    reply.text
                        .trim()
                        .takeIf { it.isNotBlank() }
                        ?.let(onResult)
                }.onFailure { e -> if (e !is CancellationException) docStatus = "İstek iyileştirilemedi: ${e.message?.take(120)}" }
        }
    }

    fun rewindToTurn(turnIndex: Int) {
        if (running) return
        val cp = checkpoints().load().lastOrNull { it.turnIndex == turnIndex } ?: return
        val plan = checkpoints().rewind(cp.checkpointId)
        if (plan.git.force || plan.git.forcePushesMain) {
            messages += ChatMessage.Notice("Geri sarma reddedildi: main dalına force-push yok.", isError = true)
            save()
            return
        }
        val kept = messages.take(plan.messageCount)
        messages.clear()
        messages.addAll(kept)
        save()
        val sha = plan.git.sha
        if (plan.git.action == "create_branch" && !sha.isNullOrBlank() && plan.git.repo.isNotBlank()) {
            viewModelScope.launch {
                val r =
                    runCatchingCancellable { withContext(Dispatchers.IO) { agent.tools.github.createBranchAt(plan.git.repo, plan.git.branch, sha) } }
                messages +=
                    ChatMessage.Notice(
                        r.fold({ "Geri alma dalı: ${plan.git.branch}" }, { "Dal oluşturulamadı: ${it.message?.take(160)}" }),
                        isError = r.isFailure,
                    )
                save()
            }
        } else {
            messages += ChatMessage.Notice("Sohbet bu tura döndü.")
            save()
        }
    }

    fun forkFromTurn(turnIndex: Int) {
        if (running) return
        val cp = checkpoints().load().lastOrNull { it.turnIndex == turnIndex } ?: return
        val fork = checkpoints().fork(cp.checkpointId)
        if (fork.force) return
        val kept = messages.take(fork.messageCount).toList()
        val id = sessionStore.newId()
        val sourceTarget = targetForSession(currentSessionId)
        val forkTarget =
            sourceTarget.copy(
                repo = cp.repo.ifBlank { sourceTarget.repo },
                branch = fork.branch.ifBlank { sourceTarget.branch },
            )
        sessionTargets[id] = forkTarget
        viewModelScope.launch {
            // Disk yazımı ana iş parçacığında yapılmaz (büyük sohbetlerde takılma).
            withContext(Dispatchers.IO) {
                sessionStore.save(id, kept, forkTarget.repo, cp.cumulativeCostUsd, forkTarget.branch, forkTarget.projectId)
            }
            val sha = cp.commitSha
            if (!sha.isNullOrBlank() && cp.repo.isNotBlank()) {
                runCatchingCancellable { withContext(Dispatchers.IO) { agent.tools.github.createBranchAt(cp.repo, fork.branch, sha) } }
            }
            sessions = withContext(Dispatchers.IO) { sessionStore.list() }
            openSession(id)
            messages += ChatMessage.Notice("Bu noktadan dallanıldı: ${fork.branch}")
            save()
        }
    }

    /**
     * Sohbeti verilen mesajdan (dahil) çatallar: 0..messageIndex kopyalanır, yeni oturum açılır.
     * Geçersiz indekste null döner; istisna fırlatmaz.
     */
    suspend fun forkSessionAt(messageIndex: Int): String? {
        val slice = forkSlice(messages.toList(), messageIndex) ?: return null
        val sourceId = currentSessionId
        val sourceTarget = targetForSession(sourceId).copy()
        val repo = sourceTarget.repo.ifBlank { repoNow() }
        val cost = runCatching { agent.sessionCost(slice) }.getOrDefault(0.0)
        val newId = sessionStore.newId()
        val forkTarget = sourceTarget.copy(repo = repo)
        val saved =
            runCatching {
                withContext(Dispatchers.IO) {
                    sessionStore.save(newId, slice, repo, cost, forkTarget.branch, forkTarget.projectId)
                }
            }
        if (saved.isFailure) return null
        val listedAfterFork = withContext(Dispatchers.IO) { sessionStore.list() }
        withContext(Dispatchers.Main) {
            save(now = true)
            releaseForegroundAgent()
            running = false
            status = null
            sessionTargets[newId] = forkTarget
            currentSessionId = newId
            activeSessionTarget = forkTarget
            configureAgentTarget(agent, forkTarget)
            messages.clear()
            messages.addAll(slice)
            sessions = listedAfterFork
            preview = null
            timeline = emptyList()
            activePlan = null
            pauseRequested = false
            refreshBackground()
        }
        return newId
    }

    fun approveSpec(
        disabled: Set<String>,
        note: String,
    ) {
        val card = pendingSpec ?: return
        val locked = settings.architectModel
        pendingSpec = null
        val approved =
            com.suarez.coder.session.SpecApprovalGate.approve(
                com.suarez.coder.session.SpecApprovalGate
                    .lock(card, locked),
                disabled,
                note,
            )
        messages += ChatMessage.Notice("Spec onaylandı · ${approved.risk}", approved.summary())
        save()
        start(null)
    }

    fun cancelSpec() {
        pendingSpec = null
    }

    /** Shows a $0 card immediately, then lets the locked architect replace the text. The architect id is never written. */
    private fun holdSpec(body: String) {
        val locked = settings.architectModel
        pendingSpec =
            com.suarez.coder.session.SpecApprovalGate.lock(
                com.suarez.coder.session.SpecApprovalGate
                    .draft(body, locked),
                locked,
            )
        viewModelScope.launch {
            val json =
                runCatching {
                    val tmp = ArrayList<ChatMessage>()
                    val system =
                        "Kilitli mimarsın. Yalnızca şu JSON'u üret, başka metin yazma: " +
                            "{\"items\":[{\"title\":\"...\"}],\"files\":[\"yol\"]," +
                            "\"costLow\":0.02,\"costHigh\":0.08,\"risk\":\"Düşük\"}. " +
                            "risk yalnızca Düşük, Orta veya Yüksek. Model kimliğini değiştirme."
                    agent
                        .callModel(
                            tmp,
                            listOf(ChatMessage.User(body.take(4_000))),
                            agent.architectRef(),
                            "architect",
                            system,
                            emptyList(),
                            ui,
                            useCache = false,
                            maxOut = 2_048,
                            thinking = "low",
                        ).text
                }.getOrNull() ?: return@launch
            val parsed =
                com.suarez.coder.session.SpecApprovalGate
                    .parse(json, locked) ?: return@launch
            if (pendingSpec != null && settings.architectModel == locked) {
                pendingSpec =
                    com.suarez.coder.session.SpecApprovalGate
                        .lock(parsed, locked)
            }
        }
    }

    fun fixLastCrash(autoTriggered: Boolean = false) {
        val rec = crashBanner ?: return
        val dir = getApplication<Application>().filesDir
        val fp =
            com.suarez.coder.qa.CrashLoopRecorder
                .fingerprint(rec)
        val attempt =
            com.suarez.coder.qa.CrashLoopRecorder
                .recordRepairAttempt(dir, fp)
        val affected =
            com.suarez.coder.qa.CrashLoopRecorder
                .affectedFiles(rec)
        val prompt =
            com.suarez.coder.qa.CrashLoopRecorder
                .prompt(rec) +
                (if (autoTriggered) "\n[Kapalı Döngü Cihaz QA · Otomatik Deneme #$attempt]" else "") +
                (if (affected.isNotEmpty()) "\nÖncelikli dosyalar: ${affected.joinToString()}" else "")
        com.suarez.coder.qa.CrashLoopRecorder
            .resolve(dir)
        crashBanner = null
        doSend(prompt)
    }

    fun polishVoice(text: String): String = if (!settings.tier0Voice) text else tier0().structureVoiceNow(text)

    fun tier0Status(): String =
        com.suarez.coder.edge
            .LiteRtLmBackend(settings.tier0ModelPath.ifBlank { null })
            .status()

    fun downloadUnifiedEmbeddingModel(url: String = settings.embeddingGemmaModelUrl) {
        val resolved =
            com.suarez.coder.memory.OnDeviceEmbeddingManager
                .resolveModelUrl(url)
        settings.embeddingGemmaModelUrl = resolved
        embeddingManager.startUnifiedDownload(resolved)
    }

    fun cancelUnifiedEmbeddingDownload() {
        embeddingManager.cancelUnifiedDownload()
    }

    fun deleteUnifiedEmbeddingModel() {
        viewModelScope.launch(Dispatchers.IO) {
            embeddingManager.deleteUnifiedModel()
            settings.embeddingGemmaLastAccelerator = "NONE"
            refreshSettings()
        }
    }

    var mcpDiscoveryStatus by mutableStateOf<String?>(null)
        private set

    /**
     * MCP araç keşfi: etkin her sunucuya initialize + tools/list gönderir ve sonucu ayarlara yazar.
     * Eskiden hiçbir üretim kodu araç listesini doldurmuyordu; sunucu eklense de ajan hiçbir araç görmüyordu.
     * Model çağrısı yapmaz; yalnızca sunuculara ağ isteği gider.
     */
    fun discoverMcpTools() {
        viewModelScope.launch(Dispatchers.IO) {
            val registry = agent.tools.mcpRegistry()
            val servers = registry.enabled()
            if (servers.isEmpty()) {
                withContext(Dispatchers.Main) { mcpDiscoveryStatus = "Etkin MCP sunucusu yok." }
                return@launch
            }
            withContext(Dispatchers.Main) { mcpDiscoveryStatus = "Araçlar keşfediliyor (${servers.size} sunucu)..." }
            val client = agent.tools.mcpClient()
            val found = ArrayList<com.suarez.coder.mcp.McpToolInfo>()
            val lines = ArrayList<String>()
            for (server in servers) {
                val r = runCatchingCancellable { client.discoverTools(server) }
                r.onSuccess { list ->
                    found += list
                    val writes = list.count { it.write }
                    val usable = if (server.readOnly) list.size - writes else list.size
                    lines += "${server.name}: ${list.size} araç ($usable kullanılabilir)"
                }.onFailure { e ->
                    // Erişilemeyen sunucunun önceki araçları korunur.
                    found += com.suarez.coder.mcp.McpRegistry.toolsFromJson(settings.mcpTools)
                        .filter { it.server.equals(server.name, true) }
                    lines += "${server.name}: erişilemedi (${e.message?.take(80)})"
                }
            }
            settings.mcpTools = com.suarez.coder.mcp.McpRegistry.toolsToJson(found)
            withContext(Dispatchers.Main) {
                mcpDiscoveryStatus = lines.joinToString("\n")
                refreshSettings()
            }
        }
    }

    var tier0ImportNotice by mutableStateOf<String?>(null)
        private set

    /**
     * Tier-0 yerel model seçimi: belge seçicinin verdiği content:// adresi dosya yolu değildir. Dosya
     * uygulamanın kendi klasörüne kopyalanır ve LiteRT bu gerçek yolu açar.
     */
    fun importTier0Model(uri: android.net.Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val name =
                runCatchingCancellable {
                    app.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                }.getOrNull()?.substringAfterLast('/')?.replace(Regex("[^A-Za-z0-9._-]"), "_").orEmpty()
            val ext = name.substringAfterLast('.', "").lowercase()
            val msg =
                if (ext !in setOf("litertlm", "task")) {
                    "Desteklenmeyen model dosyası: '$name'. .litertlm veya .task seçin."
                } else {
                    val dir = File(app.filesDir, "edge").apply { mkdirs() }
                    val target = File(dir, name)
                    val tmp = File(dir, "$name.part")
                    val copied =
                        runCatchingCancellable {
                            app.contentResolver.openInputStream(uri)?.use { input ->
                                tmp.outputStream().use { out -> input.copyTo(out, 256 * 1024) }
                            } ?: error("dosya açılamadı")
                            if (target.exists()) target.delete()
                            check(tmp.renameTo(target)) { "dosya taşınamadı" }
                        }
                    if (copied.isSuccess) {
                        settings.tier0ModelPath = target.absolutePath
                        "Tier-0 modeli yüklendi: $name (${target.length() / (1024 * 1024)} MB)"
                    } else {
                        tmp.delete()
                        "Tier-0 modeli kopyalanamadı: ${copied.exceptionOrNull()?.message?.take(120)}"
                    }
                }
            withContext(Dispatchers.Main) {
                tier0ImportNotice = msg
                refreshSettings()
            }
        }
    }

    fun importUnifiedEmbeddingModel(uri: android.net.Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = embeddingManager.importLocalModelFromUri(getApplication(), uri)
            if (ok) {
                settings.embeddingGemmaLastAccelerator = "NONE"
                refreshSettings()
                triggerAutoNpuIndexIfNeeded()
            }
        }
    }

    fun setUnifiedEmbeddingEnabled(enabled: Boolean) {
        settings.embeddingGemmaEnabled = enabled
        embeddingManager.setUnifiedEnabled(enabled)
        refreshSettings()
        if (enabled) triggerAutoNpuIndexIfNeeded()
    }

    fun downloadEmbeddingModule(kind: com.suarez.coder.memory.OnDeviceEmbeddingManager.ModuleKind) {
        val url =
            when (kind) {
                com.suarez.coder.memory.OnDeviceEmbeddingManager.ModuleKind.TEXT_CODE -> settings.embeddingGemmaTextUrl
                com.suarez.coder.memory.OnDeviceEmbeddingManager.ModuleKind.VISION -> settings.embeddingGemmaVisionUrl
            }
        embeddingManager.startDownload(kind, url)
    }

    fun pauseEmbeddingModule(kind: com.suarez.coder.memory.OnDeviceEmbeddingManager.ModuleKind) {
        embeddingManager.pauseDownload(kind)
    }

    fun deleteEmbeddingModule(kind: com.suarez.coder.memory.OnDeviceEmbeddingManager.ModuleKind) {
        viewModelScope.launch(Dispatchers.IO) {
            embeddingManager.deleteModule(kind)
        }
    }

    fun setEmbeddingModuleEnabled(
        kind: com.suarez.coder.memory.OnDeviceEmbeddingManager.ModuleKind,
        enabled: Boolean,
    ) {
        when (kind) {
            com.suarez.coder.memory.OnDeviceEmbeddingManager.ModuleKind.TEXT_CODE -> settings.embeddingGemmaTextEnabled = enabled
            com.suarez.coder.memory.OnDeviceEmbeddingManager.ModuleKind.VISION -> settings.embeddingGemmaVisionEnabled = enabled
        }
        embeddingManager.setModuleEnabled(kind, enabled)
        refreshSettings()
    }

    var hybridSearchTestResult by mutableStateOf("")
        private set

    var hybridSearchTesting by mutableStateOf(false)
        private set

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

    fun setEmbeddingTargetDim(dim: Int) {
        val normalized =
            com.suarez.coder.memory.OnDeviceEmbeddingManager
                .normalizeTargetDimension(dim)
        settings.embeddingGemmaTargetDim = normalized
        embeddingManager.setTargetDimension(normalized)
        refreshSettings()
    }

    fun downloadVisionTower(url: String = settings.embeddingGemmaVisionOnnxUrl) {
        val resolved =
            com.suarez.coder.memory.OnDeviceEmbeddingManager
                .resolveVisionUrl(url)
        settings.embeddingGemmaVisionOnnxUrl = resolved
        embeddingManager.startVisionTowerDownload(resolved)
    }

    fun cancelVisionTowerDownload() {
        embeddingManager.cancelVisionTowerDownload()
    }

    fun deleteVisionTower() {
        viewModelScope.launch(Dispatchers.IO) {
            embeddingManager.deleteVisionTower()
            refreshSettings()
        }
    }

    fun setVisionTowerEnabled(enabled: Boolean) {
        settings.embeddingGemmaVisionTowerEnabled = enabled
        embeddingManager.setVisionTowerEnabled(enabled)
        refreshSettings()
    }

    fun onDeviceIntelligenceTelemetry(): OnDeviceIntelligenceTelemetry {
        val app = getApplication<Application>()
        val embState = embeddingManager.state.value
        val repo = settings.contextRepo.ifBlank { settings.defaultRepo }
        val codeStats =
            runCatching {
                com.suarez.coder.memory.MemoryRuntime
                    .codeRetriever(app)
                    .stats(repo.ifBlank { null })
            }.getOrNull()
        val hubStats =
            runCatching {
                com.suarez.coder.memory.MemoryRuntime
                    .semanticMemoryHub(app)
                    .stats()
            }.getOrNull()
        val wt = agent.wheelTelemetrySnapshot()
        return OnDeviceIntelligenceTelemetry(
            activeModelLabel = embState.unifiedModel.fileName.ifBlank { "Model seçilmedi (BM25/VPS)" },
            targetDim = embState.targetVectorDim,
            indexedFilesCount = codeStats?.totalIndexedFiles ?: 0,
            indexedChunksCount = codeStats?.totalChunks ?: 0,
            offlineDecisionCount = hubStats?.decisionCount ?: 0,
            offlinePrCount = hubStats?.prCount ?: 0,
            offlineRecoveryCount = hubStats?.recoveryCount ?: 0,
            deduplicatedProposalsCount = hubStats?.deduplicatedCount ?: 0,
            visionTowerReady =
                embState.visionTower.status == com.suarez.coder.memory.OnDeviceEmbeddingManager.DownloadStatus.READY &&
                    embState.visionTower.enabled,
            visionTowerFileName = embState.visionTower.fileName.ifBlank { "vision_encoder_q4.onnx" },
            visionTowerBytes = embState.visionTower.downloadedBytes,
            signatureKey = embState.indexSignatureKey,
            wheelActiveRingLabel = "${wt.activeRing.shortLabel} · ${wt.activeGear.shortLabel}",
            wheelParallelWorkers = wt.parallelWorkerCount,
            wheelFailureChords = wt.failureChordCount,
            wheelPrefixHash = wt.activePrefixHash,
            wheelPrefixReusePercent = wt.prefixCacheReusePercent,
        )
    }

    /** Aktif repo kaynaklarını veya yerleşik prob dosyalarını BM25 + ONNX RRF (k=60) ile sınar. */
    fun runHybridSearchDiagnostic(query: String = "5G soket koptu Http.kt pingInterval") {
        if (hybridSearchTesting) return
        hybridSearchTesting = true
        viewModelScope.launch {
            val summary =
                withContext(Dispatchers.IO) {
                    val app = getApplication<Application>()
                    val retriever =
                        com.suarez.coder.memory.MemoryRuntime
                            .codeRetriever(app)
                    val repo = settings.contextRepo.ifBlank { settings.defaultRepo }.ifBlank { "local/probe" }
                    val graphSources = agent.tools.dependencyGraph.sources()
                    val files =
                        if (graphSources.isNotEmpty()) {
                            graphSources.entries.take(40).map { (path, content) ->
                                com.suarez.coder.context.HybridCodeRetriever
                                    .CodeFile(path, content)
                            }
                        } else {
                            listOf(
                                com.suarez.coder.context.HybridCodeRetriever.CodeFile(
                                    path = "app/src/main/java/com/suarez/coder/llm/Http.kt",
                                    content =
                                        "object Http { val client = OkHttpClient.Builder()" +
                                            ".pingInterval(20, TimeUnit.SECONDS).retryOnConnectionFailure(true).build() }",
                                ),
                                com.suarez.coder.context.HybridCodeRetriever.CodeFile(
                                    path = "app/src/main/java/com/suarez/coder/memory/OnnxEmbeddingEngine.kt",
                                    content = "class OnnxEmbeddingEngine { suspend fun embedText() {} fun normalizeL2() {} }",
                                ),
                                com.suarez.coder.context.HybridCodeRetriever.CodeFile(
                                    path = "app/src/main/java/com/suarez/coder/ui/OnDeviceNpuScreen.kt",
                                    content = "@Composable fun OnDeviceNpuScreen() { Text(\"Cihaz-İçi NPU\") }",
                                ),
                            )
                        }
                    val idxStats = retriever.indexFilesIncremental(repo, files, pruneMissing = false)
                    val res = retriever.retrieveTopCodeMap(repo, query, topK = 8)
                    val topPaths =
                        res.hits.take(3).joinToString(" · ") {
                            "${it.path.substringAfterLast('/')} (${it.signals.joinToString("+")})"
                        }
                    "${res.backendUsed} · ${res.latencyMs}ms · ${idxStats.totalIndexedFiles} dosya (${idxStats.skippedUnchangedFiles} önbellekten) → Top: $topPaths"
                }
            hybridSearchTestResult = summary
            hybridSearchTesting = false
        }
    }

    /** Ayarlar ve Kokpit üzerinden tek dokunuşla ONNX (NNAPI / CPU / BM25) kosinüs benchmark çalıştırır. */
    fun benchmarkEmbeddings(onResult: ((com.suarez.coder.memory.OnnxEmbeddingEngine.BenchmarkResult) -> Unit)? = null) {
        viewModelScope.launch {
            val result = embeddingManager.runLiveBenchmark()
            settings.embeddingGemmaLastAccelerator = result.activeAccelerator.shortLabel
            loadEvolutionVelocity()
            onResult?.invoke(result)
        }
    }

    fun clearDocsCache() {
        java.io
            .File(getApplication<Application>().filesDir, "live-docs")
            .listFiles()
            ?.forEach { it.delete() }
    }

    private fun tier0() =
        com.suarez.coder.edge.Tier0EdgeEngine(
            edgeBackend(),
            com.suarez.coder.edge
                .Tier0Flags(settings.tier0Redact, settings.tier0Voice, settings.tier0Classify),
        )

    private fun edgeBackend(): com.suarez.coder.edge.LocalEdgeModelBackend {
        val path = settings.tier0ModelPath
        // Eski sürümler content:// adresini kaydediyordu; bu bir dosya yolu değildir, sezgisel moda düşülür.
        return if (path.isBlank() || path.startsWith("content://")) {
            com.suarez.coder.edge
                .HeuristicFallbackBackend()
        } else {
            com.suarez.coder.edge
                .LiteRtLmBackend(path)
        }
    }

    private fun checkpoints() =
        com.suarez.coder.session.CheckpointManager(
            java.io.File(getApplication<Application>().filesDir, "checkpoints/$currentSessionId.json"),
        )

    private fun recordCheckpoint() {
        val sid = currentSessionId
        val snap = messages.toList()
        val turns = snap.count { it is ChatMessage.User }
        val repo = repoNow()
        val contextRef = settings.contextRef
        val defaultBranch = settings.defaultBranch
        val token = settings.githubToken
        val msgCount = snap.size
        val cost = agent.sessionCost(snap)
        val at = System.currentTimeMillis()
        val dir = getApplication<Application>().filesDir
        val github = agent.tools.github
        viewModelScope.launch(Dispatchers.IO) {
            val remote =
                if (VpsBaseBranchResolver.configured(contextRef, defaultBranch) == null &&
                    repo.isNotBlank() && token.isNotBlank()
                ) {
                    runCatching { github.defaultBranch(repo) }.getOrNull()
                } else {
                    null
                }
            val branch = VpsBaseBranchResolver.resolve(contextRef, defaultBranch, remote)
            com.suarez.coder.session
                .CheckpointManager(java.io.File(dir, "checkpoints/$sid.json"))
                .record(sid, turns, repo, branch, null, msgCount, cost, at)
        }
    }

    private fun offline(): Boolean =
        runCatching {
            val ctx = getApplication<Application>()
            val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val net = cm.activeNetwork ?: return true
            val caps = cm.getNetworkCapabilities(net) ?: return true
            !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(false)

    private fun publishMission(stage: String) {
        val long = settings.orchestratorMode == "CONTRACT_DAG" || settings.autoShip || settings.untilGreen
        if (!running || !long) return
        val phase =
            when {
                stage.contains("APK", true) -> com.suarez.coder.notifications.MissionSnapshot.Phase.APK_READY
                stage.contains("PR", true) -> com.suarez.coder.notifications.MissionSnapshot.Phase.PR_READY
                else -> com.suarez.coder.notifications.MissionSnapshot.Phase.RUNNING
            }
        com.suarez.coder.notifications.CoderMissionService.start(
            getApplication(),
            com.suarez.coder.notifications.MissionSnapshot(
                repoNow().ifBlank {
                    "Tessera"
                },
                stage.take(80),
                agent.sessionCost(messages.toList()),
                phase,
            ),
        )
    }

    fun testSandbox(onResult: (String) -> Unit) {
        val url = settings.sandboxUrl
        if (url.isBlank()) {
            onResult("Adres yok")
            return
        }
        viewModelScope.launch {
            onResult(runCatchingCancellable { agent.tools.hotBackend().pingLabel() }.getOrDefault("Erişilemedi · GitHub Actions"))
        }
    }

    /** Canlı VPS telemetrisini (LSP daemonlar, aktif işler, webhook olayları, aktif modüller) çeker. */
    fun fetchSandboxTelemetry(onResult: (com.suarez.coder.execution.HotSandboxBackend.SandboxTelemetry) -> Unit) {
        if (settings.sandboxUrl.isBlank()) {
            val offline =
                com.suarez.coder.execution.HotSandboxBackend
                    .SandboxTelemetry(false, 0)
            vpsTelemetry = offline
            onResult(offline)
            return
        }
        viewModelScope.launch {
            val t =
                withContext(Dispatchers.IO) {
                    runCatchingCancellable { agent.tools.hotBackend().telemetry() }
                        .getOrDefault(
                            com.suarez.coder.execution.HotSandboxBackend
                                .SandboxTelemetry(false, 0),
                        )
                }
            vpsTelemetry = t
            onResult(t)
        }
    }

    /** Benchmark defterini Dispatchers.IO üzerinde Kokpit'e yükler (son 50 koşu, en yeni önce). */
    fun loadBenchmarkRuns() {
        viewModelScope.launch {
            val runs = withContext(Dispatchers.IO) { benchmarkStore.load() }
            benchmarkRuns = runs
        }
    }

    /**
     * `benchmark_summary` SSE gövdesini deftere yazar. Bozuk/eksik payload sessizce atlanır;
     * aynı jobId yeniden gelirse (SSE replay) kayıt güncellenir, çift sayılmaz.
     */
    fun recordBenchmarkSummary(payload: org.json.JSONObject?) {
        val record =
            payload?.let {
                runCatching {
                    com.suarez.coder.benchmark.SessionBenchmarkRecord
                        .fromJson(it)
                }.getOrNull()
            } ?: return
        if (record.jobId.isBlank()) return
        viewModelScope.launch {
            val next = withContext(Dispatchers.IO) { benchmarkStore.append(record) }
            benchmarkRuns = next
        }
    }

    /** Harness v5: okunmuş yörünge telemetrisini Dispatchers.IO üzerinde Kokpit'e yükler. */
    fun loadHarnessTelemetry(onResult: ((com.suarez.coder.mesh.DeterministicTrajectoryRecorder.TelemetrySummary) -> Unit)? = null) {
        viewModelScope.launch {
            val summary =
                withContext(Dispatchers.IO) {
                    agent.trajectoryRecorder?.readSummary(limit = 200)
                        ?: com.suarez.coder.mesh.DeterministicTrajectoryRecorder
                            .TelemetrySummary(0, 0, 0, 0.0, 0, 0)
                }
            harnessTelemetry = summary
            onResult?.invoke(summary)
        }
    }

    /** V2 Bileşik Öz-Gelişim Hızı metriklerini Dispatchers.IO üzerinde Kokpit'e yükler. */
    fun loadEvolutionVelocity(onResult: ((EvolutionVelocitySnapshot) -> Unit)? = null) {
        viewModelScope.launch {
            val snapshot =
                withContext(Dispatchers.IO) {
                    val app = getApplication<Application>()
                    val gate =
                        com.suarez.coder.evolution
                            .ParetoEvolutionGate(java.io.File(evoStore.dir, "pareto_candidates.json"))
                    val evals = gate.historyBlocking()
                    val cacheStats =
                        com.suarez.coder.memory.MemoryRuntime
                            .semanticDecisionCache(app)
                            .stats()
                    val consolidator =
                        com.suarez.coder.memory.MemoryConsolidator(
                            com.suarez.coder.memory.MemoryConsolidator
                                .defaultStatsFile(app.filesDir),
                        )
                    val consStats =
                        consolidator.stats(
                            com.suarez.coder.memory.MemoryRuntime
                                .multimodal(app),
                        )
                    val mapOccupancy =
                        com.suarez.coder.evolution
                            .MapElitesEvolutionArchive(
                                com.suarez.coder.evolution.MapElitesEvolutionArchive
                                    .defaultFile(evoStore.dir),
                            ).occupancyStats()
                    val goldenSuite =
                        com.suarez.coder.evolution.GoldenEvalSuite(
                            com.suarez.coder.evolution.GoldenEvalSuite
                                .defaultFile(evoStore.dir),
                        )
                    val framesCount =
                        com.suarez.coder.memory.MemoryRuntime
                            .visualRegressionMemory(app)
                            .allFrames()
                            .size
                    val lineageCount =
                        com.suarez.coder.evolution
                            .DarwinLineageArchive(
                                com.suarez.coder.evolution.DarwinLineageArchive
                                    .defaultFile(evoStore.dir),
                            ).allNodesBlocking()
                            .size
                    val metaCtrl =
                        com.suarez.coder.evolution.MetaEvolutionController(
                            com.suarez.coder.evolution.MetaEvolutionController
                                .defaultFile(evoStore.dir),
                        )
                    val alphaCount =
                        com.suarez.coder.evolution
                            .AlphaEvolveKernelRunner(
                                com.suarez.coder.evolution.AlphaEvolveKernelRunner
                                    .defaultFile(evoStore.dir),
                            ).allRecordsBlocking()
                            .size
                    val expCount =
                        com.suarez.coder.evolution
                            .CrossLineageExperienceHub(
                                com.suarez.coder.evolution.CrossLineageExperienceHub
                                    .defaultFile(evoStore.dir),
                            ).allCardsBlocking()
                            .size
                    EvolutionVelocitySnapshot.collect(
                        paretoEvals = evals,
                        cacheStats = cacheStats,
                        consolidationStats = consStats,
                        mapOccupancy = mapOccupancy,
                        embeddingState = embeddingManager.state.value,
                        goldenSuite = goldenSuite,
                        visualFramesCount = framesCount,
                        lineageNodesCount = lineageCount,
                        metaRoundsCount = metaCtrl.currentRoundCount(),
                        alphaEvolveRecordsCount = alphaCount,
                        experienceCardsCount = expCount,
                    )
                }
            evolutionVelocity = snapshot
            onResult?.invoke(snapshot)
        }
    }

    /** Etkin repoyu VPS SSD önbelleğine ve Gradle daemonuna ön-ısıtır. */
    fun warmSandboxRepo(onResult: (String) -> Unit) {
        val repo = settings.contextRepo.ifBlank { settings.defaultRepo }
        val branch = settings.contextRef.ifBlank { settings.defaultBranch }
        if (settings.sandboxUrl.isBlank()) {
            onResult("Önce Sandbox adresi girin.")
            return
        }
        if (repo.isBlank()) {
            onResult("Önce varsayılan repo belirleyin.")
            return
        }
        viewModelScope.launch {
            val ok =
                withContext(Dispatchers.IO) {
                    runCatchingCancellable { agent.tools.hotBackend().warm(repo, branch) }.getOrDefault(false)
                }
            onResult(if (ok) "✓ $repo ($branch) VPS'e ısıtıldı" else "✗ VPS ısıtma başarısız")
        }
    }

    /** Rewinds by opening a new branch at the saved commit. Never force-resets and never moves main. */
    fun rewind(p: com.suarez.coder.agent.Checkpoints.Point) {
        if (running) return
        viewModelScope.launch {
            val sha = p.sha
            if (sha.isNullOrBlank()) {
                messages += ChatMessage.Notice("Bu noktanın commit'i yok. Dal silinmedi ve force-reset yapılmadı.")
                save()
                return@launch
            }
            val branch = "coder/rewind-${System.currentTimeMillis()}"
            if (!ui.confirm(
                    "Kontrol noktasına dön",
                    "${p.repo}\n$branch dalı ${sha.take(7)} üzerine açılacak. main hareket ettirilmez.",
                    "Geri dön",
                    "Vazgeç",
                )
            ) {
                return@launch
            }
            val r = runCatchingCancellable { withContext(Dispatchers.IO) { agent.tools.github.createBranchAt(p.repo, branch, sha) } }
            messages +=
                ChatMessage.Notice(
                    r.fold({ "Geri alma dalı: $branch" }, { "Dal oluşturulamadı: ${it.message?.take(200)}" }),
                    isError = r.isFailure,
                )
            agent.invalidateSnapshot()
            agent.context.invalidate()
            save()
        }
    }

    /** Repo paths for @-suggestions, loaded once per repo when the user types "@". */
    var repoPaths by mutableStateOf<List<String>>(emptyList())
        private set
    private var pathsRepo = ""

    fun loadRepoPaths() {
        val repo = agent.tools.activeRepo()
        if (repo.isBlank() || repo == pathsRepo || settings.githubToken.isBlank()) return
        pathsRepo = repo
        viewModelScope.launch {
            repoPaths =
                runCatching {
                    withContext(Dispatchers.IO) {
                        agent.tools.filteredTree(repo, settings.contextRef.ifBlank { null }).map { it.path }
                    }
                }.getOrDefault(emptyList())
        }
    }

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

    // ---- Skills & cloud tools ----

    var skills by mutableStateOf<List<com.suarez.coder.skills.Skill>>(emptyList())
        private set
    var cloudInstalls by mutableStateOf<List<com.suarez.coder.cloudtools.CloudToolRunner.Install>?>(null)
        private set
    var skillsStatus by mutableStateOf<String?>(null)
        private set

    // Kotlin runs initializers in source order: this must come after the skill state above.
    init {
        refreshSkills()
    }

    // ---- Importing skills from GitHub (starred repositories or a link) ----

    private val importer =
        com.suarez.coder.skills.SkillImporter(
            tree = { r, ref -> agent.tools.github.treeEntries(r, ref) },
            read = { r, p, ref -> agent.tools.github.readFileRaw(r, p, ref) },
        )
    var starred by mutableStateOf<List<com.suarez.coder.tools.GitHub.StarredRepo>?>(null)
        private set
    var candidates by mutableStateOf<List<com.suarez.coder.skills.SkillImporter.Candidate>?>(null)
        private set
    var importBusy by mutableStateOf<String?>(null)
        private set
    var importStatus by mutableStateOf<String?>(null)
        private set

    /** Starred repos; likely skill repositories (name, description or topics mention skills/agents) first. */
    fun loadStarred() {
        if (importBusy != null) return
        importBusy = "Yıldızlı repolar alınıyor"
        viewModelScope.launch {
            val r = runCatchingCancellable { withContext(Dispatchers.IO) { agent.tools.github.starredRepos() } }
            starred =
                r.getOrNull()?.sortedByDescending { s ->
                    val text = (s.fullName + " " + s.description + " " + s.topics.joinToString(" ")).lowercase()
                    listOf("skill", "claude", "agent", "prompt").count { text.contains(it) }
                }
            importStatus = r.exceptionOrNull()?.let { "Alınamadı: ${it.message?.take(160)}" }
            importBusy = null
        }
    }

    /** Lists the skills of a starred repo or of a pasted GitHub link (repo, folder or SKILL.md). */
    fun scanForSkills(input: String) {
        val ref =
            com.suarez.coder.skills.SkillImporter
                .parseRef(input) ?: run {
                importStatus = "Geçerli bir GitHub adresi değil."
                return
            }
        if (importBusy != null) return
        importBusy = "${ref.repo} taranıyor"
        candidates = null
        viewModelScope.launch {
            val r = runCatchingCancellable { withContext(Dispatchers.IO) { importer.scan(ref.repo, ref.ref, ref.path) } }
            candidates = r.getOrNull()
            importStatus =
                when {
                    r.isFailure -> "Taranamadı: ${r.exceptionOrNull()?.message?.take(160)}"
                    r.getOrNull().isNullOrEmpty() -> "${ref.repo} içinde SKILL.md bulunamadı."
                    else -> "${r.getOrNull()!!.size} yetenek bulundu."
                }
            importBusy = null
        }
    }

    fun clearCandidates() {
        candidates = null
        importStatus = null
    }

    fun importSkills(selected: List<com.suarez.coder.skills.SkillImporter.Candidate>) {
        if (selected.isEmpty() || importBusy != null) return
        importBusy = "İçe aktarılıyor"
        viewModelScope.launch {
            val done = ArrayList<String>()
            val failed = ArrayList<String>()
            val flagged = ArrayList<String>()
            withContext(Dispatchers.IO) {
                for (c in selected) {
                    val s = runCatching { importer.import(c) }.getOrNull()
                    if (s == null) {
                        failed += c.name
                        continue
                    }
                    agent.tools.skills?.saveGlobal(s)
                    // Suspicious content: imported but switched off until the user has looked at it.
                    if (com.suarez.coder.skills.SkillSafety
                            .scan(s)
                            .isNotEmpty()
                    ) {
                        agent.tools.skills?.setEnabled(s.name, false)
                        flagged +=
                            s.name
                    } else {
                        agent.tools.skills?.setEnabled(s.name, true)
                        done += s.name
                    }
                }
            }
            importStatus = "İçe aktarıldı: ${done.joinToString().ifBlank { "-" }}" +
                (if (flagged.isNotEmpty()) " · Uyarı nedeniyle kapalı eklendi (inceleyip açın): ${flagged.joinToString()}" else "") +
                if (failed.isNotEmpty()) " · Başarısız: ${failed.joinToString()}" else ""
            importBusy = null
            refreshSkills()
        }
    }

    /** Pulls the newest version of an imported skill from its source repository. */
    fun updateSkill(name: String) {
        val origin =
            agent.tools.skills
                ?.global(name)
                ?.origin ?: return
        viewModelScope.launch {
            skillsStatus = "$name güncelleniyor"
            val s = runCatchingCancellable { withContext(Dispatchers.IO) { importer.update(origin) } }.getOrNull()
            skillsStatus =
                if (s == null) {
                    "$name güncellenemedi (kaynak bulunamadı)."
                } else {
                    agent.tools.skills?.saveGlobal(s)
                    "$name güncellendi."
                }
            refreshSkills()
        }
    }

    fun refreshSkills(fetchRepo: Boolean = false) {
        val repo = agent.tools.activeRepo()
        viewModelScope.launch {
            val s = agent.tools.skills ?: return@launch
            if (fetchRepo) runCatchingCancellable { withContext(Dispatchers.IO) { s.refreshRepo(repo, force = true) } }
            skills = withContext(Dispatchers.IO) { s.all(repo) }
        }
    }

    fun setSkillEnabled(
        name: String,
        on: Boolean,
    ) {
        agent.tools.skills?.setEnabled(name, on)
        refreshSkills()
    }

    /** Saves a SKILL.md typed in the editor as a global skill; returns an error or null. */
    fun saveSkill(
        markdown: String,
        fallbackName: String,
    ): String? {
        val parsed =
            com.suarez.coder.skills.SkillParser
                .parse(markdown, fallbackName)
                ?: return "Geçersiz ad: küçük harf, rakam ve '-' kullanın (ör. godot-scene)."
        val old = skills.firstOrNull { it.name == parsed.name && it.source != com.suarez.coder.skills.Skill.Source.REPO }
        agent.tools.skills?.saveGlobal(parsed.copy(source = old?.source ?: com.suarez.coder.skills.Skill.Source.GLOBAL))
        refreshSkills()
        return null
    }

    fun deleteSkill(name: String) {
        agent.tools.skills?.deleteGlobal(name)
        refreshSkills()
    }

    fun refreshCloudTools() {
        val repo = agent.tools.activeRepo()
        if (repo.isBlank()) {
            cloudInstalls = emptyList()
            return
        }
        viewModelScope.launch {
            cloudInstalls = runCatchingCancellable { withContext(Dispatchers.IO) { agent.tools.cloud?.installState(repo, null) } }.getOrNull()
        }
    }

    fun installCloudTool(t: com.suarez.coder.cloudtools.CloudWorkflowTemplates.CloudTool) {
        val repo = agent.tools.activeRepo()
        viewModelScope.launch {
            skillsStatus = "${t.file} kuruluyor"
            skillsStatus =
                runCatchingCancellable { withContext(Dispatchers.IO) { agent.tools.cloud!!.install(repo, t, null, force = true) } }
                    .getOrElse { "Kurulamadı: ${it.message?.take(160)}" }
            refreshCloudTools()
        }
    }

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
    private fun expandSkillCommand(text: String): String {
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

    // ---- Release evaluation (fixed task set, statistics) ----

    var evalRuns by mutableStateOf<List<com.suarez.coder.evolution.EvalRun>>(emptyList())
        private set
    var evalSuiteSize by mutableStateOf(0)
        private set

    fun refreshEval() {
        viewModelScope.launch(Dispatchers.IO) {
            val s =
                com.suarez.coder.evolution
                    .EvalSuite(getApplication(), settings, evoStore)
            val runs = s.evals.runs()
            val size = s.evals.suite().size
            withContext(Dispatchers.Main) {
                evalRuns = runs
                evalSuiteSize = size
            }
        }
    }

    fun runEvalNow() {
        com.suarez.coder.evolution.EvalWorker
            .start(getApplication())
        evoStatus =
            "Değerlendirme arka planda başladı; bitince bildirim gelir."
    }

    fun rebuildEvalSuite() {
        viewModelScope.launch(Dispatchers.IO) {
            com.suarez.coder.evolution
                .EvalSuite(getApplication(), settings, evoStore)
                .ensureSuite(refresh = true)
            refreshEval()
        }
    }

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
                                if (settings.openrouterKey.isNotBlank()) {
                                    modelOverride =
                                        com.suarez.coder.llm
                                            .ModelRef(com.suarez.coder.data.Provider.OPENROUTER, settings.evoModel)
                                }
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
    private fun recordTrace(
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

    private var evoSummaryCache by mutableStateOf<Map<String, String>>(emptyMap())

    fun refreshEvolution(autoJudge: Boolean = true) {
        viewModelScope.launch(Dispatchers.IO) {
            val p = evoStore.pending()
            val log = evoStore.log().asReversed()
            val clusters = evoStore.clusters.all().sortedByDescending { it.occurrenceCount }
            val repo = settings.contextRepo.ifBlank { settings.defaultRepo }
            val rules = evoStore.scopedRules.all().filter { repo.isBlank() || it.repo.equals(repo, true) }
            val scores = evoStore.ctg.scores(null)
            val general =
                com.suarez.coder.evolution
                    .CrossRepoKnowledge(java.io.File(evoStore.dir, "general_rules.json"))
                    .all()
            val ab =
                com.suarez.coder.evolution
                    .StrategyAbOptimizer(
                        java.io.File(evoStore.dir, "ab.json"),
                        settings.architectModel,
                    ).snapshot()
            val sentinel =
                com.suarez.coder.evolution.SentinelReports
                    .read(evoStore.dir)
            val genomes = evoStore.genomes.topHotspots(12)
            val guards = evoStore.compiledGuards.all()
            val tunes = evoStore.harnessTuner.all()
            val replay = evoStore.replayBenchmark()
            val paretoWinners =
                com.suarez.coder.evolution
                    .ParetoEvolutionGate(
                        java.io.File(evoStore.dir, "pareto_candidates.json"),
                    ).pendingWinnerCandidates()
            val metaPending =
                com.suarez.coder.evolution
                    .MetaEvolutionController(
                        com.suarez.coder.evolution.MetaEvolutionController
                            .defaultFile(evoStore.dir),
                    ).pendingMetaCandidates()
            val alphaRecords =
                com.suarez.coder.evolution
                    .AlphaEvolveKernelRunner(
                        com.suarez.coder.evolution.AlphaEvolveKernelRunner
                            .defaultFile(evoStore.dir),
                    ).pendingRecordsBlocking()
            val rejectedRecords = evoProposalStore.rejectedRecords()
            val legacyRejected = evoStore.rejectedTopics()
            val openedPrs = evoProposalStore.openedPrs()
            val judgeCache = evoProposalStore.judgeRecommendations()
            val trajectories =
                runCatching {
                    com.suarez.coder.mesh
                        .DeterministicTrajectoryRecorder(
                            java.io.File(getApplication<Application>().filesDir, "trajectories.jsonl"),
                        ).readAllBlocking()
                        .takeLast(60)
                }.getOrDefault(emptyList())
            val unifiedAll =
                com.suarez.coder.evolution.EvolutionProposalStore.unify(
                    paretoCandidates = paretoWinners,
                    metaCandidates = metaPending,
                    alphaRecords = alphaRecords,
                    rejectedRecords = rejectedRecords,
                    openedPrs = openedPrs,
                    judgeCache = judgeCache,
                )
            val triage =
                com.suarez.coder.evolution.EvolutionAutoTriageJudge.triageLayer1(
                    proposals = unifiedAll,
                    rejectedRecords = rejectedRecords,
                    legacyRejectedTopics = legacyRejected,
                    recentTrajectories = trajectories,
                )
            val summary =
                mapOf(
                    "İncelenen seans" to evoStore.counter("reviewed").toString(),
                    "Öğrenilen kural" to evoStore.lessonCount().toString(),
                    "Yönlendirme ayarı" to log.count { it.tier == EvoTier.ROUTING && !it.undone }.toString(),
                    "Derlenmiş kural (\$0) / Genom" to "${guards.count { it.enabled }} / ${genomes.size}",
                    "Açılan / merge edilen PR" to "${evoStore.counter("prs")} / ${evoStore.counter("merged")}",
                    "Toplam evrim maliyeti" to Pricing.formatUsd(log.sumOf { it.costUsd }),
                    "Bugün" to Pricing.formatUsd(evoStore.spentToday()) + " / " + Pricing.formatUsd(settings.evoDailyBudget),
                )
            withContext(Dispatchers.Main) {
                evoPending = p
                evoLog = log
                evoClusters = clusters
                evoRules = rules
                evoCtg = scores
                evoGeneral = general
                evoAb = ab
                evoSentinel = sentinel
                evoGenomes = genomes
                evoCompiledGuards = guards
                evoHarnessTunes = tunes
                evoReplayReport = replay
                evoParetoCandidates = paretoWinners
                evoMetaCandidates = metaPending
                evoAlphaRecords = alphaRecords
                evoActiveProposals = overlayProposalUiState(triage.survivors, judgeCache)
                evoAutoRejectedProposals = triage.autoRejected
                evoOpenedPrs = openedPrs
                evoSummaryCache = summary
            }
            if (autoJudge &&
                !evoJudgeBusy &&
                triage.survivors.any { it.judgeRecommendation == null } &&
                hasConfiguredJudgeKey()
            ) {
                runEvolutionTriageJudgeNow(forceRejudge = false)
            }
        }
    }

    private fun overlayProposalUiState(
        items: List<com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal>,
        judgeCache: Map<String, com.suarez.coder.evolution.EvolutionProposalStore.JudgeRecommendation>,
    ): List<com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal> =
        items.map { item ->
            val prOverlay = synchronized(proposalPrStates) { proposalPrStates[item.proposalId] }
            item.copy(
                prStatus = prOverlay?.first ?: item.prStatus,
                prErrorMessage = prOverlay?.second ?: item.prErrorMessage,
                judgeRecommendation = judgeCache[item.proposalId] ?: item.judgeRecommendation,
            )
        }

    private fun hasConfiguredJudgeKey(): Boolean {
        val provider = resolveEvolutionJudgeRef(settings).provider
        return settings.keyFor(provider).isNotBlank()
    }

    /** Katman 2 Tek Çağrılık Hakem: Katman 1'den geçen 1-2 ciddi adayı tek JSON çağrısında değerlendirir. */
    fun runEvolutionTriageJudgeNow(forceRejudge: Boolean = true) {
        if (evoJudgeBusy) return
        viewModelScope.launch {
            val survivorsSnapshot =
                evoActiveProposals.ifEmpty {
                    withContext(Dispatchers.IO) {
                        val pareto =
                            com.suarez.coder.evolution
                                .ParetoEvolutionGate(
                                    java.io.File(evoStore.dir, "pareto_candidates.json"),
                                ).pendingWinnerCandidates()
                        val meta =
                            com.suarez.coder.evolution
                                .MetaEvolutionController(
                                    com.suarez.coder.evolution.MetaEvolutionController
                                        .defaultFile(evoStore.dir),
                                ).pendingMetaCandidates()
                        val alpha =
                            com.suarez.coder.evolution
                                .AlphaEvolveKernelRunner(
                                    com.suarez.coder.evolution.AlphaEvolveKernelRunner
                                        .defaultFile(evoStore.dir),
                                ).pendingRecordsBlocking()
                        val rejected = evoProposalStore.rejectedRecords()
                        val unified =
                            com.suarez.coder.evolution.EvolutionProposalStore.unify(
                                paretoCandidates = pareto,
                                metaCandidates = meta,
                                alphaRecords = alpha,
                                rejectedRecords = rejected,
                                openedPrs = evoProposalStore.openedPrs(),
                                judgeCache = evoProposalStore.judgeRecommendations(),
                            )
                        com.suarez.coder.evolution.EvolutionAutoTriageJudge
                            .triageLayer1(
                                proposals = unified,
                                rejectedRecords = rejected,
                                legacyRejectedTopics = evoStore.rejectedTopics(),
                            ).survivors
                    }
                }
            if (survivorsSnapshot.isEmpty()) {
                evoJudgeNote = "Hakeme gönderilecek ciddi evrim adayı yok."
                return@launch
            }
            if (!forceRejudge && survivorsSnapshot.none { it.judgeRecommendation == null }) {
                return@launch
            }
            // Hakem sağlayıcısı ana sohbet sağlayıcısından bağımsız çözülür (VERIFIER → PLANNER → ana sağlayıcı).
            val judgeRef = resolveEvolutionJudgeRef(settings)
            if (!hasConfiguredJudgeKey()) {
                if (forceRejudge) {
                    evoJudgeNote = "${judgeRef.provider.label} API anahtarı girilmedi; hakem çağrısı atlandı."
                }
                return@launch
            }

            evoJudgeBusy = true
            evoJudgeNote = "Hakem değerlendiriyor..."
            try {
                val batchRes =
                    withContext(Dispatchers.IO) {
                        // Kırmızı çizgi: architectModel okunmaz/ezilmez; yalnızca hakem modeli kullanılır.
                        val judgeModel = judgeRef.model
                        val provider = judgeRef.provider
                        val silentUi =
                            object : AgentUi {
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
                                        messages = listOf(ChatMessage.User(user)),
                                        ref =
                                            com.suarez.coder.llm
                                                .ModelRef(provider, judgeModel),
                                        role = "evolution-triage-judge",
                                        system = sys,
                                        toolSpecs = emptyList(),
                                        ui = silentUi,
                                        useCache = false,
                                        maxOut = 4_096,
                                        thinking = "low",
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
                        com.suarez.coder.evolution.EvolutionAutoTriageJudge
                            .evaluateLayer2Batch(
                                survivors = survivorsSnapshot,
                                judgeModel = judgeModel,
                                completer = completer,
                                forceRejudge = forceRejudge,
                            ).also { res ->
                                if (res.recommendations.isNotEmpty()) {
                                    evoProposalStore.saveJudgeRecommendations(res.recommendations)
                                }
                            }
                    }
                val mergedJudge = evoProposalStore.judgeRecommendations()
                evoActiveProposals = overlayProposalUiState(evoActiveProposals, mergedJudge)
                evoJudgeNote =
                    when {
                        !batchRes.errorMessage.isNullOrBlank() -> {
                            "Hakem uyarısı: ${batchRes.errorMessage}"
                        }

                        batchRes.recommendations.isNotEmpty() -> {
                            "Hakem (${batchRes.judgeModel}): ${batchRes.recommendations.size} aday değerlendirildi."
                        }

                        else -> {
                            "Hakem yanıtı eşleşen karar döndürmedi."
                        }
                    }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val reason = t.message?.trim()?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                evoJudgeNote = "Hakem çağrısı başarısız (${judgeRef.label}): ${reason.take(200)}"
            } finally {
                evoJudgeBusy = false
            }
        }
    }

    /** İnsan onayı kapısı: Hedef repoda gerçek dal + commit + Taslak PR (allowAutoMerge=false) açar; hatada kartı gizlemez. */
    fun approveEvolutionCandidate(candidateId: String) {
        viewModelScope.launch {
            val target = findProposalById(candidateId) ?: withContext(Dispatchers.IO) { loadUnifiedById(candidateId) }
            if (target == null) {
                evoStatus = "Evrim adayı bulunamadı: $candidateId"
                return@launch
            }
            val curOverlay = synchronized(proposalPrStates) { proposalPrStates[target.proposalId]?.first }
            if (curOverlay == com.suarez.coder.evolution.EvolutionProposalStore.PrSubmissionStatus.OPENING) {
                return@launch
            }

            synchronized(proposalPrStates) {
                proposalPrStates[target.proposalId] =
                    com.suarez.coder.evolution.EvolutionProposalStore.PrSubmissionStatus.OPENING to null
            }
            evoActiveProposals =
                evoActiveProposals.map {
                    if (it.proposalId == target.proposalId) {
                        it.copy(
                            prStatus = com.suarez.coder.evolution.EvolutionProposalStore.PrSubmissionStatus.OPENING,
                            prErrorMessage = null,
                        )
                    } else {
                        it
                    }
                }
            evoStatus = "GitHub'da taslak PR açılıyor..."

            val res =
                withContext(Dispatchers.IO) {
                    val repo =
                        settings.contextRepo
                            .ifBlank { settings.defaultRepo }
                            .ifBlank { EvolutionGuard.SELF_REPO }
                    val baseBranch =
                        settings.contextRef
                            .ifBlank { settings.defaultBranch }
                            .ifBlank { com.suarez.coder.evolution.EvolutionPrPublisher.DEFAULT_TARGET_BRANCH }
                    val gate =
                        com.suarez.coder.evolution
                            .ParetoEvolutionGate(java.io.File(evoStore.dir, "pareto_candidates.json"))
                    val metaCtrl =
                        com.suarez.coder.evolution.MetaEvolutionController(
                            com.suarez.coder.evolution.MetaEvolutionController
                                .defaultFile(evoStore.dir),
                        )
                    val alphaRunner =
                        com.suarez.coder.evolution.AlphaEvolveKernelRunner(
                            com.suarez.coder.evolution.AlphaEvolveKernelRunner
                                .defaultFile(evoStore.dir),
                        )
                    com.suarez.coder.evolution.EvolutionPrPublisher.publishDraftPr(
                        proposal = target,
                        gateway =
                            com.suarez.coder.evolution.EvolutionPrPublisher
                                .RealEvolutionGitHubGateway(agent.tools.github),
                        repo = repo,
                        configuredBaseBranch = baseBranch,
                        githubToken = settings.githubToken,
                        proposalStore = evoProposalStore,
                        evoStore = evoStore,
                        paretoGate = gate,
                        metaController = metaCtrl,
                        alphaRunner = alphaRunner,
                    )
                }

            when (res) {
                is com.suarez.coder.evolution.EvolutionPrPublisher.PublishResult.Success -> {
                    synchronized(proposalPrStates) { proposalPrStates.remove(target.proposalId) }
                    evoActiveProposals = evoActiveProposals.filterNot { it.proposalId == target.proposalId }
                    evoOpenedPrs = listOf(res.openedPr) + evoOpenedPrs.filterNot { it.proposalId == res.openedPr.proposalId }
                    evoStatus = "Taslak PR #${res.openedPr.prNumber} açıldı: ${res.openedPr.headBranch}"
                    botsVersion++
                    refreshEvolution()
                }

                is com.suarez.coder.evolution.EvolutionPrPublisher.PublishResult.Failure -> {
                    synchronized(proposalPrStates) {
                        proposalPrStates[target.proposalId] =
                            com.suarez.coder.evolution.EvolutionProposalStore.PrSubmissionStatus.ERROR to res.errorMessage
                    }
                    evoActiveProposals =
                        evoActiveProposals.map {
                            if (it.proposalId == target.proposalId) {
                                it.copy(
                                    prStatus = com.suarez.coder.evolution.EvolutionProposalStore.PrSubmissionStatus.ERROR,
                                    prErrorMessage = res.errorMessage,
                                )
                            } else {
                                it
                            }
                        }
                    evoStatus = "PR hatası: ${res.errorMessage}"
                    botsVersion++
                }
            }
        }
    }

    /** Tüm motorlardan (V1, V2, V3, AlphaEvolve) gelen adayı anında listeden kaldırır ve kalıcı olarak reddeder. */
    fun rejectEvolutionCandidate(candidateId: String) {
        val target = findProposalById(candidateId)
        val rawId =
            target?.rawCandidateId ?: com.suarez.coder.evolution.EvolutionProposalStore
                .stripSourcePrefix(candidateId)
        synchronized(proposalPrStates) {
            target?.let { proposalPrStates.remove(it.proposalId) }
            proposalPrStates.remove(candidateId)
        }
        evoActiveProposals =
            evoActiveProposals.filterNot {
                it.proposalId == candidateId || it.rawCandidateId == candidateId || it.rawCandidateId == rawId
            }
        evoParetoCandidates = evoParetoCandidates.filterNot { it.candidateId == candidateId || it.candidateId == rawId }
        evoMetaCandidates = evoMetaCandidates.filterNot { it.candidateId == candidateId || it.candidateId == rawId }
        evoAlphaRecords =
            evoAlphaRecords.filterNot {
                it.bestCandidateId == candidateId || it.bestCandidateId == rawId || it.canonicalProposalId() == candidateId
            }

        viewModelScope.launch(Dispatchers.IO) {
            val resolved = target ?: loadUnifiedById(candidateId)
            val gate =
                com.suarez.coder.evolution
                    .ParetoEvolutionGate(java.io.File(evoStore.dir, "pareto_candidates.json"))
            gate.updateCandidateStatus(candidateId, "REJECTED")
            val metaCtrl =
                com.suarez.coder.evolution.MetaEvolutionController(
                    com.suarez.coder.evolution.MetaEvolutionController
                        .defaultFile(evoStore.dir),
                )
            metaCtrl.rejectMetaCandidate(candidateId)
            val alphaRunner =
                com.suarez.coder.evolution.AlphaEvolveKernelRunner(
                    com.suarez.coder.evolution.AlphaEvolveKernelRunner
                        .defaultFile(evoStore.dir),
                )
            val alphaRejected = alphaRunner.rejectRecord(candidateId)
            if (resolved != null) {
                evoProposalStore.recordRejection(resolved, "Kullanıcı tarafından reddedildi")
                evoStore.reject(resolved.title)
                evoStore.addLog(EvoTier.INFO, "Kullanıcı Evrim Adayı #${resolved.proposalId} reddetti (${resolved.branchName}).")
            } else {
                evoProposalStore.recordRejectionById(
                    candidateIdOrProposalId = candidateId,
                    title = alphaRejected?.let { "AlphaEvolve ${it.kernel.label}" } ?: candidateId,
                    branchName = alphaRejected?.branchName.orEmpty(),
                    diffSummary = alphaRejected?.diffSummary.orEmpty(),
                )
                evoStore.reject(candidateId)
                evoStore.addLog(EvoTier.INFO, "Kullanıcı Evrim Adayı #$candidateId kalıcı olarak reddetti.")
            }
            withContext(Dispatchers.Main) { botsVersion++ }
            refreshEvolution()
        }
    }

    private fun findProposalById(candidateId: String): com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal? =
        evoActiveProposals.firstOrNull {
            it.proposalId == candidateId ||
                it.rawCandidateId == candidateId ||
                it.rawCandidateId ==
                com.suarez.coder.evolution.EvolutionProposalStore
                    .stripSourcePrefix(candidateId)
        }

    private fun loadUnifiedById(candidateId: String): com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal? {
        val gate =
            com.suarez.coder.evolution
                .ParetoEvolutionGate(java.io.File(evoStore.dir, "pareto_candidates.json"))
        val meta =
            com.suarez.coder.evolution.MetaEvolutionController(
                com.suarez.coder.evolution.MetaEvolutionController
                    .defaultFile(evoStore.dir),
            )
        val alpha =
            com.suarez.coder.evolution.AlphaEvolveKernelRunner(
                com.suarez.coder.evolution.AlphaEvolveKernelRunner
                    .defaultFile(evoStore.dir),
            )
        val unified =
            com.suarez.coder.evolution.EvolutionProposalStore.unify(
                paretoCandidates = gate.pendingWinnerCandidates(),
                metaCandidates = meta.pendingMetaCandidates(),
                alphaRecords = alpha.pendingRecordsBlocking(),
                rejectedRecords = evoProposalStore.rejectedRecords(),
                openedPrs = evoProposalStore.openedPrs(),
                judgeCache = evoProposalStore.judgeRecommendations(),
            )
        val raw =
            com.suarez.coder.evolution.EvolutionProposalStore
                .stripSourcePrefix(candidateId)
        return unified.firstOrNull {
            it.proposalId == candidateId || it.rawCandidateId == candidateId || it.rawCandidateId == raw
        }
    }

    fun evoToggleCompiledGuard(
        id: String,
        enabled: Boolean,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            evoStore.compiledGuards.setEnabled(id, enabled)
            refreshEvolution()
        }
    }

    fun evoApplyHarnessTune(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = evoStore.harnessTuner.applyProposal(id, settings.modelPresetOverrides)
            if (updated != null) {
                settings.modelPresetOverrides = updated
                evoStore.addLog(EvoTier.HARNESS, "Koşum ayarı onaylandı (\$0): $id")
                withContext(Dispatchers.Main) { refreshSettings() }
            }
            refreshEvolution()
        }
    }

    fun evoRunDeterministicNow() {
        viewModelScope.launch(Dispatchers.IO) {
            evoStore.traces().forEach { evoStore.genomes.ingest(it) }
            val (newGuards, newTunes, nextOverrides) =
                evoStore.runDeterministicV2(
                    compiledGuardsOn = settings.compiledGuardsEnabled,
                    adaptiveHarnessOn = settings.adaptiveHarnessEnabled,
                    autoApplyHarness = settings.autonomyLevel >= 2,
                    currentOverridesJson = settings.modelPresetOverrides,
                )
            if (nextOverrides != settings.modelPresetOverrides) settings.modelPresetOverrides = nextOverrides
            newGuards.forEach { g -> evoStore.addLog(EvoTier.GUARD, "Derlenmiş kural eklendi (\$0): ${g.id}") }
            newTunes.forEach { tp -> evoStore.addLog(EvoTier.HARNESS, "Koşum ayarı sentezlendi (\$0): ${tp.modelId} · ${tp.parameter}") }
            val rep = evoStore.replayBenchmark()
            withContext(Dispatchers.Main) {
                evoStatus =
                    "\$0 Evrim v2: +${newGuards.size} kural, +${newTunes.size} koşum ayarı · Geri oynatma %${rep.interceptionRatePercent} yakalama (${rep.falsePositives} yanlış alarm)"
                refreshSettings()
            }
            refreshEvolution()
        }
    }

    fun evoSummary(): Map<String, String> =
        evoSummaryCache.ifEmpty {
            mapOf(
                "İncelenen seans" to "0",
                "Öğrenilen kural" to "0",
                "Yönlendirme ayarı" to "0",
                "Derlenmiş kural (\$0) / Genom" to "${evoCompiledGuards.count { it.enabled }} / ${evoGenomes.size}",
                "Açılan / merge edilen PR" to "0 / 0",
                "Toplam evrim maliyeti" to Pricing.formatUsd(0.0),
                "Bugün" to Pricing.formatUsd(0.0) + " / " + Pricing.formatUsd(settings.evoDailyBudget),
            )
        }

    /** "Son seansı şimdi değerlendir": ignores the switch and the cooldown, never the budget. */
    fun evoRunNow() {
        if (evoBusy) return
        evoBusy = true
        viewModelScope.launch {
            val msg =
                runCatching {
                    withContext(Dispatchers.IO) {
                        EvolutionEngine(getApplication(), settings, evoStore).run(force = true) { s ->
                            viewModelScope.launch {
                                evoStatus =
                                    s
                            }
                        }
                    }
                }.getOrElse { "Hata: ${it.message}" }
            evoStatus = msg
            evoBusy = false
            refreshEvolution()
        }
    }

    fun evoUndo(entry: EvolutionLogEntry) {
        val prev = entry.undo ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val o = runCatching { org.json.JSONObject(prev) }.getOrNull()
            when (o?.optString("kind")) {
                "GOAL" -> {
                    o.optJSONObject("before")?.let { b ->
                        settings.costWeight = b.optDouble("cw", 0.5)
                        settings.autonomyLevel = b.optInt("al", 1)
                        settings.examWeeklyBudget = b.optDouble("eb", 1.0)
                        settings.evoDailyBudget = b.optDouble("db", 0.15)
                        settings.modelPool = b.optString("pool").lines()
                        settings.learnedRouting = b.optBoolean("lr", true)
                        settings.scoutEnabled =
                            b.optBoolean("sc", true)
                    }
                }

                "MODEL", "RULE", "SKILL" -> {
                    com.suarez.coder.evolution
                        .ExperimentApplier(
                            settings,
                            evoStore,
                            com.suarez.coder.skills.SkillRepository(
                                File(getApplication<Application>().filesDir, "skills"),
                                { null },
                                { _, _ -> null },
                            ),
                        ).undo(prev)
                }

                else -> {
                    evoStore.routing.undo(prev)
                }
            }
            withContext(Dispatchers.Main) {
                refreshSettings()
                refreshSkills()
            }
            evoStore.markUndone(entry.id)
            evoStore.addLog(EvoTier.ROUTING, "Geri alındı: ${entry.summary.take(160)}")
            refreshEvolution()
        }
    }

    suspend fun evoPrFiles(): List<String> =
        evoPending
            ?.let { p ->
                withContext(Dispatchers.IO) {
                    runCatchingCancellable { agent.tools.github.pullRequestFiles(EvolutionGuard.SELF_REPO, p.number) }.getOrDefault(p.files)
                }
            }.orEmpty()

    /** Merges the self-PR (squash), deletes its branch and waits for the release build so the APK can be installed. */
    fun evoMerge() {
        val p = evoPending ?: return
        if (evoBusy) return
        evoBusy = true
        viewModelScope.launch {
            try {
                evoStatus = "PR #${p.number} merge ediliyor"
                // The same path as automatic merges: it records last_merge.json, which "roll back the last update"
                // and the crash-spike watch need (the old inline merge never wrote it, so rollback did nothing).
                val appVersion = runCatching { getApplication<Application>().let { a -> a.packageManager.getPackageInfo(a.packageName, 0).longVersionCode } }.getOrDefault(0L)
                val (merged, msg) = withContext(Dispatchers.IO) {
                    com.suarez.coder.evolution.SelfPrActions(agent.tools.github, evoStore).merge(p, appVersion, auto = false)
                }
                if (!merged) {
                    evoStatus = msg
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    if (p.clusterKey.isNotBlank()) evoStore.clusters.mark(p.clusterKey, com.suarez.coder.evolution.ClusterStatus.RESOLVED)
                }
                refreshEvolution()
                evoStatus = "Merge edildi. Release derlemesi bekleniyor"
                val ci =
                    withContext(Dispatchers.IO) {
                        agent.tools.execute(
                            com.suarez.coder.llm.ToolCall(
                                "evo_release",
                                "ci_wait",
                                org.json
                                    .JSONObject()
                                    .put("repo", EvolutionGuard.SELF_REPO)
                                    .put("ref", msg)
                                    .put("timeout_minutes", 30),
                            ),
                            allowOps = true,
                        )
                    }
                val apk = Regex("APK: (\\S+)").find(ci)?.groupValues?.get(1)
                withContext(Dispatchers.IO) { evoStore.savePending(p.copy(state = PrState.MERGED, apkUrl = apk)) }
                evoStatus = if (apk != null) "Yeni sürüm hazır." else "Release derlemesi: " + ci.lines().take(3).joinToString(" ")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                evoStatus = "Hata: ${e.message?.take(200)}"
            } finally {
                evoBusy = false
                refreshEvolution()
            }
        }
    }

    /** Closes the self-PR, deletes its branch and never proposes the same topic again. */
    fun evoReject() {
        val p = evoPending ?: return
        if (evoBusy) return
        evoBusy = true
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val gh = agent.tools.github
                    runCatching { gh.closePullRequest(EvolutionGuard.SELF_REPO, p.number) }
                    runCatching { gh.deleteBranch(EvolutionGuard.SELF_REPO, p.branch) }
                    evoStore.reject(p.topic)
                    if (p.clusterKey.isNotBlank()) evoStore.clusters.mark(p.clusterKey, com.suarez.coder.evolution.ClusterStatus.DISMISSED)
                    evoStore.savePending(null)
                    evoStore.addLog(EvoTier.SELF_PR, "PR #${p.number} reddedildi; \"${p.topic}\" konusu tekrar açılmayacak.")
                }
                evoStatus = "PR #${p.number} kapatıldı."
            } finally {
                evoBusy = false
                refreshEvolution()
            }
        }
    }

    fun evoDismissCluster(key: String) {
        viewModelScope.launch(Dispatchers.IO) {
            evoStore.clusters.dismiss(key)
            refreshEvolution()
        }
    }

    fun evoArchiveRule(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            evoStore.scopedRules.archive(id)
            refreshEvolution()
        }
    }

    fun evoRestoreRule(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            evoStore.scopedRules.restore(id)
            refreshEvolution()
        }
    }

    fun evoAddRule(
        globs: String,
        text: String,
    ) {
        val repo = settings.contextRepo.ifBlank { settings.defaultRepo }.ifBlank { "local" }
        viewModelScope.launch(Dispatchers.IO) {
            evoStore.scopedRules.add(
                repo,
                globs
                    .split(',', '\n')
                    .map {
                        it.trim()
                    }.filter { it.isNotBlank() },
                text,
                com.suarez.coder.evolution.RuleSource.MANUAL,
            )
            refreshEvolution()
        }
    }

    fun evoResetCtg() {
        viewModelScope.launch(Dispatchers.IO) {
            evoStore.ctg.reset()
            refreshEvolution()
        }
    }

    fun evoPinImplementer(modelId: String) {
        settings.pinnedImplementer = if (settings.pinnedImplementer == modelId) "" else modelId
        refreshSettings()
    }

    fun evoApproveSkill(name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            agent.tools.skills?.approve(name)
            withContext(Dispatchers.Main) {
                refreshSkills()
                refreshEvolution()
            }
        }
    }

    fun evoResetAb() {
        viewModelScope.launch(Dispatchers.IO) {
            com.suarez.coder.evolution
                .StrategyAbOptimizer(java.io.File(evoStore.dir, "ab.json"), settings.architectModel)
                .reset()
            refreshEvolution()
        }
    }

    fun setAbEnabled(on: Boolean) {
        settings.abEnabled = on
        if (on) {
            com.suarez.coder.evolution
                .StrategyAbOptimizer(
                    java.io.File(evoStore.dir, "ab.json"),
                    settings.architectModel,
                ).ensureActive()
        }
        refreshSettings()
        refreshEvolution()
    }

    fun setSentinelEnabled(on: Boolean) {
        settings.sentinelEnabled = on
        if (on) {
            com.suarez.coder.evolution.RepoSentinelWorker
                .schedule(getApplication(), settings.sentinelHours)
        } else {
            com.suarez.coder.evolution.RepoSentinelWorker
                .cancel(getApplication())
        }
        refreshSettings()
    }

    fun setSentinelHours(hours: Int) {
        settings.sentinelHours = hours
        if (settings.sentinelEnabled) {
            com.suarez.coder.evolution.RepoSentinelWorker
                .schedule(getApplication(), settings.sentinelHours)
        }
        refreshSettings()
    }

    fun setSentinelRepos(text: String) {
        settings.sentinelRepos = text
        refreshSettings()
    }

    fun setSentinelBudget(usd: Double) {
        settings.sentinelBudget = usd
        refreshSettings()
    }

    fun setSentinelDraft(on: Boolean) {
        settings.sentinelDraft = on
        refreshSettings()
    }

    /** Hides a merged PR card once its APK was offered. */
    fun evoDismiss() {
        viewModelScope.launch(Dispatchers.IO) {
            evoStore.savePending(null)
            refreshEvolution()
        }
    }

    private fun sync(work: List<ChatMessage>) {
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

    fun setOrchestratorMode(mode: OrchestratorMode) {
        settings.orchestratorMode = mode.name
        refreshSettings()
    }

    fun dismissRunError() {
        runError = null
    }

    /**
     * "Sıkıştır & Tekrar Dene": eski bağlamı budayıp son kullanıcı isteğini yeniden çalıştırır.
     * Takılı kalan isRunning durumunu da temizler; hata kartı kapanır.
     */
    fun compressAndRetry() {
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
    fun startPlan() {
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
    fun pausePlan() {
        if (activePlan?.state == PlanState.RUNNING) pauseRequested = true
    }

    fun cancelPlan() {
        val p = activePlan ?: return
        if (p.state == PlanState.RUNNING) stop()
        pauseRequested = false
        val cancelled = p.copy(state = PlanState.CANCELLED, note = "İptal edildi.", staged = emptyMap())
        planStore.save(currentSessionId, cancelled)
        activePlan = cancelled
    }

    /** Saves the user's edits (skipped subtasks, changed descriptions) before starting. */
    fun editPlan(updated: OrchestratorPlan) {
        if (running) return
        planStore.save(currentSessionId, updated)
        activePlan = updated
    }

    /**
     * "Mimar'a Sor": the only way the architect sees an implementation failure, and only when the user asks.
     * The paused plan is closed and a new architect turn starts with the error summary.
     */
    fun askArchitect() {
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

    fun dismissPlan() {
        if (activePlan?.state == PlanState.RUNNING) return
        planStore.delete(currentSessionId)
        activePlan = null
    }

    fun stop() {
        job?.cancel()
        if (activeVpsJobId != null) controlActiveVpsJob(PersistentVpsRunnerClient.JobControlAction.CANCEL)
    }

    /** Starts a fresh chat; the current one stays in the history. */
    fun newChat() {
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
    fun refreshOpenPullRequestRadar() {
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
    fun dispatchKodcuCiFix(pr: OpenPullRequestWithChecks) {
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

    fun isOmniModeActive(): Boolean =
        settings.omniRouterEnabled ||
            currentSessionId == com.suarez.coder.bots.OmniBotProfile.CHAT_SESSION_ID ||
            activeBotHeaderTitle == com.suarez.coder.bots.OmniBotProfile.DISPLAY_NAME

    fun setOmniRouterEnabled(enabled: Boolean) {
        settings.omniRouterEnabled = enabled
        settingsVersion++
    }

    fun openOmniChat() {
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

    fun previewOmniRoute(prompt: String): com.suarez.coder.omni.OmniRoutingDecision {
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

    fun launchOmniBotMission(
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
    fun createBotChatSession(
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
    fun openBotChat(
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

    fun openSession(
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

    fun deleteSession(id: String) {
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

    suspend fun searchSessions(query: String): List<SessionMeta> = withContext(Dispatchers.IO) { sessionStore.search(query) }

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

    suspend fun finOpsSummary(): com.suarez.coder.cost.FinOpsReport.Summary =
        withContext(Dispatchers.IO) {
            com.suarez.coder.cost.FinOpsReport
                .summarize(evoStore.traces())
        }

    /** Altın değerlendirme + Cost-to-Green karnesi: son oturumları önceki yarısıyla kıyaslar ($0 yerel). */
    suspend fun goldenEvalScorecard(): String =
        withContext(Dispatchers.IO) {
            val all = evoStore.traces()
            if (all.size < 2) {
                val single =
                    com.suarez.coder.evolution.GoldenEvalHarness
                        .evaluateSuite("güncel", all)
                return@withContext "Altın Değerlendirme: ${single.passed}/${single.total} başarılı, " +
                    "ort. Cost-to-Green=$${String.format(java.util.Locale.US, "%.4f", single.avgCostToGreenUsd)}"
            }
            val mid = all.size / 2
            com.suarez.coder.evolution.GoldenEvalHarness
                .compareSuites("önceki-$mid", all.take(mid), "son-${all.size - mid}", all.drop(mid))
                .formatScorecard()
        }

    /** OpenRouter / DeepSeek canlı kredi bakiyesi + diğerleri için yerel defter kullanımı (5dk TTL önbellekli). */
    fun fetchProviderBalances(
        forceRefresh: Boolean = false,
        onResult: (List<com.suarez.coder.cost.ProviderBalanceClient.BalanceInfo>) -> Unit,
    ) {
        viewModelScope.launch {
            val entries = withContext(Dispatchers.IO) { ledger.readAll() }
            val byProv =
                entries.groupBy { e ->
                    val m = e.model.lowercase()
                    when {
                        m.startsWith("gemini/") || (m.contains("gemini") && !m.contains("/")) -> com.suarez.coder.data.Provider.GEMINI

                        m.startsWith("deepseek/") || (m.contains("deepseek") && !m.contains("/")) -> com.suarez.coder.data.Provider.DEEPSEEK

                        m.startsWith("anthropic/") || m.startsWith("claude") -> com.suarez.coder.data.Provider.ANTHROPIC

                        m.startsWith("qwen/") || m.startsWith("qwen") -> com.suarez.coder.data.Provider.QWEN

                        m.startsWith("nvidia_nim/") ||
                            (
                                settings.nvidiaNimKey.isNotBlank() &&
                                    (m.startsWith("nvidia/") || m.startsWith("meta/") || m.startsWith("deepseek-ai/"))
                            ) -> com.suarez.coder.data.Provider.NVIDIA_NIM

                        m.startsWith("aws_bedrock/") || m.startsWith("bedrock/") -> com.suarez.coder.data.Provider.AWS_BEDROCK

                        m.startsWith("azure_ai/") || m.startsWith("azure/") -> com.suarez.coder.data.Provider.AZURE_AI

                        else -> com.suarez.coder.data.Provider.OPENROUTER
                    }
                }
            val list =
                com.suarez.coder.data.Provider.entries.map { p ->
                    val spent = byProv[p]?.sumOf { it.usd } ?: 0.0
                    com.suarez.coder.cost.ProviderBalanceClient.fetchBalance(
                        provider = p,
                        apiKey = settings.keyFor(p),
                        localSpentUsd = spent,
                        forceRefresh = forceRefresh,
                    )
                }
            providerBalances = list
            onResult(list)
        }
    }

    /** Cloud Run GitHub webhook tarafından VPS'e iletilen son tetikleme olaylarını getirir. */
    suspend fun fetchWebhookEvents(limit: Int = 20): List<String> =
        withContext(Dispatchers.IO) {
            agent.tools.hotBackend().fetchWebhookEvents(limit)
        }

    /** Webhook olaylarını VPS'ten çekip sohbet uyarısı ve sistem bildirimi olarak günceller. */
    fun refreshWebhookEvents(onStatus: ((String) -> Unit)? = null) {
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
    fun syncResearchSkills(onStatus: (String) -> Unit) {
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
    fun sendBotRoomMention(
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
    fun increaseBotWalletLimit(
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
    fun triggerBriefingNotificationNow() {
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
    fun triggerAutofixNow(onStatus: (String) -> Unit) {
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

    fun dismissWebhookEvents() {
        webhookEvents = emptyList()
    }

    fun resolveWebhookEvent(summary: String) {
        webhookEvents = webhookEvents.filterNot { it == summary }
        send("Şu GitHub webhook olayını teşhis et ve çöz:\n$summary")
    }

    suspend fun costBreakdown(): CostBreakdown =
        withContext(Dispatchers.IO) {
            // Evolution runs bill outside the chat; they appear as their own role.
            val evo =
                evoStore.log().filter { it.costUsd > 0 }.map {
                    com.suarez.coder.cost
                        .LedgerEntry(it.at, "evolution", "(öz-gelişim)", "evolution", settings.evoModel, 0, 0, 0, it.costUsd)
                }
            Ledger.aggregate(ledger.readAll() + evo)
        }

    data class DailyFinOpsPoint(
        val dayLabel: String,
        val costUsd: Double,
        val cacheHitRate: Float,
    )

    suspend fun dailyFinOpsHistory(days: Int = 7): List<DailyFinOpsPoint> =
        withContext(Dispatchers.IO) {
            val safeDays = days.coerceIn(1, 30)
            val entries =
                ledger.readAll() +
                    evoStore.log().filter { it.costUsd > 0 }.map {
                        LedgerEntry(it.at, "evolution", "(öz-gelişim)", "evolution", settings.evoModel, 0, 0, 0, it.costUsd)
                    }
            val cal =
                java.util.Calendar.getInstance().apply {
                    set(java.util.Calendar.HOUR_OF_DAY, 0)
                    set(java.util.Calendar.MINUTE, 0)
                    set(java.util.Calendar.SECOND, 0)
                    set(java.util.Calendar.MILLISECOND, 0)
                }
            val dayLabels = arrayOf("Paz", "Pzt", "Sal", "Çar", "Per", "Cum", "Cmt")
            val buckets = ArrayList<Triple<Long, Long, String>>(safeDays)
            cal.add(java.util.Calendar.DAY_OF_YEAR, -(safeDays - 1))
            repeat(safeDays) {
                val start = cal.timeInMillis
                val dow = cal.get(java.util.Calendar.DAY_OF_WEEK) - 1
                val label = dayLabels[dow.coerceIn(0, 6)]
                cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
                val end = cal.timeInMillis
                buckets += Triple(start, end, label)
            }
            buckets.map { (start, end, label) ->
                val dayEntries = entries.filter { it.at in start until end }
                val usd = dayEntries.sumOf { it.usd }
                val calls = dayEntries.filter { it.role != "cache" && it.role != "decision" }
                val totalInput = calls.sumOf { it.input }
                val hit = if (totalInput > 0L) (calls.sumOf { it.cached }.toFloat() / totalInput.toFloat()).coerceIn(0f, 1f) else 0f
                DailyFinOpsPoint(dayLabel = label, costUsd = usd, cacheHitRate = hit)
            }
        }

    private fun currentDefaultTarget(): ChatSessionTarget {
        val profile = runCatching { settings.activeProfile() }.getOrNull()
        return ChatSessionTarget(
            repo = settings.contextRepo.ifBlank { settings.defaultRepo }.ifBlank { profile?.repo.orEmpty() },
            branch = settings.contextRef.ifBlank { settings.defaultBranch }.ifBlank { profile?.branch.orEmpty() },
            projectId = profile?.id?.ifBlank { null } ?: settings.activeProfileId,
        )
    }

    /** Loads an older session's repo from its index and fills missing branch/profile fields compatibly. */
    private fun targetForSession(sessionId: String): ChatSessionTarget {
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

    private fun setSessionTarget(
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

    private fun configureAgentTarget(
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

    private fun repoNow() = activeSessionTarget.repo.ifBlank { settings.contextRepo.ifBlank { settings.defaultRepo } }

    /** Aktif repo (Autopilot kartı / CI heal hook'u için). */
    fun autopilotRepoNow(): String = repoNow().trim()

    /** VPS yapılandırılmış mı? (sandboxUrl dolu ve ZERO_VPS_ACTIONS değil). */
    fun isVpsConfiguredForAutopilot(): Boolean =
        settings.executionMode != ExecutionMode.ZERO_VPS_ACTIONS && settings.sandboxUrl.isNotBlank()

    /** Autopilot istemcisi; yapılandırılmamışsa null. Token yalnızca istemci içinde kalır. */
    fun autopilotClientOrNull(): PersistentVpsRunnerClient? =
        if (isVpsConfiguredForAutopilot()) buildPersistentRunnerClient(settings.sandboxUrl.trim()) else null

    /**
     * Builds an autopilot heal request carrying the user's live credentials, mirroring how
     * [buildVpsCreateJobRequest] populates `/v2/jobs` payloads: `githubToken` from settings,
     * the active single-model endpoint (or the implementer binding) as `apiKey`/`baseUrl`/`model`,
     * and every resolved role binding (locked flags preserved) as `bindings`.
     * Secrets live only in the returned in-memory request; they are never logged or shown in UI.
     */
    fun buildAutopilotHealRequest(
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
    fun triggerAutopilotHealForPr(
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
                    baseBranch = "main",
                    log = "",
                    commitSha = pr.headSha,
                    source = "PR_CHECK",
                )
            val result = client.triggerAutopilotHeal(request)
            withContext(Dispatchers.Main) { onResult(result) }
        }
    }

    /** Gardener istemcisi; VPS yapılandırılmamışsa null. Token yalnızca istemci içinde kalır. */
    fun gardenerClientOrNull(): PersistentVpsRunnerClient? = autopilotClientOrNull()

    private fun gardenerSecrets(): List<String> = listOf(settings.githubToken, settings.sandboxToken).filter { it.isNotBlank() }

    private fun gardenerBaseBranch(): String = VpsBaseBranchResolver.resolve(settings.contextRef, settings.defaultBranch, null)

    /** Arka planda durum + son raporları yeniler; VPS yoksa sessizce döner, başlatmayı bloklamaz. */
    fun refreshGardener() {
        val client = gardenerClientOrNull() ?: return
        if (gardenerBusy) return
        viewModelScope.launch(Dispatchers.IO) {
            val status = runCatching { client.getGardenerStatus() }.getOrNull()
            val reports = runCatching { client.getGardenerReports(5) }.getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                if (status != null) gardenerStatus = status
                if (reports.isNotEmpty()) gardenerReports = reports
            }
        }
    }

    /** Seçili modla tarama başlatır; 409/422/502 sonuçları kısa Türkçe bildirime çevrilir. */
    fun runGardenerNow() {
        val client = gardenerClientOrNull()
        if (client == null) {
            gardenerNotice = "VPS bağlı değil."
            return
        }
        val repo = repoNow().trim()
        if (repo.isBlank()) {
            gardenerNotice = "Aktif repo seçili değil."
            return
        }
        if (gardenerBusy) return
        gardenerBusy = true
        gardenerNotice = ""
        viewModelScope.launch(Dispatchers.IO) {
            val result =
                runCatching {
                    client.runGardener(
                        repo = repo,
                        baseBranch = gardenerBaseBranch(),
                        mode = gardenerMode,
                        githubToken = settings.githubToken.trim().takeIf { it.isNotBlank() },
                        force = true,
                    )
                }.getOrElse {
                    PersistentVpsRunnerClient.GardenerRunResult(
                        status = "FAILED",
                        error = "VPS'e ulaşılamadı. Bağlantıyı kontrol edip tekrar deneyin.",
                    )
                }
            val notice = gardenerRunNotice(result, gardenerSecrets())
            withContext(Dispatchers.Main) {
                gardenerBusy = false
                gardenerNotice = notice
                result.report?.let { report ->
                    gardenerReports = listOf(report) + gardenerReports.filter { it.runId != report.runId }
                }
            }
            refreshGardener()
        }
    }

    fun pauseGardenerNow(reason: String = "Kokpit kill-switch") {
        val client = gardenerClientOrNull()
        if (client == null) {
            gardenerNotice = "VPS bağlı değil."
            return
        }
        if (gardenerBusy) return
        gardenerBusy = true
        viewModelScope.launch(Dispatchers.IO) {
            val ok = runCatching { client.pauseGardener(reason) }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                gardenerBusy = false
                gardenerNotice = if (ok) "Gardener duraklatıldı." else "Gardener duraklatılamadı."
            }
            refreshGardener()
        }
    }

    fun resumeGardenerNow() {
        val client = gardenerClientOrNull()
        if (client == null) {
            gardenerNotice = "VPS bağlı değil."
            return
        }
        if (gardenerBusy) return
        gardenerBusy = true
        viewModelScope.launch(Dispatchers.IO) {
            val ok = runCatching { client.resumeGardener() }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                gardenerBusy = false
                gardenerNotice = if (ok) "Gardener devam ediyor." else "Gardener devam ettirilemedi."
            }
            refreshGardener()
        }
    }

    /** Loads the logged keys; on first use imports the costs of the existing chats once. */
    private fun initLedger() {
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

    private fun entryFor(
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

    private fun isMeteredNetwork(): Boolean =
        runCatching {
            val cm =
                getApplication<Application>().getSystemService(
                    android.content.Context.CONNECTIVITY_SERVICE,
                ) as? android.net.ConnectivityManager
            cm?.isActiveNetworkMetered == true
        }.getOrDefault(false)

    private fun isPowerSaveMode(): Boolean =
        runCatching {
            val pm = getApplication<Application>().getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
            pm?.isPowerSaveMode == true
        }.getOrDefault(false)

    /** Debounced, free countTokens preview of what the next request would cost. */
    fun onInputChanged(text: String) {
        previewJob?.cancel()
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

    suspend fun fetchModels(provider: Provider): List<String> {
        if (provider == Provider.NVIDIA_NIM) {
            return com.suarez.coder.llm.NvidiaNimProvider
                .fetchModels(settings, forceRefresh = true)
        }
        if (provider == Provider.AWS_BEDROCK) {
            val baseUrl = settings.awsBedrockBaseUrl.ifBlank { com.suarez.coder.llm.RoleBindingResolver.BEDROCK_MANTLE_DEFAULT_URL }
            val mantleClient =
                OpenAiCompatClient(
                    name = "AWS Bedrock",
                    baseUrl = baseUrl,
                    apiKey =
                        com.suarez.coder.llm.CredentialPoolManager
                            .pickKey(Provider.AWS_BEDROCK, settings.awsBedrockKey),
                    model = settings.awsBedrockModel,
                    provider = Provider.AWS_BEDROCK,
                    keyPoolRaw = settings.awsBedrockKey,
                )
            val mantle =
                runCatching { mantleClient.listModels() }.getOrElse {
                    runCatching { agent.client(agent.singleRef(Provider.AWS_BEDROCK)).listModels() }.getOrDefault(emptyList())
                }
            val region =
                com.suarez.coder.llm.BedrockModelCatalog
                    .resolveRegion(settings.awsBedrockBaseUrl)
            val discovered =
                runCatching {
                    com.suarez.coder.llm.BedrockModelCatalog.fetch(
                        region = region,
                        apiKey = settings.awsBedrockKey,
                    )
                }.getOrElse { e ->
                    if (e is CancellationException) throw e
                    com.suarez.coder.llm.BedrockModelCatalog
                        .Discovery(emptyList(), emptyList())
                }
            return com.suarez.coder.llm.BedrockModelCatalog.merge(
                mantle,
                discovered.foundationModelIds,
                discovered.inferenceProfileIds,
                com.suarez.coder.llm.ModelPresetRegistry.BEDROCK_CURATED_MODELS,
            )
        }
        val client = agent.client(agent.singleRef(provider))
        if (provider != Provider.OPENROUTER || client !is OpenAiCompatClient) return client.listModels()
        // OpenRouter lists hundreds of models with prices: keep those that can call tools and remember their prices.
        val allModels = withContext(Dispatchers.IO) { OpenRouterCatalog.parse(client.modelsBody()) }
        if (allModels.isNotEmpty()) {
            Pricing.registerDynamicPrices(allModels.associate { it.id to it.price })
        }
        val models = allModels.filter { it.tools }
        settings.openrouterMeta = OpenRouterCatalog.toMeta(models)
        return models.map { it.id }.sorted()
    }

    /** Stores fetched models; picks architect/editor defaults by price when the current ones are not available. */
    fun mergeCatalog(
        p: Provider,
        models: List<String>,
    ) {
        val prefix = p.name.lowercase() + "/"
        settings.modelCatalog = settings.modelCatalog.filter { !it.startsWith(prefix) } + models.map { prefix + it }
        settings.catalogAt = System.currentTimeMillis()
        when (p) {
            Provider.AWS_BEDROCK -> settings.awsBedrockCatalog = models
            Provider.AZURE_AI -> settings.azureAiCatalog = models
            else -> Unit
        }
        // The user's choices are never replaced by a list refresh; only empty roles get a sensible default.
        if (p == Provider.GEMINI && models.isNotEmpty()) {
            if (settings.architectModel.isBlank()) {
                (models.firstOrNull { it == "gemini-4-neon" } ?: models.firstOrNull { it.contains("pro") })?.let {
                    settings.architectModel =
                        prefix + it
                }
            }
            if (settings.editorModel.isBlank()) {
                models
                    .filter { it.contains("flash") && !it.contains("tts") && !it.contains("image") && !it.contains("live") }
                    .minByOrNull { Pricing.blended(agent.price(it)) }
                    ?.let { settings.editorModel = prefix + it }
            }
        }
        refreshSettings()
    }

    var catalogStatus by mutableStateOf<String?>(null)
        private set

    private fun isRobolectricRuntime(): Boolean = "robolectric".equals(android.os.Build.FINGERPRINT, ignoreCase = true)

    /** Fetches model lists from every provider that has a key, so both dropdowns can mix providers. */
    fun refreshCatalog(quiet: Boolean = false) {
        viewModelScope.launch {
            if (!isRobolectricRuntime()) {
                PricingCatalogSync.launchBackgroundSync(
                    scope = viewModelScope,
                    cacheFile = File(getApplication<Application>().filesDir, "pricing_catalog_cache.json"),
                    forceRefresh = !quiet,
                )
            }
            if (quiet && Provider.entries.none { settings.keyFor(it).isNotBlank() }) return@launch
            val parts = ArrayList<String>()
            for (p in Provider.entries) {
                val hasKey = settings.keyFor(p).isNotBlank()
                if (!hasKey) continue
                parts +=
                    runCatching { fetchModels(p).also { mergeCatalog(p, it) }.size.let { "${p.label}: $it" } }
                        .getOrElse { "${p.label}: hata" }
            }
            if (!quiet) catalogStatus = if (parts.isEmpty()) "Önce API anahtarı girin" else parts.joinToString(", ")
            checkPrices()
        }
    }

    /** Pings a single configured provider using its current default model. */
    suspend fun testProviderConnection(provider: Provider): String {
        if (provider == Provider.NVIDIA_NIM) {
            return com.suarez.coder.llm.NvidiaNimProvider
                .testConnection(settings)
        }
        return agent.ping(agent.singleRef(provider))
    }

    /** Pings the single, architect, editor and any configured role/NVIDIA NIM models. */
    suspend fun testConnections(): String {
        val roleRefs =
            com.suarez.coder.data.AgentRole.entries.mapNotNull { role ->
                val r =
                    com.suarez.coder.llm.RoleBindingResolver
                        .resolve(settings, role)
                        .ref
                if (settings.keyFor(r.provider).isNotBlank()) r else null
            }
        val nimRef = if (settings.nvidiaNimKey.isNotBlank()) listOf(agent.singleRef(Provider.NVIDIA_NIM)) else emptyList()
        val bedrockRef = if (settings.awsBedrockKey.isNotBlank()) listOf(agent.singleRef(Provider.AWS_BEDROCK)) else emptyList()
        val azureRef = if (settings.azureAiKey.isNotBlank()) listOf(agent.singleRef(Provider.AZURE_AI)) else emptyList()
        val refs =
            (
                listOf(
                    agent.singleRef(),
                    agent.architectRef(),
                    agent.editorRef(),
                ) + roleRefs + nimRef + bedrockRef + azureRef
            ).distinctBy {
                it.key
            }
        return refs.map { agent.ping(it) }.joinToString("\n")
    }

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

    private val spanStore =
        com.suarez.coder.agent
            .SpanStore(File(app.filesDir, "chats/spans"))
    var timeline by mutableStateOf<List<com.suarez.coder.agent.Span>>(emptyList())
        private set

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

    private fun save(
        now: Boolean = false,
        target: ChatSessionTarget? = null,
    ) = saver.save(currentSessionId, messages, now, target)

    private fun saveSession(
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

    // ---- Pinned Live LLM Council ("Konsey") Actions ----

    fun konseyModelOptions(): List<ModelRef> = KonseyConfigSeeder.allSelectableModels(settings, modelOptions())

    fun konseyProviderConfigured(provider: Provider): Boolean = settings.keyFor(provider).isNotBlank()

    fun konseyListPreview(): String {
        val state = konseyState
        val chairman = konseyConfig.chairmanLabel()
        return when {
            state.isDebateActive -> {
                val speaker = state.activeSpeakerName?.takeIf { it.isNotBlank() }
                val roundTag =
                    if (state.currentRound > 0 && state.targetRounds > 0) {
                        "Tur ${state.currentRound}/${state.targetRounds}"
                    } else {
                        null
                    }
                when {
                    roundTag != null && speaker != null -> "Tartışma sürüyor · $roundTag · $speaker..."
                    roundTag != null -> "Tartışma sürüyor · $roundTag..."
                    speaker != null -> "Tartışma sürüyor · $speaker..."
                    else -> "Tartışma sürüyor..."
                }
            }

            state.latestVerdict?.consensusState == ConsensusState.DRAFT_VERDICT -> {
                "Başkan kararı onay bekliyor · $chairman"
            }

            state.latestVerdict?.consensusState == ConsensusState.REVISION_REQUESTED -> {
                "Revize bekleniyor · Başkan: $chairman"
            }

            state.latestVerdict?.consensusState == ConsensusState.APPROVED -> {
                "Mutabık kalındı · ${konseyConfig.seats.size} üye · Başkan: $chairman"
            }

            else -> {
                "${konseyConfig.seats.size} üye hazır · Başkan: $chairman"
            }
        }
    }

    fun openKonsey() {
        konseyOpen = true
        if (konseyState.unreadCount > 0) {
            val cleared = konseyState.copy(unreadCount = 0)
            konseyState = cleared
            konseyOrchestrator?.clearUnread()
            viewModelScope.launch(Dispatchers.IO) { runCatching { konseyStore.save(cleared) } }
        }
    }

    fun closeKonsey() {
        konseyOpen = false
    }

    fun updateKonseyConfig(next: KonseyConfig) {
        val safe = next.sanitized()
        settings.konseyConfigJson = safe.toJson()
        konseyConfig = safe
    }

    fun resetKonseyConfigAutoSeed() {
        settings.konseyConfigJson = ""
        konseyConfig = KonseyConfigSeeder.resolveOrSeed(settings)
    }

    private fun ensureKonseyOrchestrator(): LiveCouncilOrchestrator {
        val existing = konseyOrchestrator
        if (existing != null) return existing
        val created =
            LiveCouncilOrchestrator(
                clientFactory =
                    CouncilClientFactory { ref ->
                        val override = konseyClientFactoryOverride
                        if (override != null) {
                            override.create(ref)
                        } else {
                            if (settings.keyFor(ref.provider).isBlank()) {
                                throw LlmException("${ref.provider.label} API anahtarı ayarlı değil.")
                            }
                            val orModels = OpenRouterCatalog.fromMeta(settings.openrouterMeta)
                            val baseClient = RoleBindingResolver.buildClient(settings, ref, orModels)
                            if (botRateLimiter.isFreeModel(ref.model)) {
                                object : LlmClient {
                                    override val model: String = baseClient.model

                                    override suspend fun complete(
                                        system: String,
                                        history: List<ChatMessage>,
                                        tools: List<ToolSpec>,
                                        options: CallOptions,
                                    ): LlmResponse {
                                        botRateLimiter.acquire(ref.model)
                                        return baseClient.complete(system, history, tools, options)
                                    }

                                    override suspend fun listModels(): List<String> = baseClient.listModels()
                                }
                            } else {
                                baseClient
                            }
                        }
                    },
                priceLookup =
                    CouncilPriceLookup { modelId ->
                        val orPrice = OpenRouterCatalog.fromMeta(settings.openrouterMeta)[modelId]?.price
                        orPrice ?: Pricing.priceFor(modelId, Pricing.parseOverrides(settings.priceOverrides))
                    },
                onCallRecorded = { ref, roleTag, usage, usd ->
                    val entry =
                        LedgerEntry(
                            at = System.currentTimeMillis(),
                            session = "konsey",
                            repo = repoNow(),
                            role = "konsey-$roleTag",
                            model = ref.key,
                            input = usage.input,
                            cached = usage.cached,
                            output = usage.output + usage.thoughts,
                            usd = usd,
                        )
                    viewModelScope.launch(Dispatchers.IO) {
                        runCatching { ledger.append(listOf(entry)) }
                    }
                },
                initialState = konseyState,
            )
        konseyOrchestrator = created
        konseyCollectJob?.cancel()
        konseyCollectJob =
            viewModelScope.launch {
                var lastPersistedSig = ""
                created.state.collect { next ->
                    val prevUnread = konseyState.unreadCount
                    val addedCount = (next.messages.size - lastSeenKonseyMsgCount).coerceAtLeast(0)
                    val newMemberOrVerdict =
                        if (addedCount > 0) {
                            next.messages.takeLast(addedCount).count {
                                it.kind == KonseyMessageKind.MEMBER_ROUND_1 ||
                                    it.kind == KonseyMessageKind.MEMBER_ROUND_2 ||
                                    it.kind == KonseyMessageKind.MEMBER_REVISION ||
                                    it.kind == KonseyMessageKind.CHAIRMAN_VERDICT
                            }
                        } else {
                            0
                        }
                    lastSeenKonseyMsgCount = next.messages.size
                    val effectiveUnread =
                        if (konseyOpen) {
                            0
                        } else {
                            (prevUnread + newMemberOrVerdict).coerceAtLeast(next.unreadCount)
                        }
                    val published = next.copy(unreadCount = effectiveUnread)
                    konseyState = published
                    val sig =
                        "${published.agendaId}:${published.phase.name}:${published.currentRound}:${published.targetRounds}:" +
                            "${published.messages.size}:${published.stats.callsCount}:${published.stats.totalCachedTokens}:" +
                            "${published.latestVerdict?.consensusState?.name}:${published.latestVerdict?.sentToKodcuMissionId}:${published.unreadCount}"
                    if (sig != lastPersistedSig) {
                        lastPersistedSig = sig
                        launch(Dispatchers.IO) { runCatching { konseyStore.save(published) } }
                    }
                }
            }
        return created
    }

    fun sendKonseyMessage(text: String) {
        val docBlocks = pendingDocBlocks()
        val clean =
            (text.trim() + if (docBlocks.isNotEmpty()) "\n\n" + docBlocks.joinToString("\n\n") else "")
                .trim()
        if (clean.isBlank()) return
        clearPendingDocs()
        val orch = ensureKonseyOrchestrator()
        if (konseyRunJob?.isActive == true) {
            orch.injectUserIntervention(clean)
            return
        }
        val revTargetId = konseyRevisionTargetVerdictId
        if (revTargetId != null) {
            konseyRevisionTargetVerdictId = null
            val configSnapshot = konseyConfig.sanitized()
            konseyRunJob =
                viewModelScope.launch(Dispatchers.IO) {
                    orch.runRevisionRound(revTargetId, clean, configSnapshot)
                }
            return
        }
        val configSnapshot = konseyConfig.sanitized()
        konseyRunJob =
            viewModelScope.launch(Dispatchers.IO) {
                orch.runDebate(clean, configSnapshot)
            }
    }

    fun toggleKonseyPause() {
        val orch = ensureKonseyOrchestrator()
        if (konseyState.paused) orch.resumeDebate() else orch.pauseDebate()
    }

    fun requestKonseyChairmanNow() {
        ensureKonseyOrchestrator().requestChairmanNow()
    }

    fun extendKonseyByOneRound() {
        val orch = ensureKonseyOrchestrator()
        if (konseyRunJob?.isActive == true) {
            orch.requestExtraRound()
            return
        }
        val state = konseyState
        if (state.agendaId.isBlank() || state.topic.isBlank()) return
        if (state.latestVerdict?.consensusState == ConsensusState.APPROVED) return
        konseyRevisionTargetVerdictId = null
        val configSnapshot = konseyConfig.sanitized()
        konseyRunJob =
            viewModelScope.launch(Dispatchers.IO) {
                orch.extendOneMoreRound(configSnapshot)
            }
    }

    fun stopKonseyDebate() {
        konseyRunJob?.cancel()
        konseyRunJob = null
        konseyOrchestrator?.markStopped()
        val settledPhase = if (konseyState.latestVerdict != null) KonseyPhase.COMPLETE else KonseyPhase.IDLE
        val next =
            konseyState.copy(
                phase = settledPhase,
                activeSpeakerName = null,
                activeSpeakerModel = null,
                activeSpeakerPreview = "",
                paused = false,
            )
        konseyState = next
        viewModelScope.launch(Dispatchers.IO) { runCatching { konseyStore.save(next) } }
    }

    fun clearKonseyAgenda() {
        konseyRunJob?.cancel()
        konseyRunJob = null
        konseyRevisionTargetVerdictId = null
        lastSeenKonseyMsgCount = 0
        konseyOrchestrator?.clearAgenda()
        konseyState = KonseyState()
        viewModelScope.launch(Dispatchers.IO) { runCatching { konseyStore.clear() } }
    }

    fun approveKonseyVerdict(verdictId: String): ChairmanVerdict? {
        val orchUpdated = konseyOrchestrator?.approveVerdict(verdictId)
        val approved =
            orchUpdated ?: konseyState.latestVerdict
                ?.takeIf { it.verdictId == verdictId }
                ?.copy(consensusState = ConsensusState.APPROVED)
                ?: konseyState.messages
                    .lastOrNull { it.verdict?.verdictId == verdictId }
                    ?.verdict
                    ?.copy(consensusState = ConsensusState.APPROVED)
                ?: return null
        val nextState =
            konseyState.copy(
                messages =
                    konseyState.messages.map { m ->
                        if (m.verdict?.verdictId == verdictId) m.copy(verdict = approved) else m
                    },
                latestVerdict = if (konseyState.latestVerdict?.verdictId == verdictId) approved else konseyState.latestVerdict,
            )
        konseyState = nextState
        val repo = repoNow()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { konseyStore.save(nextState) }
            runCatching {
                com.suarez.coder.memory.MemoryRuntime
                    .semanticMemoryHub(getApplication())
                    .archiveArchitecturalDecision(
                        repoKey = repo,
                        title = "Konsey Kararı: ${approved.topic.take(90)}",
                        summary = "${approved.recommendation}\n\nUzlaşma: ${approved.consensusSummary}",
                        id = "konsey-${approved.verdictId}",
                    )
            }
        }
        return approved
    }

    fun startKonseyRevision(verdictId: String) {
        konseyOrchestrator?.markRevisionRequested(verdictId)
        val nextState =
            konseyState.copy(
                messages =
                    konseyState.messages.map { m ->
                        val v = m.verdict
                        if (v != null && v.verdictId == verdictId) {
                            m.copy(verdict = v.copy(consensusState = ConsensusState.REVISION_REQUESTED))
                        } else {
                            m
                        }
                    },
                latestVerdict =
                    konseyState.latestVerdict?.let { v ->
                        if (v.verdictId == verdictId) v.copy(consensusState = ConsensusState.REVISION_REQUESTED) else v
                    },
            )
        konseyState = nextState
        konseyRevisionTargetVerdictId = verdictId
        viewModelScope.launch(Dispatchers.IO) { runCatching { konseyStore.save(nextState) } }
    }

    fun cancelKonseyRevision() {
        konseyRevisionTargetVerdictId = null
    }

    fun sendKonseyVerdictToKodcu(
        verdictId: String,
        onDispatched: ((BotMission) -> Unit)? = null,
    ) {
        val currentVerdict =
            konseyState.latestVerdict?.takeIf { it.verdictId == verdictId }
                ?: konseyState.messages.lastOrNull { it.verdict?.verdictId == verdictId }?.verdict
                ?: return
        val existingMissionId = currentVerdict.sentToKodcuMissionId
        if (!existingMissionId.isNullOrBlank()) {
            viewModelScope.launch(Dispatchers.IO) {
                val existing = botQueueStore.get(existingMissionId)
                if (existing != null) {
                    withContext(Dispatchers.Main) { onDispatched?.invoke(existing) }
                }
            }
            return
        }
        val approved =
            if (currentVerdict.consensusState != ConsensusState.APPROVED) {
                approveKonseyVerdict(verdictId) ?: currentVerdict.copy(consensusState = ConsensusState.APPROVED)
            } else {
                currentVerdict
            }
        val repo = repoNow()
        viewModelScope.launch(Dispatchers.IO) {
            val bots = botProfileStore.all()
            val kodcu =
                (
                    bots.firstOrNull { it.handle.equals("@kodcu", ignoreCase = true) }
                        ?: bots.firstOrNull { !it.readOnly }
                )?.sanitized()
                    ?: return@launch
            val safeKodcu = kodcu.copy(allowAutoMerge = false).sanitized()
            val missionRepo = repo.ifBlank { safeKodcu.defaultRepo }
            val prompt = KonseyConfigSeeder.buildKodcuMissionPrompt(approved)
            val mission =
                BotMission(
                    botId = safeKodcu.id,
                    userIdea = prompt,
                    status = BotMissionStatus.QUEUED,
                    repo = missionRepo,
                    branchName = "${safeKodcu.branchPrefix}konsey-${approved.verdictId.take(6)}",
                    decisionLog =
                        listOf(
                            SupervisorDecision(
                                type = SupervisorDecisionType.CONTINUE,
                                summary = "Konsey onaylı karar (${approved.chairmanDisplayName}) @kodcu'ya atandı (allowAutoMerge=false).",
                            ),
                        ),
                )
            botQueueStore.enqueue(mission)
            botMailbox.post(
                toBotId = safeKodcu.id,
                fromBotId = "konsey",
                body = prompt,
                missionId = mission.missionId,
            )
            val updatedVerdict =
                konseyOrchestrator?.markSentToKodcu(verdictId, mission.missionId)
                    ?: approved.copy(consensusState = ConsensusState.APPROVED, sentToKodcuMissionId = mission.missionId)
            val nextState =
                konseyState.copy(
                    messages =
                        konseyState.messages.map { m ->
                            if (m.verdict?.verdictId == verdictId) m.copy(verdict = updatedVerdict) else m
                        },
                    latestVerdict = if (konseyState.latestVerdict?.verdictId == verdictId) updatedVerdict else konseyState.latestVerdict,
                )
            runCatching { konseyStore.save(nextState) }
            withContext(Dispatchers.Main) {
                konseyState = nextState
                createBotChatSession(
                    linkedChatId = mission.linkedChatId,
                    userIdea = approved.topic,
                    brief = prompt,
                    repo = missionRepo,
                    branch = mission.branchName,
                )
                botsVersion++
                onDispatched?.invoke(mission)
            }
            botPool.kick()
        }
    }

    /** Activity onStop: gecikmeli (debounce) kayıtları beklemeden diske yazar. */
    fun flushPendingSaves() {
        saver.flushOnTeardown()
    }

    override fun onCleared() {
        cancelAutoNpuIndex()
        konseyRunJob?.cancel()
        konseyCollectJob?.cancel()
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
        private val VPS_STEP_REGEX = Regex("""(?:^|\b)(?:ad[ıi]m|step|tur)(?=\s|#)\s*#?\s*(\d+)\b""", RegexOption.IGNORE_CASE)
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
