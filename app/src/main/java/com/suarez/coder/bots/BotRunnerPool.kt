package com.suarez.coder.bots

import com.suarez.coder.data.SessionStore
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.NoticeCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared :free endpoint pacing. All bots using OpenRouter `:free` models share this single
 * limiter so 5 parallel bots do not trip the provider's 429 chain. Paid models are never delayed.
 */
class FreeModelRateLimiter(
    private val minIntervalMs: Long = 3_200L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private var lastRequestAt = 0L

    fun isFreeModel(model: String): Boolean = model.contains(":free", ignoreCase = true)

    /** Suspends until a free-model request slot opens. No-op for paid models. */
    suspend fun acquire(model: String) {
        if (!isFreeModel(model)) return
        mutex.withLock {
            val wait = minIntervalMs - (now() - lastRequestAt)
            if (wait > 0) delay(wait)
            lastRequestAt = now()
        }
    }

    /** Blocking variant for synchronous hooks (e.g. Agent.beforeCall). */
    fun acquireBlocking(model: String) {
        if (!isFreeModel(model)) return
        synchronized(this) {
            val wait = minIntervalMs - (now() - lastRequestAt)
            if (wait > 0) Thread.sleep(wait)
            lastRequestAt = now()
        }
    }
}

/** Appends messages to the mission's linked chat session and persists them on every call. */
class MissionChat(
    val linkedChatId: String,
    private val repo: String,
    private val sessionStore: SessionStore,
    seed: List<ChatMessage>,
    private val onUpdate: ((String, List<ChatMessage>) -> Unit)? = null,
    private val branch: String = "",
    private val projectId: String = "",
) {
    val messages: MutableList<ChatMessage> = seed.toMutableList()

    @Synchronized
    fun append(message: ChatMessage) {
        messages.add(message)
        persist()
    }

    /** Replaces the session content with [all] (used when an external agent loop rewrote history). */
    @Synchronized
    fun syncFrom(all: List<ChatMessage>) {
        messages.clear()
        messages.addAll(all)
        persist()
    }

    private fun persist() {
        runCatching { sessionStore.save(linkedChatId, messages.toList(), repo, 0.0, branch, projectId) }
        onUpdate?.invoke(linkedChatId, messages.toList())
    }
}

/**
 * Coroutine-based pool that runs bot missions in parallel (default 5, 1..8 via maxConcurrent).
 * Missions on different repos run concurrently; missions targeting the same repo+branch are
 * serialized (commit-conflict protection). Claimed missions are marked RUNNING immediately,
 * so a freshly launched mission never sits in QUEUED while a slot and the repo lock are free.
 */
