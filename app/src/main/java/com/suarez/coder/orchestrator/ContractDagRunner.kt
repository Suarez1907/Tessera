package com.suarez.coder.orchestrator

import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.harness.PreFlightValidator
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.tools.GitHub
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.Collections

/**
 * Runs a contract DAG on the real editor ladder. The architect id captured at the start is never replaced.
 * Nodes write into one staged tree. A single commit is pushed only after preflight and the signature gate pass.
 * A conflict or a repeated failure drops the staged tree and finishes the plan in sequential mode.
 */
class ContractDagRunner(agent: Agent, hooks: OrchestratorHooks) : OrchestratorBase(agent, hooks) {
    suspend fun run(history: MutableList<ChatMessage>, ui: AgentUi, start: OrchestratorPlan): OrchestratorPlan {
        val architectId = com.suarez.coder.llm.RoleBindingResolver.resolve(
            settings,
            com.suarez.coder.data.AgentRole.ARCHITECT,
        ).ref.key
        val mergeArbitrator = com.suarez.coder.mesh.ParallelMergeArbitrator()
        val orch = ContractDagOrchestrator(architectId, settings.orchMaxParallel.coerceIn(1, 3)).also {
            it.cacheTracker = agent.cacheTtl
            it.cacheProvider = agent.cacheProviderKey()
        }
        val nodes = start.tasks.map { t -> DagNode(t.id, t.dependsOn, t.ownedFiles, t.acceptance, t.title, t.description) }
        val contract = orch.lock(nodes)
        if (contract.conflict || contract.architectModelId != architectId) {
            history += ChatMessage.Notice("Kontratlı DAG sıralı moda düştü (dosya çakışması veya döngü). Mimar değişmedi: $architectId")
            ui.update()
            return SequentialOrchestrator(agent, hooks).run(history, ui, start)
        }
        val serial = SerialUi(ui)
        val nodeLocals: MutableMap<String, MutableList<ChatMessage>> = Collections.synchronizedMap(LinkedHashMap())
        val nodeCosts: MutableMap<String, Double> = Collections.synchronizedMap(HashMap())
        val nodeDurations: MutableMap<String, Long> = Collections.synchronizedMap(HashMap())
        val completedEdits: MutableMap<String, List<FileEdit>> = Collections.synchronizedMap(LinkedHashMap())
        val initiallyDone = start.tasks
            .filter { it.status == TaskStatus.DONE || it.status == TaskStatus.SKIPPED }
            .map { it.id }
            .toSet()
        var plan = save(start.copy(state = PlanState.RUNNING, note = "Kontrat kilitli. Mimar: $architectId"), ui)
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
                    editNode(serial, plan, node, locked, architectId, nodeLocals, nodeCosts, mergeArbitrator)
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
            // Tamamlanan düğümleri koru: bağımlılıkları sağlanmış biten düğümlerin yamalarını dalda tut ve DONE olarak bırak.
            val preservedDone = LinkedHashSet(initiallyDone)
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
                history += ChatMessage.Notice("Atomik commit başarısız, sıralı moda geçildi: ${e.message?.take(200)}")
                ui.update()
                return SequentialOrchestrator(agent, hooks).run(history, ui, plan.copy(tasks = plan.tasks.map {
                    if (it.status == TaskStatus.DONE || it.status == TaskStatus.SKIPPED) it else it.copy(status = TaskStatus.PENDING)
                }))
            }
        }
        if (plan.tasks.any { it.requiresCi }) {
            val (failed, report) = waitCi(plan)
            history += ChatMessage.Notice(if (failed) "CI başarısız" else "CI yeşil", report, isError = failed)
        }
        plan = save(plan.copy(
            tasks = plan.tasks.map { if (it.status == TaskStatus.SKIPPED) it else it.copy(status = TaskStatus.DONE) },
            state = PlanState.DONE,
            note = null,
        ), ui)
        history += ChatMessage.Assistant("Kontratlı DAG tamamlandı: ${plan.tasks.size} alt görev, tek commit.", model = "coder")
        ui.update()
        return plan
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
    ): NodeResult {
        if (locked.architectModelId != architectId) return NodeResult.Fail("mimar değişti", conflict = true)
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
        val wtId = if (agent.tools.vpsSelected()) {
            "dag-" + node.id.replace(Regex("[^A-Za-z0-9_.-]"), "-").take(20)
        } else null
        if (wtId != null) {
            runCatching { agent.tools.hotBackend().createWorktree(plan.repo, plan.base ?: plan.branch, wtId) }
        }
        try {
        for (attempt in 0..maxRetries) {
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
            if (attempt == 1 && lastError.isNotBlank()) {
                handoffs += "Kök-neden özeti (doğrudan düzelt ve tekrar uygula): ${com.suarez.coder.mesh.FailureRootCauseExtractor.extract(lastError)}"
            } else if (attempt >= 2 && lastError.isNotBlank()) {
                val consult = runCatching {
                    agent.microConsultChannel.requestSurgicalGuidance(architectId, bundledPacket, emptyMap())
                }.getOrNull()
                val guidance = consult?.guidance?.ifBlank { consultLockedArchitect(local, ui, plan, task, lastError) }
                    ?: consultLockedArchitect(local, ui, plan, task, lastError)
                if (guidance.isNotBlank()) {
                    handoffs += "Kilitli Mimar ($architectId) MicroConsult çözümü:\n${guidance.take(1_600)}"
                }
            }
            val edited = try {
                work(local, ui, plan, task, handoffs, originals, state, StringBuilder())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: "alt görev hatası"
                failedHypotheses += msg.take(120)
                nodeMsgs.addAll(local)
                val c = local.filterIsInstance<ChatMessage.UsageRecord>().sumOf { agent.costOf(it) }
                synchronized(nodeCosts) { nodeCosts[node.id] = (nodeCosts[node.id] ?: 0.0) + c }
                if (msg.contains("çakış", true)) return NodeResult.Fail(msg, conflict = true)
                lastError = msg
                if (attempt < maxRetries && stopReason(local) == null) continue
                return NodeResult.Fail(msg.take(300))
            }
            nodeMsgs.addAll(local)
            val attemptCost = local.filterIsInstance<ChatMessage.UsageRecord>().sumOf { agent.costOf(it) }
            synchronized(nodeCosts) { nodeCosts[node.id] = (nodeCosts[node.id] ?: 0.0) + attemptCost }
            if (!edited.ok) {
                lastError = edited.text.take(600)
                failedHypotheses += lastError.take(120)
                if (attempt < maxRetries && stopReason(local) == null) continue
                return NodeResult.Fail(lastError.take(300))
            }
            val (changes, _) = editor.changesFor(task.files.map { it.path to (it.action == "delete") }, originals, state)
            val edits = changes.map { FileEdit(it.path, originals[it.path], it.content) }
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
                if (diag == null || diag.ok || diag.summary.isBlank()) {
                    return NodeResult.Ok(edits)
                }
                lastError = "VPS worktree doğrulaması (${diag.tool}): ${diag.summary.take(500)}"
            } else {
                lastError = if (!atomicTx.committed) {
                    "Atomik Yama (${atomicTx.stage}): ${atomicTx.rootCauseDigest}"
                } else preflightErrors.joinToString("; ").take(600)
            }
            failedHypotheses += lastError.take(120)
            if (attempt < maxRetries && stopReason(local) == null) continue
            return NodeResult.Fail(lastError.take(300))
        }
        return NodeResult.Fail(lastError.ifBlank { "alt görev hatası" }.take(300))
        } finally {
            mergeArbitrator.releaseOwner(node.id)
            if (wtId != null) {
                withContext(NonCancellable) { runCatching { agent.tools.hotBackend().removeWorktree(wtId) } }
            }
        }
    }
}
