package com.suarez.coder.ui

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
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
import java.io.File
import java.util.Collections
import kotlin.coroutines.coroutineContext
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Self-evolution screen: owns its state (proposals, rules, A/B, sentinel, PR card) and its actions.
 * ChatViewModel keeps thin delegating properties so the screens are unchanged.
 */
class EvolutionController(private val host: Host) {
    /** The only things self-evolution needs from the chat screen. */
    interface Host {
        val scope: kotlinx.coroutines.CoroutineScope
        val app: Application
        val settings: com.suarez.coder.data.Settings
        val agent: com.suarez.coder.agent.Agent
        val evoStore: com.suarez.coder.evolution.EvolutionStore
        val evoProposalStore: com.suarez.coder.evolution.EvolutionProposalStore
        var botsVersion: Int
        fun refreshSettings()
        fun refreshSkills()
    }

    /** Self-evolution screen state. */
    var evoPending by mutableStateOf<PendingSelfPr?>(null)
    var evoParetoCandidates by mutableStateOf<List<com.suarez.coder.evolution.ParetoEvolutionGate.CandidateEvaluation>>(emptyList())
        internal set
    var evoMetaCandidates by mutableStateOf<List<com.suarez.coder.evolution.MetaEvolutionController.MetaCandidateRecord>>(emptyList())
        internal set
    var evoAlphaRecords by mutableStateOf<List<com.suarez.coder.evolution.AlphaEvolveKernelRunner.KernelRecord>>(emptyList())
        internal set
    var evoActiveProposals by mutableStateOf<List<com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal>>(emptyList())
        internal set
    var evoAutoRejectedProposals by mutableStateOf<List<com.suarez.coder.evolution.EvolutionAutoTriageJudge.AutoRejectedProposal>>(
        emptyList(),
    )
        internal set
    var evoOpenedPrs by mutableStateOf<List<com.suarez.coder.evolution.EvolutionProposalStore.OpenedEvolutionPr>>(emptyList())
        internal set
    var evoJudgeBusy by mutableStateOf(false)
        internal set
    var evoJudgeNote by mutableStateOf<String?>(null)
        internal set
    internal val proposalPrStates =
        LinkedHashMap<String, Pair<com.suarez.coder.evolution.EvolutionProposalStore.PrSubmissionStatus, String?>>()
    var evoClusters by mutableStateOf<List<com.suarez.coder.evolution.ErrorCluster>>(emptyList())
    var evoRules by mutableStateOf<List<com.suarez.coder.evolution.ScopedRule>>(emptyList())
    var evoCtg by mutableStateOf<List<com.suarez.coder.evolution.CostToGreenScorer.Score>>(emptyList())
        internal set
    var evoGeneral by mutableStateOf<List<com.suarez.coder.evolution.GeneralRule>>(emptyList())
        internal set
    var evoAb by mutableStateOf<com.suarez.coder.evolution.StrategyAbOptimizer.Report?>(null)
        internal set
    var evoSentinel by mutableStateOf<List<com.suarez.coder.evolution.SentinelReport>>(emptyList())
        internal set
    var evoGenomes by mutableStateOf<List<com.suarez.coder.evolution.FailureGenomeRecord>>(emptyList())
        internal set
    var evoCompiledGuards by mutableStateOf<List<com.suarez.coder.evolution.CompiledGuard>>(emptyList())
        internal set
    var evoHarnessTunes by mutableStateOf<List<com.suarez.coder.evolution.HarnessTuneProposal>>(emptyList())
        internal set
    var evoReplayReport by mutableStateOf<com.suarez.coder.evolution.ReplayBenchmarkReport?>(null)
        internal set
    var evoLog by mutableStateOf<List<EvolutionLogEntry>>(emptyList())
        internal set
    var evoStatus by mutableStateOf<String?>(null)
        internal set
    var evoBusy by mutableStateOf(false)
        internal set

    internal var evoSummaryCache by mutableStateOf<Map<String, String>>(emptyMap())