class BotRunnerPool(
    private val scope: CoroutineScope,
    private val queueStore: BotQueueStore,
    private val profileStore: BotProfileStore,
    private val sessionStore: SessionStore,
    private val walletGuard: BotWalletGuard? = null,
    private val playbookStore: BotPlaybookStore? = null,
    private val researchSkillLoader: ResearchSkillLoader? = null,
    private val researchReportStore: ResearchReportStore? = null,
    private val engine: BotSupervisorEngine = BotSupervisorEngine(
        profileStore = profileStore,
        playbookStore = playbookStore,
        walletGuard = walletGuard,
        researchSkillLoader = researchSkillLoader,
        researchReportStore = researchReportStore,
    ),
    private val maxConcurrent: () -> Int = { 5 },
    val rateLimiter: FreeModelRateLimiter = FreeModelRateLimiter(),
    private val ownerId: String = "pool-" + UUID.randomUUID().toString().take(8),
    private val onChatUpdated: ((String, List<ChatMessage>) -> Unit)? = null,
    private val taskBoard: SharedTaskBoard? = null,
    private val mailbox: DurableMailbox? = null,
    private val onMissionChanged: (() -> Unit)? = null,
    private val architectResponder: (suspend (BotMission, BotProfile, String) -> String)? = null,
    private val worktreeProvisioner: (suspend (repo: String, branch: String, worktreeId: String) -> Unit)? = null,
    private val worktreeCleaner: (suspend (worktreeId: String) -> Unit)? = null,
    private val mergeArbitrator: com.suarez.coder.mesh.ParallelMergeArbitrator = com.suarez.coder.mesh.ParallelMergeArbitrator(),
    private val trajectoryRecorder: com.suarez.coder.mesh.DeterministicTrajectoryRecorder? = null,
    private val settings: com.suarez.coder.data.Settings? = null,
    private val worker: suspend (BotMission, BotProfile, MissionChat) -> Unit,
    private val projectIdForRepo: (String) -> String = { "" },
) {
    private val jobs = ConcurrentHashMap<String, Job>()
    private val drainMutex = Mutex()

    fun resolveBotEndpoint(
        profile: BotProfile,
        freeCandidates: List<com.suarez.coder.llm.ModelRef> = emptyList(),
    ): com.suarez.coder.llm.RoleBindingResolver.ResolvedEndpoint? =
        com.suarez.coder.llm.RoleBindingResolver.resolveForBot(settings, profile, freeCandidates)

    fun keyOf(m: BotMission): String {
        val profile = profileStore.all().firstOrNull { it.id == m.botId }
        val repo = m.repo.ifBlank { profile?.defaultRepo.orEmpty() }.ifBlank { "?" }
        return repo + "@" + m.branchName
    }

    /** Kick the drain loop; safe to call repeatedly (enqueue, app start, completion). */
    fun kick() {
        scope.launch(Dispatchers.IO) { drain() }
    }

    /** Claim and start as many missions as slots and repo locks allow. */
    @Volatile private var orphansRecovered = false

    suspend fun drain() = drainMutex.withLock {
        // Missions left RUNNING by a dead process (crash, force stop) go back to the queue once per pool.
        if (!orphansRecovered) { orphansRecovered = true; runCatching { queueStore.requeueOrphans(setOf(ownerId)) } }
        while (true) {
            val limit = maxConcurrent().coerceIn(1, 8)
            val mission = queueStore.claimParallel(ownerId, limit, ::keyOf) ?: break
            startMission(mission)
        }
        onMissionChanged?.invoke()
    }

    private fun startMission(mission: BotMission) {
        val job = scope.launch(Dispatchers.IO) {
            val profile = profileStore.all().firstOrNull { it.id == mission.botId }
            if (profile == null) {
                queueStore.update(mission.copy(status = BotMissionStatus.FAILED, ownerId = null, pauseReason = "Bot profili bulunamadı: ${mission.botId}"))
                jobs.remove(mission.missionId)
                onMissionChanged?.invoke()
                drain()
                return@launch
            }
            val safe = profile.sanitized()
            val resolvedBinding = resolveBotEndpoint(safe)
            val repo = mission.repo.ifBlank { safe.defaultRepo }
            val projectId = projectIdForRepo(repo)
            val branch = mission.branchName
            val brief = engine.buildWorkerBrief(safe, mission.userIdea, repo)
            val existing = runCatching { sessionStore.load(mission.linkedChatId) }.getOrDefault(emptyList())
            val seed = existing.ifEmpty {
                listOf(ChatMessage.User(mission.userIdea), ChatMessage.Assistant(brief))
            }
            if (existing.isEmpty()) {
                runCatching { sessionStore.save(mission.linkedChatId, seed, repo, 0.0, branch, projectId) }
            } else {
                runCatching { sessionStore.updateTarget(mission.linkedChatId, repo, branch, projectId) }
            }
            val chat = MissionChat(
                linkedChatId = mission.linkedChatId,
                repo = repo,
                sessionStore = sessionStore,
                seed = seed,
                onUpdate = onChatUpdated,
                branch = branch,
                projectId = projectId,
            )
            resolvedBinding?.freeOnlyWarning?.let { warn ->
                chat.append(ChatMessage.Notice(warn))
            }
            var latest = mission.copy(repo = repo)
            queueStore.update(latest)
            var boardTask = taskBoard?.let { board ->
                val created = BoardTask(
                    id = "task-" + latest.missionId.take(8),
                    title = latest.userIdea.take(120),
                    status = BoardTaskStatus.OPEN,
                    missionId = latest.missionId,
                )
                board.add(created)
                (board.claim(safe.id) ?: created).let { claimed ->
                    board.update(claimed.copy(status = BoardTaskStatus.IN_PROGRESS, ownerBotId = safe.id))
                }
            }
            onMissionChanged?.invoke()

            val worktreeId = "bot-" + mission.missionId.replace(Regex("[^A-Za-z0-9_.-]"), "").take(16)
            val targetFiles = boardTask?.targetFiles.orEmpty()
            val runwayBreaker = com.suarez.coder.mesh.RunwayCostCircuitBreaker(budgetUsd = 2.0)
            var breakerTripped = false
            var resolvedErrors = 0
            var passingTests = 0
            try {
                targetFiles.forEach { p -> mergeArbitrator.acquire(safe.id, p) }
                if (repo.isNotBlank() && worktreeProvisioner != null) {
                    runCatching { worktreeProvisioner.invoke(repo, latest.branchName, worktreeId) }
                }
                var consecutiveFailures = 0
                val maxSupervisorLoop = safe.maxSupervisorTurns.coerceIn(1, 20)
                val freeOnly = safe.workerModelPolicy == WorkerModelPolicy.FREE_ONLY

                for (turnIdx in 0 until maxSupervisorLoop) {
                    val wVerdict = walletGuard?.check(safe)
                    if (wVerdict != null && !wVerdict.allowed) {
                        walletGuard.pauseAndNotifyRoom(safe, latest, wVerdict, queueStore, mailbox)
                        boardTask = boardTask?.let { taskBoard?.update(it.copy(status = BoardTaskStatus.BLOCKED)) }
                        onMissionChanged?.invoke()
                        break
                    }

                    val inboxMsgs = mailbox?.inbox(safe.id, unackedOnly = true).orEmpty()
                    if (inboxMsgs.isNotEmpty()) {
                        val notes = inboxMsgs.joinToString("\n") { "- [${it.fromBotId}]: ${it.body}" }
                        chat.append(ChatMessage.User("[Bot Posta Kutusu]\n$notes", isHarnessInternal = true))
                        inboxMsgs.forEach { mailbox?.ack(it.id) }
                    }

                    val turnStart = chat.messages.size
                    worker(latest, safe, chat)

                    val refreshed = queueStore.get(mission.missionId)
                    if (refreshed == null || refreshed.status != BotMissionStatus.RUNNING) {
                        if (refreshed != null && refreshed.ownerId != null) {
                            queueStore.update(refreshed.copy(ownerId = null))
                        }
                        boardTask = boardTask?.let {
                            taskBoard?.update(it.copy(status = BoardTaskStatus.BLOCKED))
                        }
                        onMissionChanged?.invoke()
                        break
                    }
                    latest = refreshed

                    val delta = chat.messages.drop(turnStart)
                    val snapshot = buildSnapshot(delta, consecutiveFailures)
                    val prevFails = consecutiveFailures
                    consecutiveFailures = if (snapshot.ciFailed) consecutiveFailures + 1 else 0
                    if (prevFails > 0 && consecutiveFailures == 0) resolvedErrors++
                    if (snapshot.ciGreen) passingTests++

                    val spentTurnUsd = delta.filterIsInstance<ChatMessage.UsageRecord>().sumOf { it.actualUsd ?: 0.0 }
                    val spentTurnTokens = delta.filterIsInstance<ChatMessage.UsageRecord>()
                        .sumOf { (it.usage.input + it.usage.output + it.usage.thoughts).toLong() }
                    // Spending is recorded once, by the worker that knows the real price (AgentBotWorker: local runs and
                    // VPS jobs). Recording it here as well counted every turn twice and tripped daily limits at half.
                    val breakerDecision = runwayBreaker.observeTurn(
                        newPassingTests = passingTests,
                        resolvedErrors = resolvedErrors,
                        newlyCompletedFiles = if (snapshot.ciGreen) targetFiles else emptyList(),
                        spentUsd = spentTurnUsd,
                    )
                    if (breakerDecision.tripped) {
                        breakerTripped = true
                        val paused = latest.copy(
                            status = BotMissionStatus.PAUSED_FOR_USER,
                            ownerId = null,
                            pauseReason = breakerDecision.summary,
                            pauseOptions = breakerDecision.actions,
                        )
                        // Board first, terminal queue status last (observers waiting on the status see the board).
                        boardTask = boardTask?.let { taskBoard?.update(it.copy(status = BoardTaskStatus.BLOCKED)) }
                        queueStore.update(paused)
                        onMissionChanged?.invoke()
                        break
                    }

                    val (nextMission, outcome) = engine.decideNextStep(
                        safe,
                        latest,
                        snapshot,
                        freeOnlyMode = freeOnly,
                    )
                    latest = nextMission
                    chat.append(ChatMessage.Notice("Supervisor kararı: ${outcome::class.simpleName}"))

                    when (outcome) {
                        is BotSupervisorEngine.SupervisorOutcome.CompleteWithReport -> {
                            // The terminal queue status is published LAST: observers (UI, tests) that wait for
                            // COMPLETED must see the board and mailbox writes too (they happened-before the status).
                            boardTask = boardTask?.let { taskBoard?.update(it.copy(status = BoardTaskStatus.DONE)) }
                            val donePacket = com.suarez.coder.mesh.HandoffPacket(
                                taskId = latest.missionId,
                                goalSummary = latest.userIdea.take(200),
                                targetFiles = targetFiles.map { com.suarez.coder.mesh.TargetRange(it, 1, 80) },
                                rootCauseDigest = outcome.report.summary.take(240),
                            )
                            mailbox?.post("supervisor", safe.id, donePacket.toCompactPrompt(maxChars = 600), latest.missionId)
                            queueStore.update(latest.copy(ownerId = null))
                            onMissionChanged?.invoke()
                            break
                        }
                        is BotSupervisorEngine.SupervisorOutcome.PauseForUser -> {
                            boardTask = boardTask?.let { taskBoard?.update(it.copy(status = BoardTaskStatus.BLOCKED)) }
                            queueStore.update(latest.copy(ownerId = null))
                            onMissionChanged?.invoke()
                            break
                        }
                        is BotSupervisorEngine.SupervisorOutcome.Continue -> {
                            queueStore.update(latest)
                            chat.append(ChatMessage.User(outcome.nextPrompt, isHarnessInternal = true))
                            onMissionChanged?.invoke()
                        }
                        is BotSupervisorEngine.SupervisorOutcome.RetryWithHint -> {
                            queueStore.update(latest)
                            val rootCause = com.suarez.coder.mesh.FailureRootCauseExtractor.extract(outcome.ciErrorSummary)
                            val retryPacket = com.suarez.coder.mesh.HandoffPacket(
                                taskId = latest.missionId,
                                goalSummary = latest.userIdea.take(200),
                                targetFiles = targetFiles.map { com.suarez.coder.mesh.TargetRange(it, 1, 80) },
                                rootCauseDigest = rootCause,
                            )
                            chat.append(
                                ChatMessage.User(
                                    retryPacket.toCompactPrompt(maxChars = 1_200),
                                    isHarnessInternal = true,
                                ),
                            )
                            onMissionChanged?.invoke()
                        }
                        is BotSupervisorEngine.SupervisorOutcome.AskLockedArchitect -> {
                            val askPacket = com.suarez.coder.mesh.HandoffPacket(
                                taskId = latest.missionId,
                                goalSummary = latest.userIdea.take(200),
                                targetFiles = targetFiles.map { com.suarez.coder.mesh.TargetRange(it, 1, 80) },
                                rootCauseDigest = com.suarez.coder.mesh.FailureRootCauseExtractor.extract(outcome.question),
                            )
                            mailbox?.post("architect", safe.id, askPacket.toCompactPrompt(maxChars = 600), latest.missionId)
                            val guidance = com.suarez.coder.util.runCatchingCancellable { architectResponder?.invoke(latest, safe, outcome.question) }.getOrNull().orEmpty().trim()
                            if (guidance.isNotBlank()) {
                                latest = latest.copy(status = BotMissionStatus.RUNNING)
                                queueStore.update(latest)
                                chat.append(ChatMessage.User("Kilitli Mimar yönlendirmesi:\n$guidance", isHarnessInternal = true))
                                onMissionChanged?.invoke()
                            } else {
                                val paused = latest.copy(
                                    status = BotMissionStatus.PAUSED_FOR_USER,
                                    ownerId = null,
                                    pauseReason = "Kilitli Mimar yanıtı bekleniyor: ${outcome.question}",
                                    pauseOptions = listOf("Devam Et", "Sohbeti Aç", "Durdur"),
                                )
                                boardTask = boardTask?.let { taskBoard?.update(it.copy(status = BoardTaskStatus.BLOCKED)) }
                                queueStore.update(paused)
                                onMissionChanged?.invoke()
                                break
                            }
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                queueStore.stop(mission.missionId)
                boardTask?.let { taskBoard?.update(it.copy(status = BoardTaskStatus.BLOCKED)) }
                onMissionChanged?.invoke()
                throw e
            } catch (e: Exception) {
                chat.append(ChatMessage.Notice("Bot hatası: ${e.message ?: e::class.java.simpleName}", isError = true))
                queueStore.update(mission.copy(status = BotMissionStatus.FAILED, ownerId = null, pauseReason = e.message))
                boardTask?.let { taskBoard?.update(it.copy(status = BoardTaskStatus.BLOCKED)) }
                onMissionChanged?.invoke()
            } finally {
                mergeArbitrator.releaseOwner(safe.id)
                runCatching {
                    trajectoryRecorder?.record(
                        com.suarez.coder.mesh.DeterministicTrajectoryRecorder.TrajectoryEntry(
                            taskId = latest.missionId,
                            repo = repo,
                            modelChain = listOfNotNull(
                                resolvedBinding?.ref?.key
                                    ?: safe.supervisorModelId.takeIf { it.isNotBlank() }
                                    ?: safe.workerModelPolicy.name,
                            ),
                            riskScore = 0,
                            microConsultUsed = false,
                            costBreakerTripped = breakerTripped,
                            firstPassGreen = passingTests > 0 && resolvedErrors == 0 && !breakerTripped,
                            costUsd = 0.0,
                        ),
                    )
                }
                if (repo.isNotBlank() && worktreeCleaner != null) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        runCatching { worktreeCleaner.invoke(worktreeId) }
                    }
                }
                jobs.remove(mission.missionId)
                drain()
            }
        }
        jobs[mission.missionId] = job
    }

    private fun buildSnapshot(delta: List<ChatMessage>, prevFailures: Int): BotSupervisorEngine.WorkerTurnSnapshot {
        val lastAnswer = delta.filterIsInstance<ChatMessage.Assistant>().lastOrNull()?.text.orEmpty()
        val notices = delta.filterIsInstance<ChatMessage.Notice>()
        val toolTexts = delta.filterIsInstance<ChatMessage.ToolResult>().map { it.content }
        val combined = (listOf(lastAnswer) + notices.map { it.text + "\n" + (it.detail ?: "") } + toolTexts).joinToString("\n")
        val prUrl = Regex("https://github\\.com/[\\w.-]+/[\\w.-]+/pull/\\d+").findAll(combined).lastOrNull()?.value
        // Outcomes are read from notice codes; legacy notices without a code fall back to NoticeCode.infer.
        val budgetOrFatal = notices.firstOrNull {
            it.isError && NoticeCode.of(it) in setOf(NoticeCode.BUDGET_STOP, NoticeCode.TIMEOUT, NoticeCode.FREE_ONLY_BLOCK)
        }
        val ciFailNotice = notices.firstOrNull {
            it.isError && NoticeCode.of(it) in setOf(NoticeCode.CI_FAILED, NoticeCode.ERROR)
        }
        val hasToolOrCompileFail = ciFailNotice != null ||
            combined.contains("BUILD FAILED") ||
            combined.contains("Unresolved reference") ||
            combined.contains("[BASARISIZ")
        val needsMoreSteps = notices.any { NoticeCode.of(it) == NoticeCode.STEP_LIMIT }
        val ciErrorLog = listOfNotNull(ciFailNotice?.text, ciFailNotice?.detail).joinToString("\n")
            .ifBlank { combined.lines().filter { it.contains("error:", true) || it.contains("FAILED") }.take(6).joinToString("\n") }

        val deliveryCard = notices.lastOrNull { VpsDeliveryReport.isCard(it.text) }
        if (deliveryCard != null) {
            val cardPr = VpsDeliveryReport.prUrl(deliveryCard.text) ?: prUrl
            val testLine = VpsDeliveryReport.field(deliveryCard.text, "Test").ifBlank { "Teslimat tamamlandı" }
            return BotSupervisorEngine.WorkerTurnSnapshot(
                workerOutput = deliveryCard.text,
                isWorkFinished = true,
                consecutiveFailures = 0,
                ciFailed = false,
                ciErrorLog = "",
                ciGreen = true,
                prUrl = cardPr,
                testResult = testLine,
                learnedFacts = BotVpsJobPlanner.extractLessons(deliveryCard.text),
            )
        }
        val finishedCleanly = !hasToolOrCompileFail && !needsMoreSteps && budgetOrFatal == null
        return BotSupervisorEngine.WorkerTurnSnapshot(
            workerOutput = lastAnswer,
            isWorkFinished = finishedCleanly,
            consecutiveFailures = if (hasToolOrCompileFail) prevFailures + 1 else 0,
            ciFailed = hasToolOrCompileFail,
            ciErrorLog = ciErrorLog,
            ciGreen = finishedCleanly,
            prUrl = prUrl,
            needsUserProductDecision = budgetOrFatal?.text,
        )
    }

    /**
     * Grup odasındaki @mention mesajını ilgili bota yönlendirir, görevi kuyruğa alır ve havuzu uyandırır.
     * `@tessera` hedeflenirse [OmniBotDispatcher] deterministik yetenek yönlendirmesi ile uzman botu seçer.
     */
    fun dispatchMention(
        message: String,
        repo: String = "",
        fromId: String = "user",
    ): Pair<BotMentionRouter.MentionMatch, BotMission>? {
        val bots = profileStore.all()
        val match = BotMentionRouter.resolve(message, bots) ?: return null
        val dispatch = if (OmniBotProfile.isOmni(match.bot)) {
            OmniBotDispatcher.route(
                prompt = match.cleanPrompt,
                settings = settings,
                bots = bots,
                repo = repo,
            )
        } else null
        val target = (dispatch?.targetBot ?: match.bot).let { candidate ->
            if (dispatch?.effectiveReadOnly == true) {
                candidate.copy(
                    readOnly = true,
                    enableShellTool = false,
                    preferVpsPersistent = false,
                    allowAutoMerge = false,
                ).sanitized()
            } else {
                candidate.copy(allowAutoMerge = false).sanitized()
            }
        }
        val cleanPrompt = dispatch?.cleanPrompt ?: match.cleanPrompt
        val targetRepo = repo.ifBlank { target.defaultRepo }
        val brief = engine.buildWorkerBrief(target, cleanPrompt, targetRepo)
        val decisionSummary = if (dispatch != null) {
            "${dispatch.decision.chipSummary()} · allowAutoMerge=false"
        } else {
            "@mention yönlendirme (${target.handle}): ${brief.length} karakter brif."
        }
        val mission = BotMission(
            botId = target.id,
            userIdea = cleanPrompt,
            status = BotMissionStatus.QUEUED,
            repo = targetRepo,
            branchName = "${target.branchPrefix}mention-${System.currentTimeMillis() % 10000}",
            decisionLog = listOf(
                SupervisorDecision(
                    type = SupervisorDecisionType.CONTINUE,
                    summary = decisionSummary,
                ),
            ),
        )
        queueStore.enqueue(mission)
        mailbox?.post(
            toBotId = target.id,
            fromBotId = fromId,
            body = "$message",
            missionId = mission.missionId,
        )
        runCatching {
            val seed = buildList {
                add(ChatMessage.User(cleanPrompt))
                dispatch?.routeInfo?.let { add(it) }
                add(ChatMessage.Assistant(brief))
            }
            sessionStore.save(
                mission.linkedChatId,
                seed,
                targetRepo,
                0.0,
                mission.branchName,
                projectIdForRepo(targetRepo),
            )
        }
        kick()
        onMissionChanged?.invoke()
        return match.copy(bot = target, cleanPrompt = cleanPrompt) to mission
    }

    /** Running job count (for diagnostics/tests). */
    fun activeCount(): Int = jobs.values.count { it.isActive }
}
