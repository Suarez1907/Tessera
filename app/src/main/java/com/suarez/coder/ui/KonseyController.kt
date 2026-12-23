package com.suarez.coder.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotMissionStatus
import com.suarez.coder.bots.BotProfileStore
import com.suarez.coder.bots.BotQueueStore
import com.suarez.coder.bots.BotRunnerPool
import com.suarez.coder.bots.DurableMailbox
import com.suarez.coder.bots.FreeModelRateLimiter
import com.suarez.coder.bots.SupervisorDecision
import com.suarez.coder.bots.SupervisorDecisionType
import com.suarez.coder.cost.Ledger
import com.suarez.coder.cost.LedgerEntry
import com.suarez.coder.cost.Pricing
import com.suarez.coder.council.ChairmanVerdict
import com.suarez.coder.council.ConsensusState
import com.suarez.coder.council.CouncilClientFactory
import com.suarez.coder.council.CouncilEvidenceLoad
import com.suarez.coder.council.CouncilEvidenceLoader
import com.suarez.coder.council.CouncilPriceLookup
import com.suarez.coder.council.CouncilSourceFetcher
import com.suarez.coder.council.KonseyConfig
import com.suarez.coder.council.KonseyConfigSeeder
import com.suarez.coder.council.KonseyMessageKind
import com.suarez.coder.council.KonseyPhase
import com.suarez.coder.council.KonseyState
import com.suarez.coder.council.KonseyStore
import com.suarez.coder.council.LiveCouncilOrchestrator
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.LlmClient
import com.suarez.coder.llm.LlmException
import com.suarez.coder.llm.LlmResponse
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.OpenRouterCatalog
import com.suarez.coder.llm.RoleBindingResolver
import com.suarez.coder.llm.ToolSpec
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pinned live LLM council ("Konsey"): seats, debate rounds, the chairman's verdict, revisions, and handing an
 * approved verdict to @kodcu as a bot mission (allowAutoMerge stays false). State is persisted on every change.
 */
