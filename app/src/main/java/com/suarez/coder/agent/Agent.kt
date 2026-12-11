package com.suarez.coder.agent

import com.suarez.coder.context.ContextProvider
import com.suarez.coder.context.HistoryPruner
import com.suarez.coder.cost.Price
import com.suarez.coder.cost.Pricing
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.orchestrator.ContractDagRunner
import com.suarez.coder.orchestrator.MultiAgentOrchestrator
import com.suarez.coder.orchestrator.OrchestratorHooks
import com.suarez.coder.orchestrator.OrchestratorBase
import com.suarez.coder.orchestrator.OrchestratorMode
import com.suarez.coder.orchestrator.OrchestratorPlan
import com.suarez.coder.orchestrator.OrchestratorPlanner
import com.suarez.coder.orchestrator.PlanState
import com.suarez.coder.orchestrator.SequentialOrchestrator
import com.suarez.coder.orchestrator.TaskStatus
import com.suarez.coder.decision.DecisionChain
import com.suarez.coder.decision.DecisionClient
import com.suarez.coder.decision.DecisionProvider
import com.suarez.coder.decision.LocalRouter
import com.suarez.coder.decision.Route
import com.suarez.coder.decision.RoutingDecision
import com.suarez.coder.decision.SmartRouter
import com.suarez.coder.llm.AnthropicClient
import com.suarez.coder.llm.CacheRejectedException
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.GeminiClient
import com.suarez.coder.llm.LlmClient
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.OpenAiCompatClient
import com.suarez.coder.llm.OpenRouterCatalog
import com.suarez.coder.llm.OpenRouterModel
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.llm.ToolSpec
import com.suarez.coder.llm.Usage
import com.suarez.coder.tools.ToolRegistry
import com.suarez.coder.wheel.NpuImpactTelemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import org.json.JSONObject

/**
 * Machine-readable kind of a confirmation. Headless workers decide by kind, never by the (translatable) title text.
 */
enum class ConfirmKind { TOOL_PERMISSION, COMMIT, MERGE, BUDGET, CONTINUE_AFTER_FAILURE, SECURITY, COST, OTHER }

/** What the agent needs from the screen. */
interface AgentUi {
    fun update()
    suspend fun confirm(title: String, body: String, okText: String = "Onayla", cancelText: String = "Reddet"): Boolean

    /** Typed confirmation; screens show it like [confirm], workers override this to decide by [kind]. */
    suspend fun confirmKind(kind: ConfirmKind, title: String, body: String, okText: String = "Onayla", cancelText: String = "Reddet"): Boolean =
        confirm(title, body, okText, cancelText)
    /** What the agent is waiting for right now (shown with a running timer); null clears it. */
    fun status(text: String?) {}
    /** Live streamed assistant text preview; null clears it when the turn finishes. */
    fun streamText(text: String?) {}
    /** Step & active tool updates for the live chat progress indicator. */
    fun step(stepNumber: Int, toolName: String?) {}
    /** Notifies the UI whenever meaningful progress (file/test/stage) advances. */
    fun meaningfulProgress(atMs: Long) {}
}

/** How a bounded architect turn ended. */
sealed class ArchOutcome {
    /** The plan tool was called with a usable plan (its ToolResult is added by the caller). */
    data class Submitted(val call: ToolCall) : ArchOutcome()
    /** The architect handed the work to the executor (its ToolResult is added by the caller). */
    data class Delegated(val call: ToolCall, val instructions: String) : ArchOutcome()
    /** Answered in text: no code change needed. */
    object Answered : ArchOutcome()
    data class Unusable(val why: String) : ArchOutcome()
}

class Agent(val settings: Settings, private val filesDir: java.io.File? = null) {
    val tools = ToolRegistry(settings)
    val context = ContextProvider(settings, tools.github)
    /** Provider cache lifetime for the chat indicator and the DAG pacer. */
    val cacheTtl = com.suarez.coder.cost.CacheTtlTracker()
    /** Sıfır-maliyet şelale ve 429 soğutma yönlendiricisi (Mimar kilidine asla dokunmaz). */
    val waterfall = com.suarez.coder.cost.ZeroCostWaterfallRouter()
    /** Yazım sırasında ön-ısıtılan aday dosya yolları (Turn-0 sıralamasına eklenir). */
    @Volatile var prefetchedPaths: List<String> = emptyList()
    /** Depo bazlı hibrit hafıza deposu (app içinde MemoryRuntime ile paylaşılır). */
    var memoryStore: com.suarez.coder.memory.HybridMemoryStore? =
        filesDir?.let { com.suarez.coder.memory.HybridMemoryStore(java.io.File(it, "memory")) }
    /** Ortak 256-dim EmbeddingGemma 2 multimodal semantik hafıza (metin + kod + görsel). */
    var multimodalMemory: com.suarez.coder.memory.MultimodalSemanticMemory? =
        filesDir?.let { dir ->
            val embDir = com.suarez.coder.memory.OnDeviceEmbeddingManager.defaultDir(dir)
            com.suarez.coder.memory.MultimodalSemanticMemory(
                storeFile = com.suarez.coder.memory.MultimodalSemanticMemory.defaultFile(dir),
                embeddingManager = sharedEmbeddingManager(embDir),
            )
        }
    /** Faz 8B — Merkle-AST semantik önbelleği (CI-yeşil yamaları kaydedip $0 tekrar uygular). */
    val merkleAstCache = com.suarez.coder.cache.MerkleAstCache().also { c ->
        filesDir?.let { c.load(java.io.File(it, "merkle_ast_cache.json")) }
    }
    /** 3-Vitesli Semantik Tekerlek Topolojisi (Ring + Merkez NPU Spoke + Geri-Akış + Kısa Devre). */
    var wheelBus: com.suarez.coder.wheel.SemanticWheelBus = if (filesDir != null) {
        val embDir = com.suarez.coder.memory.OnDeviceEmbeddingManager.defaultDir(filesDir)
        val embMgr = sharedEmbeddingManager(embDir)
        com.suarez.coder.wheel.SemanticWheelBus(embeddingManager = embMgr)
    } else {
        com.suarez.coder.wheel.SemanticWheelBus()
    }
    /** L1/L2 Semantik Sanal Bellek Yönetim Birimi (`ToolRegistry.memoryMmu` ile paylaşılır). */
    val memoryMmu: com.suarez.coder.wheel.NpuVirtualMemoryMmu
        get() = tools.memoryMmu
    /** 3-Vites + Tur Bazlı Dinamik `thinking_level` Denetleyicisi. */
    val wheelController = com.suarez.coder.wheel.WheelGearAndThinkingController()
    /**
     * Cihaz genelinde tek NPU etki sayacı. Paralel ajanlar aynı JSON dosyasını paylaşır;
     * böylece NPU sekmesindeki tasarruf kartı bölünmez.
     */
    val npuImpact: NpuImpactTelemetry = NpuImpactTelemetry.shared(
        filesDir?.let { java.io.File(it, "npu_impact_telemetry.json") },
    )
    /** Baseline is captured before local Zero-VPS prefetch so the final delivery card includes its savings. */
    internal var npuImpactRunStartSnapshot: NpuImpactTelemetry.Snapshot? = null
    private var lastZeroVpsPrefetchKey: String? = null
    /** Canlı Tekerlek telemetrisi dinleyicisi (UI / ChatViewModel). */
    var onWheelTelemetry: ((com.suarez.coder.wheel.WheelTelemetrySnapshot) -> Unit)? = null

    @Volatile internal var wheelReadOnlyTurn: Boolean = true
    @Volatile internal var wheelSingleFilePatchTurn: Boolean = false
    @Volatile internal var wheelFirstCompileOrTestFail: Boolean = false
    @Volatile internal var wheelBackpressureActive: Boolean = false
    @Volatile internal var wheelRepeatedErrorCount: Int = 0
    @Volatile internal var wheelArchitectRecoveryActive: Boolean = false
    @Volatile internal var wheelPlanOrAuditTurn: Boolean = false
    @Volatile internal var wheelOuterParallelWorker: Boolean = false

    fun staticWheelPromptPrefix(): String = prompts.header()

    /** Deterministic one-line VPS toolkit note for Hybrid/VPS-aware prompts. Empty when uncached or read-only. */
    fun vpsToolkitPrefixLine(): String = prompts.vpsToolkitLine()

    fun wheelTelemetrySnapshot(): com.suarez.coder.wheel.WheelTelemetrySnapshot {
        val busStats = wheelBus.stats()
        val mmuStats = tools.memoryMmu.stats()
        val eff = wheelController.effortCounts()
        return com.suarez.coder.wheel.WheelTelemetrySnapshot(
            activeGear = wheelController.currentGear,
            activeNode = busStats.activeNode,
            l2PagedCount = mmuStats.totalPages,
            l2SavedChars = mmuStats.totalSavedChars,
            l2RecallHits = mmuStats.recallHits,
            hubEntriesCount = busStats.hubEntriesCount,
            hubRecallCount = busStats.hubRecallCount,
            backpressureCount = busStats.backpressureCount,
            shortCircuitBypassCount = busStats.shortCircuitBypassCount,
            effortLowCount = eff.low,
            effortMediumCount = eff.medium,
            effortHighCount = eff.high,
            effortXHighCount = eff.xHigh,
            lastEffort = eff.lastEffort,
            activeRing = wheelController.currentRing,
            parallelWorkerCount = wheelController.activeParallelWorkers,
            l1LockedFilesCount = mmuStats.activeFileLocks,
            l1LockConflictCount = mmuStats.lockConflicts,
            failureChordCount = busStats.failureChordCount,
            activePrefixHash = busStats.activePrefixHash,
            prefixCacheReuseRate = busStats.prefixCacheReuseRate,
            snapshotBroadcastCount = busStats.snapshotBroadcastCount,
            snapshotReuseCount = busStats.snapshotReuseCount,
        )
    }

    internal fun attachNpuImpact() {
        hybridCodeRetriever?.impactTelemetry = npuImpact
        wheelBus.impactTelemetry = npuImpact
        tools.memoryMmu.impactTelemetry = npuImpact
        tools.npuImpact = npuImpact
    }

    internal fun notifyWheelTelemetry() {
        val snap = wheelTelemetrySnapshot()
        runCatching { onWheelTelemetry?.invoke(snap) }
    }
    /** Faz 7A — Refleks kataloğu sağlayıcısı (aktif refleksleri $0 LLM-öncesi çalıştırır). */
    var reflexCatalogProvider: (() -> List<com.suarez.coder.reflex.ReflexCompiler.ReflexProgram>)? = null
    /** Ana sohbet kullanıcısının mevcut görev özeti (PinnedGoalAnchor ve TestIntegrityGuard için). */
    internal var activeUserGoal: String = ""
    @Volatile internal var activeLoopModelRef: ModelRef? = null
    internal fun activeModelRef(): ModelRef = activeLoopModelRef ?: editorRef()
    fun isFreeOrSmallModel(ref: ModelRef): Boolean = Companion.isFreeOrSmallModel(ref, settings)
    private val runCompletedSteps = ArrayList<String>()
    private val goalAnchor = com.suarez.coder.evolution.PinnedGoalAnchor()
    internal val speculativeStack by lazy {
        filesDir?.let { com.suarez.coder.evolution.SpeculativeCheckpointStack(java.io.File(it, "speculative"), tools) }
    }
    private var successfulTurnCount = 0
    private val lastCheckpointByBranch = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val steerQueue = java.util.concurrent.ConcurrentLinkedQueue<String>()

    init {
        if (filesDir != null) {
            val embDir = com.suarez.coder.memory.OnDeviceEmbeddingManager.defaultDir(filesDir)
            tools.memoryMmu = com.suarez.coder.wheel.NpuVirtualMemoryMmu(
                embeddingManager = sharedEmbeddingManager(embDir),
            )
        }
        wheelBus.memoryMmu = tools.memoryMmu
        attachNpuImpact()
        tools.subagentRunner = { tasks -> runParallelSubagents(tasks) }
        tools.swarmRunner = { repo, branch, base, message, tasks -> runParallelSwarm(repo, branch, base, message, tasks) }
        tools.criticJudge = { task, diff -> runCriticModel(task, diff) }
    }

    /** Karşıt eleştirmen: uygulayıcıdan farklı aileden ucuz bir model, düşük sıcaklık, yalnızca JSON. */
    private suspend fun runCriticModel(task: String, diff: String): String? {
        val catalog = settings.modelCatalog.mapNotNull { ModelRef.parse(it) }
            .filter { settings.keyFor(it.provider).isNotBlank() }
        if (catalog.isEmpty()) return null
        val implementer = editorRef()
        val pick = com.suarez.coder.qa.AdversarialCritic.select(implementer, catalog, architectRef().key)
        val ref = ModelRef(pick.provider, pick.modelId)
        if (settings.freeOnlyMode && !isFreeModel(ref)) return null
        val userGoal = liveHistory?.lastOrNull { it is ChatMessage.User && !it.isHarnessInternal }
            ?.let { (it as ChatMessage.User).text.take(800) }.orEmpty()
        val reply = callModel(
            history = liveHistory ?: ArrayList(),
            messages = listOf(ChatMessage.User(com.suarez.coder.qa.AdversarialCritic.prompt("$task\n$userGoal", diff))),
            ref = ref,
            role = "critic",
            system = "Bağımsız kod eleştirmeni. Yalnızca istenen JSON'u döndür.",
            toolSpecs = emptyList(),
            ui = liveUi ?: NoUi,
            useCache = false,
            maxOut = 1_500,
            jsonMode = true,
            temperature = pick.temperature,
        )
        return reply.text
    }
    fun steer(instruction: String) {
        val clean = instruction.trim()
        if (clean.isNotBlank()) steerQueue.offer(clean)
    }
    internal fun drainSteers(): List<String> {
        val out = ArrayList<String>()
        while (true) {
            val next = steerQueue.poll() ?: break
            out += next
        }
        return out
    }
    private fun loadReflexCatalog(): List<com.suarez.coder.reflex.ReflexCompiler.ReflexProgram> =
        reflexCatalogProvider?.invoke()
            ?: filesDir?.let { com.suarez.coder.reflex.ReflexCompiler.loadCatalog(java.io.File(it, "evolution/reflexes.json")) }.orEmpty()
    private val costToGreen = filesDir?.let { com.suarez.coder.evolution.CostToGreenScorer(java.io.File(it, "cost-to-green.json")) }
    private var watchdogProse = false
    val repoMaps = com.suarez.coder.repomap.RepoMapService(tools.github, filesDir)

    init {
        if (filesDir != null) {
            tools.skills = com.suarez.coder.skills.SkillRepository(
                java.io.File(filesDir, "skills"),
                listPaths = { repo -> tools.github.treeEntries(repo, null)?.second?.map { it.path } },
                readFile = { repo, path -> tools.github.readFileRaw(repo, path, null) },
            )
            tools.cloud = com.suarez.coder.cloudtools.CloudToolRunner(
                tools.github,
                com.suarez.coder.apk.ApkDownloader({ settings.githubToken }, java.io.File(filesDir, "cloud-tmp"), com.suarez.coder.llm.Http.client),
                java.io.File(filesDir, "cloud"),
                ciErrors = { repo, id -> tools.ciErrors(repo, id) },
            )
            tools.flaky = com.suarez.coder.ci.Flaky.Store(java.io.File(filesDir, "flaky.json"))
            tools.semantic = com.suarez.coder.context.SemanticIndex(tools.github, { r, ref -> tools.filteredTree(r, ref) },
                java.io.File(filesDir, "semantic"), { settings.geminiKey })
        }
        // Engelleyici (interception) kanca sırası sabittir ve bu sıra korunur:
        // CompiledGuardEngine → BotPolicyGateway → TestIntegrityGuard → ProofCarryingPatchGate.
        // Gözlemci (notification) kancaları asla ajan döngüsünü durdurmaz; hataları yutulur.
        // Tüm yürütme çağrıları WorkspaceExecutionSeam (VpsFirstExecutionSeam) üzerinden akar.
        tools.preCommit = { repo, branch, changes ->
            guards.supplyChain(repo, branch, changes) // no model call: cheapest first
            guards.differentialVerify(changes)
            guards.symbolContract(repo, branch, changes)
            guards.testIntegrity(changes)
            guards.impactRadius(changes)
            guards.architecturalImmunity(changes)
            guards.compiledGuards(repo, branch, changes)
            guards.atomicPatch(repo, branch, changes)
            guards.freeBestOfNVerify(repo, branch, changes)
            guards.freeCrossModelAudit(repo, branch, changes)
            guards.crossModelDiffVerify(repo, branch, changes)
            guards.selfReview(repo, branch, changes)
            guards.quickCheck(repo, branch, changes)
            guards.proofGate(repo, branch, changes)
            changes.forEach { (p, _, a) -> if (a != null) runCompletedFiles += p }
        }
        tools.github.commitGate = { repo, branch -> commitGateCheck(repo, branch) }
        tools.github.mergeGate = { repo, number -> mergeGateCheck(repo, number) }
        tools.beforeWrite = { repo, branch ->
            guards.checkpoint(repo, branch)
            speculativeStack?.let { st ->
                val activePaths = tools.readGate.readPaths().toList().take(8)
                if (activePaths.isNotEmpty()) {
                    lastCheckpointByBranch["$repo@$branch"] = st.push(activePaths, errorsBefore = 0)
                }
            }
        }
        tools.afterCommit = { repo, result, paths, newFiles ->
            runCatching { foresight.recordCommit(repo, result, paths, newFiles) }
            // SkillsSync: a committed .coder/skills/* file makes the repo skill cache stale and tells the agent how to
            // use the skill right now (the catalog itself is refreshed on the next request).
            if (com.suarez.coder.skills.SkillSync.touches(paths)) {
                runCatching { tools.skills?.invalidate(repo) }
                com.suarez.coder.skills.SkillSync.notice(paths)?.let { n -> if (!isEvolutionSession) liveHistory?.add(ChatMessage.Notice(n)) }
            }
        }
        tools.onCommittedDiffs = { _, _, staged ->
            var changed = false
            staged.forEach { (path, before, after) ->
                if (after == null) {
                    tools.dependencyGraph.remove(path)
                } else {
                    tools.symbolIndex.update(path, after.hashCode().toString(), after)
                }
                if (!isEvolutionSession && before != null && after != null && before != after &&
                    !path.endsWith(".md", true) && !path.endsWith(".json", true)
                ) {
                    merkleAstCache.recordVerified(before, after)
                    changed = true
                }
            }
            if (changed) filesDir?.let { merkleAstCache.save(java.io.File(it, "merkle_ast_cache.json")) }
        }
    }

    // ---- Run-scoped helpers: self-review, checkpoints, @-mentions, similar tasks, custom modes ----

    /** The conversation of the current run (hooks called from tools write their notices and costs here). */
    internal var liveHistory: MutableList<ChatMessage>? = null

    /**
     * Byte-stable prefix for one contract-DAG run: project context + repo map + locked contract.
     * Editor (`sharedPrefixSnapshot`) and blind-verifier calls reuse it so t2..tN hit t1's KV cache.
     * Cleared when the run finishes. Never includes a timestamp.
     */
    @Volatile var dagSharedPrefixSnapshot: String? = null
    internal var liveUi: AgentUi? = null
    @Volatile var activeWatchdog: ExecutionWatchdog? = null
        internal set
    internal val guards by lazy { CommitGuards(this) }
    internal val foresight by lazy { Foresight(this) }
    internal val cloudSkills by lazy { CloudSkills(this) }
    init { if (filesDir != null) tools.cloudOps = cloudSkills }
    /** Decision 1's difficulty for the current request (0..3), when routing produced one. */
    var lastComplexity: Double? = null
    internal fun filesDirOrNull() = filesDir
    internal fun architectSnapshot(): String? = snapshots["architect"]
    internal val safety by lazy { SafetyPolicy(this) }
    private val ciController by lazy { CiController(this) }
    private val requestContext by lazy { RequestContext(this) }
    private val prompts by lazy { AgentPrompts(this) }

    fun agentSystem() = prompts.agentSystem()
    fun architectSystem(hasMap: Boolean, singleShot: Boolean = false) = prompts.architectSystem(hasMap, singleShot)
    val editorSystem: String get() = prompts.editorSystem
    fun questionSystem() = prompts.questionSystem()
    fun securityQuestion(call: ToolCall, method: String?) = safety.securityQuestion(call, method)
    fun unattendedDenied(name: String, method: String?) = safety.unattendedDenied(name, method)
    /** Set by AgentBotWorker for read-only ResearcherBot so write flows and write tools are physically impossible. */
    var forcedReadOnly: Boolean = false
    var botProfile: com.suarez.coder.bots.BotProfile? = null

    /** Set by the app: a hint from similar successful earlier tasks, or null. */
    var similarFor: ((repo: String, request: String) -> String?)? = null
    /** CI error → fix memory (shared file; null without app storage). */
    val fixMemory: FixMemory? = filesDir?.let { FixMemory(java.io.File(it, "fixes.json")) }
    /** CI ders defteri: aynı hata tekrar gelince sınıf + çözüm ipucu (null depolama yoksa). */
    val ciKnowledge: com.suarez.coder.ci.CiKnowledgeBase? = filesDir?.let { com.suarez.coder.ci.CiKnowledgeBase(java.io.File(it, "ci-lessons.json")) }

    /** Harness v5: 1-hop çağrı grafiği bağlam paketleyicisi, Tier-2.5 MicroConsult ve telemetri kayıtçısı. */
    internal val callGraphBundler by lazy { com.suarez.coder.mesh.CallGraphContextBundler(tools.dependencyGraph, tools.symbolIndex) }
    internal val trajectoryRecorder: com.suarez.coder.mesh.DeterministicTrajectoryRecorder? =
        filesDir?.let { com.suarez.coder.mesh.DeterministicTrajectoryRecorder(java.io.File(it, "trajectories.jsonl")) }
    internal var semanticDecisionCache: com.suarez.coder.mesh.SemanticDecisionCache? =
        filesDir?.let { dir ->
            val embDir = com.suarez.coder.memory.OnDeviceEmbeddingManager.defaultDir(dir)
            com.suarez.coder.mesh.SemanticDecisionCache(
                storeFile = com.suarez.coder.mesh.SemanticDecisionCache.defaultFile(dir),
                similarityThreshold = evolved.double("mesh.similarity"),
                embeddingManager = sharedEmbeddingManager(embDir),
            )
        }
    internal var hybridCodeRetriever: com.suarez.coder.context.HybridCodeRetriever? =
        filesDir?.let { dir ->
            com.suarez.coder.context.HybridCodeRetriever(
                indexFile = com.suarez.coder.context.HybridCodeRetriever.defaultFile(dir),
            )
        }
    internal var semanticRouter: com.suarez.coder.decision.OnDeviceSemanticRouter? = null
    internal var visionEmbedder: com.suarez.coder.memory.OnDeviceVisionEmbedder? = null
    /** Ekran görüntüsü → Compose dosyası eşleştiricisi. Sistem önekine yazılmaz. */
    internal var npuVisualCodeMatcher: com.suarez.coder.context.NpuVisualCodeMatcher? = null
    internal var semanticMemoryHub: com.suarez.coder.memory.SemanticMemoryHub? =
        filesDir?.let { dir ->
            com.suarez.coder.memory.SemanticMemoryHub(
                storeFile = com.suarez.coder.memory.SemanticMemoryHub.defaultFile(dir),
            )
        }
    internal var lastCachedDecision: com.suarez.coder.mesh.SemanticDecisionCache.CacheHit? = null
    private var suppressClarificationForTurn: Boolean = false
    internal val microConsultChannel by lazy {
        com.suarez.coder.mesh.MicroConsultChannel { lockedId, surgicalPrompt ->
            val ref = ModelRef.parse(lockedId) ?: architectRef()
            val scratch = ArrayList<ChatMessage>()
            val reply = callModel(
                history = liveHistory ?: ArrayList(),
                messages = scratch + ChatMessage.User(surgicalPrompt),
                ref = ref,
                role = "architect",
                system = "Kilitli Mimar (Tier-2.5 MicroConsult): yalnızca kesin imza/düzeltme yönlendirmesi ver (<=250 token).",
                toolSpecs = emptyList(),
                ui = liveUi ?: NoUi,
                useCache = false,
                maxOut = com.suarez.coder.mesh.MicroConsultChannel.resolveMaxOutputTokens(ref.model, settings.maxOutArchitect),
                thinking = "high",
            )
            runMicroConsultUsed = true
            val cost = scratch.filterIsInstance<ChatMessage.UsageRecord>().sumOf { costOf(it) }
            com.suarez.coder.mesh.MicroConsultChannel.ConsultResult(
                resolved = reply.text.isNotBlank(),
                guidance = reply.text,
                lockedArchitectId = lockedId,
                promptChars = surgicalPrompt.length,
                costUsd = cost,
            )
        }
    }
    internal var runRiskScore = 0
    internal var runMicroConsultUsed = false
    internal var runCostBreakerTripped = false
    internal val runCompletedFiles = LinkedHashSet<String>()
    internal val runFailedDigests = ArrayList<String>()

    /** True when [ref] is a free model (`:free` tag, NVIDIA NIM free tier, or $0 input/output price). */
    fun isFreeModel(ref: ModelRef): Boolean =
        com.suarez.coder.llm.RoleBindingResolver.isFreeEndpoint(settings, ref.provider, ref.model)

    /** Available free models with configured API keys from catalog, OpenRouter metadata and NVIDIA NIM. */
    fun freeCandidates(): List<ModelRef> {
        val fromCatalog = settings.modelCatalog.mapNotNull { ModelRef.parse(it) }
        val fromOr = openRouterModels().keys.map { ModelRef(Provider.OPENROUTER, it) }
        val fromNim = if (settings.nvidiaNimKey.isNotBlank()) {
            (listOf(settings.nvidiaNimModel.ifBlank { com.suarez.coder.llm.NvidiaNimProvider.DEFAULT_MODEL }) +
                settings.nvidiaNimCatalog +
                com.suarez.coder.llm.NvidiaNimProvider.CURATED_MODELS)
                .distinct()
                .map { ModelRef(Provider.NVIDIA_NIM, it) }
        } else emptyList()
        return (fromCatalog + fromOr + fromNim)
            .distinctBy { it.key }
            .filter { settings.keyFor(it.provider).isNotBlank() && isFreeModel(it) }
    }

    private fun enforceFree(ref: ModelRef): ModelRef {
        if (!settings.freeOnlyMode || isFreeModel(ref)) return ref
        return freeCandidates().firstOrNull() ?: ref
    }

    /** The user's ordered stronger models (keys present); falls back to the single escalation model. */
    fun escalationChain(): List<ModelRef> {
        if (modelOverride != null) return emptyList()
        if (com.suarez.coder.llm.RoleBindingResolver.isLocked(settings, com.suarez.coder.data.AgentRole.IMPLEMENTER, botProfile?.endpointBinding)) {
            return emptyList()
        }
        val chain = Escalation.parse(settings.escalationChain).mapNotNull { ModelRef.parse(it) }
            .filter { settings.keyFor(it.provider).isNotBlank() }
            .filter { !settings.freeOnlyMode || isFreeModel(it) }
            .distinctBy { it.key }
        return chain.ifEmpty { listOfNotNull(escalationRef()) }
    }

