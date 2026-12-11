package com.suarez.coder.orchestrator

import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.ci.AutoHealer
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.repair.AutoRecoveryLedger
import com.suarez.coder.repair.AutoRecoveryPolicy
import kotlinx.coroutines.async

/**
 * Light mode: subtasks run one after another in dependency order. Each one is edited by the usual editor ladder on a
 * clean context (its description, its files and short hand-offs of the earlier subtasks) and committed on its own,
 * so a paused or killed run resumes at the next subtask.
 */
open class SequentialOrchestrator(agent: Agent, hooks: OrchestratorHooks) : OrchestratorBase(agent, hooks) {

    /** Otonom müdahaleler burada toplanır; görev sonunda tek bir Türkçe rapora dönüşür. */
    private val recovery = AutoRecoveryLedger()

    private suspend fun emitRecoveryReport(history: MutableList<ChatMessage>, repoKey: String = "") {
        val text = recovery.orchestratorReport().takeIf { it.isNotBlank() } ?: return
        history += ChatMessage.Assistant(text, model = "coder")
        runCatching {
            com.suarez.coder.memory.MemoryRuntime.semanticMemoryHub().archiveAutoRecoveryReport(
                repoKey = repoKey,
                report = text,
            )
        }
    }

    suspend fun run(history: MutableList<ChatMessage>, ui: AgentUi, start: OrchestratorPlan): OrchestratorPlan {
        var plan = save(start.copy(state = PlanState.RUNNING, note = null), ui)
        // Pipelining: the next subtask is edited while the previous one's CI runs; its result is awaited before the
        // next commit (a newer commit could cancel that CI run).
        val scope = kotlinx.coroutines.CoroutineScope(kotlin.coroutines.coroutineContext)
        var pending: Pair<String, kotlinx.coroutines.Deferred<Pair<Boolean, String>>>? = null
        suspend fun settle(): Boolean {
            val (id, d) = pending ?: return true
            pending = null
            var (failed, report) = d.await()
            history += ChatMessage.Notice(if (failed) "❌ $id: CI başarısız" else "🟢 $id: CI", report, isError = failed)
            ui.update()
            if (!failed) return true
            val taskFiles = plan.task(id)?.let { planFiles(it) }.orEmpty()
            val (still, after) = runCiRepairRounds(history, ui, plan, report, taskFiles)
            failed = still
            report = after
            if (!failed) return true
            val actionable = extractActionableCiError(report)
            val sig = AutoHealer.signature(report).takeIf { it.isNotBlank() }?.let { "[$it]\n" } ?: ""
            plan.task(id)?.let { pt -> plan = save(plan.withTask(pt.copy(status = TaskStatus.FAILED, error = "CI başarısız: $sig$actionable")), ui) }
            plan = save(plan.copy(state = PlanState.PAUSED, note = "$id CI $MAX_CI_REPAIR_ROUNDS onarım turundan sonra başarısız.\n${actionable.take(2_500)}"), ui)
            return false
        }
        for (id in Scheduler.sequentialOrder(plan.tasks).map { it.id }) {
            val t = plan.task(id) ?: continue
            if (t.status == TaskStatus.DONE || t.status == TaskStatus.SKIPPED) continue
            stopReason(history)?.let { return save(plan.copy(state = PlanState.PAUSED, note = it), ui) }
            val blocked = t.dependsOn.filter { d -> plan.task(d)?.status !in setOf(TaskStatus.DONE, TaskStatus.SKIPPED) }
            if (blocked.isNotEmpty()) {
                return save(plan.copy(state = PlanState.PAUSED, note = "${t.id} için önce şunlar bitmeli: ${blocked.joinToString()}"), ui)
            }
            plan = save(plan.withTask(t.copy(status = TaskStatus.RUNNING, error = null)), ui)
            history += ChatMessage.Notice("▶️ Alt görev ${t.id}: ${t.title}")
            ui.update()
            val from = history.size
            val taskT0 = System.currentTimeMillis()
            val baseHandoffs = plan.tasks.mapNotNull { it.handoff } + listOfNotNull(t.error?.let { "Önceki deneme başarısız oldu: ${extractActionableCiError(it, 2_500)}" })
            val maxRetries = if (settings.autoRetryFailedSubtask) settings.maxSubtaskAutoRetries.coerceAtLeast(0) else 0
            var result: SubTask = t
            var lastError: String? = null
            var pausedReason: String? = null

            for (attempt in 0..maxRetries) {
                val extraHandoffs = ArrayList<String>(baseHandoffs)
                if (attempt >= 1 && !lastError.isNullOrBlank()) {
                    // Otonom kurtarma: engeli sınıflandır, çözüm yönergesini aktif ajana geri enjekte et.
                    val decision = AutoRecoveryPolicy.classifyDecision(lastError.orEmpty())
                    if (decision.hardStop) {
                        recovery.record(t.id, attempt, decision)
                        pausedReason = decision.stopReason ?: "HARD_STOP — Geri döndürülemez kırmızı çizgi: ${decision.what}"
                        history += ChatMessage.Notice("🛑 ${t.id} HARD_STOP ile durduruldu", decision.what, isError = true, code = com.suarez.coder.llm.NoticeCode.HARD_STOP)
                        ui.update()
                        break
                    }
                    extraHandoffs += decision.guidance
                }
                if (attempt == 1 && !lastError.isNullOrBlank()) {
                    history += ChatMessage.Notice("🔄 ${t.id} otomatik yeniden deneniyor (1/$maxRetries — uygulayıcı)", lastError.take(300))
                    ui.update()
                    extraHandoffs += "Önceki deneme hatası (doğrudan düzelt ve tekrar uygula): ${lastError.take(4_000)}"
                } else if (attempt >= 2 && !lastError.isNullOrBlank()) {
                    val archKey = agent.architectRef().key
                    history += ChatMessage.Notice("🧠 ${t.id} için kilitli Mimara danışılıyor ($attempt/$maxRetries — $archKey)")
                    ui.update()
                    val guidance = consultLockedArchitect(history, ui, plan, t, lastError)
                    recovery.noteArchitect(t.id)
                    extraHandoffs += "Önceki deneme hatası: ${lastError.take(1_000)}"
                    if (guidance.isNotBlank()) {
                        extraHandoffs += "Kilitli Mimar ($archKey) çözümü:\n${guidance.take(2_000)}"
                    }
                }
                val originals = HashMap<String, String?>()
                val state = HashMap<String, String?>()
                result = try {
                    agent.budgetDeferred = true
                    val out = StringBuilder()
                    val o = work(history, ui, plan, t, extraHandoffs, originals, state, out)
                    if (!o.ok) t.copy(status = TaskStatus.FAILED, error = extractActionableCiError(o.text, 2_500))
                    else {
                        // The previous subtask's CI must be green before this commit (and before it could be cancelled).
                        if (!settle()) {
                            plan = save(plan.withTask(t.copy(status = TaskStatus.PENDING)), ui)
                            return plan
                        }
                        commit(history, plan, t, originals, state)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    t.copy(status = TaskStatus.FAILED, error = extractActionableCiError(e.message ?: "alt görev hatası", 2_500))
                } finally {
                    agent.budgetDeferred = false
                }
                if (result.status == TaskStatus.DONE && t.requiresCi && !actionsCiWatchdogEnabled(plan)) {
                    if (settings.pipelining) pending = t.id to scope.async { waitCi(plan) }
                    else {
                        var (failed, report) = waitCi(plan)
                        history += ChatMessage.Notice(if (failed) "❌ ${t.id}: CI başarısız" else "🟢 ${t.id}: CI", report, isError = failed)
                        if (failed) {
                            val (still, after) = runCiRepairRounds(history, ui, plan, report, planFiles(t))
                            failed = still
                            report = after
                        }
                        if (failed) {
                            val sig = AutoHealer.signature(report).takeIf { it.isNotBlank() }?.let { "[$it]\n" } ?: ""
                            result = result.copy(status = TaskStatus.FAILED, error = "CI başarısız: $sig" + extractActionableCiError(report))
                        }
                    }
                }
                if (result.status != TaskStatus.FAILED) break
                lastError = result.error
                val decision = AutoRecoveryPolicy.classifyDecision(lastError.orEmpty())
                recovery.record(t.id, attempt + 1, decision)
                if (decision.hardStop) {
                    pausedReason = decision.stopReason ?: "HARD_STOP — Geri döndürülemez kırmızı çizgi: ${decision.what}"
                    history += ChatMessage.Notice("🛑 ${t.id} HARD_STOP ile durduruldu", decision.what, isError = true, code = com.suarez.coder.llm.NoticeCode.HARD_STOP)
                    break
                }
                if (decision.kind == ObstacleKind.EXTERNAL_INFO_MISSING) {
                    // Harici bilgi eksik: güvenli placeholder bırak, bu alt görevi atla, sonrakilere geç.
                    result = result.copy(
                        status = TaskStatus.SKIPPED,
                        error = null,
                        handoff = decision.placeholder ?: decision.guidance,
                    )
                    history += ChatMessage.Notice("⏭ ${t.id} atlandı", decision.guidance)
                    ui.update()
                    break
                }
                if (attempt < maxRetries) {
                    val reason = stopReason(history)
                    if (reason != null) {
                        pausedReason = reason
                        break
                    }
                }
            }
            val cost = costSince(history, from)
            val taskElapsedMs = (System.currentTimeMillis() - taskT0).coerceAtLeast(1L)
            plan = save(plan.withTask(result.copy(costUsd = t.costUsd + cost, durationMs = t.durationMs + taskElapsedMs)).addCost("Görev ${t.id}", cost), ui)
            if (result.status == TaskStatus.FAILED) {
                emitRecoveryReport(history, plan.repo)
                val note = pausedReason ?: "${t.id} başarısız oldu ($maxRetries otomatik deneme tükendi); Devam Et aynı alt görevi hatasıyla birlikte yeniden dener."
                return save(plan.copy(state = PlanState.PAUSED, note = note), ui)
            }
        }
        if (!settle()) return plan
        emitRecoveryReport(history, plan.repo)
        val summary = "✅ Sıralı plan tamamlandı: ${plan.tasks.size} alt görev.\n\n" +
            plan.tasks.joinToString("\n") { "${it.status.icon} ${it.id} ${it.title}" }
        val (text, prUrl) = draftPrSummary(plan, summary, history, ui)
        history += ChatMessage.Assistant(text, model = "coder")
        val hybridCiFailed = lastHybridCiGreen == false
        val hybridSecurityGateBlocked = lastHybridSecurityGatePassed == false
        val ciFailureDetail = if (hybridCiFailed) extractActionableCiError(text, 1_200) else ""
        return save(plan.copy(
            state = if (hybridCiFailed || hybridSecurityGateBlocked) PlanState.PAUSED else PlanState.DONE,
            note = when {
                hybridSecurityGateBlocked -> "Hybrid pre-PR VPS security gate blocked; Draft PR açılmadı."
                hybridCiFailed && prUrl == null -> "Draft PR açılamadı; GitHub Actions CI watchdog başlatılmadı."
                hybridCiFailed -> "GitHub Actions CI is not green after $MAX_ZERO_VPS_CI_REPAIR_CYCLES repair cycles. PR: ${prUrl.orEmpty()}" +
                    ciFailureDetail.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()
                else -> prUrl
            },
        ), ui)
    }

    private suspend fun commit(history: MutableList<ChatMessage>, plan: OrchestratorPlan, t: SubTask,
                               originals: Map<String, String?>, state: Map<String, String?>): SubTask {
        val (changes, summary) = editor.changesFor(t.files.map { it.path to (it.action == "delete") }, originals, state)
        if (changes.isEmpty()) return t.copy(status = TaskStatus.DONE, handoff = OrchestratorTools.handoffFor(t, "değişiklik gerekmedi"))
        return try {
            val staged = changes.map { Triple(it.path, originals[it.path], if (it.delete) null else it.content) }
            agent.tools.preCommit?.invoke(plan.repo, plan.branch, staged)
            agent.tools.beforeWrite?.invoke(plan.repo, plan.branch)
            val res = agent.tools.github.commitFiles(plan.repo, plan.branch, "${plan.commitMessage} — ${t.title}", changes, plan.base)
            agent.tools.afterCommit?.invoke(plan.repo, res, changes.map { it.path }, changes.count { !it.delete && originals[it.path] == null })
            agent.tools.onCommittedDiffs?.invoke(plan.repo, plan.branch, staged)
            agent.tools.onRepoChanged()
            history += ChatMessage.Notice("✅ ${t.id} commit edildi", "$res\n$summary")
            t.copy(status = TaskStatus.DONE, handoff = OrchestratorTools.handoffFor(t, summary))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            t.copy(status = TaskStatus.FAILED, error = "Commit başarısız: ${e.message}")
        }
    }
}