class KonseyController(
    private val app: Application,
    private val scope: CoroutineScope,
    private val settings: Settings,
    private val host: Host,
) {
    /** What the council needs from the chat screen and the bot system. */
    interface Host {
        fun repo(): String
        fun pendingDocBlocks(): List<String>
        fun clearPendingDocs()

        /** P35b: read-only GitHub client for council sources; null when no token is set. */
        fun councilGitHub(): com.suarez.coder.tools.GitHub? = null
        fun modelOptions(): List<ModelRef>
        val botRateLimiter: FreeModelRateLimiter
        val ledger: Ledger
        val botQueueStore: BotQueueStore
        val botMailbox: DurableMailbox
        val botProfileStore: BotProfileStore
        val botPool: BotRunnerPool
        fun createBotChatSession(linkedChatId: String, userIdea: String, brief: String, repo: String, branch: String)
        fun bumpBots()
    }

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


    fun konseyModelOptions(): List<ModelRef> = KonseyConfigSeeder.allSelectableModels(settings, host.modelOptions())

    fun konseyProviderConfigured(provider: Provider): Boolean = settings.keyFor(provider).isNotBlank()

    fun konseyListPreview(): String {
        val state = konseyState
        val chairman = shortModel(konseyConfig.chairmanLabel())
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
            scope.launch(Dispatchers.IO) { runCatching { konseyStore.save(cleared) } }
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
                            if (host.botRateLimiter.isFreeModel(ref.model)) {
                                object : LlmClient {
                                    override val model: String = baseClient.model

                                    override suspend fun complete(
                                        system: String,
                                        history: List<ChatMessage>,
                                        tools: List<ToolSpec>,
                                        options: CallOptions,
                                    ): LlmResponse {
                                        host.botRateLimiter.acquire(ref.model)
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
                            repo = host.repo(),
                            role = "konsey-$roleTag",
                            model = ref.key,
                            input = usage.input,
                            cached = usage.cached,
                            output = usage.output + usage.thoughts,
                            usd = usd,
                        )
                    scope.launch(Dispatchers.IO) {
                        runCatching { host.ledger.append(listOf(entry)) }
                    }
                },
                initialState = konseyState,
            )
        konseyOrchestrator = created
        konseyCollectJob?.cancel()
        konseyCollectJob =
            scope.launch {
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
        val docBlocks = host.pendingDocBlocks()
        val clean =
            (text.trim() + if (docBlocks.isNotEmpty()) "\n\n" + docBlocks.joinToString("\n\n") else "")
                .trim()
        if (clean.isBlank()) return
        host.clearPendingDocs()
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
                scope.launch(Dispatchers.IO) {
                    orch.runRevisionRound(revTargetId, clean, configSnapshot)
                }
            return
        }
        val configSnapshot = konseyConfig.sanitized()
        val rawText = text.trim()
        val evidenceOn = settings.konseyEvidenceEnabled
        konseyRunJob =
            scope.launch(Dispatchers.IO) {
                val load =
                    if (evidenceOn) {
                        runCatching { loadCouncilEvidence(rawText, docBlocks) }.getOrNull()
                    } else {
                        null
                    }
                if (load?.pack == null) {
                    orch.runDebate(clean, configSnapshot)
                } else {
                    val topic =
                        if (load.failures.isEmpty()) {
                            load.topic
                        } else {
                            load.topic + "\n\n(Yüklenemeyen kaynaklar: " + load.failures.joinToString("; ") + ")"
                        }
                    orch.runDebate(topic, configSnapshot, load.pack)
                }
            }
    }

    /**
     * P35b: builds the read-only review pack from "kaynak:" lines, GitHub links and attached files. Returns a load
     * with a null pack when the message names no source, so the caller keeps the plain debate.
     */
    private suspend fun loadCouncilEvidence(
        text: String,
        docBlocks: List<String>,
    ): CouncilEvidenceLoad? {
        val (_, sources) = CouncilEvidenceLoader.parse(text)
        if (sources.isEmpty() && docBlocks.isEmpty()) return null
        val gh = host.councilGitHub()
        val fetcher =
            gh?.let { g ->
                object : CouncilSourceFetcher {
                    override suspend fun listFiles(
                        repo: String,
                        ref: String?,
                    ): List<Pair<String, Long>> = g.treeEntries(repo, ref)?.second?.map { it.path to it.size }.orEmpty()

                    override suspend fun readFiles(
                        repo: String,
                        ref: String?,
                        paths: List<String>,
                    ): Map<String, String?> = g.readFilesBatch(repo, ref, paths)

                    override suspend fun pullRequest(
                        repo: String,
                        number: Int,
                    ): Pair<String?, String> = g.pullRequestHeadRef(repo, number) to g.pullRequestPatch(repo, number, Int.MAX_VALUE)

                    override suspend fun pullRequestFiles(
                        repo: String,
                        number: Int,
                    ): List<String> = g.pullRequestFileNames(repo, number)
                }
            }
        val attachments = docBlocks.mapIndexed { i, block -> "belge-${i + 1}.txt" to block }
        return CouncilEvidenceLoader.load(text, fetcher, attachments)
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
            scope.launch(Dispatchers.IO) {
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
        scope.launch(Dispatchers.IO) { runCatching { konseyStore.save(next) } }
    }

    fun clearKonseyAgenda() {
        konseyRunJob?.cancel()
        konseyRunJob = null
        konseyRevisionTargetVerdictId = null
        lastSeenKonseyMsgCount = 0
        konseyOrchestrator?.clearAgenda()
        konseyState = KonseyState()
        scope.launch(Dispatchers.IO) { runCatching { konseyStore.clear() } }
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
        val repo = host.repo()
        scope.launch(Dispatchers.IO) {
            runCatching { konseyStore.save(nextState) }
            runCatching {
                com.suarez.coder.memory.MemoryRuntime
                    .semanticMemoryHub(app)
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
        scope.launch(Dispatchers.IO) { runCatching { konseyStore.save(nextState) } }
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
            scope.launch(Dispatchers.IO) {
                val existing = host.botQueueStore.get(existingMissionId)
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
        val repo = host.repo()
        scope.launch(Dispatchers.IO) {
            val bots = host.botProfileStore.all()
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
            host.botQueueStore.enqueue(mission)
            host.botMailbox.post(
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
                host.createBotChatSession(
                    linkedChatId = mission.linkedChatId,
                    userIdea = approved.topic,
                    brief = prompt,
                    repo = missionRepo,
                    branch = mission.branchName,
                )
                host.bumpBots()
                onDispatched?.invoke(mission)
            }
            host.botPool.kick()
        }
    }

    /** Restores the saved session at startup unless a debate already started. */
    fun restoreLoaded(loaded: KonseyState) {
        if (konseyRunJob?.isActive != true && konseyState.messages.isEmpty() &&
            (loaded.messages.isNotEmpty() || loaded.unreadCount > 0 || loaded.latestVerdict != null)
        ) {
            konseyState = loaded
            lastSeenKonseyMsgCount = loaded.messages.size
            konseyOrchestrator?.replaceState(loaded)
        }
    }

    /** Re-seeds the seat configuration when the user cleared it in settings. */
    fun reseedConfigIfBlank() {
        if (settings.konseyConfigJson.isBlank()) {
            konseyConfig = KonseyConfigSeeder.resolveOrSeed(settings)
        }
    }

    fun cancelJobs() {
        konseyRunJob?.cancel()
        konseyCollectJob?.cancel()
    }
}
