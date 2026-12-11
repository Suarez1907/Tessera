package com.suarez.coder.orchestrator

import android.content.Context
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.ArchitectEditor
import com.suarez.coder.agent.ExecutionWatchdog
import com.suarez.coder.agent.WatchdogStagnationException
import com.suarez.coder.harness.PreFlightValidator
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.notifications.CoderMissionNotification
import com.suarez.coder.notifications.TaskNotificationOutcome
import com.suarez.coder.repair.AutoRecoveryLedger
import com.suarez.coder.repair.AutoRecoveryPolicy
import com.suarez.coder.tools.GitHub
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference


/** How long the DAG waits for the shared prompt prefix before starting workers without it. */
private const val SHARED_PREFIX_WAIT_MS = 1_200L

/**
 * Runs a contract DAG on the real editor ladder. The architect id captured at the start is never replaced.
 * Nodes write into one staged tree. A single commit is pushed only after preflight and the signature gate pass.
 * A conflict or a repeated failure drops the staged tree and finishes the plan in sequential mode.
 *
 * Also wires [ExecutionWatchdog], [AutoRecoveryPolicy], and [CoderMissionNotification] into the DAG subtask loop:
 * 3 min without meaningful progress hands off surgically to the Locked Architect; 6 min without progress or an
 * [AutoRecoveryPolicy] `HARD_STOP` halts the run safely and dispatches an Android notification.
 */