    fun refreshEvolution(autoJudge: Boolean = true) {
        with(host) {
        scope.launch(Dispatchers.IO) {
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
                            java.io.File(app.filesDir, "trajectories.jsonl"),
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
    }
    internal fun overlayProposalUiState(
        items: List<com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal>,
        judgeCache: Map<String, com.suarez.coder.evolution.EvolutionProposalStore.JudgeRecommendation>,
    ): List<com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal> = with(host) {
        items.map { item ->
            val prOverlay = synchronized(proposalPrStates) { proposalPrStates[item.proposalId] }
            item.copy(
                prStatus = prOverlay?.first ?: item.prStatus,
                prErrorMessage = prOverlay?.second ?: item.prErrorMessage,
                judgeRecommendation = judgeCache[item.proposalId] ?: item.judgeRecommendation,
            )
        }
    }
    internal fun hasConfiguredJudgeKey(): Boolean {
        return with(host) {
        val provider = resolveEvolutionJudgeRef(settings).provider
        return settings.keyFor(provider).isNotBlank()
    }
    }
    /** Katman 2 Tek Çağrılık Hakem: Katman 1'den geçen 1-2 ciddi adayı tek JSON çağrısında değerlendirir. */
    fun runEvolutionTriageJudgeNow(forceRejudge: Boolean = true) {
        with(host) {
        if (evoJudgeBusy) return
        scope.launch {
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
    }
    /** İnsan onayı kapısı: Hedef repoda gerçek dal + commit + Taslak PR (allowAutoMerge=false) açar; hatada kartı gizlemez. */
    fun approveEvolutionCandidate(candidateId: String) {
        with(host) {
        scope.launch {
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
    }
    /** Tüm motorlardan (V1, V2, V3, AlphaEvolve) gelen adayı anında listeden kaldırır ve kalıcı olarak reddeder. */
    fun rejectEvolutionCandidate(candidateId: String) {
        with(host) {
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

        scope.launch(Dispatchers.IO) {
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
    }
    internal fun findProposalById(candidateId: String): com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal? = with(host) {
        evoActiveProposals.firstOrNull {
            it.proposalId == candidateId ||
                it.rawCandidateId == candidateId ||
                it.rawCandidateId ==
                com.suarez.coder.evolution.EvolutionProposalStore
                    .stripSourcePrefix(candidateId)
        }
    }
    internal fun loadUnifiedById(candidateId: String): com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal? {
        return with(host) {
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
    }
    fun evoToggleCompiledGuard(
        id: String,
        enabled: Boolean,
    ) {
        with(host) {
        scope.launch(Dispatchers.IO) {
            evoStore.compiledGuards.setEnabled(id, enabled)
            refreshEvolution()
        }
    }
    }
    fun evoApplyHarnessTune(id: String) {
        with(host) {
        scope.launch(Dispatchers.IO) {
            val updated = evoStore.harnessTuner.applyProposal(id, settings.modelPresetOverrides)
            if (updated != null) {
                settings.modelPresetOverrides = updated
                evoStore.addLog(EvoTier.HARNESS, "Koşum ayarı onaylandı (\$0): $id")
                withContext(Dispatchers.Main) { refreshSettings() }
            }
            refreshEvolution()
        }
    }
    }
    fun evoRunDeterministicNow() {
        with(host) {
        scope.launch(Dispatchers.IO) {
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
    }
    fun evoSummary(): Map<String, String> = with(host) {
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
    }
    /** "Son seansı şimdi değerlendir": ignores the switch and the cooldown, never the budget. */
    fun evoRunNow() {
        with(host) {
        if (evoBusy) return
        evoBusy = true
        scope.launch {
            val msg =
                runCatching {
                    withContext(Dispatchers.IO) {
                        EvolutionEngine(app, settings, evoStore).run(force = true) { s ->
                            scope.launch {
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
    }
    fun evoUndo(entry: EvolutionLogEntry) {
        with(host) {
        val prev = entry.undo ?: return
        scope.launch(Dispatchers.IO) {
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
                                File(app.filesDir, "skills"),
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
    }
    suspend fun evoPrFiles(): List<String> = with(host) {
        evoPending
            ?.let { p ->
                withContext(Dispatchers.IO) {
                    runCatchingCancellable { agent.tools.github.pullRequestFiles(EvolutionGuard.SELF_REPO, p.number) }.getOrDefault(p.files)
                }
            }.orEmpty()
    }
    /** Merges the self-PR (squash), deletes its branch and waits for the release build so the APK can be installed. */
    fun evoMerge() {
        with(host) {
        val p = evoPending ?: return
        if (evoBusy) return
        evoBusy = true
        scope.launch {
            try {
                evoStatus = "PR #${p.number} merge ediliyor"
                // The same path as automatic merges: it records last_merge.json, which "roll back the last update"
                // and the crash-spike watch need (the old inline merge never wrote it, so rollback did nothing).
                val appVersion = runCatching { app.let { a -> a.packageManager.getPackageInfo(a.packageName, 0).longVersionCode } }.getOrDefault(0L)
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
    }
    /** Closes the self-PR, deletes its branch and never proposes the same topic again. */
    fun evoReject() {
        with(host) {
        val p = evoPending ?: return
        if (evoBusy) return
        evoBusy = true
        scope.launch {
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
    }
    fun evoDismissCluster(key: String) {
        with(host) {
        scope.launch(Dispatchers.IO) {
            evoStore.clusters.dismiss(key)
            refreshEvolution()
        }
    }
    }
    fun evoArchiveRule(id: String) {
        with(host) {
        scope.launch(Dispatchers.IO) {
            evoStore.scopedRules.archive(id)
            refreshEvolution()
        }
    }
    }
    fun evoRestoreRule(id: String) {
        with(host) {
        scope.launch(Dispatchers.IO) {
            evoStore.scopedRules.restore(id)
            refreshEvolution()
        }
    }
    }
    fun evoAddRule(
        globs: String,
        text: String,
    ) {
        with(host) {
        val repo = settings.contextRepo.ifBlank { settings.defaultRepo }.ifBlank { "local" }
        scope.launch(Dispatchers.IO) {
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
    }
    fun evoResetCtg() {
        with(host) {
        scope.launch(Dispatchers.IO) {
            evoStore.ctg.reset()
            refreshEvolution()
        }
    }
    }
    fun evoPinImplementer(modelId: String) {
        with(host) {
        settings.pinnedImplementer = if (settings.pinnedImplementer == modelId) "" else modelId
        refreshSettings()
    }
    }
    fun evoApproveSkill(name: String) {
        with(host) {
        scope.launch(Dispatchers.IO) {
            agent.tools.skills?.approve(name)
            withContext(Dispatchers.Main) {
                refreshSkills()
                refreshEvolution()
            }
        }
    }
    }
    fun evoResetAb() {
        with(host) {
        scope.launch(Dispatchers.IO) {
            com.suarez.coder.evolution
                .StrategyAbOptimizer(java.io.File(evoStore.dir, "ab.json"), settings.architectModel)
                .reset()
            refreshEvolution()
        }
    }
    }
    fun setAbEnabled(on: Boolean) {
        with(host) {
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
    }
    fun setSentinelEnabled(on: Boolean) {
        with(host) {
        settings.sentinelEnabled = on
        if (on) {
            com.suarez.coder.evolution.RepoSentinelWorker
                .schedule(app, settings.sentinelHours)
        } else {
            com.suarez.coder.evolution.RepoSentinelWorker
                .cancel(app)
        }
        refreshSettings()
    }
    }
    fun setSentinelHours(hours: Int) {
        with(host) {
        settings.sentinelHours = hours
        if (settings.sentinelEnabled) {
            com.suarez.coder.evolution.RepoSentinelWorker
                .schedule(app, settings.sentinelHours)
        }
        refreshSettings()
    }
    }
    fun setSentinelRepos(text: String) {
        with(host) {
        settings.sentinelRepos = text
        refreshSettings()
    }
    }
    fun setSentinelBudget(usd: Double) {
        with(host) {
        settings.sentinelBudget = usd
        refreshSettings()
    }
    }
    fun setSentinelDraft(on: Boolean) {
        with(host) {
        settings.sentinelDraft = on
        refreshSettings()
    }
    }
    /** Hides a merged PR card once its APK was offered. */
    fun evoDismiss() {
        with(host) {
        scope.launch(Dispatchers.IO) {
            evoStore.savePending(null)
            refreshEvolution()
        }
    }
    }

}