    /** Plan critic: a cheap model looks for missing callers/registrations; issues go to the executor, missing files join the plan. */
    suspend fun critiquePlan(history: MutableList<ChatMessage>, ui: AgentUi, plan: ParsedPlan): ParsedPlan {
        if (!settings.planCritic || isEvolutionSession || plan.files.isEmpty()) return plan
        val map = snapshots["architect"]?.substringAfter("REPO MAP", "")?.take(40_000)
        val planText = "Repo ${plan.repo}, branch ${plan.branch}\nCommit: ${plan.message}\nNotes: ${plan.notes}\n" +
            plan.files.joinToString("\n") { "## ${it.path} [${it.action}]\n${it.instructions}" }
        ui.status("Plan eleştirmeni planı inceliyor")
        val reply = try {
            callModel(history, listOf(ChatMessage.User("PLAN:\n$planText" + (map?.takeIf { it.isNotBlank() }?.let { "\n\nREPO MAP$it" } ?: ""))),
                verifierRef(routerRef() ?: editorRef()), "critic", PlanCritic.SYSTEM, emptyList(), ui, useCache = false, maxOut = 2_048, thinking = "low")
        } catch (e: CancellationException) { throw e } catch (e: Exception) { return plan } finally { ui.status(null) }
        val v = PlanCritic.parse(reply.text) ?: return plan
        if (v.ok) { history += ChatMessage.Notice("Plan eleştirmeni: eksik bulmadı"); ui.update(); return plan }
        val known = plan.files.map { it.path }.toSet()
        // The plan's branch is often new: fall back to its base, then the default branch.
        val tree = listOf(plan.branch.takeIf { it.isNotBlank() }, plan.base, null).distinct().firstNotNullOfOrNull { ref ->
            runCatching { tools.filteredTree(plan.repo, ref) }.getOrNull()?.takeIf { it.isNotEmpty() }
        }.orEmpty().map { it.path }.toSet()
        val add = v.addFiles.filter { it.path !in known && (it.action == "create" || it.path in tree) }
        history += ChatMessage.Notice("Plan eleştirmeni ${v.issues.size} not" + (if (add.isNotEmpty()) ", ${add.size} dosya ekledi" else ""),
            (v.issues.map { "- $it" } + add.map { "+ ${it.path}: ${it.instructions}" }).joinToString("\n"))
        ui.update()
        val notes = (plan.notes + "\nReviewer concerns to address while implementing:\n" + v.issues.joinToString("\n") { "- $it" }).trim()
        return plan.copy(notes = notes, files = plan.files + add)
    }








    /** Queue runs: nobody is watching, so nothing is installed or asked; confirmations are answered by the run's own rules. */
    var unattended = false




    /** Parallel reads: no per-call status flicker (one status line covers them). */
    private class NoStatusUi(private val ui: AgentUi) : AgentUi {
        override fun update() {}
        override fun status(text: String?) {}
        override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = ui.confirm(title, body, okText, cancelText)
        override suspend fun confirmKind(kind: ConfirmKind, title: String, body: String, okText: String, cancelText: String) =
            ui.confirmKind(kind, title, body, okText, cancelText)
    }

    internal object NoUi : AgentUi {
        override fun update() {}
        override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
    }


    fun customModes(): List<CustomMode> = CustomMode.list(settings.customModes)
    fun activeMode(): CustomMode? = settings.activeMode.takeIf { it.isNotBlank() }?.let { n -> customModes().firstOrNull { it.name == n } }

    private suspend fun runMode(history: MutableList<ChatMessage>, ui: AgentUi, mode: CustomMode, task: String = "") {
        val ref = ModelRef.parse(mode.model)?.takeIf { settings.keyFor(it.provider).isNotBlank() } ?: editorRef()
        history += ChatMessage.RouteInfo("Mod: ${mode.name} (${ref.model}, ${mode.access.label})", mode.instructions.take(400), "MODE", false)
        ui.update()
        // READ_ONLY bir model kimliği değil, çalışma fazıdır: yazma niyetli görevde salt okunur moda düşmeyiz.
        val writeIntent = ReadOnlyMismatchRecovery.hasWriteIntent(task)
        val readOnly = mode.access == CustomMode.Access.READ_ONLY && !writeIntent
        val access = if (mode.access == CustomMode.Access.READ_ONLY && !readOnly) CustomMode.Access.FULL else mode.access
        val specs = when (access) {
            CustomMode.Access.READ_ONLY -> tools.readOnlySpecs.filter { it.name != "submit_plan" }
            CustomMode.Access.NO_OPS -> tools.specs.filter { it.name !in setOf("github_create_pull_request", "github_merge_pull_request", "github_run_workflow") }
            CustomMode.Access.FULL -> tools.specs
        }
        // The mode's limit holds even when lazy tool schemas or discover_tools load more tools later.
        modeDeniedTools = (tools.specs.map { it.name }.toSet() - specs.map { it.name }.toSet())
        val system = (if (readOnly) questionSystem() else agentSystem()) + "\nACTIVE MODE \"${mode.name}\" (follow it): ${mode.instructions}"
        agentLoop(history, ui, ref, "agent", system, "agent", specs, readOnly = readOnly, stopTool = null,
            maxOut = settings.maxOutAgent, thinking = settings.thinkingLevel, writeIntent = writeIntent, writeSpecs = tools.specs)
    }

    /** Tools the active custom mode forbids; enforced at execution time, not only in the offered schemas. */
    @Volatile internal var modeDeniedTools: Set<String> = emptySet()

    private val cache = GeminiCacheManager(settings)
    private var budgetApprovedUpTo = 0.0
    /** Frozen stable project context per kind ("agent" / "architect"); rebuilt only at checkpoints or after many commits. */
    private val snapshots = HashMap<String, String?>()
    private var commitsSinceSnapshot = 0
    private var flexDisabledForRun = false
    /** Whether the architect snapshot contains a repo map (limits architect reads). */
    var architectHasMap = false
        private set
    /** Approximate composition of the last main request, for the cost summary. */
    var lastAnatomy: String? = null
        private set
    private val router = SmartRouter(
        tools.github,
        listFiles = { repo, ref -> tools.filteredTree(repo, ref) },
        decide = { input, questions -> decisionChain().also { lastDecisionChain = it }.decide(input, questions) },
    )

    private var lastDecisionChain: DecisionChain? = null

    /** Decision providers to try, in order, from the setting and the keys present. */
    fun decisionProviders(): List<DecisionProvider> {
        val hasGemini = settings.geminiKey.isNotBlank()
        val hasOr = settings.openrouterKey.isNotBlank()
        return when (settings.decisionProvider) {
            "gemini" -> listOfNotNull(DecisionProvider.GEMINI.takeIf { hasGemini })
            "openrouter" -> listOfNotNull(DecisionProvider.OPENROUTER.takeIf { hasOr })
            else -> listOfNotNull(DecisionProvider.GEMINI.takeIf { hasGemini }, DecisionProvider.OPENROUTER.takeIf { hasOr })
        }
    }

    private fun decisionChain() = DecisionChain(decisionProviders().map { p ->
        val client = when (p) {
            DecisionProvider.GEMINI -> DecisionClient(settings.geminiKey, settings.decisionModel, settings.decisionTimeoutMs)
            DecisionProvider.OPENROUTER -> DecisionClient(settings.openrouterKey, settings.openrouterDecisionModel,
                settings.decisionTimeoutMs, DecisionProvider.OPENROUTER)
        }
        p.label to client::decide
    })

    init {
        tools.onRepoChanged = {
            context.invalidate()
            if (++commitsSinceSnapshot > SNAPSHOT_MAX_COMMITS) snapshots.clear()
        }
        tools.isInSnapshot = { path -> snapshots.values.any { it?.contains("### $path\n") == true || it?.contains("\n$path\n") == true } }
    }

    companion object {
        const val MAX_CONSECUTIVE_FAILURES = 3
        const val SUMMARIZE_AFTER_CHARS = 24_000

        private val embeddingManagers = java.util.concurrent.ConcurrentHashMap<String, com.suarez.coder.memory.OnDeviceEmbeddingManager>()

        /**
         * One ONNX embedding engine per models directory for the whole process. Every Agent used to build four (about
         * 300 MB each for Gemma INT8) and never closed them; an agent made only to create a worktree did the same.
         */
        fun sharedEmbeddingManager(modelsDir: java.io.File): com.suarez.coder.memory.OnDeviceEmbeddingManager =
            embeddingManagers.getOrPut(modelsDir.absolutePath) {
                com.suarez.coder.memory.OnDeviceEmbeddingManager(modelsDir = modelsDir, runtime = com.suarez.coder.memory.MemoryRuntime.createDriver())
            }

        /** Evolved values measured on real replays (evolution champion); defaults until the first acceptance. */
        @Volatile var evolved: com.suarez.coder.evolution.science.EvolvableConfig =
            com.suarez.coder.evolution.science.EvolvableConfig.DEFAULT
            private set

        /** Loads the champion configuration and applies the parts that live in process-wide state. */
        fun applyEvolvedConfig(filesDir: java.io.File) {
            val cfg = com.suarez.coder.evolution.science.EvolvableConfig.load(
                java.io.File(java.io.File(filesDir, "evolution"), com.suarez.coder.evolution.LogEvolutionService.CONFIG_FILE))
            evolved = cfg
            com.suarez.coder.mesh.ConfidenceGatedRouter.applyThresholds(
                com.suarez.coder.mesh.ConfidenceGatedRouter.RiskThresholds(cfg.int("router.riskLow"), cfg.int("router.riskHigh")))
        }
        const val MAX_ARCHITECT_READS = 8
        /** The architect is called at most this many times per task: plan, or ask for ≤8 files and then plan. */
        const val MAX_ARCHITECT_CALLS = 4
        /**
         * Watchdog Seviye 2 sınırlı cerrahi kurtarma: Kilitli Mimar en fazla bu kadar tur çalışır
         * (veya ilk başarılı yamadan sonra hemen), sonra kontrol ucuz/sabit-planlı Uygulayıcıya geri devredilir.
         * Kilitli Mimar modeli asla değiştirilmez; yalnızca aktif rol geri döner.
         */
        const val MAX_ARCHITECT_RECOVERY_TURNS = 4
        const val CLARIFY_MARK = "❓"
        /** Prefix of messages the "until green" controller adds in the user's place. */
        const val AUTO_NUDGE = "[Otomatik denetleyici] "
        const val MAX_FAILOVERS = 2
        /** Read-only tools that may run at the same time. */
        val PARALLEL_SAFE = setOf(
            "github_read_file", "github_read_files", "github_get_tree", "github_search_code", "github_list_repos",
            "github_list_symbols", "github_find_impact", "read_symbol", "semantic_search", "lsp_query",
            "web_search", "web_fetch", "fetch_live_docs", "lookup_docs", "fetch_md",
            "find_references", "ci_errors", "load_skill", "discover_tools",
            "read_memory_page", "search_memory_pages",
        )
        /** Roles whose output cap is learned (adaptive budget). */
        val ADAPTIVE_ROLES = setOf("agent", "editor", "escalation", "architect")

        /** Overload, rate limit, server error, timeout or a dead stream: worth trying another model. */
        fun isTransient(e: Exception): Boolean {
            val m = e.message.orEmpty().lowercase()
            return Regex("\\((429|500|502|503|504|520|522|524|529)\\)").containsMatchIn(m) ||
                listOf("overload", "rate limit", "unavailable", "bağlantı hatası", "takıldı", "20 dakikayı aştı", "boş yanıt", "timeout").any { m.contains(it) }
        }
        /** Decision 1 difficulty (0 trivial … 3 very hard) below which the medium architect is used. */
        const val MEDIUM_COMPLEXITY = 1.5
        const val SNAPSHOT_MAX_COMMITS = 6
        const val STABLE_ACK = "Tamam, proje bağlamını aldım."

        fun isFreeOrSmallModel(ref: ModelRef, settings: Settings?): Boolean {
            val clean = ref.model.trim()
            if (clean.isBlank()) return false
            val lower = clean.lowercase(java.util.Locale.ROOT)
            if (lower == "openrouter/free") return true
            if (com.suarez.coder.llm.RoleBindingResolver.isFreeEndpoint(settings, ref.provider, clean)) {
                return true
            }
            return lower.startsWith("local/") ||
                lower.startsWith("on-device/") ||
                lower.startsWith("ondevice/") ||
                lower.startsWith("ollama/") ||
                lower.startsWith("litert/") ||
                lower.startsWith("npu/")
        }

        internal fun evolutionModelFamily(ref: ModelRef): String {
            val clean = ref.model.trim().lowercase(java.util.Locale.ROOT).substringBefore(':')
            return if ('/' in clean) {
                clean.substringBefore('/')
            } else {
                clean.substringBefore('-').ifBlank { ref.provider.name.lowercase(java.util.Locale.ROOT) }
            }
        }

        internal fun toEvolutionModelRef(ref: ModelRef): com.suarez.coder.evolution.ModelRef =
            com.suarez.coder.evolution.ModelRef(id = ref.key, family = evolutionModelFamily(ref))

        fun roleLabel(role: String) = when (role) {
            "architect" -> "Mimar"
            "editor" -> "Uygulayıcı"
            "summary" -> "Özet"
            "cache" -> "Önbellek"
            "decision" -> "Karar"
            "router" -> "Yönlendirici"
            "escalation" -> "Yükseltme"
            "planner" -> "Planlayıcı"
            "reviewer" -> "İnceleyici"
            else -> "Ajan"
        }
    }

    /** Deletes the active explicit cache (stops storage billing). */
    suspend fun clearCache(): String = cache.clear(settings.geminiKey)

    val cacheStatus: String get() = cache.describe()

    fun resetSession() {
        budgetApprovedUpTo = 0.0
        cache.invalidate()
        context.invalidate()
        invalidateSnapshot()
        wheelBus.clear()
        tools.memoryMmu.clear()
        wheelController.reset()
        wheelReadOnlyTurn = true
        wheelSingleFilePatchTurn = false
        wheelFirstCompileOrTestFail = false
        wheelBackpressureActive = false
        wheelRepeatedErrorCount = 0
        wheelArchitectRecoveryActive = false
        wheelPlanOrAuditTurn = false
        wheelOuterParallelWorker = false
        tools.memoryMmu.ledger.configureBudget(
            maxTokens = com.suarez.coder.wheel.NpuVirtualMemoryMmu.DEFAULT_TOKEN_BUDGET,
            maxCostUsd = if (settings.budgetUsd > 0.0) settings.budgetUsd else com.suarez.coder.wheel.NpuVirtualMemoryMmu.DEFAULT_COST_BUDGET_USD,
        )
        notifyWheelTelemetry()
    }

    /** Forces the stable context to be rebuilt on the next request (pinned files or repo changed). */
    fun invalidateSnapshot() {
        snapshots.clear()
        commitsSinceSnapshot = 0
    }

    // ---- Models ----

    fun agentRef(): ModelRef {
        modelOverride?.let { return enforceFree(it) }
        val resolved = com.suarez.coder.llm.RoleBindingResolver.resolve(
            settings = settings,
            role = com.suarez.coder.data.AgentRole.AGENT,
            candidateOverride = roleOverrides["agent"],
            botBinding = botProfile?.endpointBinding,
        )
        return enforceFree(resolved.ref)
    }

    fun singleRef(): ModelRef = agentRef()

    fun singleRef(p: Provider): ModelRef = enforceFree(modelOverride ?: ModelRef(p, settings.modelFor(p)))

    /** Per-request override chosen from Decision 1's difficulty score (cleared after each run). */
    private var architectOverride: ModelRef? = null
    private var architectThinkingOverride: String? = null

    fun architectRef(): ModelRef {
        modelOverride?.let { return enforceFree(it) }
        val resolved = com.suarez.coder.llm.RoleBindingResolver.resolve(
            settings = settings,
            role = com.suarez.coder.data.AgentRole.ARCHITECT,
            candidateOverride = roleOverrides["architect"] ?: architectOverride,
        )
        return enforceFree(resolved.ref)
    }

    fun architectThinking(): String =
        com.suarez.coder.llm.RoleBindingResolver.resolve(settings, com.suarez.coder.data.AgentRole.ARCHITECT).effortOverride
            ?: architectThinkingOverride
            ?: settings.thinkingArchitect

    fun editorRef(): ModelRef {
        modelOverride?.let { return enforceFree(it) }
        val resolved = com.suarez.coder.llm.RoleBindingResolver.resolve(
            settings = settings,
            role = com.suarez.coder.data.AgentRole.IMPLEMENTER,
            candidateOverride = roleOverrides["editor"] ?: roleOverrides["implementer"],
            botBinding = botProfile?.endpointBinding,
        )
        return enforceFree(resolved.ref)
    }

    /** Dış Halka paralel işçi hatları için `qwen4-max` / hızlı worker modeli seçer; kilitli rolü asla ezmez. */
    internal fun resolveOuterRingWorkerRef(): ModelRef {
        val base = editorRef()
        if (modelOverride != null ||
            com.suarez.coder.llm.RoleBindingResolver.isLocked(
                settings,
                com.suarez.coder.data.AgentRole.IMPLEMENTER,
                botProfile?.endpointBinding,
            )
        ) {
            return base
        }
        val archKey = architectRef().key
        val candidates = buildList {
            if (settings.qwenKey.isNotBlank()) {
                if (settings.qwenModel.contains("qwen4-max", ignoreCase = true)) {
                    add(ModelRef(Provider.QWEN, settings.qwenModel.trim()))
                }
                settings.modelCatalog
                    .mapNotNull { ModelRef.parse(it) }
                    .filter { it.provider == Provider.QWEN && it.model.contains("qwen4-max", ignoreCase = true) }
                    .forEach { add(it) }
            }
            if (settings.openrouterKey.isNotBlank()) {
                settings.modelCatalog
                    .mapNotNull { ModelRef.parse(it) }
                    .filter { it.provider == Provider.OPENROUTER && it.model.contains("qwen4-max", ignoreCase = true) }
                    .forEach { add(it) }
            }
        }
        return candidates.firstOrNull { ref ->
            ref.key != archKey &&
                settings.keyFor(ref.provider).isNotBlank() &&
                (!settings.freeOnlyMode || isFreeModel(ref))
        } ?: base
    }

    fun plannerRef(): ModelRef {
        modelOverride?.let { return enforceFree(it) }
        val resolved = com.suarez.coder.llm.RoleBindingResolver.resolve(
            settings = settings,
            role = com.suarez.coder.data.AgentRole.PLANNER,
            candidateOverride = roleOverrides["planner"],
        )
        return enforceFree(resolved.ref)
    }

    fun verifierRef(fallback: ModelRef? = null): ModelRef {
        modelOverride?.let { return enforceFree(it) }
        val explicit = settings.roleBindingFor(com.suarez.coder.data.AgentRole.VERIFIER)
        if (explicit != null) {
            val resolved = com.suarez.coder.llm.RoleBindingResolver.resolve(
                settings = settings,
                role = com.suarez.coder.data.AgentRole.VERIFIER,
                candidateOverride = roleOverrides["verifier"] ?: roleOverrides["reviewer"],
            )
            return enforceFree(resolved.ref)
        }
        return fallback ?: escalationRef() ?: editorRef()
    }

    fun cacheProviderKey(): String = when (editorRef().provider) {
        Provider.GEMINI -> "gemini"
        Provider.OPENROUTER -> "openrouter"
        Provider.DEEPSEEK -> "deepseek"
        Provider.ANTHROPIC -> "anthropic"
        Provider.QWEN -> "qwen"
        Provider.NVIDIA_NIM -> "nvidia_nim"
        Provider.AWS_BEDROCK -> "aws_bedrock"
        Provider.AZURE_AI -> "azure_ai"
    }

    /** Monochrome meta line, only while the provider cache is still warm. */
    fun cacheWarmLabel(hitPercent: Int?, now: Long = System.currentTimeMillis()): String? =
        com.suarez.coder.cost.CacheTtlTracker.label(hitPercent, cacheTtl.view(cacheProviderKey(), now))
    fun mainRef() = if (settings.architectMode) architectRef() else singleRef()

    private fun activeKeyFor(provider: Provider): String =
        com.suarez.coder.llm.CredentialPoolManager.pickKey(provider, settings.keyFor(provider))

    fun client(ref: ModelRef, explicitKey: String? = null): LlmClient =
        com.suarez.coder.llm.RoleBindingResolver.buildClient(settings, ref, openRouterModels(), explicitKey)

    private var orMetaRaw: String? = null
    private var orMeta: Map<String, OpenRouterModel> = emptyMap()

    /** Prices and capabilities from the last OpenRouter model-list fetch (parsed once per change). */
    fun openRouterModels(): Map<String, OpenRouterModel> {
        val raw = settings.openrouterMeta
        if (raw != orMetaRaw) { orMeta = OpenRouterCatalog.fromMeta(raw); orMetaRaw = raw }
        return orMeta
    }

    /** True when [ref] can read screenshots. */
    fun supportsVision(ref: ModelRef) = when (ref.provider) {
        Provider.GEMINI -> true
        Provider.DEEPSEEK -> false
        Provider.OPENROUTER -> openRouterModels()[ref.model]?.vision == true
        Provider.ANTHROPIC -> true
        Provider.QWEN -> ref.model.contains("vl", ignoreCase = true)
        Provider.NVIDIA_NIM -> ref.model.contains("vision", ignoreCase = true) || ref.model.contains("-vl", ignoreCase = true)
        Provider.AWS_BEDROCK -> com.suarez.coder.llm.RoleBindingResolver.isBedrockClaudeModel(ref.model) ||
            ref.model.contains("nova", ignoreCase = true) || ref.model.contains("vision", ignoreCase = true)
        Provider.AZURE_AI -> ref.model.contains("gpt-4", ignoreCase = true) ||
            ref.model.contains("gpt-5", ignoreCase = true) ||
            ref.model.contains("claude", ignoreCase = true) ||
            ref.model.contains("vision", ignoreCase = true)
    }

    // ---- Cost ----

    private fun overrides() = Pricing.parseOverrides(settings.priceOverrides)
    fun price(model: String): Price {
        val o = overrides()
        val m = model.lowercase()
        if (o.keys.none { m.contains(it) }) openRouterModels()[model]?.let { return it.price }
        return Pricing.priceFor(model, o)
    }
    fun costOf(r: ChatMessage.UsageRecord) = (r.actualUsd ?: (Pricing.cost(r.usage, price(r.model)) * r.discount)) + r.extraCostUsd

    /** Share of input tokens served from cache (implicit or explicit) across [records]. */
    fun cacheHitRate(records: List<ChatMessage.UsageRecord>): Double? {
        val input = records.sumOf { it.usage.input }
        return if (input <= 0) null else records.sumOf { it.usage.cached }.toDouble() / input
    }
    fun sessionCost(history: List<ChatMessage>) = history.filterIsInstance<ChatMessage.UsageRecord>().sumOf { costOf(it) }
    fun money(usd: Double) = "${Pricing.formatUsd(usd)} (${Pricing.formatTry(usd * settings.usdTry)})"

    /**
     * The architect's whole turn, bounded: at most [MAX_ARCHITECT_CALLS] calls with the same system prompt and the same
     * tool list (so the prefix stays cacheable). Ask-for-files is served once from the repo; after that the architect must
     * plan, delegate or answer. It never gets a tool loop, write tools or repository operations.
     */
    suspend fun architectTurns(
        history: MutableList<ChatMessage>,
        ui: AgentUi,
        role: String,
        system: String,
        tools: List<ToolSpec>,
        submitName: String,
        validate: (ToolCall) -> String?,
    ): ArchOutcome {
        val stable = stableContext("architect", history, ui)
        var lastError = "Mimar plan göndermedi."
        val prevPlanOrAudit = wheelPlanOrAuditTurn
        wheelController.enterInnerStrategyRing(
            if (role == "planner") com.suarez.coder.wheel.WheelNode.PLANNER else com.suarez.coder.wheel.WheelNode.ROUTER,
        )
        wheelPlanOrAuditTurn = true
        notifyWheelTelemetry()
        try {
            for (step in 1..MAX_ARCHITECT_CALLS) {
                val final = step == MAX_ARCHITECT_CALLS
                val prepared = HistoryPruner.prepare(history, settings.keepTurns)
                val turnRef = if (role == "planner") plannerRef() else architectRef()
                val reply = callModel(history, prepared.messages, turnRef, role, system, tools, ui,
                    maxOut = settings.maxOutArchitect, thinking = architectThinking(), stable = stable)
                history += reply
                ui.update()
                if (reply.toolCalls.isEmpty()) return ArchOutcome.Answered
                val submit = reply.toolCalls.firstOrNull { it.name == submitName }
                val delegate = reply.toolCalls.firstOrNull { it.name == "delegate_to_executor" }
                val chosen = submit?.takeIf { validate(it) == null } ?: delegate
                // Every call needs an answer before the next request; the chosen one is answered by the caller.
                for (c in reply.toolCalls) {
                    if (c === chosen) continue
                    val text = when {
                        c === submit -> "Plan kullanılamadı: ${validate(c)}".also { lastError = it }
                        c.name == "need_more_info" && !final -> {
                            val repo = context.repo.takeIf { it.isNotBlank() }?.let { this.tools.normalizeRepo(it) }
                            val paths = com.suarez.coder.tools.Args.stringList(c.args, "paths").orEmpty().take(MAX_ARCHITECT_READS)
                            val files = if (repo != null && paths.isNotEmpty()) {
                                runCatching { this.tools.readFilesText(repo, paths, context.ref) }.getOrElse { "(okunamadı: ${it.message})" }
                            } else "(dosya yolu verilmedi)"
                            "İstenen dosyalar aşağıda. Bu SON adım: şimdi $submitName veya delegate_to_executor çağır ya da metinle cevap ver.\n\n$files"
                        }
                        else -> "Bu adımda kullanılamaz: ${c.name}. $submitName veya delegate_to_executor çağır.".also { lastError = it }
                    }
                    history += ChatMessage.ToolResult(c.id, c.name, text, isError = c === submit || c.name != "need_more_info")
                }
                ui.update()
                when {
                    chosen != null && chosen === delegate -> return ArchOutcome.Delegated(delegate,
                        delegate.args.optString("instructions").ifBlank { "Kullanıcının isteğini uygula." })
                    chosen != null -> return ArchOutcome.Submitted(chosen)
                }
            }
            return ArchOutcome.Unusable(lastError)
        } finally {
            wheelPlanOrAuditTurn = prevPlanOrAudit
            notifyWheelTelemetry()
        }
    }

    /** Runs a delegated task with the executor (full tools); the architect is not involved any more. */
    suspend fun runDelegated(history: MutableList<ChatMessage>, ui: AgentUi, call: ToolCall, instructions: String) {
        history += ChatMessage.ToolResult(call.id, call.name, "Uygulayıcı'ya devredildi.")
        history += ChatMessage.RouteInfo("Mimar → Uygulayıcı'ya devretti (${editorRef().model})", instructions.take(600), Route.SIMPLE_EDIT.name, false)
        ui.update()
        agentLoop(history, ui, editorRef(), "agent", agentSystem(), "agent", tools.specs, readOnly = false, stopTool = null,
            maxOut = settings.maxOutAgent, thinking = settings.thinkingLevel)
    }

