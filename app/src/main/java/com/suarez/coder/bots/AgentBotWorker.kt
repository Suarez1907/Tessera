package com.suarez.coder.bots

import android.content.Context
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.StopException
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.Usage
import com.suarez.coder.memory.MemoryRuntime
import com.suarez.coder.notifications.CoderMissionNotification
import com.suarez.coder.notifications.TaskNotificationOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Default bot worker: runs the mission headlessly with [Agent] (unattended, write-guarded to the
 * bot's branch prefix or strictly read-only for ResearcherBot, budget & daily wallet guarded)
 * and streams every agent update into the mission's linked chat via [MissionChat.syncFrom].
 */
class AgentBotWorker(
    private val context: Context,
    private val rateLimiter: FreeModelRateLimiter,
    private val walletGuard: BotWalletGuard? = null,
    private val researchSkillLoader: ResearchSkillLoader? = null,
    private val researchReportStore: ResearchReportStore? = null,
    private val profileStore: BotProfileStore? = null,
    private val vpsClientFactory: ((String, String) -> PersistentVpsRunnerClient)? = null,
) {
    suspend fun run(
        mission: BotMission,
        profile: BotProfile,
        chat: MissionChat,
    ) {
        val settings = Settings(context)
        val initialSafe =
            profile.sanitized().let { candidate ->
                if (candidate.id == ResearcherBotProfile.BOT_ID) candidate.copy(readOnly = true) else candidate
            }
        val omniDispatch =
            if (OmniBotProfile.isOmni(initialSafe)) {
                val bots = profileStore?.all().orEmpty()
                OmniBotDispatcher
                    .route(
                        prompt = mission.userIdea,
                        settings = settings,
                        bots = bots,
                        repo = mission.repo.ifBlank { initialSafe.defaultRepo },
                        branch = mission.branchName,
                    ).also { dispatch ->
                        if (chat.messages.none {
                                it is ChatMessage.RouteInfo &&
                                    it.omniCapability == dispatch.decision.primaryCapability.name
                            }
                        ) {
                            chat.append(dispatch.routeInfo)
                        }
                    }
            } else {
                null
            }
        val safe =
            (omniDispatch?.targetBot ?: initialSafe).sanitized().let { candidate ->
                when {
                    candidate.id == ResearcherBotProfile.BOT_ID || omniDispatch?.effectiveReadOnly == true -> {
                        candidate
                            .copy(
                                readOnly = true,
                                enableShellTool = false,
                                preferVpsPersistent = false,
                                autoRebase = false,
                                waitForCi = false,
                                allowedTools = ResearcherBotProfile.ALLOWED_TOOLS,
                                allowAutoMerge = false,
                            ).sanitized()
                    }

                    else -> {
                        candidate.copy(allowAutoMerge = false).sanitized()
                    }
                }
            }
        val readOnly = safe.readOnly
        val repo = mission.repo.ifBlank { safe.defaultRepo }
        if (!readOnly && safe.preferVpsPersistent) {
            val handled = tryPersistentVps(settings, safe, mission, repo, chat)
            if (handled) return
        }
        val agent = Agent(settings, context.filesDir)
        agent.unattended = true
        agent.forcedReadOnly = readOnly
        agent.botProfile = safe
        agent.memoryStore = MemoryRuntime.store(context)
        agent.tools.repoOverride = repo
        agent.tools.activeBotProfile = safe
        agent.tools.researchSkillLoader = researchSkillLoader
        agent.tools.researchReportStore = researchReportStore
        val evoBridge =
            com.suarez.coder.evolution.ResearchToEvolutionBridge(
                queueFile =
                    com.suarez.coder.evolution.ResearchToEvolutionBridge
                        .defaultFile(java.io.File(context.filesDir, "evolution")),
                semanticHub = MemoryRuntime.semanticMemoryHub(context),
            )
        agent.tools.researchEvolutionBridge = evoBridge
        agent.context.repoOverride = repo
        agent.tools.github.writeGuard = { _, branch ->
            if (readOnly) {
                "ResearcherBot salt-okunurdur (readOnly=true); repo değişikliği yapamaz."
            } else {
                CiRadarMission.branchWriteError(safe, mission.branchName, branch)
            }
        }

        val freeOnly = safe.workerModelPolicy == WorkerModelPolicy.FREE_ONLY
        val freeCands = agent.freeCandidates()
        val resolvedBot =
            com.suarez.coder.llm.RoleBindingResolver
                .resolveForBot(settings, safe, freeCands)
        val activeModelId: String
        val activeProvider: Provider
        if (safe.endpointBinding != null && safe.endpointBinding.modelId.isNotBlank()) {
            if (resolvedBot == null) {
                chat.append(
                    ChatMessage.Notice(
                        "FREE_ONLY bot politikası için kullanılabilir :free, NVIDIA NIM veya AMD Token Lab ücretsiz model anahtarı bulunamadı.",
                        isError = true,
                    ),
                )
                return
            }
            resolvedBot.freeOnlyWarning?.let { chat.append(ChatMessage.Notice(it)) }
            agent.modelOverride = resolvedBot.ref
            agent.roleOverrides = mapOf("agent" to resolvedBot.ref, "editor" to resolvedBot.ref)
            activeModelId = resolvedBot.ref.model
            activeProvider = resolvedBot.ref.provider
        } else if (freeOnly) {
            val freeRef =
                freeCands.firstOrNull()
                    ?: agent.editorRef().takeIf { agent.isFreeModel(it) }
                    ?: safe.supervisorModelId
                        .takeIf { it.contains(":free", true) && settings.openrouterKey.isNotBlank() }
                        ?.let { ModelRef(Provider.OPENROUTER, it) }
            if (freeRef == null) {
                chat.append(
                    ChatMessage.Notice(
                        "FREE_ONLY bot politikası için kullanılabilir :free veya \$0 model anahtarı bulunamadı.",
                        isError = true,
                    ),
                )
                return
            }
            agent.modelOverride = freeRef
            agent.roleOverrides = mapOf("agent" to freeRef, "editor" to freeRef)
            activeModelId = freeRef.model
            activeProvider = freeRef.provider
        } else {
            val roleDefault =
                com.suarez.coder.llm.RoleBindingResolver.resolve(
                    settings,
                    com.suarez.coder.data.AgentRole.IMPLEMENTER,
                )
            if (!roleDefault.locked && safe.workerModelPolicy == WorkerModelPolicy.BALANCED) {
                val cheapRef = freeCands.firstOrNull() ?: roleDefault.ref
                agent.roleOverrides = mapOf("agent" to cheapRef, "editor" to cheapRef)
                activeModelId = cheapRef.model
                activeProvider = cheapRef.provider
            } else {
                agent.roleOverrides = mapOf("agent" to roleDefault.ref, "editor" to roleDefault.ref)
                activeModelId = roleDefault.ref.model
                activeProvider = roleDefault.ref.provider
            }
        }

        var spent = 0.0
        agent.onUsage = { spent += it }
        agent.beforeCall = {
            if ((freeOnly && activeProvider != Provider.NVIDIA_NIM && activeProvider != Provider.AMD_TOKENLAB) || rateLimiter.isFreeModel(activeModelId)) {
                rateLimiter.acquireBlocking(if (freeOnly && !rateLimiter.isFreeModel(activeModelId)) "openrouter/free" else activeModelId)
            }
            val usesExplicitPaidLock =
                freeOnly && safe.endpointBinding?.locked == true &&
                    !com.suarez.coder.llm.RoleBindingResolver
                        .isFreeEndpoint(settings, activeProvider, activeModelId)
            val budgetBaseUrl =
                resolvedBot?.baseUrl
                    ?: com.suarez.coder.llm.RoleBindingResolver
                        .defaultBaseUrl(activeProvider)
            if (BotBudgetGate.enforceMaxBudgetUsd(
                    policy = safe.workerModelPolicy,
                    baseUrl = budgetBaseUrl,
                    providerName = activeProvider.name,
                    modelId = activeModelId,
                    explicitPaidLock = usesExplicitPaidLock,
                ) && spent >= safe.maxBudgetUsd
            ) {
                throw StopException("Bot bütçesi (\$%.2f) doldu.".format(safe.maxBudgetUsd), com.suarez.coder.llm.NoticeCode.BUDGET_STOP)
            }
            walletGuard?.check(safe)?.let { wVerdict ->
                if (!wVerdict.allowed) {
                    throw StopException("${BotWalletGuard.WALLET_CARD_PREFIX} ${wVerdict.reason}")
                }
            }
        }

        val startCount = chat.messages.size
        val history = chat.messages.toMutableList()
        val ui =
            object : AgentUi {
                override fun update() {
                    runCatching { chat.syncFrom(history.toList()) }
                }

                override suspend fun confirm(
                    title: String,
                    body: String,
                    okText: String,
                    cancelText: String,
                ): Boolean = false

                override suspend fun confirmKind(
                    kind: com.suarez.coder.agent.ConfirmKind,
                    title: String,
                    body: String,
                    okText: String,
                    cancelText: String,
                ): Boolean =
                    when (kind) {
                        // The bot wallet guard enforces the real limit; the chat budget prompt does not stop a bot.
                        com.suarez.coder.agent.ConfirmKind.BUDGET -> true
                        com.suarez.coder.agent.ConfirmKind.TOOL_PERMISSION, com.suarez.coder.agent.ConfirmKind.COMMIT -> !readOnly
                        else -> false
                    }
            }

        val holdZeroVpsForeground =
            !readOnly &&
                (settings.executionMode == com.suarez.coder.execution.ExecutionMode.ZERO_VPS_ACTIONS || settings.sandboxUrl.isBlank())
        if (holdZeroVpsForeground) {
            com.suarez.coder.notifications.CoderMissionService.start(
                context,
                com.suarez.coder.notifications.MissionSnapshot(
                    repo = repo,
                    stage = "Sıfır VPS · GitHub Actions görevi sürüyor",
                    costUsd = spent,
                    phase = com.suarez.coder.notifications.MissionSnapshot.Phase.RUNNING,
                ),
            )
        }
        val outcome: Pair<String, String>? =
            try {
                withTimeout(AGENT_TIMEOUT_MS) { agent.run(history, ui) }
                null
            } catch (e: StopException) {
                val m = e.message ?: "Durduruldu"
                val code = e.code ?: when {
                    m.contains("FREE_ONLY", ignoreCase = true) -> com.suarez.coder.llm.NoticeCode.FREE_ONLY_BLOCK
                    m.contains("bütçe", ignoreCase = true) -> com.suarez.coder.llm.NoticeCode.BUDGET_STOP
                    else -> com.suarez.coder.llm.NoticeCode.STOPPED
                }
                m to code
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                "Zaman aşımı" to com.suarez.coder.llm.NoticeCode.TIMEOUT
            } finally {
                if (holdZeroVpsForeground) {
                    withContext(NonCancellable) {
                        runCatching {
                            com.suarez.coder.notifications.CoderMissionService
                                .stop(context)
                        }
                    }
                }
            }
        outcome?.let { (text, code) -> history += ChatMessage.Notice(text, isError = true, code = code) }
        chat.syncFrom(history.toList())

        val delta = history.drop(startCount)
        val turnTokens =
            delta
                .filterIsInstance<ChatMessage.UsageRecord>()
                .sumOf { (it.usage.input + it.usage.output + it.usage.thoughts).toLong() }
        walletGuard?.recordSpend(safe, turnTokens, spent)

        val text =
            history.joinToString("\n") {
                when (it) {
                    is ChatMessage.Assistant -> it.text
                    is ChatMessage.ToolResult -> it.content
                    else -> ""
                }
            }
        if (readOnly && researchReportStore != null) {
            val answer =
                delta
                    .filterIsInstance<ChatMessage.Assistant>()
                    .lastOrNull()
                    ?.text
                    .orEmpty()
            val alreadySaved = delta.filterIsInstance<ChatMessage.ToolResult>().any { it.name == "research_save_report" && !it.isError }
            if (answer.isNotBlank() && !alreadySaved) {
                val urls =
                    Regex("https?://[^\\s)\\]>\"']+")
                        .findAll(text)
                        .map { it.value }
                        .distinct()
                        .take(10)
                        .toList()
                val rep =
                    ResearchReport(
                        title = mission.userIdea.take(80),
                        query = mission.userIdea,
                        summary = answer.lineSequence().firstOrNull { it.isNotBlank() }?.take(220) ?: answer.take(220),
                        findingsMarkdown = answer.take(6_000),
                        sourceUrls = urls,
                        confidence =
                            if (urls.size >= 2) {
                                "YÜKSEK"
                            } else if (urls.size == 1) {
                                "ORTA"
                            } else {
                                "DÜŞÜK"
                            },
                    )
                researchReportStore.save(rep)
                runCatching { evoBridge.enqueueFromReport(rep) }
            }
        }
        val pr = Regex("https://github\\.com/[\\w.-]+/[\\w.-]+/pull/\\d+").findAll(text).lastOrNull()?.value
        if (!readOnly && pr != null && history.none { it is ChatMessage.Notice && it.text.contains(pr) }) {
            chat.append(ChatMessage.Notice("PR açıldı: $pr"))
        }
    }

    /**
     * Submits a non-read-only coding mission to :vps-runner.
     * Returns true when the VPS job was accepted (local GitHub loop must not also run).
     * Returns false after a Notice when VPS is unconfigured or still unreachable after wake.
     */
    private suspend fun tryPersistentVps(
        settings: Settings,
        safe: BotProfile,
        mission: BotMission,
        repo: String,
        chat: MissionChat,
    ): Boolean {
        if (safe.readOnly || safe.id == ResearcherBotProfile.BOT_ID || !safe.preferVpsPersistent) return false
        val vpsUrl = settings.sandboxUrl.trim().trimEnd('/')
        if (vpsUrl.isBlank()) {
            chat.append(
                ChatMessage.Notice(
                    "VPS kalıcı motoru seçili ancak sandboxUrl boş; yerel GitHub API ajan döngüsüne düşüldü.",
                ),
            )
            return false
        }
        val probe = Agent(settings, context.filesDir)
        val health =
            try {
                withContext(Dispatchers.IO) {
                    probe.tools
                        .hotBackend()
                        .healthOrWake()
                        .first
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                null
            }
        if (health == null || !health.ok) {
            chat.append(
                ChatMessage.Notice(
                    "VPS kalıcı motoru uyandırma sonrası erişilemedi; yerel GitHub API ajan döngüsüne düşüldü.",
                ),
            )
            return false
        }
        val baseBranch =
            com.suarez.coder.ui.VpsBaseBranchResolver.configured("", settings.defaultBranch)
                ?: com.suarez.coder.ui.VpsBaseBranchResolver.resolve(
                    "",
                    "",
                    try {
                        withContext(Dispatchers.IO) { probe.tools.github.defaultBranch(repo) }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        null
                    },
                )
        val freeCands = probe.freeCandidates()
        val workerResolved =
            com.suarez.coder.llm.RoleBindingResolver
                .resolveForBot(settings, safe, freeCands)
        val architectResolved =
            runCatching {
                com.suarez.coder.llm.RoleBindingResolver
                    .resolve(settings, com.suarez.coder.data.AgentRole.ARCHITECT)
            }.getOrNull()
        val criticResolved =
            runCatching {
                com.suarez.coder.llm.RoleBindingResolver
                    .resolve(settings, com.suarez.coder.data.AgentRole.VERIFIER)
            }.getOrNull()
        if (workerResolved == null || architectResolved == null) {
            chat.append(
                ChatMessage.Notice(
                    "VPS kalıcı motoru için worker veya kilitli Mimar bağlamı çözülemedi; yerel GitHub API ajan döngüsüne düşüldü.",
                ),
            )
            return false
        }
        val hints = buildNpuHints(probe, safe, mission, repo)
        val plan =
            BotVpsJobPlanner.plan(
                profile = safe,
                mission = mission.copy(repo = repo),
                vpsUrl = vpsUrl,
                baseBranch = baseBranch,
                worker =
                    PersistentVpsRunnerClient.ModelBindingPayload(
                        role = "implementer",
                        provider = workerResolved.ref.provider.name,
                        model = workerResolved.ref.model,
                        baseUrl = workerResolved.baseUrl,
                        apiKey = workerResolved.apiKey,
                        locked = workerResolved.locked,
                    ),
                architect =
                    PersistentVpsRunnerClient.ModelBindingPayload(
                        role = "architect",
                        provider = architectResolved.ref.provider.name,
                        model = architectResolved.ref.model,
                        baseUrl = architectResolved.baseUrl,
                        apiKey = architectResolved.apiKey,
                        locked = true,
                    ),
                critic =
                    criticResolved?.let {
                        PersistentVpsRunnerClient.ModelBindingPayload(
                            role = "critic",
                            provider = it.ref.provider.name,
                            model = it.ref.model,
                            baseUrl = it.baseUrl,
                            apiKey = it.apiKey,
                            locked = it.locked,
                        )
                    },
                npuHints = hints,
                lessons = safe.persistentMemory.takeLast(8).map { it.text },
                freeTierMode = settings.freeTierModeEnabled,
                freeTierPool = PersistentVpsRunnerClient.freeTierPoolPayloads(settings),
            )
        if (!plan.useVps || plan.request == null) {
            plan.fallbackReason?.let { chat.append(ChatMessage.Notice(it)) }
            return false
        }
        val client =
            vpsClientFactory?.invoke(vpsUrl, settings.sandboxToken)
                ?: PersistentVpsRunnerClient(baseUrl = vpsUrl, token = settings.sandboxToken)
        var foregroundStarted = false
        return try {
            try {
                withContext(Dispatchers.IO) { client.refreshInstalledTools() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            }
            val created = client.createJob(plan.request)
            com.suarez.coder.notifications.CoderMissionService.start(
                context,
                com.suarez.coder.notifications.MissionSnapshot(
                    repo = repo,
                    stage = "VPS Persistent · ${safe.name} görevi sürüyor",
                    costUsd = 0.0,
                    phase = com.suarez.coder.notifications.MissionSnapshot.Phase.RUNNING,
                ),
            )
            foregroundStarted = true
            chat.append(
                ChatMessage.Notice(
                    "VPS Persistent görev başladı (${created.jobId}) · dal ${created.branch ?: plan.branch}",
                ),
            )
            var latestTelemetry: PersistentVpsRunnerClient.TelemetrySnapshot? = null
            val terminal =
                client.streamEvents(
                    jobId = created.jobId,
                    onEvent = { evt ->
                        if (evt.type.equals("benchmark_summary", ignoreCase = true)) {
                            // Bot koşuları da Kokpit "Benchmark & A/B" defterine yazılır (aynı yerel dosya).
                            // Bu yalnızca yerel telemetri kalıcılığıdır; botun araç yüzeyi değişmez.
                            runCatching {
                                val payload = evt.json ?: return@runCatching
                                val record =
                                    com.suarez.coder.benchmark.SessionBenchmarkRecord
                                        .fromJson(payload)
                                if (record.jobId.isNotBlank()) {
                                    com.suarez.coder.data
                                        .SessionBenchmarkStore(
                                            java.io.File(context.filesDir, "benchmarks/session-benchmarks.json"),
                                        ).append(record)
                                }
                            }
                            return@streamEvents
                        }
                        if (evt.isTelemetry) {
                            latestTelemetry = evt.telemetry ?: latestTelemetry
                            return@streamEvents
                        }
                        if (evt.isTerminal && evt.json?.has("ciStatus") == true) return@streamEvents
                        // LLM keepalive heartbeats keep the SSE socket up. They are not chat messages.
                        if (evt.json?.optBoolean("keepalive") == true) return@streamEvents
                        val text = evt.message.take(800)
                        if (text.isBlank()) return@streamEvents
                        if (evt.type.equals("tool", ignoreCase = true)) {
                            chat.append(
                                ChatMessage.ToolResult(
                                    callId = evt.id ?: "vps-${evt.type}",
                                    name =
                                        evt.json
                                            ?.optString("tool")
                                            .orEmpty()
                                            .ifBlank { "vps" },
                                    content = text,
                                    isError = evt.isFailed,
                                ),
                            )
                        } else {
                            chat.append(ChatMessage.Notice(text, isError = evt.isFailed))
                        }
                    },
                    onReconnect = { attempt, _, reason ->
                        chat.append(ChatMessage.Notice("VPS bağlantısı koptu, yeniden bağlanılıyor ($attempt): $reason"))
                    },
                )
            val json = terminal?.json
            val snap = terminal?.telemetry ?: latestTelemetry
            val input = snap?.inputTokens ?: (json?.optLong("inputTokens", 0L) ?: 0L)
            val output = snap?.outputTokens ?: (json?.optLong("outputTokens", 0L) ?: 0L)
            val cached = snap?.cachedTokens ?: (json?.optLong("cachedTokens", 0L) ?: 0L)
            val usd = snap?.estimatedUsd ?: (json?.optDouble("estimatedUsd", 0.0) ?: 0.0)
            if (input > 0L || output > 0L || cached > 0L || usd > 0.0) {
                chat.append(
                    ChatMessage.UsageRecord(
                        model = snap?.model?.ifBlank { workerResolved.ref.model } ?: workerResolved.ref.model,
                        role = "vps",
                        usage = Usage(input = input, output = output, cached = cached),
                        extraCostUsd = if (snap?.hasEstimatedUsd == true) 0.0 else usd.coerceAtLeast(0.0),
                        actualUsd = if (snap?.hasEstimatedUsd == true) usd.coerceAtLeast(0.0) else null,
                        label = "VPS Persistent",
                    ),
                )
                walletGuard?.recordSpend(safe, input + output, usd.coerceAtLeast(0.0))
            }
            val summary = json?.optString("summary").orEmpty().ifBlank { terminal?.message.orEmpty() }
            BotVpsJobPlanner.extractLessons(summary).forEach { fact ->
                profileStore?.addMemoryFact(safe.id, fact)
            }
            val pr = json?.optString("prUrl")?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
            if (json?.has("ciStatus") == true) {
                val card = VpsDeliveryReport.render(json)
                chat.append(ChatMessage.Notice(card))
                CoderMissionNotification.notifyTaskOutcome(
                    context,
                    TaskNotificationOutcome.COMPLETED,
                    safe.name,
                    card,
                )
            } else if (pr != null) {
                chat.append(ChatMessage.Notice("PR açıldı: $pr"))
            }
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            chat.append(
                ChatMessage.Notice(
                    "VPS kalıcı motoru erişilemedi (${t.message?.take(160) ?: "hata"}); yerel GitHub API ajan döngüsüne düşüldü.",
                    isError = true,
                ),
            )
            false
        } finally {
            if (foregroundStarted) {
                withContext(NonCancellable) {
                    runCatching {
                        com.suarez.coder.notifications.CoderMissionService
                            .stop(context)
                    }
                }
            }
        }
    }

    private suspend fun buildNpuHints(
        probe: Agent,
        safe: BotProfile,
        mission: BotMission,
        repo: String,
    ): org.json.JSONObject? {
        val query = mission.userIdea
        val codeFiles =
            try {
                val brief =
                    com.suarez.coder.context
                        .NpuSemanticBriefBuilder(
                            retriever = probe.hybridCodeRetriever,
                            wheelBus = probe.wheelBus,
                        ).build(repoKey = repo, request = query)
                brief?.topFiles?.map { it.path to it.score }.orEmpty()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList()
            }
        val memory =
            try {
                MemoryRuntime.semanticMemoryHub(context).searchOffline(query, repoKey = repo, topK = 8)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList()
            }
        val memoryFiles =
            memory.flatMap { hit ->
                val score = hit.cosineScore ?: hit.score
                hit.record.relatedFiles.map { it to score }
            }
        val lessons =
            (safe.persistentMemory.takeLast(6).map { it.text } + memory.take(4).map { it.record.summary })
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
        val capsule =
            memory.take(3).joinToString("\n") { hit ->
                "${hit.record.title}: ${hit.record.summary}".take(240)
            }
        return BotVpsJobPlanner.hintsJson(
            files = codeFiles + memoryFiles,
            semanticCapsule = capsule,
            lessons = lessons,
        )
    }

    companion object {
        const val AGENT_TIMEOUT_MS = 90 * 60_000L
    }
}