open class ContractDagRunner(
    agent: Agent,
    hooks: OrchestratorHooks,
    private val watchdogFactory: (taskId: String, ui: AgentUi) -> ExecutionWatchdog = { _, ui ->
        ExecutionWatchdog(onProgressUpdated = { ts -> ui.meaningfulProgress(ts) })
    },
    private val watchdogPollIntervalMs: Long = 5_000L,
    private val notificationContext: Context? = null,
    private val notifyOutcome: ((TaskNotificationOutcome, String, String) -> Unit)? = null,
) : OrchestratorBase(agent, hooks) {

    private data class DagFatalStop(
        val nodeId: String,
        val outcome: TaskNotificationOutcome,
        val reason: String,
    )

    private sealed class FailureStep {
        data class Fatal(val fail: NodeResult.Fail) : FailureStep()
        data class ArchitectRetry(val guidance: String) : FailureStep()
        object NormalRetryOrStop : FailureStep()
    }

    private val runningLock = java.util.concurrent.atomic.AtomicBoolean(false)
    val isRunning: Boolean get() = runningLock.get()

    private class WatchdogHandoffCancelException(
        val verdict: ExecutionWatchdog.Verdict.HandoffToLockedArchitect,
    ) : CancellationException("Watchdog Level 2 handoff: ${verdict.reason}")

    private class WatchdogStagnationCancelException(
        val verdict: ExecutionWatchdog.Verdict.HardStopStagnation,
    ) : CancellationException("Watchdog Level 3 stagnation: ${verdict.rootCause3Lines}")

    private class WatchdogSiblingAbortException(
        val stop: DagFatalStop,
    ) : CancellationException("DAG fatal stop on ${stop.nodeId}")

    @Volatile private var sharedPrefixJob: Job? = null

    suspend fun run(history: MutableList<ChatMessage>, ui: AgentUi, start: OrchestratorPlan): OrchestratorPlan {
        runningLock.set(true)
        val ownsAgentWatchdog = agent.activeWatchdog == null
        if (ownsAgentWatchdog) {
            agent.activeWatchdog = ExecutionWatchdog(onProgressUpdated = { ts -> ui.meaningfulProgress(ts) })
        }
        var delegatedToSequential = false
        try {
            return runGuarded(history, ui, start) { delegatedToSequential = true }
        } catch (t: Throwable) {
            if (t is CancellationException) {
                // İptal asla yutulmaz: planı devam ettirilebilir PAUSED olarak sakla (save suspend değildir)
                // ve CancellationException'ı hemen yeniden fırlat.
                val lastCe = current ?: start
                if (!delegatedToSequential && lastCe.state == PlanState.RUNNING) {
                    runCatching {
                        save(
                            lastCe.copy(
                                tasks = lastCe.tasks.map { task ->
                                    if (task.status == TaskStatus.RUNNING) task.copy(status = TaskStatus.PENDING) else task
                                },
                                state = PlanState.PAUSED,
                                note = "Durduruldu.",
                            ),
                            ui,
                        )
                    }
                }
                throw t
            }
            val last = current ?: start
            if (!delegatedToSequential && last.state == PlanState.RUNNING) {
                val pausedTasks = last.tasks.map { task ->
                    if (task.status == TaskStatus.RUNNING) task.copy(status = TaskStatus.PENDING) else task
                }
                val note = when (t) {
                    is WatchdogStagnationException -> t.summary3Lines
                    is CancellationException -> "Durduruldu."
                    else -> "Durduruldu: ${(t.message ?: t.javaClass.simpleName).take(200)}"
                }
                runCatching {
                    save(last.copy(tasks = pausedTasks, state = PlanState.PAUSED, note = note), ui)
                }
            }
            throw t
        } finally {
            withContext(NonCancellable) {
                runningLock.set(false)
                sharedPrefixJob?.cancel(); sharedPrefixJob = null
                agent.dagSharedPrefixSnapshot = null
                agent.budgetDeferred = false
                agent.wheelOuterParallelWorker = false
                agent.wheelPlanOrAuditTurn = false
                agent.tools.onToolHeartbeat = null
                if (ownsAgentWatchdog) agent.activeWatchdog = null
                runCatching { ui.status(null); ui.streamText(null) }
                runCatching {
                    (notificationContext ?: hooks.notificationContext())?.let {
                        com.suarez.coder.notifications.CoderMissionService.stop(it)
                    }
                }
            }
        }
    }

    private suspend fun runGuarded(
        history: MutableList<ChatMessage>,
        ui: AgentUi,
        start: OrchestratorPlan,
        onSequentialFallback: () -> Unit,
    ): OrchestratorPlan {
        val architectId = com.suarez.coder.llm.RoleBindingResolver.resolve(
            settings,
            com.suarez.coder.data.AgentRole.ARCHITECT,
        ).ref.key
        val mergeArbitrator = com.suarez.coder.mesh.ParallelMergeArbitrator()
        val nodes = start.tasks.map { t -> DagNode(t.id, t.dependsOn, t.ownedFiles, t.acceptance, t.title, t.description) }
        val pendingTasks = start.tasks.filter { it.status != TaskStatus.DONE && it.status != TaskStatus.SKIPPED }
        val ringPlan = agent.wheelController.planConcentricExecution(
            subtaskFileGroups = pendingTasks.map { it.ownedFiles },
            requestedMaxParallel = settings.orchMaxParallel.coerceIn(1, 3),
        )
        val effectiveConcurrency = if (ringPlan.useParallelOuterRing) ringPlan.parallelWorkerLanes else 1
        val orch = ContractDagOrchestrator(architectId, effectiveConcurrency).also {
            it.cacheTracker = agent.cacheTtl
            it.cacheProvider = agent.cacheProviderKey()
        }
        val contract = orch.lock(nodes)
        agent.memoryMmu.ledger.registerContractsFromSignatures(contract.signatures + contract.models)
        if (ringPlan.useParallelOuterRing && !contract.conflict) {
            runCatching {
                agent.wheelBus.broadcastContextSnapshot(
                    staticAgentPrefix = agent.staticWheelPromptPrefix(),
                    mmu = agent.memoryMmu,
                    query = start.request,
                )
            }
        }
        agent.notifyWheelTelemetry()
        if (contract.conflict || contract.architectModelId != architectId) {
            history += ChatMessage.Notice("Kontratlı DAG sıralı moda düştü (dosya çakışması veya döngü). Mimar değişmedi: $architectId")
            ui.update()
            onSequentialFallback()
            return SequentialOrchestrator(agent, hooks).run(history, ui, start)
        }
        val serial = SerialUi(ui)
        val nodeLocals: MutableMap<String, MutableList<ChatMessage>> = Collections.synchronizedMap(LinkedHashMap())
        val nodeCosts: MutableMap<String, Double> = Collections.synchronizedMap(HashMap())
        val nodeDurations: MutableMap<String, Long> = Collections.synchronizedMap(HashMap())
        val completedEdits: MutableMap<String, List<FileEdit>> = Collections.synchronizedMap(LinkedHashMap())
        val recoveryLedger = AutoRecoveryLedger()
        val fatalStop = AtomicReference<DagFatalStop?>(null)
        val initiallyDone = start.tasks
            .filter { it.status == TaskStatus.DONE || it.status == TaskStatus.SKIPPED }
            .map { it.id }
            .toSet()
        var plan = save(start.copy(state = PlanState.RUNNING, note = "Kontrat kilitli. Mimar: $architectId"), ui)
        // The shared prefix (project context + repo map from GitHub) only makes worker prompts cache-friendly; it must
        // not hold the first worker back. Wait a short budget, then let it finish in the background.
        // Own scope on IO (not a child of the run: the run must never wait for it); cancelled in run()'s finally.
        val prefixJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
            .async { assembleDagSharedPrefix(ArrayList(history), ui, plan, contract) }
        sharedPrefixJob = prefixJob
        agent.dagSharedPrefixSnapshot = kotlinx.coroutines.withTimeoutOrNull(SHARED_PREFIX_WAIT_MS) { prefixJob.await() }
        if (agent.dagSharedPrefixSnapshot == null) {
            prefixJob.invokeOnCompletion { cause ->
                if (cause == null && runningLock.get()) agent.dagSharedPrefixSnapshot = runCatching { prefixJob.getCompleted() }.getOrNull()
            }
        }
        val run = try {
            agent.budgetDeferred = true
            orch.execute(nodes, validate = { tx ->
                val local = tx.edits().flatMap { e -> PreFlightValidator.check(e.path, e.before, e.after).map { "${e.path}: ${it.detail}" } }
                val gate = PreFlightValidator.signatureGate(agent.tools.dependencyGraph, tx)
                val sym = agent.tools.symbolContractGuard.check(tx.edits().map { Triple(it.path, it.before, it.after) })
                val symErrors = if (sym.blocked && !sym.isStale) {
                    val d = com.suarez.coder.mesh.FailureRootCauseExtractor.extractStructured(sym.summary())
                    if (d.location == "-" && d.failingTest == "-") emptyList() else listOf(sym.summary())
                } else emptyList()
                local +
                    (if (gate.blocked) listOf(gate.repairPrompt()) else emptyList()) +
                    symErrors
            }, initiallyDone = initiallyDone, worker = { node, locked ->
                val nodeT0 = System.currentTimeMillis()
                val res = try {
                    editNode(
                        ui = serial,
                        plan = plan,
                        node = node,
                        locked = locked,
                        architectId = architectId,
                        nodeLocals = nodeLocals,
                        nodeCosts = nodeCosts,
                        mergeArbitrator = mergeArbitrator,
                        recoveryLedger = recoveryLedger,
                        fatalStop = fatalStop,
                        isParallelOuterWorker = ringPlan.useParallelOuterRing,
                    )
                } finally {
                    val elapsed = (System.currentTimeMillis() - nodeT0).coerceAtLeast(1L)
                    synchronized(nodeDurations) { nodeDurations[node.id] = (nodeDurations[node.id] ?: 0L) + elapsed }
                }
                if (res is NodeResult.Ok) {
                    completedEdits[node.id] = res.edits
                    res.edits.forEach { e ->
                        if (e.after != null) agent.tools.symbolContractGuard.indexFile(e.path, e.after)
                    }
                }
                res
            })
        } finally {
            agent.budgetDeferred = false
        }
        synchronized(nodeLocals) {
            nodeLocals.values.forEach { history.addAll(it) }
        }
        for (t in plan.tasks) {
            val spent = nodeCosts[t.id] ?: 0.0
            val dur = nodeDurations[t.id] ?: 0L
            if (spent > 0.0 || dur > 0L) {
                plan = plan.withTask(t.copy(costUsd = t.costUsd + spent, durationMs = t.durationMs + dur))
                    .let { if (spent > 0.0) it.addCost("DAG ${t.id}", spent) else it }
            }
        }
        if (!run.committed) {
            val stop = fatalStop.get()
            // Tamamlanan düğümleri koru: bağımlılıkları sağlanmış biten düğümlerin yamalarını dalda tut ve DONE olarak bırak.
            val preservedDone = LinkedHashSet(initiallyDone)
            if (stop == null || stop.outcome == TaskNotificationOutcome.WATCHDOG_STAGNATION) {
                val candidateIds = completedEdits.keys.toList()
                val candidatePrefix = LinkedHashSet<String>()
                var grew = true
                while (grew) {
                    grew = false
                    for (id in candidateIds) {
                        if (id in candidatePrefix || id in preservedDone) continue
                        val deps = plan.task(id)?.dependsOn.orEmpty()
                        if (deps.all { it in preservedDone || it in candidatePrefix }) {
                            candidatePrefix += id
                            grew = true
                        }
                    }
                }
                if (candidatePrefix.isNotEmpty()) {
                    val prefixEdits = candidatePrefix.flatMap { completedEdits[it].orEmpty() }
                    if (prefixEdits.isEmpty()) {
                        preservedDone += candidatePrefix
                    } else {
                        val committedPartial = try {
                            val staged = prefixEdits.map { Triple(it.path, it.before, it.after) }
                            val changes = prefixEdits.map { GitHub.FileChange(it.path, it.after, it.after == null) }
                            agent.tools.preCommit?.invoke(plan.repo, plan.branch, staged)
                            agent.tools.beforeWrite?.invoke(plan.repo, plan.branch)
                            val res = agent.tools.github.commitFiles(
                                plan.repo,
                                plan.branch,
                                "${plan.commitMessage} (tamamlanan DAG düğümleri: ${candidatePrefix.joinToString(",")})",
                                changes,
                                plan.base,
                            )
                            agent.tools.afterCommit?.invoke(plan.repo, res, changes.map { it.path }, prefixEdits.count { it.after != null && it.before == null })
                            agent.tools.onCommittedDiffs?.invoke(plan.repo, plan.branch, staged)
                            agent.tools.onRepoChanged()
                            history += ChatMessage.Notice("Tamamlanan DAG düğümleri korundu (${candidatePrefix.joinToString()})", res)
                            true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            false
                        }
                        if (committedPartial) preservedDone += candidatePrefix
                    }
                }
            }

            if (stop != null) {
                emitRecoveryReport(history, recoveryLedger, plan.repo)
                val stoppedTasks = plan.tasks.map { t ->
                    when {
                        t.status == TaskStatus.DONE || t.status == TaskStatus.SKIPPED -> t
                        t.id in preservedDone -> {
                            val editsForTask = completedEdits[t.id].orEmpty()
                            val summary = if (editsForTask.isEmpty()) "tamamlandı" else editsForTask.joinToString(", ") { it.path }
                            t.copy(status = TaskStatus.DONE, error = null, handoff = t.handoff ?: OrchestratorTools.handoffFor(t, summary))
                        }
                        t.id == stop.nodeId -> t.copy(status = TaskStatus.FAILED, error = stop.reason.take(1_500))
                        else -> t.copy(status = TaskStatus.PENDING)
                    }
                }
                val pausedPlan = save(
                    plan.copy(
                        tasks = stoppedTasks,
                        state = PlanState.PAUSED,
                        note = stop.reason,
                    ),
                    ui,
                )
                emitNotification(stop.outcome, "${plan.repo} · ${stop.nodeId}", stop.reason)
                return pausedPlan
            }

            history += ChatMessage.Notice(
                "Kontratlı DAG atomik commit atmadı. Sıralı moda geçildi (tamamlanan düğümler korundu). Mimar: $architectId" +
                    run.errors.take(3).joinToString("; ").let { if (it.isBlank()) "" else "\n$it" },
            )
            ui.update()
            val failedById = run.errors.mapNotNull { err ->
                val id = err.substringBefore(':').trim()
                if (plan.task(id) != null) id to err.substringAfter(':').trim() else null
            }.toMap()
            val fallbackTasks = plan.tasks.map { t ->
                when {
                    t.status == TaskStatus.DONE || t.status == TaskStatus.SKIPPED -> t
                    t.id in preservedDone -> {
                        val editsForTask = completedEdits[t.id].orEmpty()
                        val summary = if (editsForTask.isEmpty()) "tamamlandı" else editsForTask.joinToString(", ") { it.path }
                        t.copy(status = TaskStatus.DONE, error = null, handoff = t.handoff ?: OrchestratorTools.handoffFor(t, summary))
                    }
                    else -> t.copy(status = TaskStatus.PENDING, error = failedById[t.id] ?: t.error)
                }
            }
            val reset = save(plan.copy(
                tasks = fallbackTasks,
                note = "Sıralı tamamlanma (tamamlanan düğümler korundu). Mimar kilitli: $architectId",
            ), ui)
            onSequentialFallback()
            return SequentialOrchestrator(agent, hooks).run(history, ui, reset)
        }
        val edits = run.staged.edits()
        if (edits.isNotEmpty()) {
            val changes = edits.map { GitHub.FileChange(it.path, it.after, it.after == null) }
            try {
                val staged = edits.map { Triple(it.path, it.before, it.after) }
                if (agent.tools.vpsSelected()) {
                    val intWt = "dag-int-" + plan.branch.replace(Regex("[^A-Za-z0-9_.-]"), "-").take(16)
                    try {
                        val diag = agent.tools.checkDiagnosticsOnVps(plan.repo, plan.base ?: plan.branch, staged, worktreeId = intWt)
                        if (diag != null && !diag.ok && diag.summary.isNotBlank()) {
                            throw IllegalStateException("VPS birleşik kontrol (${diag.tool}): ${diag.summary.take(500)}")
                        }
                    } finally {
                        withContext(NonCancellable) { runCatching { agent.tools.hotBackend().removeWorktree(intWt) } }
                    }
                }
                agent.tools.preCommit?.invoke(plan.repo, plan.branch, staged)
                agent.tools.beforeWrite?.invoke(plan.repo, plan.branch)
                val res = agent.tools.github.commitFiles(plan.repo, plan.branch, plan.commitMessage, changes, plan.base)
                agent.tools.afterCommit?.invoke(plan.repo, res, changes.map { it.path }, edits.count { it.after != null && it.before == null })
                agent.tools.onCommittedDiffs?.invoke(plan.repo, plan.branch, staged)
                agent.tools.onRepoChanged()
                history += ChatMessage.Notice("Kontratlı DAG tek commit", res)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                history += ChatMessage.Notice("Atomik commit başarısız, sıralı moda geçildi: ${e.message?.let { extractActionableCiError(it, 2_500) }}")
                ui.update()
                onSequentialFallback()
                return SequentialOrchestrator(agent, hooks).run(history, ui, plan.copy(tasks = plan.tasks.map {
                    if (it.status == TaskStatus.DONE || it.status == TaskStatus.SKIPPED) it else it.copy(status = TaskStatus.PENDING)
                }))
            }
        }
        var ciFailed = false
        var ciReport = ""
        if (plan.tasks.any { it.requiresCi } && !actionsCiWatchdogEnabled(plan)) {
            val (failed, report) = waitCi(plan)
            ciFailed = failed
            ciReport = report
            history += ChatMessage.Notice(if (failed) "CI başarısız" else "CI yeşil", report, isError = failed)
            if (failed) {
                val files = plan.tasks.flatMap { planFiles(it) }
                val (still, after) = runCiRepairRounds(history, ui, plan, report, files, agent.dagSharedPrefixSnapshot)
                ciFailed = still
                ciReport = after
            }
        }
        emitRecoveryReport(history, recoveryLedger, plan.repo)
        if (ciFailed) {
            val summary = extractActionableCiError(ciReport)
            val note = "CI $MAX_CI_REPAIR_ROUNDS cerrahi onarım turundan sonra başarısız. Plan duraklatıldı.\n$summary"
            val paused = save(plan.copy(
                tasks = plan.tasks.map { t ->
                    when {
                        t.status == TaskStatus.SKIPPED -> t
                        t.requiresCi -> t.copy(status = TaskStatus.FAILED, error = summary)
                        else -> t.copy(status = TaskStatus.DONE, error = null)
                    }
                },
                state = PlanState.PAUSED,
                note = note,
            ), ui)
            history += ChatMessage.Assistant(
                "CI başarısız kaldı; kontratlı DAG tamamlanmış sayılmadı.\n\n$summary",
                model = "coder",
            )
            ui.update()
            return paused
        }
        val summary = "Kontratlı DAG tamamlandı: ${plan.tasks.size} alt görev, tek commit."
        val (text, prUrl) = draftPrSummary(plan, summary, history, ui)
        val hybridCiFailed = lastHybridCiGreen == false
        val hybridSecurityGateBlocked = lastHybridSecurityGatePassed == false
        val ciFailureDetail = if (hybridCiFailed) extractActionableCiError(text, 1_200) else ""
        plan = save(plan.copy(
            tasks = plan.tasks.map { if (it.status == TaskStatus.SKIPPED) it else it.copy(status = TaskStatus.DONE) },
            state = if (hybridCiFailed || hybridSecurityGateBlocked) PlanState.PAUSED else PlanState.DONE,
            note = when {
                hybridSecurityGateBlocked -> "Hybrid pre-PR VPS security gate blocked; Draft PR açılmadı."
                hybridCiFailed && prUrl == null -> "Draft PR açılamadı; GitHub Actions CI watchdog başlatılmadı."
                hybridCiFailed -> "GitHub Actions CI is not green after $MAX_ZERO_VPS_CI_REPAIR_CYCLES repair cycles. PR: ${prUrl.orEmpty()}" +
                    ciFailureDetail.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()
                else -> prUrl
            },
        ), ui)
        history += ChatMessage.Assistant(text, model = "coder")
        ui.update()
        return plan
    }

    /**
     * Built once, before any DAG node runs. Project context + repo map + locked contract, with no clock.
     * Passed through [agent.dagSharedPrefixSnapshot] into every editFiles and blind-verifier call.
     */
    private suspend fun assembleDagSharedPrefix(
        history: MutableList<ChatMessage>,
        ui: AgentUi,
        plan: OrchestratorPlan,
        contract: TaskContract,
    ): String {
        val project = try {
            agent.stableContext("dag", history, ui).orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ""
        }
        val repoMap = try {
            val peeked = agent.repoMaps.peek(plan.repo).orEmpty()
            when {
                peeked.isNotBlank() -> peeked
                !settings.repoMapForArchitect -> ""
                else -> agent.repoMaps.get(plan.repo, plan.base ?: plan.branch).map
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            plan.tasks.flatMap { it.ownedFiles }.distinct().sorted().joinToString("\n") { "- $it" }
        }
        val snap = buildDagSharedPrefixSnapshot(project, repoMap, renderLockedContractSummary(contract))
        val note = agent.vpsToolkitPrefixLine()
        return if (note.isBlank()) snap else snap + note + "\n"
    }

    private suspend fun editNode(
        ui: AgentUi,
        plan: OrchestratorPlan,
        node: DagNode,
        locked: TaskContract,
        architectId: String,
        nodeLocals: MutableMap<String, MutableList<ChatMessage>>,
        nodeCosts: MutableMap<String, Double>,
        mergeArbitrator: com.suarez.coder.mesh.ParallelMergeArbitrator,
        recoveryLedger: AutoRecoveryLedger,
        fatalStop: AtomicReference<DagFatalStop?>,
        isParallelOuterWorker: Boolean = false,
    ): NodeResult {
        if (locked.architectModelId != architectId) return NodeResult.Fail("mimar değişti", conflict = true)
        fatalStop.get()?.let { return NodeResult.Fail(it.reason, fatal = true) }
        val task = plan.task(node.id) ?: return NodeResult.Fail("görev yok")
        val acquiredLocks = task.ownedFiles.map { path -> path to mergeArbitrator.acquire(node.id, path) }
        val conflictOwner = acquiredLocks.firstOrNull { !it.second }?.first
        if (conflictOwner != null) {
            mergeArbitrator.releaseOwner(node.id)
            return NodeResult.Fail("Paralel dosya sahipliği çakışması: $conflictOwner", conflict = true)
        }
        val maxRetries = if (settings.autoRetryFailedSubtask) settings.maxSubtaskAutoRetries.coerceAtLeast(0) else 0
        var lastError = ""
        val failedHypotheses = ArrayList<String>()
        val nodeMsgs = nodeLocals.getOrPut(node.id) { Collections.synchronizedList(ArrayList()) }
        val watchdog = watchdogFactory(node.id, ui)
        val wtId = if (agent.tools.vpsSelected()) {
            "dag-" + node.id.replace(Regex("[^A-Za-z0-9_.-]"), "-").take(20)
        } else null
        if (wtId != null) {
            runCatching { agent.tools.hotBackend().createWorktree(plan.repo, plan.base ?: plan.branch, wtId) }
        }
        return agent.memoryMmu.ledger.withFileLocks("dag-${node.id}", task.ownedFiles) {
            try {
            var attempt = 0
            var architectRecoveryGranted = false
            var watchdogArchitectGuidance: String? = null
            val maxTotalAttempts = maxRetries + 2

            while ((attempt <= maxRetries || architectRecoveryGranted) && attempt < maxTotalAttempts) {
                fatalStop.get()?.let { return@withFileLocks NodeResult.Fail(it.reason, fatal = true) }
                architectRecoveryGranted = false
                when (val preVerdict = watchdog.evaluate()) {
                    is ExecutionWatchdog.Verdict.HardStopStagnation -> {
                        return@withFileLocks hardStopWatchdog(node.id, preVerdict.rootCause3Lines, nodeMsgs, ui, fatalStop)
                    }
                    is ExecutionWatchdog.Verdict.HandoffToLockedArchitect -> {
                        val archLocal = ArrayList<ChatMessage>()
                        val guidance = handleLevel2Handoff(
                            local = archLocal,
                            ui = ui,
                            plan = plan,
                            task = task,
                            architectId = architectId,
                            verdict = preVerdict,
                            lastError = lastError,
                            recoveryLedger = recoveryLedger,
                        )
                        nodeMsgs.addAll(archLocal)
                        recordLocalCost(node.id, archLocal, nodeCosts)
                        watchdogArchitectGuidance = guidance
                    }
                    ExecutionWatchdog.Verdict.Healthy -> Unit
                }

                val local = ArrayList<ChatMessage>()
                val originals = HashMap<String, String?>()
                val state = HashMap<String, String?>()
                val handoffs = ArrayList<String>()
                val basePacket = com.suarez.coder.mesh.HandoffPacket(
                    taskId = node.id,
                    goalSummary = "${task.title}: ${task.description}".take(240),
                    targetFiles = task.ownedFiles.map { com.suarez.coder.mesh.TargetRange(it, 1, 120) },
                    failedHypotheses = failedHypotheses.toList(),
                    rootCauseDigest = com.suarez.coder.mesh.FailureRootCauseExtractor.extract(lastError),
                    acceptanceChecks = task.acceptance.filter { it.isNotBlank() },
                )
                val bundledPacket = runCatching {
                    agent.callGraphBundler.bundle(basePacket, focusSymbols = task.ownedFiles.map { it.substringAfterLast('/').substringBefore('.') })
                }.getOrDefault(basePacket)
                handoffs += bundledPacket.toCompactPrompt()
                if (lastError.isNotBlank()) {
                    val decision = AutoRecoveryPolicy.classifyDecision(lastError)
                    if (decision.hardStop) {
                        recoveryLedger.record(node.id, attempt, decision)
                        return@withFileLocks hardStopRedLine(node.id, decision.stopReason ?: decision.what, decision.what, nodeMsgs, ui, fatalStop)
                    }
                    handoffs += decision.guidance
                }
                if (!watchdogArchitectGuidance.isNullOrBlank()) {
                    handoffs += "Kilitli Mimar ($architectId) Watchdog Seviye 2 cerrahi kurtarma talimatı:\n${watchdogArchitectGuidance.take(1_600)}"
                    watchdogArchitectGuidance = null
                } else if (attempt == 1 && lastError.isNotBlank()) {
                    handoffs += "Kök-neden özeti (doğrudan düzelt ve tekrar uygula): ${com.suarez.coder.mesh.FailureRootCauseExtractor.extract(lastError)}"
                } else if (attempt >= 2 && lastError.isNotBlank()) {
                    val consult = runCatching {
                        agent.microConsultChannel.requestSurgicalGuidance(architectId, bundledPacket, emptyMap())
                    }.getOrNull()
                    val guidance = consult?.guidance?.ifBlank { consultLockedArchitect(local, ui, plan, task, lastError) }
                        ?: consultLockedArchitect(local, ui, plan, task, lastError)
                    recoveryLedger.noteArchitect(node.id)
                    if (guidance.isNotBlank()) {
                        handoffs += "Kilitli Mimar ($architectId) MicroConsult çözümü:\n${guidance.take(1_600)}"
                    }
                }
                val workerSnap = if (isParallelOuterWorker) {
                    agent.wheelBus.consumeBroadcastSnapshot("dag-worker-${node.id}")
                } else null
                val edited = try {
                    runWorkWithWatchdog(watchdog, fatalStop) {
                        withContext(
                            WheelWorkDispatchContext(
                                sharedSnapshot = workerSnap,
                                isParallelOuterWorker = isParallelOuterWorker,
                                workerWatchdog = watchdog,
                            ),
                        ) {
                            work(local, ui, plan, task, handoffs, originals, state, StringBuilder())
                        }
                    }
                } catch (e: CancellationException) {
                    val siblingAbort = unwrapCause<WatchdogSiblingAbortException>(e)
                    if (siblingAbort != null) {
                        nodeMsgs.addAll(local)
                        recordLocalCost(node.id, local, nodeCosts)
                        return@withFileLocks NodeResult.Fail(siblingAbort.stop.reason, fatal = true)
                    }
                    val stagnate = unwrapCause<WatchdogStagnationCancelException>(e)
                    if (stagnate != null) {
                        nodeMsgs.addAll(local)
                        recordLocalCost(node.id, local, nodeCosts)
                        return@withFileLocks hardStopWatchdog(node.id, stagnate.verdict.rootCause3Lines, nodeMsgs, ui, fatalStop)
                    }
                    val stagnateEx = unwrapCause<WatchdogStagnationException>(e)
                    if (stagnateEx != null) {
                        nodeMsgs.addAll(local)
                        recordLocalCost(node.id, local, nodeCosts)
                        return@withFileLocks hardStopWatchdog(node.id, stagnateEx.summary3Lines, nodeMsgs, ui, fatalStop)
                    }
                    val handoffCancel = unwrapCause<WatchdogHandoffCancelException>(e)
                    if (handoffCancel != null) {
                        nodeMsgs.addAll(local)
                        recordLocalCost(node.id, local, nodeCosts)
                        watchdog.recordFailure(handoffCancel.verdict.reason)
                        val archLocal = ArrayList<ChatMessage>()
                        val guidance = handleLevel2Handoff(
                            local = archLocal,
                            ui = ui,
                            plan = plan,
                            task = task,
                            architectId = architectId,
                            verdict = handoffCancel.verdict,
                            lastError = lastError.ifBlank { handoffCancel.verdict.reason },
                            recoveryLedger = recoveryLedger,
                        )
                        nodeMsgs.addAll(archLocal)
                        recordLocalCost(node.id, archLocal, nodeCosts)
                        watchdogArchitectGuidance = guidance
                        architectRecoveryGranted = true
                        attempt++
                        continue
                    }
                    throw e
                } catch (e: WatchdogStagnationException) {
                    nodeMsgs.addAll(local)
                    recordLocalCost(node.id, local, nodeCosts)
                    return@withFileLocks hardStopWatchdog(node.id, e.summary3Lines, nodeMsgs, ui, fatalStop)
                } catch (e: Exception) {
                    val msg = e.message ?: "alt görev hatası"
                    failedHypotheses += msg.take(120)
                    nodeMsgs.addAll(local)
                    recordLocalCost(node.id, local, nodeCosts)
                    if (msg.contains("çakış", true)) return@withFileLocks NodeResult.Fail(msg, conflict = true)
                    lastError = msg
                    when (
                        val step = handleAttemptFailure(
                            nodeId = node.id,
                            attempt = attempt,
                            lastError = lastError,
                            watchdog = watchdog,
                            recoveryLedger = recoveryLedger,
                            nodeMsgs = nodeMsgs,
                            nodeCosts = nodeCosts,
                            ui = ui,
                            plan = plan,
                            task = task,
                            architectId = architectId,
                            fatalStop = fatalStop,
                        )
                    ) {
                        is FailureStep.Fatal -> return@withFileLocks step.fail
                        is FailureStep.ArchitectRetry -> {
                            watchdogArchitectGuidance = step.guidance
                            architectRecoveryGranted = true
                            attempt++
                            continue
                        }
                        FailureStep.NormalRetryOrStop -> {
                            if (attempt < maxRetries && stopReason(local) == null) {
                                attempt++
                                continue
                            }
                            return@withFileLocks NodeResult.Fail(msg.take(300))
                        }
                    }
                }
                nodeMsgs.addAll(local)
                recordLocalCost(node.id, local, nodeCosts)
                if (!edited.ok) {
                    lastError = edited.text.take(600)
                    failedHypotheses += lastError.take(120)
                    when (
                        val step = handleAttemptFailure(
                            nodeId = node.id,
                            attempt = attempt,
                            lastError = lastError,
                            watchdog = watchdog,
                            recoveryLedger = recoveryLedger,
                            nodeMsgs = nodeMsgs,
                            nodeCosts = nodeCosts,
                            ui = ui,
                            plan = plan,
                            task = task,
                            architectId = architectId,
                            fatalStop = fatalStop,
                        )
                    ) {
                        is FailureStep.Fatal -> return@withFileLocks step.fail
                        is FailureStep.ArchitectRetry -> {
                            watchdogArchitectGuidance = step.guidance
                            architectRecoveryGranted = true
                            attempt++
                            continue
                        }
                        FailureStep.NormalRetryOrStop -> {
                            if (attempt < maxRetries && stopReason(local) == null) {
                                attempt++
                                continue
                            }
                            return@withFileLocks NodeResult.Fail(lastError.take(300))
                        }
                    }
                }
                val (changes, _) = editor.changesFor(task.files.map { it.path to (it.action == "delete") }, originals, state)
                val edits = changes.map { FileEdit(it.path, originals[it.path], it.content) }
                if (edits.isNotEmpty()) {
                    watchdog.recordProgress(ExecutionWatchdog.ProgressKind.FILE_CHANGED, edits.first().path)
                    if (agent.activeWatchdog !== watchdog) {
                        agent.activeWatchdog?.recordProgress(ExecutionWatchdog.ProgressKind.FILE_CHANGED, edits.first().path)
                    }
                }
                val preflightErrors = edits.flatMap { e -> PreFlightValidator.check(e.path, e.before, e.after).map { "${e.path}: ${it.detail}" } }
                val stagedTriples = edits.map { Triple(it.path, it.before, it.after) }
                runCatching { agent.guards.refreshBranchSymbols(plan.repo, plan.base ?: plan.branch, stagedTriples) }
                val atomicTx = com.suarez.coder.mesh.AtomicPatchTransaction(
                    checkpoints = agent.speculativeStack,
                    symbolGuard = agent.tools.symbolContractGuard,
                ).execute(stagedTriples)
                if (preflightErrors.isEmpty() && atomicTx.committed) {
                    val diag = if (wtId != null) {
                        runCatching {
                            agent.tools.checkDiagnosticsOnVps(
                                plan.repo,
                                plan.base ?: plan.branch,
                                edits.map { Triple(it.path, it.before, it.after) },
                                worktreeId = wtId,
                            )
                        }.getOrNull()
                    } else null
                    if (diag != null) {
                        agent.memoryMmu.ledger.recordGradleOutcome(
                            exitCode = if (diag.ok || diag.summary.isBlank()) 0 else 1,
                            rawOutput = diag.summary,
                        )
                    }
                    if (diag == null || diag.ok || diag.summary.isBlank()) {
                        watchdog.recordProgress(ExecutionWatchdog.ProgressKind.TEST_PASSED, "DAG ${node.id} doğrulandı")
                        if (agent.activeWatchdog !== watchdog) {
                            agent.activeWatchdog?.recordProgress(ExecutionWatchdog.ProgressKind.TEST_PASSED, "DAG ${node.id} doğrulandı")
                        }
                        return@withFileLocks NodeResult.Ok(edits)
                    }
                    lastError = "VPS worktree doğrulaması (${diag.tool}): ${diag.summary.take(500)}"
                } else {
                    lastError = if (!atomicTx.committed) {
                        "Atomik Yama (${atomicTx.stage}): ${atomicTx.rootCauseDigest}"
                    } else preflightErrors.joinToString("; ").take(600)
                }
                failedHypotheses += lastError.take(120)
                when (
                    val step = handleAttemptFailure(
                        nodeId = node.id,
                        attempt = attempt,
                        lastError = lastError,
                        watchdog = watchdog,
                        recoveryLedger = recoveryLedger,
                        nodeMsgs = nodeMsgs,
                        nodeCosts = nodeCosts,
                        ui = ui,
                        plan = plan,
                        task = task,
                        architectId = architectId,
                        fatalStop = fatalStop,
                    )
                ) {
                    is FailureStep.Fatal -> return@withFileLocks step.fail
                    is FailureStep.ArchitectRetry -> {
                        watchdogArchitectGuidance = step.guidance
                        architectRecoveryGranted = true
                        attempt++
                        continue
                    }
                    FailureStep.NormalRetryOrStop -> {
                        if (attempt < maxRetries && stopReason(local) == null) {
                            attempt++
                            continue
                        }
                        return@withFileLocks NodeResult.Fail(lastError.take(300))
                    }
                }
            }
            return@withFileLocks NodeResult.Fail(lastError.ifBlank { "alt görev hatası" }.take(300))
        } finally {
            mergeArbitrator.releaseOwner(node.id)
            if (wtId != null) {
                withContext(NonCancellable) { runCatching { agent.tools.hotBackend().removeWorktree(wtId) } }
            }
        }
        }
    }

    private suspend fun handleAttemptFailure(
        nodeId: String,
        attempt: Int,
        lastError: String,
        watchdog: ExecutionWatchdog,
        recoveryLedger: AutoRecoveryLedger,
        nodeMsgs: MutableList<ChatMessage>,
        nodeCosts: MutableMap<String, Double>,
        ui: AgentUi,
        plan: OrchestratorPlan,
        task: SubTask,
        architectId: String,
        fatalStop: AtomicReference<DagFatalStop?>,
    ): FailureStep {
        watchdog.recordFailure(lastError)
        if (agent.activeWatchdog !== watchdog) agent.activeWatchdog?.recordFailure(lastError)
        // A red line stops the whole DAG: decide it first so sibling workers are cancelled at once, before the
        // (slow) failure telemetry below runs.
        val decision = AutoRecoveryPolicy.classifyDecision(lastError)
        recoveryLedger.record(nodeId, attempt + 1, decision)
        if (decision.hardStop) {
            return FailureStep.Fatal(
                hardStopRedLine(nodeId, decision.stopReason ?: decision.what, decision.what, nodeMsgs, ui, fatalStop),
            )
        }
        runCatching {
            agent.wheelBus.routeVerifierFailure(
                findings = listOf(lastError),
                affectedFiles = task.ownedFiles,
                fullErrorOrStacktrace = lastError,
                consecutiveLocalFailures = attempt,
                round = attempt + 1,
                queryForIntent = plan.request,
            )
            agent.notifyWheelTelemetry()
        }
        return when (val wv = watchdog.evaluate()) {
            is ExecutionWatchdog.Verdict.HardStopStagnation ->
                FailureStep.Fatal(hardStopWatchdog(nodeId, wv.rootCause3Lines, nodeMsgs, ui, fatalStop))
            is ExecutionWatchdog.Verdict.HandoffToLockedArchitect -> {
                val archLocal = ArrayList<ChatMessage>()
                val guidance = handleLevel2Handoff(
                    local = archLocal,
                    ui = ui,
                    plan = plan,
                    task = task,
                    architectId = architectId,
                    verdict = wv,
                    lastError = lastError,
                    recoveryLedger = recoveryLedger,
                )
                nodeMsgs.addAll(archLocal)
                recordLocalCost(nodeId, archLocal, nodeCosts)
                FailureStep.ArchitectRetry(guidance)
            }
            ExecutionWatchdog.Verdict.Healthy -> FailureStep.NormalRetryOrStop
        }
    }

    private suspend fun runWorkWithWatchdog(
        watchdog: ExecutionWatchdog,
        fatalStop: AtomicReference<DagFatalStop?>,
        block: suspend () -> ArchitectEditor.Outcome,
    ): ArchitectEditor.Outcome {
        val pollMs = watchdogPollIntervalMs.coerceAtLeast(10L)
        return coroutineScope {
            var workerJob: Job? = null
            val monitor = launch(start = CoroutineStart.UNDISPATCHED) {
                while (true) {
                    delay(pollMs)
                    val stop = fatalStop.get()
                    if (stop != null) {
                        workerJob?.cancel(WatchdogSiblingAbortException(stop))
                        break
                    }
                    when (val verdict = watchdog.evaluate()) {
                        is ExecutionWatchdog.Verdict.HardStopStagnation -> {
                            workerJob?.cancel(WatchdogStagnationCancelException(verdict))
                            break
                        }
                        is ExecutionWatchdog.Verdict.HandoffToLockedArchitect -> {
                            workerJob?.cancel(WatchdogHandoffCancelException(verdict))
                            break
                        }
                        ExecutionWatchdog.Verdict.Healthy -> Unit
                    }
                }
            }
            try {
                async { block() }.also { workerJob = it }.await()
            } finally {
                monitor.cancel()
            }
        }
    }

    private suspend fun handleLevel2Handoff(
        local: MutableList<ChatMessage>,
        ui: AgentUi,
        plan: OrchestratorPlan,
        task: SubTask,
        architectId: String,
        verdict: ExecutionWatchdog.Verdict.HandoffToLockedArchitect,
        lastError: String,
        recoveryLedger: AutoRecoveryLedger,
    ): String {
        local += ChatMessage.Notice(
            "🛡️ Watchdog Seviye 2 (3 dk ilerlemesiz — ${task.id}): Kilitli Mimara ($architectId) cerrahi kurtarma devri",
            verdict.reason,
        )
        ui.update()
        val errorSummary = buildString {
            append(verdict.reason)
            if (lastError.isNotBlank()) append('\n').append(lastError)
        }
        val guidance = consultLockedArchitect(local, ui, plan, task, errorSummary).ifBlank { verdict.reason }
        recoveryLedger.noteArchitect(task.id)
        return guidance
    }

    private fun hardStopWatchdog(
        nodeId: String,
        summary3Lines: String,
        nodeMsgs: MutableList<ChatMessage>,
        ui: AgentUi,
        fatalStop: AtomicReference<DagFatalStop?>,
    ): NodeResult.Fail {
        nodeMsgs += ChatMessage.Notice(
            "🛑 Watchdog Seviye 3 (6 dk ilerlemesiz kesin durdurma — $nodeId)\n$summary3Lines",
            isError = true,
            code = com.suarez.coder.llm.NoticeCode.WATCHDOG_L3,
        )
        ui.update()
        fatalStop.compareAndSet(null, DagFatalStop(nodeId, TaskNotificationOutcome.WATCHDOG_STAGNATION, summary3Lines))
        return NodeResult.Fail(summary3Lines, fatal = true)
    }

    private fun hardStopRedLine(
        nodeId: String,
        stopReason: String,
        what: String,
        nodeMsgs: MutableList<ChatMessage>,
        ui: AgentUi,
        fatalStop: AtomicReference<DagFatalStop?>,
    ): NodeResult.Fail {
        nodeMsgs += ChatMessage.Notice("🛑 $nodeId HARD_STOP ile durduruldu", what, isError = true, code = com.suarez.coder.llm.NoticeCode.HARD_STOP)
        ui.update()
        fatalStop.compareAndSet(null, DagFatalStop(nodeId, TaskNotificationOutcome.HARD_STOP, stopReason))
        return NodeResult.Fail(stopReason, fatal = true)
    }

    private fun recordLocalCost(nodeId: String, local: List<ChatMessage>, nodeCosts: MutableMap<String, Double>) {
        val c = local.filterIsInstance<ChatMessage.UsageRecord>().sumOf { agent.costOf(it) }
        if (c > 0.0) {
            synchronized(nodeCosts) { nodeCosts[nodeId] = (nodeCosts[nodeId] ?: 0.0) + c }
        }
    }

    private fun emitNotification(outcome: TaskNotificationOutcome, subtitle: String, detail: String) {
        val custom = notifyOutcome
        if (custom != null) {
            custom(outcome, subtitle, detail)
            return
        }
        val ctx = notificationContext ?: hooks.notificationContext()
        if (ctx != null) {
            CoderMissionNotification.notifyTaskOutcome(ctx, outcome, subtitle, detail)
        } else {
            hooks.notifyOutcome(outcome, subtitle, detail)
        }
    }

    private suspend fun emitRecoveryReport(
        history: MutableList<ChatMessage>,
        ledger: AutoRecoveryLedger,
        repoKey: String,
    ) {
        val text = ledger.orchestratorReport().takeIf { it.isNotBlank() } ?: return
        history += ChatMessage.Assistant(text, model = "coder")
        runCatching {
            com.suarez.coder.memory.MemoryRuntime.semanticMemoryHub().archiveAutoRecoveryReport(
                repoKey = repoKey,
                report = text,
            )
        }
    }

    private inline fun <reified T : Throwable> unwrapCause(t: Throwable?): T? {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth++ < 12) {
            if (cur is T) return cur
            cur = cur.cause
        }
        return null
    }
}