    // ---- Self-improvement manager hooks ----

    /** Per-role models for the current run (learned choice) or for a whole exam run (the variant under test). */
    var roleOverrides: Map<String, ModelRef> = emptyMap()
    /** Picks models for a route ("role" -> model); null/empty = keep the user's models. */
    /** Set by the app: prompt sections adopted by self-improvement (PromptSections ids). */
    var promptOverrides: (() -> Map<String, String>)? = null
    var modelPicker: ((route: String, ctx: DoubleArray?, paths: List<String>, intent: String) -> com.suarez.coder.evolution.SelfManager.Pick?)? = null
    /** Context and propensities of the last learned model choice (recorded in the run's trace). */
    var lastCtx: DoubleArray? = null
    var lastProp: String? = null
    private val langCache = HashMap<String, DoubleArray>()

    /** The task context for a contextual model choice: difficulty, files involved, the repo's languages. */
    private suspend fun routeContext(files: Int): DoubleArray? {
        val repo = context.repo.takeIf { it.isNotBlank() }?.let { tools.normalizeRepo(it) } ?: return null
        val langs = langCache[repo] ?: runCatching { tools.filteredTree(repo, context.ref).map { it.path } }.getOrNull()
            ?.let { com.suarez.coder.evolution.RouteContext.langShares(it) }?.also { langCache[repo] = it } ?: return null
        return com.suarez.coder.evolution.RouteContext.features(lastComplexity, files, langs)
    }
    /**
     * Implementer-only tactic for the current session (strategy A/B). Null on the control arm.
     * Never applied to the architect prompt.
     */
    var implementerTactic: String? = null
    /** What the last run used, for its trace. */
    var lastArm: String? = null
    var lastRoute: String? = null
    /** Working rules adopted by the manager (appended to every system prompt). */
    var policyText: (() -> String?)? = null

    // ---- Self-evolution hooks ----

    /** Runs of the evolution engine: never recorded as traces, so they can never start another evolution. */
    var isEvolutionSession = false
    /** Red-then-green CI lessons for the active repo. Null outside the app shell. */
    var ciLessons: com.suarez.coder.evolution.CiLessonLearner? = null
    /** Evolution runs use one isolated model for every role, independent of the chat models. */
    var modelOverride: ModelRef? = null
    /** Called with the cost of every model call (evolution budget accounting). */
    var onUsage: ((Double) -> Unit)? = null
    /** Called before every model call; may throw [StopException] (evolution daily budget). */
    var beforeCall: (() -> Unit)? = null
    /** Locally learned lessons for a repo, added to the stable context (rarely changes, so it stays cacheable). */
    var lessonsFor: ((String) -> String?)? = null
    /** Routing parameters tuned by evolution tier 2. */
    var adaptiveRouting: (() -> com.suarez.coder.evolution.AdaptiveRouting)? = null

    private fun mediumThreshold() = adaptiveRouting?.invoke()?.complexityThreshold ?: MEDIUM_COMPLEXITY

    /** Editor models that repeatedly fail switch to the escalation model earlier (tier-2 note). */
    fun earlyEscalation(model: String) = adaptiveRouting?.invoke()?.earlyEscalation(model) == true

    /** Orchestrator: the budget is checked between subtasks (and the run paused) instead of asking mid-task. */
    var budgetDeferred = false

    fun budgetExceeded(history: List<ChatMessage>): Boolean {
        val budget = settings.budgetUsd
        return budget > 0 && sessionCost(history) >= maxOf(budget, budgetApprovedUpTo)
    }

    /** Resuming a plan paused at the budget counts as approving one more budget step. */
    fun approveBudget(history: List<ChatMessage>) { budgetApprovedUpTo = sessionCost(history) + settings.budgetUsd }

    var orchestratorHooks: OrchestratorHooks? = null

    private fun orchestratorMode() = OrchestratorMode.of(settings.orchestratorMode)

    /** Architect route: the normal two-phase flow, or the orchestrator the user picked. */
    private suspend fun architectFlow(history: MutableList<ChatMessage>, ui: AgentUi) {
        val mode = orchestratorMode()
        val hooks = orchestratorHooks
        if (mode == OrchestratorMode.OFF || hooks == null) { ArchitectEditor(this).run(history, ui); return }
        val plan = OrchestratorPlanner(this).plan(history, ui, mode) ?: return
        hooks.save(plan)
        history += ChatMessage.Notice("🗂 ${mode.label} plan: ${plan.tasks.size} alt görev → ${plan.repo}@${plan.branch}",
            plan.tasks.joinToString("\n\n") { t -> "${t.id}. ${t.title} [${t.ownedFiles.joinToString()}]" +
                (if (t.dependsOn.isNotEmpty()) " ← ${t.dependsOn.joinToString()}" else "") + "\n${t.description}" })
        ui.update()
        if (!settings.autoApprove) {
            history += ChatMessage.Assistant("🗂 Plan hazır. Aşağıdaki kartta inceleyip **Planı Başlat**'a dokunun (veya düzenleyin / iptal edin).", model = "coder")
            return
        }
        runPlanSteps(history, ui, plan)
    }

    /** Starts or resumes a saved plan (the card's start / resume buttons). */
    suspend fun executePlan(history: MutableList<ChatMessage>, ui: AgentUi, plan: OrchestratorPlan) {
        flexDisabledForRun = false
        val start = history.size
        val runStartMs = System.currentTimeMillis()
        npuImpact.beginRun()
        if (npuImpactRunStartSnapshot == null) npuImpactRunStartSnapshot = npuImpact.liveSnapshot()
        activeWatchdog = ExecutionWatchdog(onProgressUpdated = { ts -> ui.meaningfulProgress(ts) })
        try {
            prepareZeroVpsNpuContext(history, plan.repo, plan.request)
            history += ChatMessage.Notice("▶️ Plan ${if (plan.state == PlanState.AWAITING_APPROVAL) "başlatıldı" else "devam ediyor"}: ${plan.tasks.count { it.status != TaskStatus.DONE }} alt görev kaldı")
            ui.update()
            runPlanSteps(history, ui, plan)
        } finally {
            activeWatchdog = null
            tools.onToolHeartbeat = null
            val durationMs = (System.currentTimeMillis() - runStartMs).coerceAtLeast(0L)
            usageSummary(history, start, durationMs)?.let { history += it }
            val npuKv = NpuImpactTelemetry.kvCachePercent(
                history.drop(start).filterIsInstance<ChatMessage.UsageRecord>(),
            )
            val npuSeal = npuImpact.endRun(npuKv)
            if (npuSeal.freshlySealed) npuSeal.run?.badgeLine?.let { history += ChatMessage.Notice(NpuImpactTelemetry.badgeNotice(it)) }
            ui.update()
        }
    }

    private suspend fun runPlanSteps(history: MutableList<ChatMessage>, ui: AgentUi, plan0: OrchestratorPlan) {
        val hooks = orchestratorHooks ?: return
        hooks.clearPause()
        if (budgetExceeded(history)) approveBudget(history)
        // Failed or interrupted subtasks go back to the queue (their error is kept as context for the retry).
        val plan = plan0.copy(tasks = plan0.tasks.map { if (it.status == TaskStatus.FAILED || it.status == TaskStatus.RUNNING) it.copy(status = TaskStatus.PENDING) else it })
        val dag = if (plan.mode == OrchestratorMode.CONTRACT_DAG) ContractDagRunner(this, hooks) else null
        val runner = if (plan.mode == OrchestratorMode.FULL_MULTI_AGENT) MultiAgentOrchestrator(this, hooks) else null
        val seq = if (runner == null && dag == null) SequentialOrchestrator(this, hooks) else null
        val actionsForegroundContext = hooks.notificationContext().takeIf {
            OrchestratorBase.isHybridCiWatchdogBranch(settings.executionMode, settings.sandboxUrl.isNotBlank(), plan.branch) ||
                OrchestratorBase.isZeroVpsCiWatchdogBranch(settings.executionMode, settings.sandboxUrl.isNotBlank(), plan.branch)
        }
        actionsForegroundContext?.let { ctx ->
            val zeroVps = settings.executionMode == com.suarez.coder.execution.ExecutionMode.ZERO_VPS_ACTIONS || settings.sandboxUrl.isBlank()
            com.suarez.coder.notifications.CoderMissionService.start(
                ctx,
                com.suarez.coder.notifications.MissionSnapshot(
                    repo = plan.repo,
                    stage = if (zeroVps) "Sıfır VPS · GitHub Actions CI ve onarım izleniyor" else "Hybrid · CI ve onarım izleniyor",
                    costUsd = sessionCost(history),
                    phase = com.suarez.coder.notifications.MissionSnapshot.Phase.RUNNING,
                ),
            )
        }
        try {
            when {
                dag != null -> dag.run(history, ui, plan)
                runner != null -> runner.run(history, ui, plan)
                else -> seq!!.run(history, ui, plan)
            }
        } catch (e: Throwable) {
            if (e is CancellationException) {
                // İptal asla yutulmaz: planı devam ettirilebilir PAUSED olarak sakla ve CE'yi hemen yeniden fırlat.
                val lastCe = dag?.current ?: runner?.current ?: seq?.current ?: plan
                if (!lastCe.state.finished) runCatching {
                    hooks.save(lastCe.copy(state = PlanState.PAUSED, note = "Durduruldu.",
                        tasks = lastCe.tasks.map { if (it.status == TaskStatus.RUNNING) it.copy(status = TaskStatus.PENDING) else it }))
                }
                throw e
            }
            // Stopped or crashed mid-step: keep the plan resumable.
            val last = dag?.current ?: runner?.current ?: seq?.current ?: plan
            if (!last.state.finished) hooks.save(last.copy(state = PlanState.PAUSED, note = "Durduruldu: ${e.message ?: e.javaClass.simpleName}".take(200),
                tasks = last.tasks.map { if (it.status == TaskStatus.RUNNING) it.copy(status = TaskStatus.PENDING) else it }))
            throw e
        } finally {
            if (actionsForegroundContext != null) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    runCatching { com.suarez.coder.notifications.CoderMissionService.stop(actionsForegroundContext) }
                }
            }
        }
    }

    private suspend fun checkBudget(history: List<ChatMessage>, ui: AgentUi, ref: ModelRef) {
        if (budgetDeferred) return
        if (!budgetPauseRequired(history, ref)) return
        val cost = sessionCost(history)
        val limit = maxOf(settings.budgetUsd, budgetApprovedUpTo)
        val ok = ui.confirmKind(
            ConfirmKind.BUDGET,
            "Bütçe eşiği aşıldı",
            "Bu sohbetin maliyeti ${money(cost)}, eşik ${money(limit)}.\nYeni API isteği gönderilsin mi?",
            "Devam et", "Durdur",
        )
        if (!ok) throw StopException("Bütçe eşiğinde durduruldu (${money(cost)}).", com.suarez.coder.llm.NoticeCode.BUDGET_STOP)
        budgetApprovedUpTo = cost + settings.budgetUsd
    }

    /** Zero-dollar endpoints must not inherit a low-dollar pause caused by earlier paid turns. */
    internal fun isZeroMarginalCostEndpoint(ref: ModelRef): Boolean =
        isFreeModel(ref) || ref.model.contains("qwen4-max", ignoreCase = true) ||
            ref.model.contains("coarena", ignoreCase = true)

    internal fun budgetPauseRequired(history: List<ChatMessage>, ref: ModelRef): Boolean {
        val budget = settings.budgetUsd
        return budget > 0.0 && !isZeroMarginalCostEndpoint(ref) &&
            sessionCost(history) >= maxOf(budget, budgetApprovedUpTo)
    }

    // ---- Prompts ----









    // ---- Stable project context ----

    /**
     * Notes, repo map (architect) and pinned files as one frozen block, sent right after the system prompt so that every
     * request in a session starts with the same content. Our own later commits appear in the conversation instead.
     */
    suspend fun stableContext(kind: String, history: MutableList<ChatMessage>, ui: AgentUi): String? {
        if (snapshots.containsKey(kind)) return snapshots[kind]
        ui.status(if (kind == "architect") "Proje bağlamı ve repo haritası hazırlanıyor" else "Proje bağlamı hazırlanıyor")
        val parts = ArrayList<String>()
        if (settings.projectNotes) context.loadNotes()?.let { parts += "PROJECT NOTES (.coder/NOTES.md):\n$it" }
        context.loadRepoInstructions()?.let { parts += com.suarez.coder.security.RepoInstructionGuard.section(it) }
        context.repo.takeIf { it.isNotBlank() }?.let { r -> lessonsFor?.invoke(tools.normalizeRepo(r))?.takeIf { it.isNotBlank() } }
            ?.let { parts += "LEARNED LESSONS (Coder's memory for this repo; follow them):\n$it" }
        if (settings.multiRepoMeshEnabled && filesDir != null) runCatching {
            val tags = com.suarez.coder.evolution.MultiRepoMesh.detectStackTags(settings.contextFiles, context.repo)
            com.suarez.coder.evolution.MultiRepoMesh(java.io.File(filesDir, "evolution/multi_repo_mesh.json")).formatContext(tags)?.let { parts += it }
        }
        var hasMap = false
        if (kind == "architect") repoMapFor(history, ui)?.let { parts += "REPO MAP (paths, types, signatures; bodies removed):\n$it"; hasMap = true }
        context.load()?.let { parts += it.text }
        val deps = if (settings.docsLookup) runCatching { requestContext.dependencies() }.getOrNull().orEmpty() else emptyList()
        if (deps.isNotEmpty()) {
            parts += "DEPENDENCIES (versions the project uses; write code for these, check unsure APIs with fetch_live_docs):\n" + deps.joinToString(", ")
        }
        runCatching {
            val allSkills = tools.skills?.all(tools.activeRepo()).orEmpty()
            if (allSkills.isNotEmpty()) {
                val pruned = com.suarez.coder.skills.ProactiveSkillNudger.pruneRedundantSkills(
                    skills = allSkills,
                    repoName = context.repo,
                    files = settings.contextFiles,
                    dependencies = deps,
                    maxCount = 20,
                )
                val top = com.suarez.coder.skills.SkillRanker.topForContext(
                    skills = pruned,
                    repoName = context.repo,
                    files = settings.contextFiles,
                    dependencies = deps,
                    limit = 8,
                )
                com.suarez.coder.skills.SkillRanker.formatPrioritizedCatalog(top, limit = 8)?.let { parts += it }
            }
        }
        if (kind == "architect") architectHasMap = hasMap
        // No date in the prefix: an identical snapshot stays cacheable across days.
        val text = if (parts.isEmpty()) null else
            "STABLE PROJECT CONTEXT (snapshot; changes made after it appear later in the conversation).\n\n" + parts.joinToString("\n\n")
        snapshots[kind] = text
        commitsSinceSnapshot = 0
        return text
    }

    /** Repo map for the architect, or null when disabled/unavailable (the architect then reads files with tools). */
    private suspend fun repoMapFor(history: MutableList<ChatMessage>, ui: AgentUi): String? {
        if (!settings.repoMapForArchitect) return null
        val repo = context.repo.takeIf { it.isNotBlank() }?.let { tools.normalizeRepo(it) } ?: return null
        return try {
            val r = kotlinx.coroutines.withTimeout(45_000) { repoMaps.get(repo, context.ref) }
            history += ChatMessage.Notice(
                "🗺 Repo haritası: ${r.files} dosya, ~${Pricing.formatTokens((r.map.length / 4).toLong())} token" +
                    (if (r.fromCache) " (önbellekten, ${r.sha.take(7)})" else " (oluşturuldu, ${r.sha.take(7)})"),
                r.map.take(20_000),
            )
            ui.update()
            r.map
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            history += ChatMessage.Notice("Repo haritası zamanında hazırlanamadı; Mimar dosyaları araçlarla okuyacak.")
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            history += ChatMessage.Notice("Repo haritası oluşturulamadı (${e.message?.take(100)}); Mimar dosyaları araçlarla okuyacak.")
            null
        }
    }

    // ---- Model calls ----

    /**
     * One API call with budget check, cache handling, Flex tier and usage bookkeeping.
     * [stable] is sent as the first user message (followed by a short model acknowledgement) so it forms a cacheable prefix.
     */
    suspend fun callModel(
        history: MutableList<ChatMessage>,
        messages: List<ChatMessage>,
        ref: ModelRef,
        role: String,
        system: String,
        toolSpecs: List<ToolSpec>,
        ui: AgentUi,
        useCache: Boolean = true,
        maxOut: Int? = null,
        thinking: String? = null,
        stable: String? = null,
        jsonMode: Boolean = false,
        temperature: Double? = null,
    ): ChatMessage.Assistant {
        var cur = ref
        val tried = HashSet<String>()
        val roleLocked = com.suarez.coder.llm.RoleBindingResolver.isRoleStringLocked(settings, role, botProfile)
        while (true) {
            tried += cur.key
            if (settings.zeroCostWaterfallEnabled && role != "architect" && !roleLocked) {
                waterfall.recordRequest(cur.key)
            }
            val t0 = System.currentTimeMillis()
            val mark = history.size
            fun spent() = history.drop(mark).filterIsInstance<ChatMessage.UsageRecord>().sumOf { costOf(it) }
            try {
                return callModelOn(history, messages, cur, role, system, toolSpecs, ui, useCache, maxOut, thinking, stable, jsonMode, temperature)
                    .also { span(Span.MODEL, "${cur.model} ($role)", t0, spent()) }
            } catch (e: com.suarez.coder.llm.LlmException) {
                span(Span.MODEL, "${cur.model} ($role)", t0, spent(), ok = false)
                if (settings.zeroCostWaterfallEnabled && (e.message?.contains("429") == true || e.message?.contains("rate", true) == true || e.message?.contains("quota", true) == true)) {
                    waterfall.record429(cur.key)
                }
                // Provider failover: an overloaded or failing model hands the same call to the next model in the user's chain.
                // Locked roles NEVER fail over to another model/provider (key pool rotation still happens inside the provider).
                val next = if (!roleLocked && settings.failover && isTransient(e) && !isEvolutionSession && modelOverride == null && role !in setOf("router", "decision")) {
                    waterfallNext(cur, tried, preferFree = role != "architect")
                        ?: (escalationChain() + listOfNotNull(escalationRef())).firstOrNull { it.key !in tried && settings.keyFor(it.provider).isNotBlank() }
                } else null
                if (next == null || tried.size > evolved.int("llm.failoverCount")) throw e
                history += ChatMessage.Notice("${cur.model} yanıt vermedi; aynı istek ${next.model} ile tekrarlanıyor", e.message?.take(300))
                ui.update()
                cur = next
            }
        }
    }

    /** Set by the app: every timed step of a run (model calls, tools, CI waits, cloud runs) for the timeline. */
    var onSpan: ((Span) -> Unit)? = null

    internal fun span(kind: String, name: String, start: Long, cost: Double = 0.0, ok: Boolean = true) {
        runCatching { onSpan?.invoke(Span(kind, name, start, System.currentTimeMillis(), cost, ok)) }
    }

    private val sessionFloorByRole = HashMap<String, Int>()

    /** The output cap for a role: learned from real answers (adaptive budget) or the configured value. */
    fun learnedMaxOut(role: String, configured: Int?, thinking: String? = null): Int? {
        if (configured == null || !settings.adaptiveBudget || role !in ADAPTIVE_ROLES) return configured
        val thinkingOn = !thinking.isNullOrBlank() && thinking != "minimal" && thinking != "none"
        val baseFloor = com.suarez.coder.cost.OutputStats.floorFor(role, thinkingOn)
        val sessionFloor = sessionFloorByRole[role] ?: 0
        val effectiveFloor = maxOf(baseFloor, sessionFloor)
        val ceiling = maxOf(configured, sessionFloor)
        return outputStats?.cap(role, ceiling, effectiveFloor) ?: ceiling
    }

    /** Raises the in-session floor immediately (2x and >=16384, bounded by model maxOutputTokens or 65536) after truncation. */
    fun noteTruncatedOutput(role: String, currentCap: Int, configured: Int?, modelId: String): Int {
        val rawMaxOut = com.suarez.coder.llm.ModelPresetRegistry.resolve(modelId).maxOutputTokens
        val modelMaxOut = if (modelId.contains("gemini", ignoreCase = true)) {
            rawMaxOut.coerceAtMost(GeminiClient.MAX_OUTPUT_TOKENS_CEILING)
        } else rawMaxOut
        val bigger = com.suarez.coder.cost.OutputStats.truncatedRetryCap(currentCap, configured, modelMaxOut)
        sessionFloorByRole[role] = maxOf(sessionFloorByRole[role] ?: 0, bigger)
        return bigger
    }

    private val outputStats: com.suarez.coder.cost.OutputStats? = filesDir?.let { com.suarez.coder.cost.OutputStats(java.io.File(it, "outstats.json")) }

    private suspend fun callModelOn(
        history: MutableList<ChatMessage>,
        messages: List<ChatMessage>,
        ref: ModelRef,
        role: String,
        system: String,
        toolSpecs: List<ToolSpec>,
        ui: AgentUi,
        useCache: Boolean,
        maxOutConfigured: Int?,
        thinking: String?,
        stable: String?,
        jsonMode: Boolean,
        temperature: Double? = null,
    ): ChatMessage.Assistant {
        val learned = learnedMaxOut(role, maxOutConfigured, thinking)
        val rawMaxOut = if (settings.outputDietEnabled && learned != null && role in setOf("agent", "editor", "escalation")) {
            val thinkingOn = !thinking.isNullOrBlank() && thinking != "minimal" && thinking != "none"
            val floor = maxOf(com.suarez.coder.cost.OutputStats.floorFor(role, thinkingOn), sessionFloorByRole[role] ?: 0, if (learned >= 16_384) 16_384 else 0)
            val difficulty = when {
                role == "escalation" -> com.suarez.coder.llm.OutputDietController.Difficulty.MODERATE
                lastComplexity != null && lastComplexity!! < 1.2 -> com.suarez.coder.llm.OutputDietController.Difficulty.SIMPLE
                else -> com.suarez.coder.llm.OutputDietController.Difficulty.MODERATE
            }
            val diet = com.suarez.coder.llm.OutputDietController.plan(
                difficulty = difficulty,
                targetLines = 250,
                defaultMaxTokens = learned,
                manualThinkingOverride = thinking,
                isReadWriteToolTurn = toolSpecs.isNotEmpty(),
                reasoningHeadroom = if (thinkingOn) 2.5 else 1.0,
                minOutputFloor = floor,
                modelId = ref.model,
            )
            minOf(learned, diet.maxOutputTokens).coerceAtLeast(floor)
        } else learned
        val flooredMaxOut = if (rawMaxOut != null && com.suarez.coder.llm.ModelPresetRegistry.supportsThinking(ref.model)) {
            maxOf(rawMaxOut, com.suarez.coder.llm.OutputDietController.THINKING_MIN_OUTPUT_TOKENS)
        } else rawMaxOut
        val maxOut = if (flooredMaxOut != null && ref.provider == Provider.GEMINI) {
            flooredMaxOut.coerceAtMost(GeminiClient.MAX_OUTPUT_TOKENS_CEILING)
        } else flooredMaxOut
        beforeCall?.invoke()
        checkBudget(history, ui, ref)
        val chosenKey = activeKeyFor(ref.provider)
        var client = client(ref, chosenKey)
        val prefix = stable?.let { listOf(ChatMessage.User(it), ChatMessage.Assistant(STABLE_ACK)) } ?: emptyList()
        val full = prefix + messages
        val roleEffort = com.suarez.coder.llm.RoleBindingResolver.resolveByRoleString(settings, role, botProfile).effortOverride
        val wheelDispatch = kotlin.coroutines.coroutineContext[com.suarez.coder.orchestrator.OrchestratorBase.WheelWorkDispatchContext]
        val effortDecision = wheelController.resolveTurnEffort(
            com.suarez.coder.wheel.WheelGearAndThinkingController.TurnEffortContext(
                modelId = ref.model,
                roleEffortOverride = roleEffort,
                manualThinkingOverride = thinking,
                isReadOnlyOrSearch = wheelReadOnlyTurn || role in setOf("router", "decision", "summary", "review", "critic"),
                touchedFileCount = runCompletedFiles.size,
                isSingleFilePatch = wheelSingleFilePatchTurn,
                isFirstCompileOrTestFailure = wheelFirstCompileOrTestFail,
                isVerifierBackpressure = wheelBackpressureActive,
                repeatedErrorCount = wheelRepeatedErrorCount,
                isArchitectRecovery = wheelArchitectRecoveryActive || role in setOf("architect_retry", "escalation"),
                wheelNode = wheelBus.stats().activeNode,
                activeRing = wheelController.currentRing,
                isPlanOrAuditTurn = wheelPlanOrAuditTurn || role in setOf("architect", "planner", "reviewer", "critic"),
                isOuterParallelWorker = wheelOuterParallelWorker || (wheelDispatch?.isParallelOuterWorker == true),
            ),
            recordTelemetry = true,
        )
        val dynamicThinking = effortDecision.wireValue
        val effectiveTemperature = if (effortDecision.allowTemperature) temperature else null
        notifyWheelTelemetry()
        val chosenTtl = if (ref.provider == Provider.ANTHROPIC) {
            com.suarez.coder.cost.FrontierHarnessOptimizer.chooseAnthropicCacheTtl(
                prefixTokens = ((system.length + (stable?.length ?: 0)) / 4).toLong(),
                expectedMinutesIdleBetweenTurns = if (unattended || isEvolutionSession) 6.0 else 2.0,
                expectedRemainingHits = settings.maxSteps.coerceAtMost(8),
            )
        } else null
        // Background work (self-improvement, queue) may wait: it uses Flex (half price) when enabled.
        val background = (isEvolutionSession || unattended)
        val flex = (settings.economyMode || (settings.backgroundFlex && background)) && ref.provider == Provider.GEMINI && role != "router" && !flexDisabledForRun
        val economic = com.suarez.coder.cost.FinOpsArbitrageEngine.route(
            ref.provider.name, ref.model,
            if (background) com.suarez.coder.cost.PriorityTier.BACKGROUND_FLEX else com.suarez.coder.cost.PriorityTier.INTERACTIVE,
            settings.flexArbitrage,
        )
        val tier = when {
            flex -> "flex"
            economic.supported && economic.serviceTier == "flex" && ref.provider != Provider.GEMINI -> "flex"
            else -> null
        }
        val large = if (settings.streamWatchdog) tools.dependencyGraph.sources().filterValues { it.count { ch -> ch == '\n' } >= 200 }.entries
            .sortedByDescending { it.value.length }.take(8).associate { it.key to it.value } else emptyMap()
        val dog = if (settings.streamWatchdog && role !in setOf("router", "decision", "summary", "critic", "review")) {
            com.suarez.coder.llm.MidStreamWatchdog(
                proseGuard = watchdogProse && role in setOf("agent", "editor", "escalation"),
                diffToolAvailable = toolSpecs.any { it.name == "github_apply_diff" },
                largeFiles = large,
            )
        } else null
        var opts = CallOptions(
            thinkingLevel = dynamicThinking.takeIf { it != "minimal" },
            maxOutputTokens = maxOut,
            minimalThinking = dynamicThinking == "minimal",
            serviceTier = tier,
            jsonMode = jsonMode,
            temperature = effectiveTemperature,
            watchdog = dog,
            priceSort = economic.supported && economic.priceSort,
            cacheTtl = chosenTtl,
        )
        var send = full
        if (useCache && client is GeminiClient) {
            cache.prepare(client, system, toolSpecs, prefix)?.let { p ->
                opts = opts.copy(cachedContent = p.name)
                send = full.drop(p.prefixCount)
                if (p.createdOrExtended) {
                    history += ChatMessage.UsageRecord(ref.model, "cache", Usage(),
                        Pricing.storageCost(p.tokens, p.ttlMinutes.toDouble(), price(ref.model)), cache.lastStatus)
                }
            }
        }
        if (stable != null || role == "agent" || role == "architect") {
            fun tok(chars: Int) = Pricing.formatTokens((chars / 4).toLong())
            lastAnatomy = "kurallar ~${tok(system.length)} · araçlar ~${tok(toolSpecs.sumOf { it.description.length + it.parameters.toString().length })}" +
                " · sabit bağlam ~${tok(stable?.length ?: 0)} · konuşma ~${tok(HistoryPruner.charSize(messages))} token"
        }

        suspend fun once(o: CallOptions): com.suarez.coder.llm.LlmResponse {
            return try {
                client.complete(system, if (o.cachedContent != null) send else full, toolSpecs, o)
            } catch (e: com.suarez.coder.llm.LlmException) {
                val msg = e.message.orEmpty()
                val code = e.httpCode ?: when { "429" in msg -> 429; "402" in msg -> 402; else -> 0 }
                val rawKeys = settings.keyFor(ref.provider)
                if (code != 0 && com.suarez.coder.llm.CredentialPoolManager.parseKeys(rawKeys).size > 1) {
                    com.suarez.coder.llm.CredentialPoolManager.reportQuotaOrRateLimit(ref.provider, chosenKey, code, e.retryAfter)
                    val nextKey = activeKeyFor(ref.provider)
                    if (nextKey.isNotBlank() && nextKey != chosenKey) {
                        client = client(ref, nextKey)
                        return client.complete(system, if (o.cachedContent != null) send else full, toolSpecs, o)
                    }
                }
                throw e
            } catch (e: CacheRejectedException) {
                cache.invalidate()
                client.complete(system, full, toolSpecs, o.copy(cachedContent = null))
            } catch (e: GeminiClient.FlexUnavailableException) {
                val ok = (isEvolutionSession || unattended) || ui.confirmKind(
                    ConfirmKind.COST,
                    "Flex kullanılamıyor",
                    "${e.message}\nFlex (%50 indirimli) kendiliğinden standart fiyata geçmez. Bu çalıştırma standart fiyatla devam etsin mi?",
                    "Standart fiyatla devam", "Durdur",
                )
                if (!ok) throw StopException("Flex kapasitesi yok; durduruldu.")
                flexDisabledForRun = true
                client.complete(system, if (o.cachedContent != null) send else full, toolSpecs, o.copy(serviceTier = null))
            }
        }

        fun record(resp: com.suarez.coder.llm.LlmResponse, o: CallOptions) {
            val servedFlex = resp.serviceTier?.contains("flex") ?: (o.serviceTier == "flex" && !flexDisabledForRun)
            val usageRec = ChatMessage.UsageRecord(
                ref.model, role, resp.usage,
                label = if (servedFlex) "flex" else "", discount = if (servedFlex) 0.5 else 1.0,
                actualUsd = resp.costUsd ?: resp.usage.actualUsd?.takeIf { it.isFinite() && it > 0.0 },
            )
            history += usageRec
            if (!resp.truncated && role in ADAPTIVE_ROLES) runCatching { outputStats?.add(role, resp.usage.output + resp.usage.thoughts) }
            val stepUsd = costOf(usageRec)
            onUsage?.invoke(stepUsd)
            tools.memoryMmu.ledger.recordSpend(
                tokens = resp.usage.input + resp.usage.output + resp.usage.thoughts,
                costUsd = stepUsd,
            )
            if (client is GeminiClient) cache.recordUsage(ref.model, resp.usage, o.cachedContent != null)
            if (resp.usage.cached > 0 || o.cachedContent != null) {
                val explicit = o.cachedContent != null
                val ttl = com.suarez.coder.cost.FinOpsArbitrageEngine.defaultTtlSec(ref.provider.name, explicit, settings.cacheTtlMinutes)
                cacheTtl.note(ref.provider.name, ttl)
            }
        }

        fun noteCut(e: com.suarez.coder.llm.WatchdogCut, maxTokens: Int?) {
            val consumed = e.usage.output.takeIf { it > 0 } ?: (e.consumedChars / 4L).coerceAtLeast(1)
            val saved = Pricing.savedOutputTokens(consumed, maxTokens)
            val row = Pricing.recordStreamCut(ref.model, consumed, saved, price(ref.model))
            history += ChatMessage.UsageRecord(ref.model, role, Usage(output = consumed), label = "watchdog")
            history += ChatMessage.Notice(
                "Akış devre kesicisi: ${e.reason.label}. kurtarılanToken=$saved kurtarılanUsd=${String.format(java.util.Locale.US, "%.6f", row.savedUsd)}",
                e.partialText.take(400),
            )
        }

        suspend fun timed(o0: CallOptions): com.suarez.coder.llm.LlmResponse {
            val tier = if (o0.serviceTier == "flex") " · Flex (yavaş olabilir)" else ""
            val think = o0.thinkingLevel?.let { " · düşünme $it" } ?: if (o0.minimalThinking) " · düşünme minimal" else ""
            val base = "${ref.model} yanıtı bekleniyor ($role)$think$tier"
            ui.status(base)
            var hopNo = 1
            // Seviye 1 (60 sn Ağ/Stream Kesici): 60 sn boyunca yeni token/bayt gelmezse iptal + 1 kez temiz soketle yeniden dene.
            val idleMs = ExecutionWatchdog.STREAM_IDLE_TIMEOUT_MS
            val dog = wheelDispatch?.workerWatchdog ?: activeWatchdog ?: ExecutionWatchdog()
            return try {
                dog.runWithIdleBreaker(
                    operationName = "${ref.model} ($role)",
                    idleTimeoutMs = idleMs,
                    maxRetries = ExecutionWatchdog.MAX_CLEAN_SOCKET_RETRIES,
                    onRetry = { _, reason ->
                        ui.status("$base · temiz soketle yeniden deneniyor")
                        ui.streamText(null)
                    },
                ) { _, freshSocket, heartbeat ->
                    val o = o0.copy(
                        hopTimeoutMs = 20 * 60_000L,
                        stallTimeoutMs = idleMs,
                        freshSocket = freshSocket,
                        onHop = { n ->
                            hopNo = n
                            heartbeat()
                            ui.status("$base · uzun yanıt, parça $n")
                        },
                        onProgress = { p ->
                            heartbeat()
                            val parts = ArrayList<String>()
                            if (hopNo > 1) parts += "parça $hopNo"
                            if (p.lastThought.isNotBlank() && p.textChars == 0 && p.toolCalls == 0) parts += "düşünüyor: “${p.lastThought.take(60)}”"
                            else if (p.thoughtChars > 0 && p.textChars == 0 && p.toolCalls == 0) parts += "düşünüyor"
                            if (p.textChars > 0) parts += "yazıyor ~${Pricing.formatTokens((p.textChars / 4).toLong())} token"
                            if (p.toolCalls > 0) parts += "${p.toolCalls} araç çağrısı"
                            ui.status("$base · " + parts.joinToString(" · "))
                            if (p.previewText.isNotEmpty() && role in setOf("agent", "editor", "architect", "escalation")) {
                                ui.streamText(p.previewText)
                            }
                        },
                    )
                    once(o)
                }
            } catch (e: com.suarez.coder.llm.WatchdogCut) {
                noteCut(e, o0.maxOutputTokens)
                throw e
            } catch (e: StreamIdleTimeoutException) {
                throw com.suarez.coder.llm.LlmException("${ref.model}: ${e.message}")
            } catch (e: GeminiClient.StallException) {
                throw com.suarez.coder.llm.LlmException(
                    "${ref.model}: ${e.message}; istek takıldı. Tekrar deneyin; sürerse düşünme seviyesini düşürün veya başka model seçin."
                )
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                throw com.suarez.coder.llm.LlmException("${ref.model}: tek parça 20 dakikayı aştı; istek durduruldu.")
            } finally {
                ui.status(null)
                ui.streamText(null)
            }
        }

        var resp = timed(opts)
        record(resp, opts)
        if (resp.truncated && (maxOut == null || maxOut >= 64)) {
            // A cut-off answer is useless (and a cut-off diff is dangerous): retry once with >=16384 and raise session floor.
            val currentCap = maxOut ?: com.suarez.coder.llm.OutputDietController.THINKING_MIN_OUTPUT_TOKENS
            val bigger = noteTruncatedOutput(role, currentCap, maxOutConfigured, ref.model)
                .let { if (ref.provider == Provider.GEMINI) it.coerceAtMost(GeminiClient.MAX_OUTPUT_TOKENS_CEILING) else it }
            history += ChatMessage.Notice("✂️ ${roleLabel(role)} yanıtı çıktı sınırına ($currentCap token) takıldı; $bigger ile bir kez yeniden deneniyor.")
            ui.update()
            val o2 = opts.copy(maxOutputTokens = bigger)
            resp = timed(o2)
            record(resp, o2)
            if (resp.truncated) {
                history += ChatMessage.Notice("⚠️ Yanıt $bigger tokenda yine kesildi. Ayarlar'dan çıktı sınırını artırın veya düşünme seviyesini düşürün.", isError = true)
            }
        }
        return resp.message
    }

    // ---- Entry point ----

    /** repo@branch pairs the user allowed for this run (default-branch writes, unknown repositories). */
    private val approvedWrites = java.util.Collections.synchronizedSet(HashSet<String>())

    private fun knownRepos(): Set<String> = listOf(context.repo, settings.defaultRepo, settings.contextRepo)
        .map { tools.normalizeRepo(it).lowercase() }.filter { it.isNotBlank() }.toSet()

    /**
     * Every commit, from every path: a repository the user did not select, or the repository's default branch
     * (main/master), needs a yes for this run. Unattended runs (queue, bots, evolution) are refused instead of asked.
     */
    internal suspend fun commitGateCheck(repo: String, branch: String) {
        val key = "${repo.lowercase()}@$branch"
        if (key in approvedWrites) return
        val background = unattended || isEvolutionSession
        // Background jobs (queue, issue watch, exams) legitimately work in other repos, on their own prefixed
        // branches (their writeGuard enforces the prefix); for them only the default branch is closed.
        val unknown = !background && repo.lowercase() !in knownRepos()
        val default = branch.equals("main", true) || branch.equals("master", true) ||
            runCatching { tools.github.defaultBranch(repo) }.getOrNull()?.equals(branch, true) == true
        if (!unknown && !default) return
        val why = buildString {
            if (unknown) append("$repo seçili proje değil. ")
            if (default) append("$branch bu deponun varsayılan dalı. ")
        }
        if (background) {
            throw com.suarez.coder.tools.ToolException("Yazma reddedildi: ${why}Gözetimsiz işler yalnızca kendi coder/* dallarına yazar.")
        }
        if (!unknown && settings.autoApprove) { approvedWrites += key; return }
        // No run in progress (liveUi unset): the caller is app code acting on an explicit user action, not a model.
        val ui = liveUi ?: return
        val ok = ui.confirmKind(ConfirmKind.COMMIT, "Commit onayı", "${why}\nDepo: $repo\nDal: $branch\n\nBu çalıştırmada bu dala yazılsın mı?", "Yaz", "Vazgeç")
        if (!ok) throw com.suarez.coder.tools.ToolException("Kullanıcı $repo@$branch dalına yazmayı onaylamadı; yeni bir coder/* dalı kullan.")
        approvedWrites += key
    }

    internal suspend fun mergeGateCheck(repo: String, number: Int) {
        if (unattended || isEvolutionSession) {
            throw com.suarez.coder.tools.ToolException("Gözetimsiz işler PR birleştiremez (#$number).")
        }
        val ui = liveUi ?: return
        val title = runCatching {
            org.json.JSONObject(tools.github.raw("GET", "/repos/$repo/pulls/$number", null).substringAfter('\n')).optString("title")
        }.getOrDefault("")
        val ok = ui.confirmKind(ConfirmKind.MERGE, "PR birleştirilsin mi?", "Depo: $repo\nPR #$number" + (if (title.isNotBlank()) ": $title" else "") +
            "\n\nBu işlem geri alınamaz.", "Birleştir", "Vazgeç")
        if (!ok) throw com.suarez.coder.tools.ToolException("Kullanıcı PR #$number birleştirmesini onaylamadı.")
    }

    /**
     * Faz 7A/8B — Sıfır-maliyetli ön geçiş: ana LLM çağrısından önce aktif Refleks kataloğunu ve
     * Merkle-AST semantik önbelleğini dener. Kesin eşleşme + tüm önkoşul/kanıt kapıları geçerse
     * $0.0000 LLM maliyetiyle commit atar; aksi halde sessizce normal LLM döngüsüne devreder.
     */
    internal suspend fun tryZeroCostPreflight(
        history: MutableList<ChatMessage>,
        ui: AgentUi,
        requestText: String,
    ): Boolean {
        // A patch replayed from a cache without a model is never committed unattended.
        if (unattended || isEvolutionSession) return false
        val rawRepo = context.repo.takeIf { it.isNotBlank() } ?: return false
        val repo = tools.normalizeRepo(rawRepo)
        val activeCatalog = loadReflexCatalog().filter { it.status == com.suarez.coder.reflex.ReflexCompiler.Status.ACTIVE }
        val mentioned = Regex("[\\w./-]+\\.[A-Za-z0-9]{1,8}").findAll(requestText).map { it.value }.toList()
        val candidatePaths = (settings.contextFiles + mentioned)
            .map { it.trim().removePrefix("./") }
            .filter { it.isNotBlank() }
            .distinct()
            .take(5)
        if (activeCatalog.isEmpty() && (merkleAstCache.size() == 0 || candidatePaths.isEmpty())) return false

        val branch = context.ref?.takeIf { it.isNotBlank() } ?: "coder/reflex-${System.currentTimeMillis() / 1000}"
        val base = context.ref?.takeIf { it.isNotBlank() }
        val files = LinkedHashMap<String, String>()
        val targetPaths = (candidatePaths + activeCatalog.flatMap { p -> p.operations.map { it.targetPath } })
            .filter { !it.contains("{{") && it.isNotBlank() }
            .distinct()
            .take(8)
        for (p in targetPaths) {
            runCatching { tools.readForEdit(repo, branch, base, p) }.getOrNull()?.let { files[p] = it }
        }
        val invariants = runCatching { guards.invariantsForRepo(repo, branch) }.getOrDefault(emptyList())

        // 1) Declarative Reflex IR execution
        if (activeCatalog.isNotEmpty()) {
            val res = com.suarez.coder.reflex.ReflexExecutor.tryExecute(requestText, activeCatalog, files, invariants)
            if (res.matched && res.succeeded && res.staged.edits().isNotEmpty()) {
                val edits = res.staged.edits()
                val staged = edits.map { Triple(it.path, it.before, it.after) }
                val fc = edits.map { com.suarez.coder.tools.GitHub.FileChange(it.path, it.after, it.after == null) }
                val msg = "reflex(${res.reflexId ?: "auto"}): ${res.reflexName ?: "zero-cost"}"
                if (commitZeroCostPatch(history, ui, repo, branch, base, msg, staged, fc, res.statusLine(), "reflex")) {
                    return true
                }
            }
        }

        // 2) Merkle-AST zero-cost isomorphic adaptation on targeted files
        if (merkleAstCache.size() > 0 && candidatePaths.isNotEmpty()) {
            val adapted = ArrayList<Triple<String, String, com.suarez.coder.cache.MerkleAstCache.AdaptResult>>()
            for (p in candidatePaths) {
                val before = files[p] ?: continue
                val res = merkleAstCache.tryAdapt(p, before, invariants)
                if (res.hit && res.applied && res.adaptedCode != null && res.adaptedCode != before) {
                    adapted += Triple(p, before, res)
                }
            }
            if (adapted.isNotEmpty()) {
                val staged = adapted.map { (p, before, r) -> Triple(p, before, r.adaptedCode) }
                val fc = adapted.map { (p, _, r) -> com.suarez.coder.tools.GitHub.FileChange(p, r.adaptedCode, false) }
                val banner = adapted.first().third.statusLine()
                if (commitZeroCostPatch(history, ui, repo, branch, base, "merkle-ast: isomorphic zero-cost patch", staged, fc, banner, "merkle-ast")) {
                    return true
                }
            }
        }
        return false
    }

    private suspend fun commitZeroCostPatch(
        history: MutableList<ChatMessage>,
        ui: AgentUi,
        repo: String,
        branch: String,
        base: String?,
        commitMessage: String,
        staged: List<Triple<String, String?, String?>>,
        changes: List<com.suarez.coder.tools.GitHub.FileChange>,
        banner: String,
        modelTag: String,
    ): Boolean {
        // The cache can match a file that only looks like an earlier one: show what would change and ask.
        val summary = staged.joinToString("\n") { (p, b, a) -> "- $p (${b?.lines()?.size ?: 0} → ${a?.lines()?.size ?: 0} satır)" }
        if (!ui.confirm("Önbellekten yama uygulansın mı?", "$banner\n\nModel çağrılmadan, daha önce görülmüş bir değişiklik uygulanacak:\n$summary\n\nDal: $branch",
                "Uygula", "Normal çalıştır")) return false
        val committed = runCatching {
            tools.preCommit?.invoke(repo, branch, staged)
            tools.beforeWrite?.invoke(repo, branch)
            tools.github.commitFiles(repo, branch, commitMessage, changes, base).also { out ->
                changes.forEach { if (!it.delete) tools.readGate.markRead(it.path) }
                val newCount = staged.count { it.first.isNotBlank() && it.second == null && it.third != null }
                tools.afterCommit?.invoke(repo, out, changes.map { it.path }, newCount)
                tools.onCommittedDiffs?.invoke(repo, branch, staged)
                tools.onRepoChanged()
            }
        }.getOrNull() ?: return false
        history += ChatMessage.Notice(banner, committed)
        history += ChatMessage.Assistant("$banner — ${changes.joinToString { it.path }} ($branch) üzerine önbellekten uygulandı; CI sonucu henüz yok.", model = modelTag)
        ui.update()
        return true
    }

    /** [override] forces a route for this request (e.g. the user re-runs it in Architect mode). */
    suspend fun run(history: MutableList<ChatMessage>, ui: AgentUi, override: Route? = null) {
        val runStartMs = System.currentTimeMillis()
        flexDisabledForRun = false
        activeWatchdog = ExecutionWatchdog(onProgressUpdated = { ts -> ui.meaningfulProgress(ts) })
        sessionFloorByRole.clear()
        lastArm = null
        lastRoute = null
        approvedWrites.clear()
        modeDeniedTools = emptySet()
        tools.oscillation.reset()
        tools.antiLoop.reset()
        tools.readGate.reset()
        tools.resetDiscoveredGroups()
        steerQueue.clear()
        runCompletedSteps.clear()
        runRiskScore = 0
        runMicroConsultUsed = false
        runCostBreakerTripped = false
        runCompletedFiles.clear()
        runFailedDigests.clear()
        lastCachedDecision = null
        prefetchedPaths = emptyList()
        lastZeroVpsPrefetchKey = null
        suppressClarificationForTurn = false
        wheelController.resetRunEffortCounters()
        wheelReadOnlyTurn = true
        wheelSingleFilePatchTurn = false
        wheelFirstCompileOrTestFail = false
        wheelBackpressureActive = false
        wheelRepeatedErrorCount = 0
        wheelArchitectRecoveryActive = false
        wheelPlanOrAuditTurn = false
        wheelOuterParallelWorker = false
        npuImpact.beginRun()
        npuImpactRunStartSnapshot = npuImpact.liveSnapshot()
        tools.memoryMmu.ledger.configureBudget(
            maxTokens = com.suarez.coder.wheel.NpuVirtualMemoryMmu.DEFAULT_TOKEN_BUDGET,
            maxCostUsd = if (settings.budgetUsd > 0.0) settings.budgetUsd else com.suarez.coder.wheel.NpuVirtualMemoryMmu.DEFAULT_COST_BUDGET_USD,
        )
        val runStartCostUsd = sessionCost(history)
        activeUserGoal = history.lastOrNull { it is ChatMessage.User && !it.isHarnessInternal }
            ?.let { (it as ChatMessage.User).text }.orEmpty().take(240)
        architectOverride = null
        architectThinkingOverride = null
        val start = history.size
        liveHistory = history
        liveUi = ui
        lastComplexity = null
        var warm: kotlinx.coroutines.Job? = null
        guards.startRun()
        try {
            history.lastOrNull { it is ChatMessage.User && !it.isHarnessInternal }
                ?.let { prepareZeroVpsNpuContext(history, tools.activeRepo(), (it as ChatMessage.User).text) }
            if (activeUserGoal.isNotBlank() && !isEvolutionSession) {
                runCatching {
                    wheelBus.publishToHub(
                        node = com.suarez.coder.wheel.WheelNode.ROUTER,
                        kind = com.suarez.coder.wheel.SemanticWheelBus.HubArtifactKind.INTENT,
                        title = "Kullanıcı Niyeti",
                        content = activeUserGoal,
                        files = settings.contextFiles,
                    )
                }
            }
            // Repo skills can read GitHub; keep the device-local NPU and episodic lookup ahead of that call.
            tools.skills?.let { s -> runCatching { kotlinx.coroutines.withTimeout(8_000) { s.refreshRepo(tools.activeRepo()) } } }
            if (settings.quickCheck && settings.quickCheckWarm && !unattended && !isEvolutionSession) guards.prewarmQuickCheck(tools.activeRepo())
            // Overlap: the tree, the repo map and the dependency versions load while routing decides (all cached afterwards).
            warm = if (settings.pipelining && !isEvolutionSession) kotlinx.coroutines.CoroutineScope(kotlin.coroutines.coroutineContext).launch {
                val repo = context.repo.takeIf { it.isNotBlank() }?.let { tools.normalizeRepo(it) } ?: return@launch
                runCatching { tools.filteredTree(repo, context.ref) }
                if (settings.riskModel) runCatching { foresight.labelPending() }
                if (settings.docsLookup) runCatching { requestContext.dependencies() }
                if (settings.repoMapForArchitect && (settings.architectMode || settings.smartRouting)) runCatching { repoMaps.get(repo, context.ref) }
            } else null
            val requestIndex = history.indexOfLast { it is ChatMessage.User }
            val request = history.getOrNull(requestIndex) as? ChatMessage.User
            // @-mentions and similar earlier tasks go right after the request (the volatile end, not the cached prefix).
            if (request != null && requestIndex >= 0 && !isEvolutionSession) {
                tools.unlockToolGroupsForText(request.text)
                var at = requestIndex + 1
                requestContext.mentionContext(request.text)?.let { history.add(at++, it); ui.update() }
                val repoNow = tools.activeRepo()
                if (settings.similarTasks) similarFor?.let { f -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { f(repoNow, request.text) } }?.let {
                    history.add(at++, ChatMessage.ContextBlock(it, "benzer geçmiş görevler"))
                }
                val mcpAndLazy = listOfNotNull(
                    tools.mcpTaskContext().takeIf { it.isNotBlank() },
                    tools.compactDeferredCatalog(!settings.architectMode).takeIf { it.isNotBlank() },
                ).joinToString("\n")
                if (mcpAndLazy.isNotBlank()) {
                    history.add(at, ChatMessage.ContextBlock(mcpAndLazy, "mcp/tools"))
                }
            }
            val mode = if (override == null && !isEvolutionSession) activeMode() else null
            if (mode != null) { runMode(history, ui, mode, request?.text.orEmpty()); return }
            if (override == null && !isEvolutionSession && request != null && tryZeroCostPreflight(history, ui, request.text)) {
                return
            }
            var route: Route? = override
            var auto: com.suarez.coder.context.ContextProvider.Loaded? = null
            var autoPaths: List<String> = emptyList()
            val cachedDecision = if (!isEvolutionSession && request != null) {
                runCatching {
                    semanticDecisionCache?.lookup(
                        queryText = request.text,
                        repo = tools.activeRepo(),
                        kind = com.suarez.coder.mesh.SemanticDecisionCache.RequestKind.TASK,
                    )
                }.getOrNull()
            } else null
            lastCachedDecision = cachedDecision
            if (cachedDecision != null && requestIndex >= 0 && request != null) {
                val turn0Packet = semanticDecisionCache?.injectIntoHandoff(
                    com.suarez.coder.mesh.HandoffPacket(
                        taskId = "turn0-${System.currentTimeMillis() % 100000}",
                        goalSummary = request.text.take(220),
                    ),
                    cachedDecision,
                )
                if (turn0Packet != null) {
                    val atHandoff = (requestIndex + 1 until history.size).lastOrNull { history[it] is ChatMessage.ContextBlock }
                        ?: requestIndex
                    history.add(
                        atHandoff + 1,
                        ChatMessage.ContextBlock(
                            turn0Packet.toCompactPrompt(maxChars = 1_600),
                            "0-token NPU karar önbelleği (${cachedDecision.backendUsed}, ${cachedDecision.latencyMs}ms)",
                        ),
                    )
                }
                if (autoPaths.isEmpty() && cachedDecision.targetFiles.isNotEmpty()) {
                    autoPaths = cachedDecision.targetFiles
                }
            }
            if (override != null) {
                history += ChatMessage.RouteInfo("↻ Kullanıcı kararı geçersiz kıldı → Mimar Modu (${architectRef().model} + ${editorRef().model})",
                    null, override.name, false)
                ui.update()
            } else if (settings.smartRouting && request != null) {
                val previousActiveRoute = history.subList(0, maxOf(requestIndex, 0))
                    .filterIsInstance<ChatMessage.RouteInfo>()
                    .lastOrNull()
                    ?.route
                    ?.let { runCatching { Route.valueOf(it) }.getOrNull() }
                val semDecision = runCatching {
                    semanticRouter?.route(
                        message = request.text,
                        hasPreviousActiveTask = recentContext(history) != null,
                        previousRoute = previousActiveRoute,
                    )
                }.getOrNull()
                if (semDecision?.skipClarification == true) {
                    suppressClarificationForTurn = true
                }
                if (semDecision != null && (semDecision.shortcutAllowed || semDecision.continuePreviousTask)) {
                    route = semDecision.recommendedRoute
                    val tag = if (semDecision.continuePreviousTask) {
                        "Cihaz-İçi NPU (₺0) → Devam Et"
                    } else {
                        "Cihaz-İçi NPU (₺0) → ${modeName(semDecision.recommendedRoute)}"
                    }
                    history += ChatMessage.RouteInfo(
                        tag,
                        "Anlamsal yönlendirme: ${semDecision.reason} (${semDecision.latencyMs}ms)",
                        semDecision.recommendedRoute.name,
                        semDecision.recommendedRoute != Route.COMPLEX_ARCHITECT,
                    )
                } else {
                    // Tier 1: free local rules (gri bölge NPU belirsizliğinde kısayolu güvenli bırak).
                    val npuUncertainGrayZone = semDecision != null && semDecision.inGrayZone && semDecision.topScore > 0.0
                    val local = if (npuUncertainGrayZone) null else LocalRouter.classify(
                        request.text,
                        settings.contextFiles.size,
                        adaptiveRouting?.invoke()?.localHints.orEmpty().map { it.pattern to it.route },
                    )
                    if (local != null) {
                        route = local.route
                        history += ChatMessage.RouteInfo(
                            "Yerel Kural → ${modeName(local.route)} • $0",
                            "Gerekçe: ${local.reason}",
                            local.route.name,
                            local.route != Route.COMPLEX_ARCHITECT,
                        )
                    } else {
                        var decisionError: String? = null
                        if (settings.useDecision1 && decisionProviders().isNotEmpty()) {
                            val repo = context.repo.takeIf { it.isNotBlank() }?.let { tools.normalizeRepo(it) }
                            val d = router.route(request.text, recentContext(history), repo, context.ref, context.hasManualFiles)
                            if (d.fallbackReason == null) {
                                history += ChatMessage.UsageRecord(
                                    d.decisionModel ?: settings.decisionModel,
                                    "decision",
                                    Usage(input = d.inputTokens),
                                    actualUsd = d.costUsd,
                                )
                                lastDecisionChain?.skipped?.takeIf { it.isNotEmpty() }?.let { s ->
                                    history += ChatMessage.Notice("↪️ Yedek karar sağlayıcısı kullanıldı", s.joinToString("\n"))
                                }
                                route = d.route
                                lastComplexity = d.complexity
                                // A vague change request: ask 1-3 cheap questions instead of planning the wrong thing.
                                if (needsClarification(d, history)) {
                                    history += routeInfo(d)
                                    askClarification(history, ui, request.text, d.clarity!!)
                                    return
                                }
                                // Moderate work does not need the most expensive architect or deep thinking (unless ARCHITECT is locked).
                                val medium = ModelRef.parse(settings.architectModelMedium)
                                if (!com.suarez.coder.llm.RoleBindingResolver.isLocked(settings, com.suarez.coder.data.AgentRole.ARCHITECT) &&
                                    d.route == Route.COMPLEX_ARCHITECT && d.complexity != null && d.complexity < mediumThreshold() &&
                                    medium != null && medium.key != (ModelRef.parse(settings.architectModel)?.key)
                                ) {
                                    architectOverride = medium
                                    architectThinkingOverride = "low"
                                }
                                if (d.selected.isNotEmpty() && d.repo != null) {
                                    autoPaths = d.selected.map { it.path }
                                    autoPaths.forEach { tools.readGate.markRead(it) }
                                    auto = context.loadAuto(d.repo, d.ref, autoPaths)
                                }
                                history += routeInfo(d)
                            } else decisionError = d.fallbackReason
                        }
                        if (route == null) {
                            if (npuUncertainGrayZone) {
                                route = Route.COMPLEX_ARCHITECT
                                history += ChatMessage.RouteInfo(
                                    "Güvenli Mod → ${modeName(Route.COMPLEX_ARCHITECT)}",
                                    semDecision?.reason ?: "Anlamsal yönlendirici gri bölge (<0.85) — Kilitli Mimar seçildi.",
                                    Route.COMPLEX_ARCHITECT.name,
                                    false,
                                )
                            } else {
                                // Tier 2: one-word answer from the cheapest suitable model.
                                val cheap = cheapRoute(history, request.text, ui)
                                val why = decisionError?.let { "Decision 1 kullanılamadı: ${it.take(100)}\n" } ?: ""
                                if (cheap != null) {
                                    route = cheap.first
                                    history += ChatMessage.RouteInfo(
                                        "${cheap.second.model} → ${modeName(cheap.first)} • ${Pricing.formatUsd(cheap.third)}",
                                        why + "Tek kelimelik sınıflandırma (en fazla 10 çıktı tokenı).",
                                        cheap.first.name,
                                        cheap.first != Route.COMPLEX_ARCHITECT,
                                    )
                                } else {
                                    history += ChatMessage.RouteInfo(
                                        "Otomatik yönlendirme yapılamadı → manuel seçim: ${manualModeLabel()}",
                                        why.ifBlank { null },
                                        "MANUAL",
                                        !settings.architectMode,
                                    )
                                }
                            }
                        }
                    }
                }
                ui.update()
            }
            // Request-specific files go into the conversation (the volatile end), not the stable prefix.
            // The (expensive) architect only gets their names: contents go to the (cheap) editor, which reads the planned files anyway.
            auto?.let {
                if (requestIndex < 0) return@let
                val block = if (route == Route.COMPLEX_ARCHITECT || (route == null && settings.architectMode)) {
                    ChatMessage.ContextBlock(
                        "Decision 1'e göre bu istekle ilgili dosyalar: ${autoPaths.joinToString(", ")}. Yapıları repo haritasında; " +
                            "içerikleri plan sonrası Uygulayıcı'ya verilir. Plan için gerçekten gerekirse oku.",
                        autoPaths.joinToString(", ") + " (yalnızca adlar)",
                    )
                } else ChatMessage.ContextBlock(it.text, autoPaths.joinToString(", "))
                history.add(requestIndex + 1, block)
            }
            // Scoped rules follow the files of this turn. They stay out of the cached system prefix.
            // A Turn-0 pack, when it is used, carries the same rules inside the first task message.
            var ruleText: String? = null
            if (!isEvolutionSession && requestIndex >= 0) {
                val mentioned = Regex("[\\w./-]+\\.[A-Za-z0-9]{1,8}").findAll(request?.text.orEmpty()).map { it.value }.toList()
                val rulePaths = (autoPaths + settings.contextFiles + mentioned).map { it.trim().removePrefix("./") }.filter { it.isNotBlank() }.distinct()
                val repoForRules = context.repo.takeIf { it.isNotBlank() }?.let { tools.normalizeRepo(it) }
                if (!repoForRules.isNullOrBlank() && rulePaths.isNotEmpty()) ruleText = context.matchingRulesBlock(repoForRules, rulePaths)
            }
            val packed = if (request != null && requestIndex >= 0) {
                prepareTurn0(
                    history,
                    requestIndex,
                    request,
                    route,
                    (autoPaths + cachedDecision?.targetFiles.orEmpty()).distinct(),
                    ruleText,
                )
            } else false
            if (!packed && ruleText != null && requestIndex >= 0) {
                val at = (requestIndex + 1 until history.size).lastOrNull { history[it] is ChatMessage.ContextBlock }
                if (at != null) {
                    val b = history[at] as ChatMessage.ContextBlock
                    history[at] = b.copy(text = b.text.trimEnd() + "\n\n" + ruleText)
                } else history.add(requestIndex + 1, ChatMessage.ContextBlock(ruleText, "proje kuralları"))
            }
            // Learned model choice for this run (the user's pool; otherwise their fixed models).
            val assessedRisk = com.suarez.coder.mesh.ConfidenceGatedRouter.assess(
                goalText = activeUserGoal,
                targetPaths = (autoPaths + settings.contextFiles).distinct(),
                oscillationCount = tools.oscillation.escalations,
                graph = tools.dependencyGraph,
                cachedDecision = cachedDecision,
            )
            runRiskScore = assessedRisk.score
            if (assessedRisk.lane == com.suarez.coder.mesh.ConfidenceGatedRouter.Lane.LOCKED_ARCHITECT_FULL &&
                override == null &&
                route != Route.QUESTION_ONLY &&
                route != Route.COMPLEX_ARCHITECT &&
                com.suarez.coder.mesh.ConfidenceGatedRouter.maySwitchToArchitect(settings.roleRoutingMatrix, com.suarez.coder.data.AgentRole.AGENT)
            ) {
                route = Route.COMPLEX_ARCHITECT
                history += ChatMessage.Notice(
                    "🛡️ ConfidenceGatedRouter (Risk ${assessedRisk.score}/100 → Kilitli Mimar)",
                    assessedRisk.reasons.joinToString(" · "),
                )
                ui.update()
            } else if (assessedRisk.lane == com.suarez.coder.mesh.ConfidenceGatedRouter.Lane.MICRO_CONSULT) {
                history += ChatMessage.Notice(
                    "⚖️ ConfidenceGatedRouter (Risk ${assessedRisk.score}/100 · MicroConsult hazır)",
                    assessedRisk.reasons.joinToString(" · ").ifBlank { null },
                )
            }
            lastRoute = (route ?: if (settings.architectMode) Route.COMPLEX_ARCHITECT else Route.SIMPLE_EDIT).name
            val estScopeFiles = (autoPaths + settings.contextFiles + cachedDecision?.targetFiles.orEmpty()).distinct()
            val selectedGear = wheelController.selectGear(
                com.suarez.coder.wheel.WheelGearAndThinkingController.GearSelectionInput(
                    estimatedFileCount = estScopeFiles.size,
                    complexityScore = lastComplexity,
                    riskScore = assessedRisk.score,
                    requestText = request?.text.orEmpty(),
                    orchestratorMode = orchestratorMode(),
                ),
            )
            val nextWheelNode = if (selectedGear == com.suarez.coder.wheel.WheelGear.GEAR_1_FAST) {
                com.suarez.coder.wheel.WheelNode.WORKER
            } else {
                com.suarez.coder.wheel.WheelNode.PLANNER
            }
            wheelBus.sendRingHandoff(
                com.suarez.coder.wheel.SemanticWheelBus.WheelHandoffPacket(
                    fromNode = com.suarez.coder.wheel.WheelNode.ROUTER,
                    toNode = nextWheelNode,
                    taskSummary = activeUserGoal.ifBlank { "Görev yönlendirmesi" },
                    changedFiles = estScopeFiles,
                    gear = selectedGear,
                ),
            )
            notifyWheelTelemetry()
            lastCtx = null; lastProp = null
            val ctx = if (modelPicker != null && settings.contextualRouting) routeContext(maxOf(autoPaths.size, settings.contextFiles.size)) else null
            val intent = request?.text.orEmpty()
            modelPicker?.invoke(lastRoute!!, ctx, autoPaths.ifEmpty { settings.contextFiles }, intent)?.takeIf { it.models.isNotEmpty() }?.let { pick ->
                val unlockedPicks = pick.models.filterKeys { roleKey ->
                    !com.suarez.coder.llm.RoleBindingResolver.isRoleStringLocked(settings, roleKey, botProfile)
                }
                lastCtx = pick.ctx; lastProp = pick.prop
                roleOverrides = unlockedPicks
                if (unlockedPicks.isNotEmpty()) {
                    lastArm = unlockedPicks.entries.joinToString(";") { "${lastRoute}|${it.key}|${it.value.key}" }
                    history += ChatMessage.Notice("🎯 Yönetici seçimi: " + unlockedPicks.entries.joinToString(", ") { "${roleLabel(it.key)} ${it.value.model}" },
                        "Öğrenen model seçimi: geçmiş başarı ve maliyete göre seçildi (arada bir alternatif denenir).")
                    ui.update()
                }
            }
            val questionSpecs = tools.readOnlySpecs.filter { it.name != "submit_plan" }
            if (forcedReadOnly || botProfile?.readOnly == true) {
                val allowedNames = botProfile?.allowedTools?.takeIf { it.isNotEmpty() }
                    ?: com.suarez.coder.bots.ResearcherBotProfile.ALLOWED_TOOLS
                val researchSpecs = questionSpecs.filter { it.name in allowedNames }
                agentLoop(
                    history, ui, singleRef(), "agent", questionSystem(), "agent",
                    researchSpecs, readOnly = true, stopTool = null,
                    maxOut = settings.maxOutAgent, thinking = settings.thinkingLevel,
                )
            } else when (route) {
                Route.COMPLEX_ARCHITECT -> architectFlow(history, ui)
                Route.SIMPLE_EDIT ->
                    agentLoop(history, ui, editorRef(), "agent", agentSystem(), "agent", tools.specs, readOnly = false, stopTool = null,
                        maxOut = settings.maxOutAgent, thinking = settings.thinkingLevel)
                Route.QUESTION_ONLY -> {
                    // Salt okunur yalnızca gerçek bir soru görevinde; yazma niyeti varsa READ_WRITE başla.
                    val ro = ReadOnlyMismatchRecovery.readOnlyForRoute(route, request?.text.orEmpty())
                    agentLoop(history, ui, editorRef(), "agent", if (ro) questionSystem() else agentSystem(), "agent",
                        if (ro) questionSpecs else tools.specs, readOnly = ro, stopTool = null,
                        maxOut = settings.maxOutAgent, thinking = settings.thinkingLevel,
                        writeIntent = ReadOnlyMismatchRecovery.hasWriteIntent(request?.text.orEmpty()), writeSpecs = tools.specs)
                }
                null ->
                    if (settings.architectMode) architectFlow(history, ui)
                    else agentLoop(history, ui, singleRef(), "agent", agentSystem(), "agent", tools.specs, readOnly = false, stopTool = null,
                        maxOut = settings.maxOutAgent, thinking = settings.thinkingLevel)
            }
        } finally {
            warm?.cancel()
            if (!isEvolutionSession) {
                successfulTurnCount++
                val ciGreen = runCompletedSteps.any { it.contains("CI geçti") }
                if (ciGreen && runFailedDigests.isNotEmpty()) {
                    val lastDigest = runFailedDigests.last()
                    runCatching {
                        com.suarez.coder.mesh.PostMortemLessonExtractor.recordIfResolved(
                            store = memoryStore,
                            repoKey = tools.activeRepo(),
                            tierTag = if (runMicroConsultUsed) "MicroConsult" else "AgentLoop",
                            errorDigest = lastDigest,
                            fixSummary = runCompletedSteps.lastOrNull() ?: "CI geçti",
                            relatedFiles = runCompletedFiles.toList(),
                            multimodal = multimodalMemory,
                        )
                    }
                }
                val usedModels = history.drop(start).filterIsInstance<ChatMessage.UsageRecord>().map { it.model }.distinct()
                val runDeltaCost = (sessionCost(history) - runStartCostUsd).coerceAtLeast(0.0)
                val firstPass = ciGreen && runFailedDigests.isEmpty()
                val completedPaths = runCompletedFiles.toList()
                val failedList = runFailedDigests.toList()
                runCatching {
                    trajectoryRecorder?.record(
                        com.suarez.coder.mesh.DeterministicTrajectoryRecorder.TrajectoryEntry(
                            taskId = "run-${System.currentTimeMillis()}",
                            repo = tools.activeRepo(),
                            modelChain = usedModels,
                            riskScore = runRiskScore,
                            microConsultUsed = runMicroConsultUsed,
                            costBreakerTripped = runCostBreakerTripped,
                            firstPassGreen = firstPass,
                            costUsd = runDeltaCost,
                            goalSummary = activeUserGoal,
                            targetFiles = completedPaths,
                            failedHypotheses = failedList,
                        ),
                    )
                }
                if (firstPass && activeUserGoal.isNotBlank() && completedPaths.isNotEmpty()) {
                    val learnedLane = when {
                        runRiskScore > com.suarez.coder.mesh.ConfidenceGatedRouter.activeThresholds.microConsultMax ->
                            com.suarez.coder.mesh.ConfidenceGatedRouter.Lane.LOCKED_ARCHITECT_FULL
                        runMicroConsultUsed || runRiskScore > com.suarez.coder.mesh.ConfidenceGatedRouter.activeThresholds.fastCheapMax ->
                            com.suarez.coder.mesh.ConfidenceGatedRouter.Lane.MICRO_CONSULT
                        else -> com.suarez.coder.mesh.ConfidenceGatedRouter.Lane.FAST_CHEAP
                    }
                    runCatching {
                        semanticDecisionCache?.recordDecision(
                            id = "run-${System.currentTimeMillis()}",
                            repo = tools.activeRepo(),
                            kind = com.suarez.coder.mesh.SemanticDecisionCache.RequestKind.TASK,
                            queryText = activeUserGoal,
                            targetFiles = completedPaths,
                            failedHypotheses = failedList,
                            recommendedLane = learnedLane,
                            riskScore = runRiskScore,
                            firstPassGreen = true,
                            costUsd = runDeltaCost,
                        )
                    }
                }
                val nudge = com.suarez.coder.skills.ProactiveSkillNudger.evaluateTurn(
                    totalSuccessfulTurns = successfulTurnCount,
                    resolvedCriticalFailure = ciGreen,
                    requestSummary = activeUserGoal,
                )
                if (nudge.shouldSuggest) {
                    history += ChatMessage.Notice("💡 Beceri Önerisi (${nudge.reason})", nudge.promptHint)
                }
            }
            liveHistory = null
            liveUi = null
            activeWatchdog = null
            tools.onToolHeartbeat = null
            val totalDurationMs = (System.currentTimeMillis() - runStartMs).coerceAtLeast(0L)
            usageSummary(history, start, totalDurationMs)?.let { history += it }
            val npuKv = NpuImpactTelemetry.kvCachePercent(
                history.drop(start).filterIsInstance<ChatMessage.UsageRecord>(),
            )
            val npuSeal = npuImpact.endRun(npuKv)
            if (npuSeal.freshlySealed) {
                npuSeal.run?.badgeLine?.let { line ->
                    history += ChatMessage.Notice(NpuImpactTelemetry.badgeNotice(line))
                }
            }
            architectOverride = null
            architectThinkingOverride = null
            roleOverrides = emptyMap()
            ui.update()
        }
    }

    /** Runs local NPU retrieval plus repo-scoped episodic FixMemory before any Zero-VPS cloud/model work. */
    private suspend fun prepareZeroVpsNpuContext(history: MutableList<ChatMessage>, repoInput: String, requestText: String) {
        val zeroVps = settings.executionMode == com.suarez.coder.execution.ExecutionMode.ZERO_VPS_ACTIONS ||
            settings.sandboxUrl.isBlank()
        if (!zeroVps || isEvolutionSession || forcedReadOnly || botProfile?.readOnly == true ||
            requestText.isBlank() || !ReadOnlyMismatchRecovery.hasWriteIntent(requestText)) return
        val repoRaw = repoInput.ifBlank { tools.activeRepo() }
        if (repoRaw.isBlank()) return
        val repo = tools.normalizeRepo(repoRaw)
        val key = "${repo.lowercase()}|${requestText.trim()}"
        if (lastZeroVpsPrefetchKey == key) return
        lastZeroVpsPrefetchKey = key

        val fixHint = runCatching {
            val signature = com.suarez.coder.ci.AutoHealer.signature(requestText)
            fixMemory?.hint(fixMemory.lookup(repo, signature))
        }.getOrNull()

        val brief = try {
            kotlinx.coroutines.withTimeout(8_000L) {
                com.suarez.coder.context.NpuSemanticBriefBuilder(
                    retriever = hybridCodeRetriever,
                    wheelBus = wheelBus,
                    similarTasksHint = { similarFor?.invoke(repo, requestText) },
                    impactTelemetry = npuImpact,
                ).build(repoKey = repo, request = requestText)
            }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        prefetchedPaths = brief?.topFiles?.map { it.path }.orEmpty()
        val context = buildString {
            if (!fixHint.isNullOrBlank()) append("EPISODIC FIX MEMORY (verify relevance before reuse):\n").append(fixHint).append("\n\n")
            if (brief != null) {
                append("DEVICE-LOCAL ZERO-VPS NPU PREFETCH (0 cloud search calls):\n")
                if (brief.topFiles.isNotEmpty()) append("Likely files: ").append(brief.topFiles.joinToString { it.path }).append('\n')
                if (brief.semanticCapsule.isNotBlank()) append(brief.semanticCapsule)
            }
        }.trim().take(3_200)
        if (context.isNotBlank()) {
            val label = "Zero-VPS NPU prefetch · ${Integer.toHexString(key.hashCode())}"
            val alreadyPresent = history.filterIsInstance<ChatMessage.ContextBlock>().any { it.label == label }
            if (!alreadyPresent) {
                val requestIndex = history.indexOfLast { it is ChatMessage.User && it.text == requestText }
                val insertAt = if (requestIndex >= 0) requestIndex + 1 else history.size
                history.add(insertAt.coerceIn(0, history.size), ChatMessage.ContextBlock(context, label))
            }
        }
    }

    /**
     * Builds a Turn-0 pack from the local graph (and a short GitHub read) and appends it as a context block
     * on the first task message. Returns false for questions, a blank repo, or when nothing relevant was indexed.
     * The system prompt is not touched.
     */
    private suspend fun prepareTurn0(
        history: MutableList<ChatMessage>,
        requestIndex: Int,
        request: ChatMessage.User,
        route: Route?,
        ranked: List<String>,
        rules: String?,
    ): Boolean {
        if (!settings.turn0Pack || isEvolutionSession || route == Route.QUESTION_ONLY || request.isHarnessInternal) return false
        val repo = context.repo.takeIf { it.isNotBlank() }?.let { tools.normalizeRepo(it) } ?: return false
        try {
            kotlinx.coroutines.withTimeout(8_000) {
                val tree = runCatching { tools.filteredTree(repo, context.ref) }.getOrDefault(emptyList())
                val code = tree.filter { e ->
                    val ext = e.path.substringAfterLast('.', "").lowercase()
                    ext in setOf("kt", "kts", "java", "py", "gd") && e.size in 1..250_000
                }
                val paths = code.map { it.path }
                val order = (ranked + prefetchedPaths + com.suarez.coder.decision.RouterLogic.rank(request.text, paths))
                    .map { it.trim().removePrefix("./") }.distinct()
                val targets = order.filter { p ->
                    val ext = p.substringAfterLast('.', "").lowercase()
                    ext in setOf("kt", "kts", "java", "py", "gd") && !com.suarez.coder.context.Turn0ContextPacker.isTestPath(p)
                }.take(com.suarez.coder.context.Turn0ContextPacker.MAX_FILES)
                val tests = targets.flatMap { t ->
                    val base = t.substringAfterLast('/').substringBeforeLast('.')
                    paths.filter { p ->
                        com.suarez.coder.context.Turn0ContextPacker.isTestPath(p) &&
                            p.substringAfterLast('/').contains(base, ignoreCase = true)
                    }
                }.distinct()
                for (path in (targets + tests).distinct()) {
                    val sha = code.firstOrNull { it.path == path }?.sha?.ifBlank { null } ?: path
                    if (!tools.dependencyGraph.needs(path, sha)) continue
                    val text = runCatching { tools.github.readFileRaw(repo, path, context.ref) }.getOrNull() ?: continue
                    tools.symbolIndex.update(path, sha, text)
                    tools.readGate.markRead(path)
                }
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            // The pack is optional.
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // A missing tree must not block the task.
        }
        val sources = tools.dependencyGraph.sources().map { com.suarez.coder.context.Turn0ContextPacker.Source(it.key, it.value) }
        val retriever = hybridCodeRetriever
        val indexedCodeFiles = sources.map { s ->
            com.suarez.coder.context.HybridCodeRetriever.CodeFile(s.path, s.text)
        }
        if (retriever != null && indexedCodeFiles.isNotEmpty()) {
            runCatching { retriever.indexFilesIncremental(repo, indexedCodeFiles, pruneMissing = false) }
        }
        val imageBytesList = if (request.images.isNotEmpty()) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                request.images.mapNotNull { path ->
                    runCatching { java.io.File(path).takeIf { it.isFile }?.readBytes() }.getOrNull()
                }
            }
        } else emptyList()
        val npuVisual = if (imageBytesList.isNotEmpty() && npuVisualCodeMatcher != null) {
            try {
                npuVisualCodeMatcher!!.match(repo, imageBytesList, request.text)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        } else null
        val visualMatch = if (npuVisual == null && imageBytesList.isNotEmpty() && visionEmbedder != null && retriever != null) {
            runCatching {
                visionEmbedder!!.matchUiFilesForImages(repo, imageBytesList, retriever)
            }.getOrNull()
        } else null
        val hybridCodeMap = if (retriever != null && request.text.isNotBlank()) {
            runCatching {
                retriever.retrieveTopCodeMap(
                    repoKey = repo,
                    query = request.text,
                    topK = com.suarez.coder.context.HybridCodeRetriever.DEFAULT_TOP_K,
                    attributeToTurnZero = true,
                    impactTelemetry = npuImpact,
                )
            }.getOrNull()
        } else null
        val visualPaths = npuVisual?.matches?.map { it.path }.orEmpty()
        if (visualPaths.isNotEmpty()) {
            val combined = (visualPaths + hybridCodeMap?.hits?.map { it.path }.orEmpty()).distinct()
            npuImpact.recordTurn0PreFetch(
                fileCount = combined.size,
                lineRangeCount = npuVisual?.matches.orEmpty().sumOf { it.matchedLineRanges.size } +
                    hybridCodeMap?.hits.orEmpty().sumOf { it.matchedLineRanges.size },
                paths = combined,
                latencyMs = hybridCodeMap?.latencyMs ?: 0L,
                recordLatencySample = hybridCodeMap == null,
            )
        }
        val offlineHubHits = if (semanticMemoryHub != null && request.text.isNotBlank()) {
            runCatching {
                semanticMemoryHub!!.searchOffline(request.text, repoKey = repo, topK = 3)
            }.getOrDefault(emptyList())
        } else emptyList()
        val (memories, crossModalPaths) = if (settings.autoInjectMemoryOnTurn0) {
            memoryStore?.let { store ->
                com.suarez.coder.memory.MemoryInjector.recallMultimodal(
                    store = store,
                    multimodal = multimodalMemory,
                    repoKey = repo,
                    task = request.text,
                    imageBytesList = imageBytesList,
                    graph = tools.dependencyGraph,
                    activePaths = ranked,
                    maxChars = com.suarez.coder.context.Turn0ContextPacker.MEMORY_CHAR_CAP,
                )
            } ?: (emptyList<String>() to emptyList<String>())
        } else (emptyList<String>() to emptyList<String>())
        val offlineMemories = offlineHubHits.map { h ->
            "- [ARŞİV|${h.record.kind.name}] ${h.record.title} — ${h.record.summary.take(150)}"
        }
        val combinedMemories = (memories + offlineMemories).distinct()
            .take(com.suarez.coder.memory.MemoryInjector.MAX_ITEMS)
        val effectiveRanked = (
            npuVisual?.matches?.map { it.path }.orEmpty() +
                visualMatch?.matchedFiles?.map { it.path }.orEmpty() +
                hybridCodeMap?.hits?.map { it.path }.orEmpty() +
                crossModalPaths +
                ranked
            ).distinct()
        val hybridBlock = hybridCodeMap?.let {
            com.suarez.coder.context.HybridCodeRetriever.formatStartingMapBlock(it)
        }.orEmpty()
        val visualBlock = visualMatch?.hintBlock.orEmpty()
        val npuVisualSection = com.suarez.coder.context.NpuVisualCodeMatcher.formatContextSection(
            npuVisual?.matches.orEmpty(),
        )
        if (sources.isEmpty() && combinedMemories.isEmpty() && hybridBlock.isBlank() && visualBlock.isBlank() && npuVisualSection.isBlank()) return false
        val ruleLines = rules?.lines()?.map { it.removePrefix("-").trim() }?.filter { line ->
            line.isNotBlank() && !line.startsWith("[")
        }.orEmpty()
        val pack = com.suarez.coder.context.Turn0ContextPacker.pack(
            com.suarez.coder.context.Turn0ContextPacker.Request(
                task = request.text,
                taskKind = com.suarez.coder.context.Turn0ContextPacker.TaskKind.WRITE,
                sources = sources,
                graph = tools.dependencyGraph,
                ranked = effectiveRanked,
                rules = ruleLines,
                memories = combinedMemories,
                visualMatches = npuVisual?.matches.orEmpty(),
                charCap = settings.turn0CharCap,
            ),
        )
        val extraHints = listOf(hybridBlock, visualBlock).filter { it.isNotBlank() }.joinToString("\n\n")
        val finalBlock = when {
            pack.used && extraHints.isNotBlank() -> "${pack.block.trimEnd()}\n\n$extraHints"
            pack.used -> pack.block
            extraHints.isNotBlank() -> "${com.suarez.coder.context.Turn0ContextPacker.HEADER}\n$extraHints"
            else -> return false
        }
        val at = (requestIndex + 1 until history.size).lastOrNull { history[it] is ChatMessage.ContextBlock } ?: requestIndex
        history.add(at + 1, ChatMessage.ContextBlock(finalBlock, "TURN-0 BAĞLAM PAKETİ"))
        val visualNotice = npuVisual?.noticeLine().orEmpty()
        if (visualNotice.isNotBlank()) {
            history.add(at + 2, ChatMessage.Notice(visualNotice))
        }
        return true
    }

    /** True for a vague change request when the user has not just answered our questions. */
    fun needsClarification(d: RoutingDecision, history: List<ChatMessage>): Boolean {
        if (suppressClarificationForTurn || !settings.clarifyFirst || isEvolutionSession || d.route == Route.QUESTION_ONLY) return false
        val clarity = d.clarity ?: return false
        if (clarity >= com.suarez.coder.decision.RouterLogic.CLARITY_MIN) return false
        val lastUser = history.indexOfLast { it is ChatMessage.User }
        val prev = history.subList(0, maxOf(lastUser, 0)).lastOrNull { it is ChatMessage.Assistant } as? ChatMessage.Assistant
        return prev?.text?.startsWith(CLARIFY_MARK) != true
    }

    /** One short, cheap call (the executor model): at most 3 questions, each with a sensible default. */
    private suspend fun askClarification(history: MutableList<ChatMessage>, ui: AgentUi, request: String, clarity: Double) {
        val system = "You are an autonomous coding agent with full read, edit, compile, and PR access to the user's connected GitHub repository. NEVER claim you lack repo access and NEVER ask how to deliver code or diffs. The user's request to a coding assistant is too vague to implement well. Ask at most 3 short, numbered questions " +
            "in the user's language whose answers would change what gets built (what, where, how it should behave). For each, offer a " +
            "sensible default in parentheses so the user can just say \"varsayılanlarla devam\". No preamble."
        val reply = callModel(history, listOf(ChatMessage.User(request.take(16_000) + (recentContext(history)?.let { "\n\nPrevious exchange:\n$it" } ?: ""))),
            editorRef(), "agent", system, emptyList(), ui, useCache = false, maxOut = 1_500, thinking = "low")
        history += ChatMessage.Assistant("$CLARIFY_MARK Başlamadan önce netleştirelim (istek netliği %${(clarity * 100).toInt()}):\n\n" + reply.text.trim(), model = reply.model)
        ui.update()
    }

    /** The previous exchange as plain text, so follow-ups like "devam et" can be classified. */
    private fun recentContext(history: List<ChatMessage>): String? {
        val lastUser = history.indexOfLast { it is ChatMessage.User }
        if (lastUser <= 0) return null
        val prevAnswer = history.subList(0, lastUser).lastOrNull { it is ChatMessage.Assistant && it.text.isNotBlank() } as? ChatMessage.Assistant
        val prevUser = history.subList(0, lastUser).lastOrNull { it is ChatMessage.User } as? ChatMessage.User
        if (prevAnswer == null && prevUser == null) return null
        return buildString {
            prevUser?.let { append("User: ").append(it.text.take(300)).append('\n') }
            prevAnswer?.let { append("Assistant: ").append(HistoryPruner.stripCodeBlocks(it.text).take(500)) }
        }
    }

    private fun modeName(r: Route) = when (r) {
        Route.SIMPLE_EDIT -> "Hızlı Mod (${editorRef().model})"
        Route.QUESTION_ONLY -> "Soru Modu (${editorRef().model})"
        Route.COMPLEX_ARCHITECT -> "Mimar Modu (${architectRef().model} + ${editorRef().model})"
    }

    /**
     * Middle rung of the editor ladder: the configured model, or the cheapest known model priced between the editor and
     * the architect (e.g. a Flash model between Flash-Lite and Neon). Null when none fits or set to "none".
     */
    fun escalationRef(): ModelRef? {
        if (modelOverride != null) return null
        if (settings.escalationModel.equals("none", true)) return null
        ModelRef.parse(settings.escalationModel)?.let { parsed ->
            if (!settings.freeOnlyMode || isFreeModel(parsed)) return parsed
        }
        val skip = Regex("tts|image|live|decision|embedding|transcribe|robotics|omni|banana", RegexOption.IGNORE_CASE)
        if (settings.freeOnlyMode) {
            return freeCandidates()
                .filter { !skip.containsMatchIn(it.model) }
                .firstOrNull { it.key != editorRef().key && it.key != architectRef().key }
        }
        val lo = Pricing.blended(price(editorRef().model))
        val hi = Pricing.blended(price(architectRef().model))
        val candidates = (settings.modelCatalog + listOf("gemini/gemini-3.8-flash", "gemini/gemini-2.5-flash"))
            .distinct().mapNotNull { ModelRef.parse(it) }
            .filter { !skip.containsMatchIn(it.model) }
            .filter { settings.keyFor(it.provider).isNotBlank() }
            .filter { it.key != editorRef().key && it.key != architectRef().key }
            .filter { Pricing.blended(price(it.model)) in (lo * 1.2)..(hi * 0.8) }
        val catalog = settings.modelCatalog.toSet()
        val pool = candidates.filter { it.key in catalog }.ifEmpty { candidates }
        return pool.minByOrNull { Pricing.blended(price(it.model)) }
    }

    /** Model for tier-2 routing: the configured one, else the cheapest catalog model whose thinking can be turned (nearly) off. */
    fun routerRef(): ModelRef? {
        ModelRef.parse(settings.routerModel)?.let { parsed ->
            if (!settings.freeOnlyMode || isFreeModel(parsed)) return parsed
        }
        if (settings.freeOnlyMode) {
            return freeCandidates().firstOrNull()
        }
        val candidates = (settings.modelCatalog + listOf("gemini/gemini-2.5-flash-lite", "gemini/gemini-3.1-flash-lite", "deepseek/deepseek-chat"))
            .distinct().mapNotNull { ModelRef.parse(it) }
            .filter { settings.keyFor(it.provider).isNotBlank() }
            .filter { Pricing.canNearlyDisableThinking(it.model) }
        val catalog = settings.modelCatalog.toSet()
        // Prefer models the account actually listed; fall back to the built-in candidates.
        val pool = candidates.filter { it.key in catalog }.ifEmpty { candidates }
        return pool.minByOrNull { Pricing.blended(price(it.model)) }
    }

    /** Returns (route, model, cost) or null when the classifier is unavailable or unsure. */
    private suspend fun cheapRoute(history: MutableList<ChatMessage>, request: String, ui: AgentUi): Triple<Route, ModelRef, Double>? {
        val ref = routerRef() ?: return null
        val system = "You classify requests sent to a coding assistant that edits a GitHub repository. Reply with exactly one word: " +
            "SIMPLE (single-file bug fix, UI/style/text change, small refactor, clearly scoped change, debugging a reported error, " +
            "or a GitHub operation), COMPLEX (only a new feature or structural change across several files that needs design) " +
            "or QUESTION (no code change needed). When unsure between SIMPLE and COMPLEX, answer SIMPLE."
        val prompt = (recentContext(history)?.let { "Previous exchange:\n$it\n\n" } ?: "") + "Request:\n" + request.take(2_000)
        val scratch = ArrayList<ChatMessage>()
        return try {
            val reply = kotlinx.coroutines.withTimeout(8_000) {
                callModel(scratch, listOf(ChatMessage.User(prompt)), ref, "router", system, emptyList(), ui,
                    useCache = false, maxOut = 10, thinking = "minimal")
            }
            val recs = scratch.filterIsInstance<ChatMessage.UsageRecord>()
            history.addAll(recs)
            LocalRouter.parseOneWord(reply.text)?.let { Triple(it, ref, recs.sumOf { r -> costOf(r) }) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: StopException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun pct(v: Double) = "%${(v * 100).roundToInt()}"

    private fun manualModeLabel() =
        if (settings.architectMode) "Mimar Modu (${architectRef().model} + ${editorRef().model})" else singleRef().model

    fun routeInfo(d: RoutingDecision): ChatMessage.RouteInfo {
        if (d.fallbackReason != null) {
            return ChatMessage.RouteInfo(
                "Decision 1 kullanılamadı (${d.fallbackReason.take(80)}) → manuel seçim: ${manualModeLabel()}",
                null, "MANUAL", !settings.architectMode,
            )
        }
        val mode = when (d.route) {
            Route.SIMPLE_EDIT -> "Hızlı Mod (${editorRef().model}, ${pct(d.confidence)} güven)"
            Route.QUESTION_ONLY -> "Soru Modu (${editorRef().model}, ${pct(d.confidence)} güven)"
            Route.COMPLEX_ARCHITECT ->
                if (d.upgraded && d.rawRoute == Route.SIMPLE_EDIT) "Mimar Modu (basit düzenleme ${pct(d.confidence)} < %75, yükseltildi)"
                else if (d.upgraded) "Mimar Modu (karar okunamadı, güvenli seçim)"
                else "Mimar Modu (${architectRef().model} + ${editorRef().model}, ${pct(d.confidence)} güven" +
                    (d.complexity?.let { c -> ", zorluk ${"%.1f".format(c)}/3" } ?: "") + ")"
        }
        val files = when {
            d.manualFiles -> "📎 manuel dosyalar korundu"
            d.totalFiles > 0 -> "${d.selected.size}/${d.totalFiles} dosya seçildi"
            else -> null
        }
        val who = if (d.decisionModel?.contains('/') == true) d.decisionModel.substringAfterLast('/') else "Decision 1"
        val text = listOfNotNull("$who → $mode", files, "${d.latencyMs} ms").joinToString(" • ")
        val detail = buildString {
            if (d.routeProbabilities.isNotEmpty()) {
                append("Sınıflandırma olasılıkları:\n")
                d.routeProbabilities.entries.sortedByDescending { it.value }.forEach { append("  ${it.key}: ${pct(it.value)}\n") }
            }
            if (d.selected.isNotEmpty()) {
                append("\nBağlama eklenen dosyalar (evet olasılığı):\n")
                d.selected.forEach { append("  ${it.path}: ${pct(it.yes)}\n") }
            } else if (!d.manualFiles && d.totalFiles > 0) append("\nEşik (%60) üzerinde dosya yok; otomatik bağlam eklenmedi.\n")
            d.complexity?.let { c ->
                append("\nZorluk: ${"%.1f".format(c)} / 3")
                if (architectOverride != null) append(" → orta Mimar: ${architectOverride!!.model}, düşünme low")
                append('\n')
            }
            append("\nKarar çağrısı: ${d.inputTokens} giriş token, 0 çıkış token.")
        }
        return ChatMessage.RouteInfo(text, detail, d.route.name, d.route != Route.COMPLEX_ARCHITECT)
    }

    private fun usageSummary(history: List<ChatMessage>, from: Int, durationMs: Long = 0L): ChatMessage.Notice? {
        val recs = history.drop(from).filterIsInstance<ChatMessage.UsageRecord>()
        val durLabel = if (durationMs >= 1_000L) DurationFormatter.formatDurationTr(durationMs) else null
        if (recs.isEmpty()) {
            return durLabel?.let { ChatMessage.Notice("⏱ Süre $it") }
        }
        val overrides = Pricing.parseOverrides(settings.priceOverrides)
        fun estimated(model: String) = !Pricing.isKnown(model) && model !in openRouterModels() && overrides.keys.none { model.lowercase().contains(it) } &&
            recs.any { it.model == model && it.actualUsd == null }
        val parts = recs.groupBy { it.role to it.model }.map { (k, list) ->
            val (role, model) = k
            val u = list.fold(Usage()) { acc, r -> acc + r.usage }
            val c = list.sumOf { costOf(it) }
            val name = if (role in setOf("architect", "editor", "router", "planner", "reviewer")) "${roleLabel(role)} ($model)" else roleLabel(role)
            if (role == "cache") "$name ${Pricing.formatUsd(c)}"
            else "$name ${Pricing.formatTokens(u.input)}→${Pricing.formatTokens(u.output + u.thoughts)} ${Pricing.formatUsd(c)}" +
                if (estimated(model)) "*" else ""
        }
        val total = recs.sumOf { costOf(it) }
        val callRecs = recs.filter { it.role != "cache" && it.role != "decision" }
        val hit = cacheHitRate(callRecs)
        val flexCalls = recs.count { it.label == "flex" }
        val detail = (lastAnatomy?.let { "İstek anatomisi (son ana çağrı, yaklaşık): $it\n" } ?: "") +
            (durLabel?.let { "Toplam süre: $it\n" } ?: "") +
            (hit?.let { "Önbellekten okunan giriş: %${(it * 100).roundToInt()} (${callRecs.sumOf { r -> r.usage.cached }} / ${callRecs.sumOf { r -> r.usage.input }} token)\n" } ?: "") +
            (if (flexCalls > 0) "Flex (%50 indirimli) çağrı: $flexCalls\n" else "") +
            "Önbellek durumu: ${cache.describe()}\n" + recs.groupBy { it.role to it.model }.entries.joinToString("\n") { (k, list) ->
            val u = list.fold(Usage()) { acc, r -> acc + r.usage }
            "${roleLabel(k.first)} (${k.second}), ${list.size} çağrı: giriş ${u.input} (önbellekten ${u.cached}), " +
                "çıkış ${u.output}, düşünme ${u.thoughts}, maliyet ${money(list.sumOf { costOf(it) })}"
        } + "\n" + recs.groupBy {
            when {
                it.model.startsWith("gemini") -> "Gemini"
                it.model.startsWith("deepseek") && !it.model.contains('/') -> "DeepSeek"
                it.model.startsWith("claude") -> "Claude"
                it.model.startsWith("qwen") && !it.model.contains('/') -> "Qwen"
                it.model.startsWith("nvidia/") || it.model.startsWith("meta/") || it.model.startsWith("deepseek-ai/") -> "NVIDIA NIM"
                it.model.contains('/') -> "OpenRouter"
                else -> "Gemini"
            }
        }.entries.joinToString("\n") { (p, l) ->
            "$p toplamı: ${money(l.sumOf { costOf(it) })}"
        } + "\nOturum toplamı: ${money(sessionCost(history))}" +
            (if (recs.any { estimated(it.model) }) "\n* Tahmini fiyat: bu model fiyat tablosunda yok; Ayarlar > Fiyat düzeltmeleri'nden girin." else "")
        val durPart = durLabel?.let { " · Süre $it" } ?: ""
        val hitText = hit?.let { " · KV %${(it * 100).roundToInt()}" } ?: ""
        val wt = wheelTelemetrySnapshot()
        val wheelHeadPart = " · ${wt.activeGear.shortLabel}" +
            (if (wt.l2PagedCount > 0) " · L2 Sayfa: ${wt.l2PagedCount}" else "")
        val wheelDetailBlock = "\nTekerlek: ${wt.activeGear.badgeLabel} (${wt.activeRing.shortLabel}, İşçi:${wt.parallelWorkerCount})" +
            " · L2 Sayfa: ${wt.l2PagedCount} (~${Pricing.formatTokens(wt.l2SavedTokensEstimate.toLong())} token tasarrufu)" +
            " · Efor: ${wt.effortSummaryLabel} · Hub: ${wt.hubEntriesCount} kayıt/${wt.hubRecallCount} hatırlama" +
            (if (wt.backpressureCount > 0) " · Geri-Akış: ${wt.backpressureCount}" else "") +
            (if (wt.failureChordCount > 0) " · FailureChord: ${wt.failureChordCount}" else "") +
            (if (wt.activePrefixHash.isNotBlank()) " · Önek #${wt.activePrefixHash.take(6)} (%${wt.prefixCacheReusePercent})" else "") +
            (if (wt.shortCircuitBypassCount > 0) " · Kısa Devre: ${wt.shortCircuitBypassCount}" else "")
        val counters = HashMap<String, Int>()
        val steps = recs.filter { it.role in setOf("architect", "agent", "editor", "escalation", "planner", "reviewer") }.joinToString("\n") { r ->
            val n = counters.merge(r.role, 1, Int::plus)
            val u = r.usage
            val cachePct = if (u.input > 0) (u.cached * 100 / u.input) else 0
            "  ${roleLabel(r.role)} adım $n (${r.model}): ${Pricing.formatTokens(u.input)} giriş (önbellek %$cachePct) → " +
                "${Pricing.formatTokens(u.output)} çıkış + ${Pricing.formatTokens(u.thoughts)} düşünme · ${Pricing.formatUsd(costOf(r))}" +
                if (r.label == "flex") " (Flex)" else ""
        }
        val detailWithWheel = detail + wheelDetailBlock
        val detailWithSteps = if (steps.isBlank()) detailWithWheel else "Adım adım:\n$steps\n\n$detailWithWheel"
        return ChatMessage.Notice("💰 " + parts.joinToString(" · ") + " · Toplam ${money(total)}$durPart$hitText$wheelHeadPart", detailWithSteps)
    }

    /** Folds compacted old turns into a short summary once they get large (only right after a checkpoint). */
    private suspend fun maybeSummarize(history: MutableList<ChatMessage>, ui: AgentUi) {
        val p = HistoryPruner.prepare(history, settings.keepTurns)
        if (HistoryPruner.charSize(p.summarizable) < evolved.int("context.summarizeTokens")) return
        val prompt = buildString {
            if (p.summary != null) append("Önceki özet:\n").append(p.summary).append("\n\n")
            append("Konuşma:\n").append(HistoryPruner.transcript(p.summarizable))
        }
        val system = "Summarize this coding conversation for a future assistant in at most 15 short bullet points, in the conversation's language. " +
            "Keep: user goals and preferences, repos/branches/files touched, decisions, commits and PRs (with links), open problems. Drop code and tool output."
        try {
            val scratch = ArrayList<ChatMessage>()
            val reply = callModel(scratch, listOf(ChatMessage.User(prompt)), editorRef(), "summary", system, emptyList(), ui,
                useCache = false, maxOut = 1024, thinking = "minimal")
            val rec = scratch.filterIsInstance<ChatMessage.UsageRecord>()
            if (reply.text.isNotBlank() && !reply.text.startsWith("(Model boş")) {
                history.add(p.summaryInsertIndex, ChatMessage.Summary(reply.text.trim()))
                history.addAll(p.summaryInsertIndex + 1, rec)
                ui.update()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: StopException) {
            throw e
        } catch (e: Exception) {
            history += ChatMessage.Notice("Özetleme yapılamadı, kısaltılmış geçmişle devam ediliyor: ${e.message}")
        }
    }

    /**
     * Tool-use loop. Returns the [stopTool] call when the model makes it (its result is left to the caller),
     * or null when the model answered without tools.
     *
     * Kanca hattı: gözlemci (notification) kancaları bu döngüyü asla durdurmaz; yalnızca engelleyici
     * (interception) kancalar CompiledGuardEngine → BotPolicyGateway → TestIntegrityGuard →
     * ProofCarryingPatchGate sırasıyla çalışır. Tüm yürütme çağrıları WorkspaceExecutionSeam üzerinden akar.
     */
    suspend fun agentLoop(
        history: MutableList<ChatMessage>,
        ui: AgentUi,
        ref: ModelRef,
        role: String,
        system: String,
        stableKind: String?,
        toolSpecs: List<ToolSpec>,
        readOnly: Boolean,
        stopTool: String?,
        maxOut: Int? = null,
        maxReads: Int? = null,
        thinking: String? = null,
        allowOps: Boolean = false,
        writeIntent: Boolean = false,
        writeSpecs: List<ToolSpec>? = null,
    ): ToolCall? {
        var consecutiveFailures = 0
        var reads = 0
        var cur = ref
        var watchdogStrikes = 0
        var swappedImplementer = false
        // Sınırlı cerrahi Mimar devri: en fazla MAX_ARCHITECT_RECOVERY_TURNS tur, sonra Uygulayıcıya geri dönüş.
        val architectRecovery = ArchitectRecoveryWindow()
        var preRecoveryRef: ModelRef? = null
        var preRecoveryThink: String? = null
        watchdogProse = !readOnly && role in setOf("agent", "editor", "escalation")
        val ci = CiController.CiState()
        val runwayBreaker = com.suarez.coder.mesh.RunwayCostCircuitBreaker(budgetUsd = settings.budgetUsd)
        val loopStartCostUsd = sessionCost(history)
        var loopPassingTests = 0
        var loopResolvedErrors = 0
        // Yetki kurtarma: yazma niyetli görevde salt okunur yanıt gelirse oturumu bir kez READ_WRITE'a yükselt.
        var ro = readOnly
        var specs = toolSpecs
        var upgrades = 0
        fun tryUpgrade(why: String): Boolean {
            if (!ro || !writeIntent) return false
            val action = ReadOnlyMismatchRecovery.next(upgrades)
            if (action == ReadOnlyMismatchRecovery.Action.HANDOFF) return false
            upgrades++
            ro = false
            specs = writeSpecs ?: toolSpecs
            history += ChatMessage.User(ReadOnlyMismatchRecovery.upgradePrompt(), isHarnessInternal = true)
            history += ChatMessage.Notice(ReadOnlyMismatchRecovery.statusLine(action), why)
            ui.update()
            return true
        }
        // Adaptive budget: the executor starts with low thinking and goes back to the configured level once it struggles.
        val adaptiveThink = settings.adaptiveBudget && role == "agent" && !ro && thinking in setOf("medium", "high", "xhigh")
        var think = if (adaptiveThink) "low" else thinking
        fun raiseThinking(why: String) {
            if (think != thinking) { think = thinking; history += ChatMessage.Notice("Düşünme seviyesi $thinking'e yükseltildi ($why)") }
        }
        var lastTurnWasReadOnlyOnly = true
        // Şeffaflık: salt okunur fazda başlayan görev zaman çizelgesine tek satırla kaydedilir.
        if (ro) {
            history += ChatMessage.Notice(ReadOnlyMismatchRecovery.phaseLine())
            ui.update()
        }
        try {
        for (step in 1..settings.maxSteps) {
            activeLoopModelRef = cur
            ui.step(step, null)
            // Sınırlı cerrahi pencere: bütçe tükendiğinde veya ilk başarılı yama sonrası kontrol Uygulayıcıya döner.
            if (architectRecovery.active && architectRecovery.onTurnStart()) {
                val back = preRecoveryRef ?: cur
                cur = back
                think = preRecoveryThink
                preRecoveryRef = null
                preRecoveryThink = null
                wheelArchitectRecoveryActive = false
                notifyWheelTelemetry()
                history += ChatMessage.Notice(
                    "🔁 Sınırlı cerrahi kurtarma tamamlandı: kontrol Uygulayıcıya (${back.model}) geri devredildi (Kilitli Mimar modeli değişmedi).",
                )
                history += ChatMessage.User(
                    "[KURTARMA DEVRİ TAMAM — UYGULAYICI]: Mimar cerrahi düzeltmeyi uyguladı. Göreve normal uygulama planıyla devam et; " +
                        "aynı başarısız adımı tekrarlama, mevcut temiz işi koru.",
                    isHarnessInternal = true,
                )
                ui.update()
            }
            when (val wv = activeWatchdog?.evaluate()) {
                is ExecutionWatchdog.Verdict.HandoffToLockedArchitect -> {
                    val arch = architectRef()
                    if (!architectRecovery.active) {
                        preRecoveryRef = cur
                        preRecoveryThink = think
                    }
                    architectRecovery.start()
                    cur = arch
                    think = architectThinking()
                    wheelArchitectRecoveryActive = true
                    notifyWheelTelemetry()
                    history += ChatMessage.Notice(
                        "🛡️ Watchdog Seviye 2 (3 dk ilerlemesiz): Kilitli Mimara (${arch.model}) sınırlı cerrahi kurtarma devri " +
                            "(en fazla $MAX_ARCHITECT_RECOVERY_TURNS tur veya ilk başarılı yama; sonra Uygulayıcıya geri dönüş)",
                        wv.reason,
                    )
                    history += ChatMessage.User(
                        "[WATCHDOG CERRAHİ KURTARMA — KİLİTLİ MİMAR]: Son 3 dakikada yeni dosya değişikliği, test geçişi veya aşama ilerlemesi olmadı. " +
                            "Son hata: ${activeWatchdog?.lastObservedError.orEmpty().ifBlank { "tekrarlayan döngü" }}. " +
                            "Aynı başarısız adımı tekrarlama; mevcut temiz işi koruyarak doğrudan cerrahi düzeltme uygula. " +
                            "En fazla $MAX_ARCHITECT_RECOVERY_TURNS cerrahi turun var; ilk başarılı yamadan sonra kontrol Uygulayıcıya geri devredilecek.",
                        isHarnessInternal = true,
                    )
                    ui.update()
                }
                is ExecutionWatchdog.Verdict.HardStopStagnation -> {
                    history += ChatMessage.Notice(
                        "🛑 Watchdog Seviye 3 (6 dk ilerlemesiz kesin durdurma)\n${wv.rootCause3Lines}",
                        isError = true,
                        code = com.suarez.coder.llm.NoticeCode.WATCHDOG_L3,
                    )
                    ui.update()
                    throw WatchdogStagnationException(wv.rootCause3Lines, wv.stagnantMs)
                }
                else -> Unit
            }
            val steers = drainSteers()
            if (steers.isNotEmpty()) {
                val combined = steers.joinToString("\n- ")
                history += ChatMessage.User("[KULLANICI CANLI YÖNLENDİRMESİ — HEMEN UYGULA]:\n- $combined", isHarnessInternal = true)
                history += ChatMessage.Notice("↪️ Canlı yönlendirme uygulandı", combined)
                ui.update()
            }
            // Rare bulk compaction instead of re-shortening every step: the prefix changes once, then stays cacheable.
            val pace = com.suarez.coder.cost.FinOpsArbitrageEngine.pace(cacheTtl, cacheProviderKey())
            val tail = if (pace.preferCompactAndTurn0) minOf(settings.compactTailChars, 24_000) else settings.compactTailChars
            HistoryPruner.checkpointIndex(history, settings.keepTurns, tail)?.let { idx ->
                val curChars = HistoryPruner.charSize(history)
                val econ = com.suarez.coder.cost.FrontierHarnessOptimizer.evaluatePruneEconomics(
                    prefixTokens = ((system.length + (snapshots[stableKind]?.length ?: 0)) / 4).toLong(),
                    evictableTokens = ((curChars - tail).coerceAtLeast(0) / 4).toLong(),
                    remainingTurns = (settings.maxSteps - step).coerceAtLeast(1),
                    inputPricePerMillionUsd = price(cur.model).input,
                    hardCapReached = curChars >= tail * 2,
                )
                if (econ.shouldPrune) {
                    val mmuEvict = tools.memoryMmu.evictEligibleToL2Async(
                        history = history,
                        keepRecentTurns = com.suarez.coder.wheel.NpuVirtualMemoryMmu.DEFAULT_L1_RECENT_TURNS,
                        minChars = com.suarez.coder.wheel.NpuVirtualMemoryMmu.DEFAULT_EVICT_MIN_CHARS,
                        upToExclusive = idx,
                    )
                    history.add(idx, ChatMessage.CompactMark)
                    snapshots.clear()
                    val mmuNote = if (mmuEvict.pagedCount > 0) " · L2 Sayfa +${mmuEvict.pagedCount} (~${mmuEvict.savedTokensEstimate} token)" else ""
                    history += ChatMessage.Notice("🗜 Geçmiş toplu sıkıştırıldı (${econ.reason})$mmuNote; önbellek bu adımda bir kez yenilenecek.")
                    maybeSummarize(history, ui)
                    notifyWheelTelemetry()
                    ui.update()
                }
            }
            val stable = stableKind?.let { stableContext(it, history, ui) }
            val prepared = HistoryPruner.prepare(history, settings.keepTurns)
            val compressedRaw = if (settings.forensicDiffEnabled) com.suarez.coder.context.TokenBudgetCompressor.compress(prepared.messages) else prepared.messages
            val smallMode = when {
                settings.freeOnlyMode || cur.model.contains(":free") -> com.suarez.coder.evolution.PinnedGoalAnchor.Mode.FREE_AGENT
                cur.model.contains("flash-lite") || cur.model.contains("mini") || cur.model.contains("nano") -> com.suarez.coder.evolution.PinnedGoalAnchor.Mode.FAST_SMALL
                else -> com.suarez.coder.evolution.PinnedGoalAnchor.Mode.OTHER
            }
            val anchored = if (goalAnchor.applies(smallMode) && activeUserGoal.isNotBlank()) {
                val lastIdx = compressedRaw.indexOfLast { it is ChatMessage.User }
                if (lastIdx >= 0) {
                    compressedRaw.mapIndexed { idx, m ->
                        if (idx == lastIdx && m is ChatMessage.User) {
                            m.copy(
                                text = goalAnchor.apply(
                                    m.text,
                                    smallMode,
                                    activeUserGoal,
                                    runCompletedSteps.takeLast(3).joinToString("; ").ifBlank { "Başlangıç" },
                                    "Mevcut hatayı çöz ve doğrula",
                                ),
                            )
                        } else m
                    }
                } else compressedRaw
            } else compressedRaw
            val compressed = if (!ro && isFreeOrSmallModel(cur)) {
                appendSmallModelTurnContext(anchored, cur)
            } else {
                anchored
            }
            val stepSpecs = (if (settings.lazyToolSchemas && stopTool == null) tools.activeSpecs(!ro) else specs)
                .filter { it.name !in modeDeniedTools }
            wheelReadOnlyTurn = ro || (runCompletedFiles.isEmpty() && lastTurnWasReadOnlyOnly && consecutiveFailures == 0 && !wheelBackpressureActive && !wheelFirstCompileOrTestFail)
            wheelSingleFilePatchTurn = !wheelReadOnlyTurn && runCompletedFiles.size <= 1
            wheelRepeatedErrorCount = consecutiveFailures
            val reply = try {
                callModel(history, compressed, cur, role, system, stepSpecs, ui, maxOut = maxOut, thinking = think, stable = stable)
            } catch (e: com.suarez.coder.llm.WatchdogCut) {
                watchdogStrikes++
                history += ChatMessage.User(com.suarez.coder.llm.MidStreamWatchdog.CONSTRAINT, isHarnessInternal = true)
                ui.update()
                if (watchdogStrikes == 1) continue
                val roleLocked = com.suarez.coder.llm.RoleBindingResolver.isRoleStringLocked(settings, role, botProfile)
                val backup = if (!swappedImplementer && !roleLocked && role !in setOf("architect", "planner")) backupImplementer(cur) else null
                if (backup != null) {
                    history += ChatMessage.Notice("Yedek uygulayıcıya geçildi (${backup.model}). Kilitli mimar modeli değişmedi.")
                    cur = backup
                    swappedImplementer = true
                    watchdogStrikes = 1
                    ui.update()
                    continue
                }
                history += ChatMessage.Notice("Akış devre kesicisi ikinci kez durdurdu.", e.partialText.take(300), isError = true)
                return null
            }
            history += reply
            ui.update()
            if (reply.toolCalls.isEmpty()) {
                // Yetki kurtarma: "yetkim yok" halüsinasyonu → yükselt ve aynı görevi bir kez daha dene.
                if (ReadOnlyMismatchRecovery.isMismatch(reply.text, writeIntent, ro)) {
                    if (tryUpgrade("model yazma yetkisi olmadığını söyledi")) continue
                    // Yükseltme tükendi: salt okunur oturumu kapat, görev yazma yetkili Uygulayıcı'ya devredilir.
                    history += ChatMessage.Notice(ReadOnlyMismatchRecovery.statusLine(ReadOnlyMismatchRecovery.Action.HANDOFF),
                        "Görev yazma gerektiriyor; bu salt okunur oturum burada bırakıldı.")
                    ui.update()
                    return null
                }
                // Until green: the model may not stop on a red CI (twice at most, then the user decides).
                if (settings.untilGreen && ci.lastFailed && !ro && !isEvolutionSession && ci.nudges < 2) {
                    ci.nudges++
                    history += ChatMessage.User(AUTO_NUDGE + "CI hâlâ kırmızı. Son hatayı düzelt, commit et ve ci_wait ile doğrula; " +
                        "düzeltilemiyorsa nedenini kısaca açıkla.")
                    ui.update()
                    continue
                }
                return null
            }

            var stopCall: ToolCall? = null
            val calls = reply.toolCalls
            // Same-turn read-only calls run concurrently with coroutineScope { map { async { ... } }.awaitAll() } in original order.
            var startIdx = 0
            if (calls.size > 1 && calls.all { it.name in PARALLEL_SAFE } && maxReads == null) {
                ui.step(step, calls.firstOrNull()?.name)
                ui.status("${calls.size} salt-okunur çağrı paralel çalışıyor")
                val results = ParallelToolExecutor.executeOrdered(
                    calls = calls,
                    isParallelSafe = { true },
                ) { c -> executeTool(c, ro, allowOps, NoStatusUi(ui), role) }
                ui.status(null)
                results.forEach { (r, _) -> history += r }
                consecutiveFailures = if (results.all { it.first.isError }) consecutiveFailures + 1 else 0
                if (results.all { it.first.isError }) {
                    activeWatchdog?.recordFailure(results.firstOrNull()?.first?.content.orEmpty())
                }
                lastTurnWasReadOnlyOnly = true
                wheelRepeatedErrorCount = consecutiveFailures
                notifyWheelTelemetry()
                ui.update()
                continue
            } else if (calls.size > 1 && maxReads == null) {
                var leadReads = 0
                while (leadReads < calls.size && calls[leadReads].name in PARALLEL_SAFE) leadReads++
                if (leadReads >= 2) {
                    val readBatch = calls.subList(0, leadReads)
                    ui.step(step, readBatch.firstOrNull()?.name)
                    ui.status("$leadReads salt-okunur çağrı paralel çalışıyor")
                    val results = ParallelToolExecutor.executeOrdered(
                        calls = readBatch,
                        isParallelSafe = { true },
                    ) { c -> executeTool(c, ro, allowOps, NoStatusUi(ui), role) }
                    ui.status(null)
                    results.forEach { (r, _) -> history += r }
                    ui.update()
                    startIdx = leadReads
                }
            }
            var stepHadNonRead = false
            for (i in startIdx until calls.size) {
                val call = calls[i]
                if (call.name !in PARALLEL_SAFE && call.name != "update" && call.name != "update_todos") {
                    stepHadNonRead = true
                }
                ui.step(step, call.name)
                if (call.name == stopTool) { stopCall = call; continue }
                val readCount = if (call.name == "github_read_files") call.args.optJSONArray("paths")?.length() ?: 1 else 1
                if (maxReads != null && call.name in setOf("github_read_file", "github_read_files") && reads >= maxReads) {
                    history += ChatMessage.ToolResult(call.id, call.name,
                        "Okuma sınırına ($maxReads dosya) ulaşıldı. Repo haritası ve okuduğun dosyalarla planı şimdi submit_plan ile gönder.")
                    ui.update()
                    continue
                }
                if (call.name in setOf("github_read_file", "github_read_files")) reads += readCount
                var (result, rejected) = executeTool(call, ro, allowOps, ui, role)
                if (call.name == "ci_wait" && !result.isError) {
                    val (r2, next) = ciController.afterCi(call, result, ci, cur, history, ui)
                    result = r2
                    if (ci.lastFailed) {
                        raiseThinking("kırmızı CI")
                        wheelFirstCompileOrTestFail = true
                        activeWatchdog?.recordFailure(result.content.take(200))
                        tools.memoryMmu.ledger.recordGradleOutcome(exitCode = 1, rawOutput = result.content)
                        runCatching {
                            wheelBus.publishToHub(
                                node = com.suarez.coder.wheel.WheelNode.VERIFIER,
                                kind = com.suarez.coder.wheel.SemanticWheelBus.HubArtifactKind.ERROR,
                                title = "Kırmızı CI",
                                content = result.content.takeLast(1_200),
                                files = runCompletedFiles.toList(),
                            )
                        }
                        notifyWheelTelemetry()
                        val key = "${tools.activeRepo()}@${context.ref ?: settings.defaultBranch}"
                        lastCheckpointByBranch[key]?.let { cpId ->
                            val rb = speculativeStack?.checkAndRollback(cpId, errorsAfter = 1)
                            if (rb != null && rb.rolledBack) {
                                history += ChatMessage.Notice("⏪ SpeculativeCheckpointStack: ${rb.message}")
                            }
                        }
                    } else {
                        loopPassingTests++
                        runCompletedSteps += "CI geçti"
                        wheelFirstCompileOrTestFail = false
                        wheelBackpressureActive = false
                        tools.memoryMmu.ledger.recordGradleOutcome(exitCode = 0, rawOutput = result.content)
                        wheelBus.markVerifierPassed()
                        notifyWheelTelemetry()
                        activeWatchdog?.recordProgress(ExecutionWatchdog.ProgressKind.TEST_PASSED, "CI geçti (${call.args.optString("ref").ifBlank { "HEAD" }})")
                    }
                    if (next == null) {
                        history += result
                        calls.drop(i + 1).forEach { history += ChatMessage.ToolResult(it.id, it.name, "İptal edildi: kullanıcı durdurdu.", true) }
                        history += ChatMessage.Notice("Kullanıcı kırmızı CI'dan sonra durdurdu.")
                        return null
                    }
                    cur = next
                } else if (!result.isError && call.name in setOf("patch_file", "github_apply_diff", "github_write_files", "replace_lines", "parallel_swarm")) {
                    architectRecovery.recordSuccessfulPatch()
                    runCompletedSteps += "${call.name} uygulandı"
                    val editedPath = call.args.optString("path").ifBlank { call.name }
                    if (editedPath != call.name) {
                        tools.memoryMmu.ledger.markFileModified(editedPath)
                    } else {
                        tools.memoryMmu.ledger.recordModifiedFiles(runCompletedFiles)
                    }
                    wheelBackpressureActive = false
                    wheelFirstCompileOrTestFail = false
                    runCatching {
                        wheelBus.publishToHub(
                            node = com.suarez.coder.wheel.WheelNode.WORKER,
                            kind = com.suarez.coder.wheel.SemanticWheelBus.HubArtifactKind.PATCH,
                            title = "${call.name}: $editedPath",
                            content = result.content.take(800),
                            files = if (editedPath != call.name) listOf(editedPath) else runCompletedFiles.toList(),
                        )
                    }
                    notifyWheelTelemetry()
                    activeWatchdog?.recordProgress(ExecutionWatchdog.ProgressKind.FILE_CHANGED, editedPath)
                } else if (!result.isError && call.name in setOf("github_create_branch", "github_create_pull_request", "submit_plan", "github_run_workflow")) {
                    val stageTag = "${call.name}:${call.args.optString("branch").ifBlank { call.args.optString("title") }}"
                    activeWatchdog?.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, stageTag)
                }
                if (ci.pendingSig != null && !result.isError && call.name in setOf("patch_file", "github_apply_diff", "github_write_files")) {
                    val desc = call.args.optString("path").takeIf { it.isNotBlank() }
                        ?: Regex("(?m)^([\\w./-]+\\.[\\w]+)\\s*$").findAll(call.args.optString("diff")).map { it.groupValues[1] }.distinct().take(4).joinToString()
                    ci.fixes += (call.args.optString("message").ifBlank { "değişiklik" }) + " [" + desc + "]"
                }
                if (result.isError && !rejected) {
                    sliceCompileErrorContext(result.content)?.let { sliced ->
                        val nextText = if (result.content.lines().size > 40 || result.content.length > 1_500) {
                            "${result.content.lines().take(4).joinToString("\n")}\n\n$sliced"
                        } else {
                            "${result.content}\n\n$sliced"
                        }
                        result = result.copy(content = nextText)
                    }
                    if (isFreeOrSmallModel(cur) && call.name == "github_write_files") {
                        val arr = call.args.optJSONArray("files")
                        if (arr != null) {
                            val hints = ArrayList<String>()
                            for (fi in 0 until arr.length()) {
                                val fObj = arr.optJSONObject(fi) ?: continue
                                val fPath = fObj.optString("path")
                                val lineCount = fObj.optString("content").lines().size
                                smallModelSkeletonGuidance(cur, fPath, lineCount)?.let { hints += it }
                            }
                            if (hints.isNotEmpty()) {
                                result = result.copy(content = "${result.content}\n\n${hints.joinToString("\n")}")
                            }
                        }
                    }
                }
                history += result
                ui.update()
                // Araç salt okunur reddettiyse oturumu yükselt; kalan çağrılar bir sonraki adımda yeniden denenebilir.
                if (result.isError && ReadOnlyMismatchRecovery.isMismatch(result.content, writeIntent, ro)) {
                    calls.drop(i + 1).forEach { history += ChatMessage.ToolResult(it.id, it.name, "Yetki yükseltildi; sonraki adımda yeniden çağrılabilir.", true) }
                    if (tryUpgrade("araç yazmayı salt okunur gerekçesiyle reddetti")) break
                    history += ChatMessage.Notice(ReadOnlyMismatchRecovery.statusLine(ReadOnlyMismatchRecovery.Action.HANDOFF),
                        "Araç yazmayı reddetti; görev yazma yetkili Uygulayıcı'ya devredildi.")
                    ui.update()
                    return null
                }
                val wasFailing = consecutiveFailures > 0
                consecutiveFailures = if (result.isError && !rejected) consecutiveFailures + 1 else 0
                if (wasFailing && consecutiveFailures == 0) loopResolvedErrors++
                if (result.isError && !rejected) {
                    activeWatchdog?.recordFailure(result.content.take(200))
                    val digest = com.suarez.coder.mesh.FailureRootCauseExtractor.extract(result.content)
                    if (digest.isNotBlank()) runFailedDigests += digest
                    if (consecutiveFailures == 1) wheelFirstCompileOrTestFail = true
                    wheelRepeatedErrorCount = consecutiveFailures
                    runCatching {
                        wheelBus.publishToHub(
                            node = com.suarez.coder.wheel.WheelNode.WORKER,
                            kind = com.suarez.coder.wheel.SemanticWheelBus.HubArtifactKind.ERROR,
                            title = "Araç Hatası: ${call.name}",
                            content = digest.ifBlank { result.content.take(500) },
                        )
                    }
                    notifyWheelTelemetry()
                } else {
                    wheelRepeatedErrorCount = consecutiveFailures
                }
                val breakerDecision = runwayBreaker.observeTurn(
                    newPassingTests = loopPassingTests,
                    resolvedErrors = loopResolvedErrors,
                    newlyCompletedFiles = runCompletedFiles,
                    spentUsd = (sessionCost(history) - loopStartCostUsd).coerceAtLeast(0.0),
                )
                if (breakerDecision.tripped && !isEvolutionSession) {
                    runCostBreakerTripped = true
                    val handoffToArchitect = if (unattended) {
                        true
                    } else {
                        ui.confirm(
                            "⚡ Maliyet Sigortası",
                            "${breakerDecision.summary}\n\nKilitli Mimara (${architectRef().model}) devredilsin mi?",
                            "Kilitli Mimara Devret",
                            "Durdur",
                        )
                    }
                    if (!handoffToArchitect) {
                        calls.drop(i + 1).forEach { history += ChatMessage.ToolResult(it.id, it.name, "İptal edildi: maliyet sigortası.", true) }
                        history += ChatMessage.Notice("🛑 Maliyet sigortası: kullanıcı durdurdu.", breakerDecision.summary)
                        return null
                    }
                    cur = architectRef()
                    think = architectThinking()
                    history += ChatMessage.Notice("⚡ Maliyet sigortası: Kilitli Mimara (${cur.model}) devredildi", breakerDecision.summary)
                    ui.update()
                }
                if (consecutiveFailures >= 2) raiseThinking("üst üste hata")
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES && !isEvolutionSession) {
                    // Önce SelfHealingLadder ile kademeli onarım + gerekirse Kilitli Mimar devralması (EscalationPacket + high-think)
                    if (filesDir != null) {
                        val packetErr = "Hedef: $activeUserGoal\nSon hata:\n${result.content.take(1_500)}"
                        val healed = runCatching { healWithLadder(packetErr, emptyMap(), history, ui) }.getOrNull()
                        if (healed != null && healed.resolved) {
                            history += ChatMessage.Notice("🪜 ${healed.timelineNotice()}")
                            consecutiveFailures = 0
                            ui.update()
                        }
                    }
                    // Climb the user's model chain before asking (only if current role is not locked).
                    if (!com.suarez.coder.llm.RoleBindingResolver.isRoleStringLocked(settings, role, botProfile)) {
                        Escalation.next(escalationChain(), cur)?.let { up ->
                            history += ChatMessage.Notice("$MAX_CONSECUTIVE_FAILURES başarısız deneme: daha güçlü modele geçiliyor (${up.model})")
                            cur = up
                            consecutiveFailures = 0
                            ui.update()
                        }
                    }
                }
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    val ok = ui.confirmKind(
                        ConfirmKind.CONTINUE_AFTER_FAILURE,
                        "$MAX_CONSECUTIVE_FAILURES deneme üst üste başarısız",
                        "Ajan aynı hatayı tekrarlıyor olabilir; devam etmek maliyeti artırır.\n\nSon hata:\n${result.content.take(800)}\n\nDevam edilsin mi?",
                        "Devam et", "Durdur",
                    )
                    if (!ok) {
                        // Every tool call must get an answer, or the next request is rejected.
                        calls.drop(i + 1).forEach { history += ChatMessage.ToolResult(it.id, it.name, "İptal edildi: kullanıcı durdurdu.", true) }
                        history += ChatMessage.Notice("$MAX_CONSECUTIVE_FAILURES başarısız denemeden sonra durduruldu.")
                        return null
                    }
                    consecutiveFailures = 0
                }
            }
            if (stopCall != null) return stopCall
            lastTurnWasReadOnlyOnly = !stepHadNonRead
        }
        history += ChatMessage.Notice("Adım sınırına (${settings.maxSteps}) ulaşıldı. Devam etmek için \"devam et\" yazın.", code = com.suarez.coder.llm.NoticeCode.STEP_LIMIT)
        return null
        } finally {
            activeLoopModelRef = null
            watchdogProse = false
        }
    }

    /** Sıfır-maliyet şelalesi etkinse önce ücretsiz kotalardan, yoksa verimli ücretli adaydan seçer (Mimar kilitli kalır). */
    private fun waterfallNext(current: ModelRef, excluded: Set<String>, preferFree: Boolean = true): ModelRef? {
        if (!settings.zeroCostWaterfallEnabled) return null
        if (com.suarez.coder.llm.RoleBindingResolver.isLocked(settings, com.suarez.coder.data.AgentRole.IMPLEMENTER, botProfile?.endpointBinding)) {
            return null
        }
        val architect = architectRef()
        val domain = com.suarez.coder.evolution.CostToGreenScorer.classify(emptyList(), "")
        val ctgMap = costToGreen?.scores(domain).orEmpty().associateBy { it.modelId.lowercase() }
        val configuredFree = settings.freeQuotaFallbackModels
            .split(',', '\n', ';')
            .mapNotNull { ModelRef.parse(it.trim()) }
        val poolRefs = (configuredFree + freeCandidates() + escalationChain() + listOfNotNull(escalationRef()))
            .distinctBy { it.key }
            .filter {
                it.key !in excluded &&
                    it.key != current.key &&
                    it.key != architect.key &&
                    settings.keyFor(it.provider).isNotBlank() &&
                    (!settings.freeOnlyMode || isFreeModel(it))
            }
        if (poolRefs.isEmpty()) return null
        val buckets = poolRefs.map { ref ->
            val score = ctgMap[ref.key.lowercase()]?.let { costToGreen?.selectionScore(it) }
                ?: ctgMap[ref.model.lowercase()]?.let { costToGreen?.selectionScore(it) }
                ?: 0.5
            val tier = if (isFreeModel(ref)) com.suarez.coder.cost.ZeroCostWaterfallRouter.BucketTier.CLOUD_FREE_QUOTA
            else com.suarez.coder.cost.ZeroCostWaterfallRouter.BucketTier.PAID_IMPLEMENTER
            com.suarez.coder.cost.ZeroCostWaterfallRouter.EndpointBucket(
                id = ref.key,
                modelId = ref.key,
                tier = tier,
                costToGreenScore = score,
            )
        }
        val kind = if (preferFree) com.suarez.coder.cost.ZeroCostWaterfallRouter.TaskKind.SIMPLE_CODE
        else com.suarez.coder.cost.ZeroCostWaterfallRouter.TaskKind.HIGH_RISK_COMPLEX
        val chosen = waterfall.selectNext(
            taskKind = kind,
            waterfallEnabled = settings.zeroCostWaterfallEnabled,
            lockedArchitectModelId = architect.key,
            buckets = buckets,
        ).bucket?.modelId ?: return null
        return ModelRef.parse(chosen)?.takeIf { it.key != architect.key }
    }

    /**
     * Another implementer from the cost-to-green window, else the user's escalation model.
     * The locked architect id is never returned.
     */
    private fun backupImplementer(current: ModelRef): ModelRef? {
        if (com.suarez.coder.llm.RoleBindingResolver.isLocked(settings, com.suarez.coder.data.AgentRole.IMPLEMENTER, botProfile?.endpointBinding)) {
            return null
        }
        val architect = architectRef()
        waterfallNext(current, setOf(current.key), preferFree = settings.freeOnlyMode)?.let { return it }
        val domain = com.suarez.coder.evolution.CostToGreenScorer.classify(emptyList(), "")
        val ranked = costToGreen?.scores(domain).orEmpty().filter {
            !it.modelId.equals(current.model, true) && !it.modelId.equals(architect.model, true) &&
                !it.modelId.equals(architect.key, true) && !it.coolingDown && it.n > 0
        }
        val picked = ranked.maxByOrNull { costToGreen?.selectionScore(it) ?: 0.0 }?.modelId
        val fromScore = picked?.let { ModelRef.parse(it) ?: ModelRef.parse("gemini/$it") }
            ?.takeIf { !settings.freeOnlyMode || isFreeModel(it) }
        val next = fromScore ?: escalationRef() ?: settings.modelCatalog.mapNotNull { ModelRef.parse(it) }.firstOrNull {
            it.key != current.key && it.key != architect.key &&
                settings.keyFor(it.provider).isNotBlank() && (!settings.freeOnlyMode || isFreeModel(it))
        }
        if (next == null || next.key == architect.key || next.key == current.key) return null
        if (settings.keyFor(next.provider).isBlank()) return null
        if (settings.freeOnlyMode && !isFreeModel(next)) return null
        return next
    }

    /** Returns the result and whether the user rejected it. */
    private suspend fun executeTool(call: ToolCall, readOnly: Boolean, allowOps: Boolean, ui: AgentUi, role: String? = null): Pair<ChatMessage.ToolResult, Boolean> {
        val t0 = System.currentTimeMillis()
        return executeToolTimed(call, readOnly, allowOps, ui, role).also { (r, _) ->
            val name = if (call.name == "run_cloud_tool") "run_cloud_tool:" + call.args.optString("tool") else call.name
            span(Span.kindOfTool(call.name), name, t0, ok = !r.isError)
        }
    }

    /** Tools with side effects: anything the registry asks approval for, plus shells and scripts. */
    private fun isWriteTool(call: ToolCall): Boolean =
        tools.needsApproval(call) || call.name in setOf("vps_run_shell", "run_batch_script", "github_api", "patch_file",
            "github_write_files", "github_apply_diff", "codemod", "run_cloud_tool") ||
            call.name.contains("commit") || call.name.contains("push") || call.name.contains("merge") || call.name.contains("write")

    private suspend fun executeToolTimed(call: ToolCall, readOnly: Boolean, allowOps: Boolean, ui: AgentUi, role: String?): Pair<ChatMessage.ToolResult, Boolean> {
        val vpsActive = (call.name == "ci_wait" || call.name == "run_cloud_tool") &&
            settings.executionBackend == "sandbox" && settings.sandboxUrl.isNotBlank()
        ui.status(when {
            call.name == "ci_wait" && vpsActive -> "Sıcak VPS uyandırılıyor..."
            call.name == "ci_wait" -> "GitHub Actions derlemesi bekleniyor"
            vpsActive -> "Sıcak VPS üzerinde çalıştırılıyor: ${call.name}"
            else -> "Araç çalışıyor: ${call.name}"
        })
        return try {
            val method = call.args.optString("method").ifBlank { null }
            if (call.name in modeDeniedTools) {
                return ChatMessage.ToolResult(call.id, call.name, "Bu modda ${call.name} kullanılamaz (mod kısıtı).", true) to false
            }
            botProfile?.let { profile ->
                com.suarez.coder.bots.BotPolicyGateway.enforceToolAllowedOrThrow(profile, call.name, method)
            }
            if (unattended) unattendedDenied(call.name, method)?.let { return ChatMessage.ToolResult(call.id, call.name, it, true) to false }
            // Hard rules (prompt injection, auto-approve): dangerous API calls and writes to unknown repos always ask.
            securityQuestion(call, method)?.let { (title, body) ->
                if (unattended || isEvolutionSession) return ChatMessage.ToolResult(call.id, call.name, "Güvenlik: $title gözetimsiz çalışmada yapılamaz.", true) to false
                if (!ui.confirmKind(ConfirmKind.SECURITY, title, body, "Yine de yap", "İptal")) {
                    return ChatMessage.ToolResult(call.id, call.name, "Kullanıcı güvenlik onayı vermedi: $title. Bunu neden yapmak istediğini kullanıcıya açıkla.", true) to true
                }
                call.args.optString("repo").takeIf { it.isNotBlank() }?.let { safety.confirmedRepos += tools.normalizeRepo(it).lowercase() }
            }
            val denied = (if (role in ToolRegistry.ARCHITECT_ROLES) ToolRegistry.architectDenied(call.name, method) else null)
                ?: ToolRegistry.accessError(call.name, method, readOnly, allowOps)
            if (denied == null && tools.needsApproval(call) && !settings.autoApprove &&
                !ui.confirmKind(ConfirmKind.TOOL_PERMISSION, "İzin ver: ${call.name}", "Bu işlem GitHub'da değişiklik yapacak.\n\n" + call.args.toString(2).take(20_000))
            ) {
                ChatMessage.ToolResult(call.id, call.name, "Kullanıcı bu işlemi reddetti. Ne yapmak istediğini kullanıcıya sor.", true) to true
            } else {
                // Onay adımından SONRA ağ/stream kesicisini devreye al (ağır dosya yazma ve Gradle araçları 180 sn; diğerleri 60 sn).
                val dog = kotlin.coroutines.coroutineContext[com.suarez.coder.orchestrator.OrchestratorBase.WheelWorkDispatchContext]?.workerWatchdog
                    ?: activeWatchdog
                    ?: ExecutionWatchdog()
                val toolIdleMs = ExecutionWatchdog.idleTimeoutForTool(call.name, call.args.toString())
                val rawOut = dog.runWithIdleBreaker(
                    operationName = "Araç:${call.name}",
                    idleTimeoutMs = toolIdleMs,
                    // A tool that writes (commit, shell, batch script, PR...) is never re-run after an idle timeout: the
                    // first attempt may have done its work, and a second shell or commit is not harmless.
                    maxRetries = if (isWriteTool(call)) 0 else ExecutionWatchdog.MAX_CLEAN_SOCKET_RETRIES,
                    onRetry = { _, _ ->
                        ui.status("${call.name}: ${toolIdleMs / 1000L} sn yanıtsız · temiz soketle yeniden deneniyor")
                    },
                ) { _, _, heartbeat ->
                    tools.onToolHeartbeat = heartbeat
                    if (vpsActive) tools.onVpsPhase = { m -> heartbeat(); ui.status(m) }
                    try {
                        tools.execute(call, readOnly, allowOps, role)
                    } finally {
                        tools.onToolHeartbeat = null
                    }
                }
                ChatMessage.ToolResult(call.id, call.name, rawOut) to false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ChatMessage.ToolResult(call.id, call.name, e.message ?: e.toString(), true) to false
        } finally {
            tools.onToolHeartbeat = null
            ui.status(null)
        }
    }

    /**
     * Best-of-N Worktree Turnuvası: verilen aday yamaları (isteğe bağlı olarak VPS izole `git worktree`
     * + canlı derleyici tanılaması ile) paralel doğrular ve kazanan yamayı döndürür.
     */
    suspend fun runCandidateTournament(
        repo: String,
        branch: String,
        candidates: List<WorktreeTournament.PatchCandidate>,
        beforeFiles: Map<String, String?> = emptyMap(),
        useVpsWorktrees: Boolean = settings.tournamentEnabled,
        immunityStore: com.suarez.coder.security.ArchitecturalImmunity.Store? = null,
    ): WorktreeTournament.TournamentOutcome {
        val invariants = runCatching { guards.invariantsForRepo(repo, branch) }.getOrDefault(emptyList())
        val verifier = if (useVpsWorktrees) {
            WorktreeTournament.hotSandboxVerifier(tools.hotBackend(), repo, branch)
        } else null
        return WorktreeTournament.evaluateAndSelect(
            candidates = candidates,
            beforeFiles = beforeFiles,
            invariants = invariants,
            immunityStore = immunityStore,
            vpsVerifier = verifier,
        )
    }

    /**
     * Paralel Alt-Ajan Dağıtıcısı (`parallel_subagents`): bağımsız araştırma/analiz alt görevlerini
     * salt okunur izole ajanlara eşzamanlı dağıtıp bulguları tek turda toplar.
     */
    suspend fun runParallelSubagents(tasks: List<ToolRegistry.SubagentTask>): String {
        val bounded = tasks.filter { it.goal.isNotBlank() }.take(3)
        if (bounded.isEmpty()) return "Geçerli alt-ajan görevi verilmedi."
        val workerRef = freeCandidates().firstOrNull { settings.keyFor(it.provider).isNotBlank() } ?: editorRef()
        val roSpecs = tools.readOnlySpecs.filter { it.name != "parallel_subagents" && it.name != "submit_plan" }
        val noopUi = object : AgentUi {
            override fun update() = Unit
            override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
        }
        val sys = "Sen salt okunur paralel araştırma alt-ajanısın. Yalnızca okuma araçlarını kullan ve 3 tur içinde kısa, kanıta dayalı yanıt ver."
        val results = kotlinx.coroutines.coroutineScope {
            bounded.mapIndexed { idx, task ->
                async {
                    runCatching {
                        val subHistory = mutableListOf<ChatMessage>(
                            ChatMessage.User(buildString {
                                append("Rol: ").append(task.role.ifBlank { "Araştırmacı-${idx + 1}" }).append('\n')
                                append("Görev: ").append(task.goal)
                                if (task.paths.isNotEmpty()) append("\nOdak yollar: ").append(task.paths.joinToString(", "))
                            }),
                        )
                        var lastText = ""
                        for (step in 1..3) {
                            val reply = callModel(
                                subHistory, subHistory, workerRef, "subagent", sys, roSpecs, noopUi,
                                useCache = false, maxOut = settings.maxOutEditor,
                            )
                            subHistory += reply
                            if (reply.text.isNotBlank()) lastText = reply.text
                            if (reply.toolCalls.isEmpty()) break
                            for (call in reply.toolCalls.take(4)) {
                                val out = runCatching {
                                    tools.execute(call, readOnly = true, allowOps = false, role = "subagent")
                                }.getOrElse { "Hata: ${it.message}" }
                                subHistory += ChatMessage.ToolResult(call.id, call.name, out.take(6_000))
                            }
                        }
                        if (lastText.isBlank()) {
                            subHistory += ChatMessage.User("Şimdiye kadar topladıklarınla net özeti yaz.")
                            val reply = callModel(
                                subHistory, subHistory,
                                workerRef, "subagent", sys, emptyList(), noopUi,
                                useCache = false, maxOut = settings.maxOutEditor,
                            )
                            lastText = reply.text
                        }
                        "### Alt-Ajan ${idx + 1} [${task.role.ifBlank { "Worker" }}]\n${lastText.trim().take(2_000)}"
                    }.getOrElse { e ->
                        "### Alt-Ajan ${idx + 1} [${task.role}]\nHata: ${e.message ?: e.toString()}"
                    }
                }
            }.map { it.await() }
        }
        return results.joinToString("\n\n")
    }

    /**
     * Paralel Yazıcı Swarm (`parallel_swarm`): en fazla 3 çakışmasız dosya grubunu eşzamanlı
     * `ArchitectEditor` işçileriyle düzenler, birleştirilmiş yamayı VPS worktree + güvenlik/imza
     * kapılarından geçirip TEK atomik GitHub commit'i olarak yazar.
     */
    suspend fun runParallelSwarm(
        repo: String,
        branch: String,
        base: String?,
        message: String,
        tasks: List<ToolRegistry.SubagentTask>,
    ): String {
        val bounded = tasks.filter { it.goal.isNotBlank() && it.paths.isNotEmpty() }.take(3)
        if (bounded.isEmpty()) throw com.suarez.coder.tools.ToolException("parallel_swarm için her görevde geçerli goal ve paths bulunmalıdır.")

        val seen = HashSet<String>()
        for (t in bounded) {
            for (raw in t.paths) {
                val clean = raw.trim().removePrefix("./").removePrefix("/")
                if (!seen.add(clean)) {
                    throw com.suarez.coder.tools.ToolException("Swarm görevlerinde çakışan dosya yolu: $clean (her dosya tek işçiye atanmalı)")
                }
            }
        }

        val editor = ArchitectEditor(this)
        val noopUi = object : AgentUi {
            override fun update() = Unit
            override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
        }

        val ringPlan = wheelController.planConcentricExecution(
            subtaskFileGroups = bounded.map { it.paths },
            requestedMaxParallel = bounded.size.coerceIn(1, 3),
        )
        if (ringPlan.useParallelOuterRing) {
            runCatching {
                wheelBus.broadcastContextSnapshot(
                    staticAgentPrefix = staticWheelPromptPrefix(),
                    mmu = tools.memoryMmu,
                    query = message,
                )
            }
        }
        notifyWheelTelemetry()
        val outerWorkerRef = if (ringPlan.useParallelOuterRing) resolveOuterRingWorkerRef() else null

        data class WorkerOut(
            val role: String,
            val outcome: ArchitectEditor.Outcome,
            val paths: List<String>,
            val originals: Map<String, String?>,
            val state: Map<String, String?>,
        )

        val workerOuts = tools.memoryMmu.ledger.executeLockGuardedTasks(
            tasks = bounded,
            workerIdOf = { "swarm-${it.role.ifBlank { "worker" }}" },
            filesOf = { it.paths },
            maxParallel = if (ringPlan.useParallelOuterRing) ringPlan.parallelWorkerLanes else 1,
        ) { task ->
            val paths = task.paths.map { it.trim().removePrefix("./").removePrefix("/") }.distinct()
            val planFiles = paths.map { p -> PlanFile(p, "modify", task.goal) }
            val planText = editor.planTextFor(message, "[${task.role}] ${task.goal}", planFiles)
            val originals = LinkedHashMap<String, String?>()
            val state = LinkedHashMap<String, String?>()
            val outputs = StringBuilder()
            val h = mutableListOf<ChatMessage>()
            val snap = if (ringPlan.useParallelOuterRing) {
                wheelBus.consumeBroadcastSnapshot("swarm-${task.role.ifBlank { "worker" }}")
            } else null
            val outcome = editor.editFiles(
                history = h,
                ui = noopUi,
                planText = planText,
                files = planFiles,
                repo = repo,
                branch = branch,
                base = base,
                originals = originals,
                state = state,
                outputs = outputs,
                sharedPrefixSnapshot = snap?.renderedSharedPrefix,
                workerRefOverride = outerWorkerRef,
                isOuterParallelWorker = ringPlan.useParallelOuterRing,
            )
            if (outcome.ok) {
                tools.memoryMmu.ledger.recordModifiedFiles(paths)
            }
            WorkerOut(task.role, outcome, paths, originals, state)
        }
        notifyWheelTelemetry()

        val failed = workerOuts.filter { !it.outcome.ok }
        if (failed.isNotEmpty()) {
            throw com.suarez.coder.tools.ToolException(
                "Swarm işçisi başarısız, commit yapılmadı:\n" +
                    failed.joinToString("\n") { "- [${it.role}]: ${it.outcome.text}" },
            )
        }

        val mergedBefores = LinkedHashMap<String, String?>()
        val staged = ArrayList<Triple<String, String?, String?>>()
        val workerSummaries = ArrayList<String>()
        for (w in workerOuts) {
            var touched = 0
            for (p in w.paths) {
                val before = w.originals[p]
                val after = w.state[p]
                if (after != null && after != before) {
                    mergedBefores[p] = before
                    staged += Triple(p, before, after)
                    touched++
                }
            }
            workerSummaries += "- [${w.role}]: $touched dosya güncellendi (${w.paths.joinToString()})"
        }
        if (staged.isEmpty()) return "Swarm tamamlandı ancak değiştirilen dosya yok."

        // Birden fazla dosya VPS'de birlikte doğrulanacaksa, worktree tanılama + tüm kapıları çalıştırıp tek commit yap.
        val commitRes = tools.verifyAndCommitBatch(repo, branch, base, message, staged, mergedBefores)
        return "[Paralel Swarm · ${workerOuts.size} işçi · ${staged.size} dosya birleştirildi]\n" +
            workerSummaries.joinToString("\n") + "\n$commitRes"
    }

    /**
     * ErrorScopedContextSlicer ($0, tüm modeller): başarısız Gradle/Kotlin derleme loglarını
     * ±15 satır + hata satırı + sembol imzası penceresine kırpar; gürültülü logları temizler.
     * Sabit sistem önekine asla dokunmaz (yalnızca tur içi mesajlara eklenir).
     */
    internal fun sliceCompileErrorContext(
        gradleLog: String,
        sourceByPath: Map<String, String> = tools.dependencyGraph.sources(),
        repoRoot: String = "",
    ): String? {
        if (gradleLog.isBlank() || sourceByPath.isEmpty()) return null
        var sliced = com.suarez.coder.evolution.ErrorScopedContextSlicer.slice(gradleLog, sourceByPath, repoRoot)
        if (sliced.windowLines.isEmpty()) {
            val matchPath = Regex("""\b([A-Za-z0-9_/.]+\.kt):\d+:\d+: (?:error|warning):""")
                .find(gradleLog)?.groupValues?.get(1)?.trimStart('/')
            if (!matchPath.isNullOrBlank()) {
                val matchedEntry = sourceByPath.entries.firstOrNull { (k, _) ->
                    val normK = k.trimStart('/')
                    matchPath == normK || matchPath.endsWith("/$normK")
                }
                if (matchedEntry != null) {
                    val augmented = LinkedHashMap<String, String>(sourceByPath)
                    augmented[matchPath] = matchedEntry.value
                    sliced = com.suarez.coder.evolution.ErrorScopedContextSlicer.slice(gradleLog, augmented, repoRoot)
                }
            }
        }
        if (sliced.windowLines.isEmpty()) return null
        return buildString {
            appendLine("[ErrorScopedContextSlicer · ±15 satır · ${sliced.gradleNoiseLinesStripped} gürültü satırı temizlendi]")
            appendLine("Hata: ${sliced.errorLine}")
            if (sliced.symbolSignature.isNotBlank()) appendLine("Sembol: ${sliced.symbolSignature}")
            appendLine("```kotlin")
            sliced.windowLines.forEach { (ln, src) -> appendLine("$ln: $src") }
            append("```")
        }
    }

    /**
     * DeterministicKotlinAutoFixer ($0, tüm modeller): Kotlin derleme hatalarından önce
     * paket bildirimi uyumsuzluğu ve belirsiz olmayan eksik import'ları yerel olarak onarır.
     */
    internal fun attemptDeterministicKotlinAutoFix(
        compileLog: String,
        files: MutableMap<String, String>,
        repoRoot: String = "",
    ): List<Pair<String, com.suarez.coder.evolution.FixReport>> {
        if (files.isEmpty()) return emptyList()
        val appliedFixes = ArrayList<Pair<String, com.suarez.coder.evolution.FixReport>>()
        val unresolvedLines = compileLog.lineSequence().filter { it.contains("Unresolved reference:") }.toList()
        for (path in files.keys.toList()) {
            if (!path.endsWith(".kt", ignoreCase = true)) continue
            var current = files[path] ?: continue
            val pkgFix = com.suarez.coder.evolution.DeterministicKotlinAutoFixer.fixPackageMismatch(path, current, repoRoot)
            if (pkgFix.applied && pkgFix.after != null) {
                current = pkgFix.after
                files[path] = current
                appliedFixes += path to pkgFix
            }
            val fileName = path.substringAfterLast('/')
            for (errLine in unresolvedLines) {
                val matchesPath = errLine.contains(path) || errLine.contains(fileName) || files.size == 1
                if (!matchesPath) continue
                val impFix = com.suarez.coder.evolution.DeterministicKotlinAutoFixer.addMissingImports(
                    compileErrorLine = errLine,
                    fileText = current,
                    indexer = tools.symbolIndex,
                    repoRoot = repoRoot,
                )
                if (impFix.applied && impFix.after != null) {
                    current = impFix.after
                    files[path] = current
                    appliedFixes += path to impFix
                }
            }
        }
        return appliedFixes
    }

    /**
     * RepoExemplarInjector (YALNIZCA free/small modeller): hedefle aynı uzantıdan ≤25 satırlık
     * dinamik repo örneği döndürür; ücretli/frontier modellerde derhal null döner.
     */
    internal fun smallModelExemplarBlock(
        ref: ModelRef,
        targetPaths: Collection<String>,
        repoFiles: Map<String, String> = tools.dependencyGraph.sources(),
    ): String? {
        if (!isFreeOrSmallModel(ref) || targetPaths.isEmpty() || repoFiles.isEmpty()) return null
        for (path in targetPaths) {
            val ctx = com.suarez.coder.evolution.RepoExemplarInjector.context(
                path = path,
                repoFiles = repoFiles,
                maxLines = com.suarez.coder.evolution.RepoExemplarInjector.MAX_LINES,
            )
            if (!ctx.isNullOrBlank()) return ctx
        }
        return null
    }

    /**
     * SkeletonFirstWriter (YALNIZCA free/small modeller ve >100 satır): önce-iskelet-sonra-doldur
     * rehberi üretir; ücretli/frontier modellerde derhal null döner.
     */
    internal fun smallModelSkeletonGuidance(
        ref: ModelRef,
        path: String,
        estimatedBodyLines: Int,
    ): String? {
        if (!isFreeOrSmallModel(ref)) return null
        val sk = com.suarez.coder.evolution.SkeletonFirstWriter.skeletonFor(
            path = path,
            freeOrSmallModel = true,
            estimatedBodyLines = estimatedBodyLines,
        ) ?: return null
        return buildString {
            appendLine("[SkeletonFirstWriter · $path (>100 satır için önce iskelet)]")
            if (sk.pkg.isNotBlank()) appendLine("package ${sk.pkg}")
            sk.signatures.forEach { appendLine(it) }
        }.trimEnd()
    }

    private fun appendSmallModelTurnContext(
        messages: List<ChatMessage>,
        ref: ModelRef,
    ): List<ChatMessage> {
        val lastIdx = messages.indexOfLast { it is ChatMessage.User }
        if (lastIdx < 0) return messages
        val lastMsg = messages[lastIdx] as? ChatMessage.User ?: return messages
        val sources = tools.dependencyGraph.sources()
        val ktGoalPaths = Regex("""[\w./-]+\.kt\b""").findAll(activeUserGoal).map { it.value }.toList()
        val targetPaths = (runCompletedFiles + tools.readGate.readPaths() + ktGoalPaths)
            .filter { it.endsWith(".kt", ignoreCase = true) }
            .distinct()
        if (targetPaths.isEmpty()) return messages
        val additions = ArrayList<String>(2)
        if (!lastMsg.text.contains("Ornek (")) {
            smallModelExemplarBlock(ref, targetPaths, sources)?.let { additions += it }
        }
        if (!lastMsg.text.contains("[SkeletonFirstWriter")) {
            targetPaths.firstNotNullOfOrNull { p ->
                val lineCount = sources[p]?.lines()?.size ?: 0
                smallModelSkeletonGuidance(ref, p, lineCount)
            }?.let { additions += it }
        }
        if (additions.isEmpty()) return messages
        val suffix = "\n\n" + additions.joinToString("\n\n")
        return messages.mapIndexed { idx, m ->
            if (idx == lastIdx && m is ChatMessage.User) m.copy(text = m.text + suffix) else m
        }
    }

    /**
     * SelfHealingLadder canlı bağlantısı: Kademe 0 ($0 deterministik) → Kademe 1 (ücretsiz aday) →
     * Kademe 2 (uygulayıcı) → Kademe 3 (kesinlikle kullanıcının kilitli Mimar'ı + EscalationPacket + `high` düşünme).
     */
    suspend fun healWithLadder(
        errorLog: String,
        files: Map<String, String>,
        history: MutableList<ChatMessage> = liveHistory ?: ArrayList(),
        ui: AgentUi = liveUi ?: NoUi,
    ): com.suarez.coder.repair.SelfHealingLadder.HealingResult {
        val workingFiles = if (files.isEmpty()) {
            files
        } else {
            LinkedHashMap(files).also { mutable ->
                val fixes = attemptDeterministicKotlinAutoFix(errorLog, mutable)
                if (fixes.isNotEmpty() && !isEvolutionSession) {
                    history += ChatMessage.Notice(
                        "⚡ DeterministicKotlinAutoFixer ($0 pre-retry)",
                        fixes.joinToString("\n") { (p, r) -> "- $p: ${r.summary}" },
                    )
                }
            }
        }
        val archResolved = com.suarez.coder.llm.RoleBindingResolver.resolve(settings, com.suarez.coder.data.AgentRole.ARCHITECT)
        val arch = archResolved.ref
        val implResolved = com.suarez.coder.llm.RoleBindingResolver.resolve(
            settings,
            com.suarez.coder.data.AgentRole.IMPLEMENTER,
            botBinding = botProfile?.endpointBinding,
        )
        val digest = com.suarez.coder.mesh.FailureRootCauseExtractor.extract(errorLog)
        val rawPacket = com.suarez.coder.mesh.HandoffPacket(
            taskId = "heal-${errorLog.hashCode().toUInt()}",
            goalSummary = activeUserGoal.ifBlank { "Otonom onarım" },
            targetFiles = workingFiles.keys.take(4).map { com.suarez.coder.mesh.TargetRange(it, 1, 80) },
            rootCauseDigest = digest,
        )
        val basePacket = runCatching {
            callGraphBundler.bundle(rawPacket, focusSymbols = workingFiles.keys.map { it.substringAfterLast('/').substringBefore('.') })
        }.getOrDefault(rawPacket)
        val errCacheHit = runCatching {
            semanticDecisionCache?.lookup(
                queryText = digest.ifBlank { errorLog.take(400) },
                repo = tools.activeRepo(),
                kind = com.suarez.coder.mesh.SemanticDecisionCache.RequestKind.COMPILE_ERROR,
            )
        }.getOrNull()
        val enrichedPacket = if (errCacheHit != null) {
            semanticDecisionCache?.injectIntoHandoff(basePacket, errCacheHit) ?: basePacket
        } else basePacket
        val ladder = com.suarez.coder.repair.SelfHealingLadder(
            microConsultChannel = microConsultChannel,
            tier3LockedArchitect = { lockedId, err, targetFiles ->
                val lockedRef = if (archResolved.locked) archResolved.ref else (ModelRef.parse(lockedId) ?: arch)
                val packet = buildString {
                    appendLine("[ESCALATION PACKET]")
                    appendLine(enrichedPacket.toCompactPrompt(maxChars = 1_600))
                    appendLine("Hata / Stderr:\n${err.take(2_500)}")
                    if (targetFiles.isNotEmpty()) {
                        appendLine("Dosyalar:")
                        targetFiles.entries.take(4).forEach { (p, body) ->
                            appendLine("### $p\n${body.take(1_500)}")
                        }
                    }
                }
                val scratch = ArrayList<ChatMessage>()
                val reply = runCatching {
                    callModel(
                        history = history,
                        messages = scratch + ChatMessage.User(packet),
                        ref = lockedRef,
                        role = "architect",
                        system = "Kilitli Mimar olarak hata kök nedenini teşhis et. Yalnızca {\"path\":\"updated content\"} JSON nesnesi veya net çözüm üret.",
                        toolSpecs = emptyList(),
                        ui = ui,
                        useCache = false,
                        maxOut = settings.maxOutEditor,
                        thinking = "high",
                    )
                }.getOrNull()
                val raw = reply?.text?.trim().orEmpty()
                val updated = runCatching {
                    val obj = JSONObject(raw.substringAfter('{', "").let { "{$it" }.substringBeforeLast('}', "") + "}")
                    buildMap<String, String> { obj.keys().forEach { k -> put(k, obj.optString(k)) } }
                }.getOrNull()?.takeIf { it.isNotEmpty() }
                updated to 0.0
            },
        )
        val repo = tools.activeRepo()
        val branch = context.ref ?: settings.defaultBranch
        val invariants = runCatching { guards.invariantsForRepo(repo, branch) }.getOrDefault(emptyList())
        val lockedBindings = buildMap {
            putAll(settings.roleRoutingMatrix.bindings)
            if (implResolved.locked) {
                put(
                    com.suarez.coder.data.AgentRole.IMPLEMENTER,
                    com.suarez.coder.data.RoleEndpointBinding(implResolved.ref.provider, implResolved.ref.model, implResolved.effortOverride, true),
                )
            }
        }
        return ladder.heal(
            errorLog,
            workingFiles,
            lockedArchitectModelId = arch.key,
            invariants = invariants,
            handoffPacket = enrichedPacket,
            lockedRoleBindings = lockedBindings,
        ).also { res ->
            if (res.tier == com.suarez.coder.repair.SelfHealingLadder.Tier.TIER_2_5_MICRO_CONSULT) {
                runMicroConsultUsed = true
            }
            if (res.resolved) {
                com.suarez.coder.mesh.PostMortemLessonExtractor.recordIfResolved(
                    store = memoryStore,
                    repoKey = repo,
                    tierTag = res.tier.label,
                    errorDigest = digest,
                    fixSummary = res.summary,
                    relatedFiles = workingFiles.keys.take(4).toList(),
                    multimodal = multimodalMemory,
                )
            }
        }
    }

    /** Sends a tiny request to a model and reports latency or the error, to diagnose hangs and wrong settings. */
    suspend fun ping(ref: ModelRef): String {
        val started = System.currentTimeMillis()
        return try {
            val r = kotlinx.coroutines.withTimeout(60_000) {
                client(ref).complete("Reply with the single word OK.", listOf(ChatMessage.User("ping")), emptyList(),
                    CallOptions(maxOutputTokens = 64, minimalThinking = true))
            }
            val ms = System.currentTimeMillis() - started
            "✓ ${ref.model}: $ms ms" + if (r.message.text.isBlank()) " (boş yanıt)" else ""
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            "✗ ${ref.model}: 60 sn içinde yanıt yok"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "✗ ${ref.model}: ${e.message?.take(160)}"
        }
    }

    // ---- Token preview ----

    data class Preview(val tokens: Long, val costUsd: Double, val exact: Boolean, val model: String)

    suspend fun preview(history: List<ChatMessage>, input: String): Preview {
        val ref = mainRef()
        val kind = if (settings.architectMode) "architect" else "agent"
        val stable = snapshots[kind] // only an already built snapshot; no network work for a preview
        val system = if (settings.architectMode) architectSystem(architectHasMap) else agentSystem()
        val toolSpecs = if (settings.architectMode) tools.singleShotSpecs else tools.specs
        val prefix = stable?.let { listOf(ChatMessage.User(it), ChatMessage.Assistant(STABLE_ACK)) } ?: emptyList()
        val msgs = prefix + HistoryPruner.prepare(history + ChatMessage.User(input), settings.keepTurns).messages
        val client = client(ref)
        val exact = runCatching { client.countTokens(system, msgs, toolSpecs) }.getOrNull()
        val tokens = exact ?: run {
            val chars = system.length + HistoryPruner.charSize(msgs) + toolSpecs.sumOf { it.parameters.toString().length + it.description.length }
            (chars / 3.5).toLong()
        }
        return Preview(tokens, Pricing.inputCost(tokens, price(ref.model)), exact != null, ref.model)
    }
}
