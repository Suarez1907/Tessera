package com.suarez.coder.orchestrator

import com.suarez.coder.agent.escalationRef
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.ArchitectEditor
import com.suarez.coder.repair.AutoRecoveryPolicy
import com.suarez.coder.llm.ChatMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.util.Collections

/**
 * Full mode, a deterministic state machine:
 * waves of isolated workers (ready subtasks with disjoint files, at most maxParallelWorkers at once) edit a shared
 * staging area → a reviewer checks the combined diff against the acceptance criteria and opens fix tickets (at most
 * maxReviewRounds rounds) → one atomic commit → CI if a subtask asked for it (failures go back to the reviewer while
 * rounds remain).
 */
class MultiAgentOrchestrator(agent: Agent, hooks: OrchestratorHooks) : OrchestratorBase(agent, hooks) {
    companion object {
        /** Two candidates: B wins only with a higher score, or the same score at a lower cost. Unmeasurable B never wins. */
        fun pickSecond(aScore: Double?, bScore: Double?, costA: Double, costB: Double): Boolean =
            bScore != null && (aScore == null || bScore > aScore || (bScore == aScore && costB < costA))
    }


    private class WorkerResult(val slot: Int, val task: SubTask, val outcome: ArchitectEditor.Outcome,
                               val local: List<ChatMessage>, val output: String, val durationMs: Long)

    suspend fun run(history: MutableList<ChatMessage>, ui: AgentUi, start: OrchestratorPlan): OrchestratorPlan {
        val recovery = AutoRecoveryPolicy()
        val maxParallel = settings.orchMaxParallel
        val maxRounds = settings.orchMaxReviewRounds
        var plan = start.copy(state = PlanState.RUNNING, note = null)
        // Staged edits survive restarts; their baseline is re-read from the branch (nothing was committed since).
        val originals: MutableMap<String, String?> = Collections.synchronizedMap(HashMap())
        val state: MutableMap<String, String?> = Collections.synchronizedMap(HashMap(plan.staged))
        for (p in plan.staged.keys) originals[p] = agent.tools.readForEdit(plan.repo, plan.branch, plan.base, p)
        plan = save(plan, ui)
        var ciReport: String? = null

        // Two candidates: a fresh plan is built twice with two editor models; only the better one continues.
        if (settings.bestOfTwo && plan.reviewRound == 0 && plan.staged.isEmpty() && plan.tasks.all { it.status == TaskStatus.PENDING }) {
            bestOfTwo(history, ui, plan, maxParallel, originals, state)?.let { plan = it }
            if (plan.state != PlanState.RUNNING) return plan
        }

        while (true) {
            plan = runWaves(history, ui, plan, maxParallel, originals, state, recovery)
            if (plan.state != PlanState.RUNNING) return plan

            val deleted = plan.tasks.flatMap { t -> t.files.filter { it.action == "delete" }.map { it.path } }.toSet()
            val diff = OrchestratorTools.renderDiff(originals, state, deleted)
            if (diff.isBlank() && ciReport == null) {
                val (text, prUrl) = draftPrSummary(plan, "ℹ️ Alt görevler değişiklik üretmedi; commit yapılmadı.")
                history += ChatMessage.Assistant(text, model = "coder")
                return save(plan.copy(state = PlanState.DONE, staged = emptyMap(), note = prUrl), ui)
            }
            stopReason(history)?.let { return save(plan.copy(state = PlanState.PAUSED, note = it, staged = HashMap(state)), ui) }

            val from = history.size
            val r = try {
                agent.budgetDeferred = true
                review(history, ui, plan, diff.ifBlank { "(son commit'ten sonra değişiklik yok)" }, ciReport)
            } finally {
                agent.budgetDeferred = false
            }
            plan = save(plan.addCost("İnceleyici", costSince(history, from)), ui)
            history += ChatMessage.Notice(
                "🔍 İnceleme (tur ${plan.reviewRound + 1}): " + when {
                    r.approved -> "onaylandı"
                    !r.readable -> "sonuç okunamadı"
                    else -> "${r.issues.size} sorun"
                },
                (r.summary + "\n" + r.issues.joinToString("\n") { "- ${it.path}: ${it.problem}" }).trim().ifBlank { null },
                isError = !r.approved,
            )
            ui.update()
            ciReport = null

            val action = OrchestratorTools.afterReview(r, plan.reviewRound, maxRounds)
            if (action != ReviewAction.COMMIT) {
                if (action == ReviewAction.FIX) {
                    val resolution = lastFailureResolution
                    if (resolution is com.suarez.coder.wheel.SemanticWheelBus.VerifierFailureResolution.ArchitecturalChord) {
                        history += ChatMessage.Notice(
                            "🎯 Hata Kirişi (VERIFIER ⇢ PLANNER): Mimari kusur doğrudan Planlayıcı'ya iletildi",
                            resolution.packet.renderCompact(1_200),
                            isError = true,
                        )
                        ui.update()
                        val replanned = OrchestratorPlanner(agent).replanFromFailureChord(history, ui, plan, resolution.packet)
                        if (replanned != null) {
                            plan = save(replanned.copy(staged = HashMap(state)), ui)
                            continue
                        }
                        val tickets = OrchestratorTools.ticketsFor(
                            r,
                            plan.reviewRound + 1,
                            plan,
                            surgicalCapsule = resolution.packet.renderCompact(1_400),
                        )
                        plan = save(plan.copy(tasks = plan.tasks + tickets, reviewRound = plan.reviewRound + 1, staged = HashMap(state)), ui)
                        continue
                    }
                    val capsuleText = (resolution as? com.suarez.coder.wheel.SemanticWheelBus.VerifierFailureResolution.LocalBackEdge)
                        ?.capsule
                        ?.renderCompact(1_400)
                    val tickets = OrchestratorTools.ticketsFor(r, plan.reviewRound + 1, plan, surgicalCapsule = capsuleText)
                    plan = save(plan.copy(tasks = plan.tasks + tickets, reviewRound = plan.reviewRound + 1, staged = HashMap(state)), ui)
                    continue
                }
                val why = if (plan.reviewRound >= maxRounds) "İnceleme turu sınırına ($maxRounds) ulaşıldı." else "İnceleyici net bir sonuç vermedi."
                val ok = ui.confirm("İnceleme bitmedi", "$why\n\n${r.summary}\n" + r.issues.joinToString("\n") { "- ${it.path}: ${it.problem}" }.take(3_000) +
                    "\n\nDeğişiklikler yine de commit edilsin mi?", "Commit et", "Durdur")
                if (!ok) {
                    history += ChatMessage.Assistant("⏸ $why Değişiklikler hazırlık alanında bekliyor; özet yukarıda.", model = "coder")
                    return save(plan.copy(state = PlanState.PAUSED, note = "$why Devam Et yeniden inceler.", staged = HashMap(state)), ui)
                }
            }

            // One atomic commit for every subtask of the run.
            val paths = plan.tasks.flatMap { t -> t.files.map { it.path to (it.action == "delete") } }
            val (changes, summary) = editor.changesFor(paths, originals, state)
            if (changes.isNotEmpty()) {
                try {
                    agent.tools.preCommit?.invoke(plan.repo, plan.branch, changes.map { Triple(it.path, originals[it.path], if (it.delete) null else it.content) })
                    agent.tools.beforeWrite?.invoke(plan.repo, plan.branch)
                    val res = agent.tools.github.commitFiles(plan.repo, plan.branch, plan.commitMessage, changes, plan.base)
                    agent.tools.afterCommit?.invoke(plan.repo, res, changes.map { it.path }, changes.count { !it.delete && originals[it.path] == null })
                    agent.tools.onRepoChanged()
                    history += ChatMessage.Notice("✅ Tek commit: ${changes.size} dosya", "$res\n$summary")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return save(plan.copy(state = PlanState.PAUSED, note = "Commit başarısız: ${e.message?.let { extractActionableCiError(it, 2_500) }}", staged = HashMap(state)), ui)
                }
                for (c in changes) originals[c.path] = if (c.delete) null else c.content
                plan = save(plan.copy(staged = emptyMap()), ui)
            }

            // Pipelining: the evaluator does not need CI's result, so it runs while CI does.
            val evalEarly = if (settings.pipelining && settings.evaluatorEnabled && changes.isNotEmpty() && plan.tasks.any { it.requiresCi }) {
                val p0 = plan
                kotlinx.coroutines.CoroutineScope(kotlin.coroutines.coroutineContext).async { evaluateSafely(history, ui, p0) }
            } else null
            if (plan.tasks.any { it.requiresCi } && changes.isNotEmpty() && !actionsCiWatchdogEnabled(plan)) {
                val (failed, report) = waitCi(plan)
                history += ChatMessage.Notice(if (failed) "❌ CI başarısız" else "🟢 CI geçti", report, isError = failed)
                ui.update()
                if (failed) {
                    evalEarly?.cancel()
                    if (plan.reviewRound >= maxRounds) {
                        return save(plan.copy(state = PlanState.PAUSED, note = "CI başarısız ve inceleme turu sınırı doldu."), ui)
                    }
                    ciReport = report
                    continue
                }
            }
            // Evaluator: the running app against the contract (web: Playwright in GitHub Actions). Failures go back to
            // the reviewer as evidence and become fix tickets, within the same round limit.
            if (settings.evaluatorEnabled && changes.isNotEmpty()) {
                val (ev, evCost) = evalEarly?.await() ?: evaluateSafely(history, ui, plan)
                plan = save(plan.addCost("Değerlendirici", evCost), ui)
                if (ev != null) {
                    history += ChatMessage.Notice(
                        "🧪 Değerlendirici: " + (if (ev.criteria.isEmpty()) "ölçülemedi" else ev.summary) +
                            (ev.visualChange?.takeIf { it >= VisualDiff.NOTICE }?.let { " · görünüm %${(it * 100).toInt()} değişti" } ?: ""),
                        (ev.report() + "\n" + (ev.outputMarker ?: "")).trim(),
                        isError = ev.criteria.isNotEmpty() && !ev.passed,
                    )
                    ui.update()
                    if (ev.criteria.isNotEmpty() && !ev.passed) {
                        if (plan.reviewRound >= maxRounds) {
                            return save(plan.copy(state = PlanState.PAUSED, note = "Değerlendirici: ${ev.summary}; inceleme turu sınırı doldu."), ui)
                        }
                        ciReport = ev.report()
                        continue
                    }
                }
            }
            val recoveryText = if (recovery.ledger.size > 0) "\n\n" + recovery.report() else ""
            if (recoveryText.isNotBlank()) {
                runCatching {
                    com.suarez.coder.memory.MemoryRuntime.semanticMemoryHub().archiveAutoRecoveryReport(
                        repoKey = plan.repo,
                        report = recoveryText,
                        relatedFiles = plan.tasks.flatMap { it.files.map { f -> f.path } }.distinct(),
                    )
                }
            }
            val doneSummary = "✅ Çoklu ajan planı tamamlandı: ${plan.tasks.size} alt görev, ${plan.reviewRound} düzeltme turu.\n\n" +
                plan.roleCosts.entries.joinToString("\n") { "${it.key}: ${agent.money(it.value)}" } +
                recoveryText
            val (text, prUrl) = draftPrSummary(plan, doneSummary, history, ui)
            val hybridCiFailed = lastHybridCiGreen == false
            val hybridSecurityGateBlocked = lastHybridSecurityGatePassed == false
            val ciFailureDetail = if (hybridCiFailed) extractActionableCiError(text, 1_200) else ""
            val pausedForMissingPr = hybridCiFailed && prUrl == null
            history += ChatMessage.Assistant(text, model = "coder")
            return save(plan.copy(
                state = if (hybridCiFailed || hybridSecurityGateBlocked) PlanState.PAUSED else PlanState.DONE,
                note = when {
                    hybridSecurityGateBlocked -> "Hybrid pre-PR VPS security gate blocked; Draft PR açılmadı."
                    pausedForMissingPr -> "Draft PR açılamadı; GitHub Actions CI watchdog başlatılmadı."
                    hybridCiFailed -> "GitHub Actions CI is not green after $MAX_ZERO_VPS_CI_REPAIR_CYCLES repair cycles. PR: ${prUrl.orEmpty()}" +
                        ciFailureDetail.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()
                    else -> prUrl
                },
            ), ui)
        }
    }

    /** The evaluator with its cost (from the usage records it added); errors become an unmeasured result. */
    private suspend fun evaluateSafely(history: MutableList<ChatMessage>, ui: AgentUi, plan: OrchestratorPlan): Pair<Evaluator.Result?, Double> {
        val mark = history.size
        val ev = try {
            agent.budgetDeferred = true
            runCatching { Evaluator(agent).evaluate(history, ui, plan) }.getOrElse { e ->
                if (e is CancellationException) throw e
                Evaluator.Result(emptyList(), emptyList(), "Değerlendirme hatası: ${e.message?.take(200)}")
            }
        } finally {
            agent.budgetDeferred = false
        }
        val cost = history.drop(mark).filterIsInstance<ChatMessage.UsageRecord>().sumOf { agent.costOf(it) }
        return ev to cost
    }

    /** The second editor for "two candidates": a pool model or the escalation model, never the same as the first. */
    private fun altEditor(): com.suarez.coder.llm.ModelRef? {
        val first = agent.editorRef().key
        val pool = settings.modelPool.mapNotNull { com.suarez.coder.llm.ModelRef.parse(it) }.filter { settings.keyFor(it.provider).isNotBlank() && it.key != first }
        return pool.firstOrNull() ?: agent.escalationRef()?.takeIf { it.key != first }
    }

    private suspend fun bestOfTwo(
        history: MutableList<ChatMessage>, ui: AgentUi, start: OrchestratorPlan, maxParallel: Int,
        originals: MutableMap<String, String?>, state: MutableMap<String, String?>,
    ): OrchestratorPlan? {
        val alt = altEditor() ?: run {
            history += ChatMessage.Notice("İki aday atlandı: ikinci bir Uygulayıcı modeli yok (model havuzu veya yükseltme modeli gerekli).")
            return null
        }
        val first = agent.editorRef()
        history += ChatMessage.Notice("İki aday: ${first.model} ve ${alt.model} aynı planı ayrı ayrı uyguluyor")
        ui.update()
        val oA: MutableMap<String, String?> = Collections.synchronizedMap(HashMap()); val sA: MutableMap<String, String?> = Collections.synchronizedMap(HashMap())
        var from = history.size
        val planA = runWaves(history, ui, start, maxParallel, oA, sA)
        val costA = costSince(history, from)
        if (planA.state != PlanState.RUNNING) return planA
        val oB: MutableMap<String, String?> = Collections.synchronizedMap(HashMap()); val sB: MutableMap<String, String?> = Collections.synchronizedMap(HashMap())
        val saved = agent.roleOverrides
        agent.roleOverrides = saved + ("editor" to alt)
        from = history.size
        val planB = try { runWaves(history, ui, start, maxParallel, oB, sB) } finally { agent.roleOverrides = saved }
        val costB = costSince(history, from)
        val (aScore, bScore) = if (planB.state != PlanState.RUNNING) (1.0 to null) else judge(history, ui, start, oA to sA, oB to sB)
        val pickB = pickSecond(aScore, bScore, costA, costB)
        val (w, wo, ws) = if (pickB) Triple(planB, oB, sB) else Triple(planA, oA, sA)
        originals.clear(); originals.putAll(wo); state.clear(); state.putAll(ws)
        fun fmt(x: Double?) = x?.let { String.format(java.util.Locale.US, "%.1f", it) } ?: "ölçülemedi"
        history += ChatMessage.Notice("Seçilen aday: ${if (pickB) alt.model else first.model}",
            "${first.model}: puan ${fmt(aScore)}, ${agent.money(costA)}\n${alt.model}: puan ${fmt(bScore)}, ${agent.money(costB)}")
        ui.update()
        return save(w.copy(staged = HashMap(state)).addCost("Diğer aday", if (pickB) costA else costB), ui)
    }

    /**
     * Scores two candidates on throwaway branches: the evaluator's passed criteria (web, when enabled), else CI
     * (1 pass / 0 fail). null = not measurable. Branches are deleted afterwards.
     */
    private suspend fun judge(
        history: MutableList<ChatMessage>, ui: AgentUi, plan: OrchestratorPlan,
        a: Pair<Map<String, String?>, Map<String, String?>>, b: Pair<Map<String, String?>, Map<String, String?>>,
    ): Pair<Double?, Double?> {
        val gh = agent.tools.github
        val source = if (runCatching { gh.headSha(plan.repo, plan.branch) }.isSuccess) plan.branch else plan.base
        val evaluator = if (settings.evaluatorEnabled) Evaluator(agent) else null
        val paths = plan.tasks.flatMap { t -> t.files.map { it.path to (it.action == "delete") } }
        suspend fun score(tag: String, o: Map<String, String?>, s: Map<String, String?>): Double? {
            val (changes, _) = editor.changesFor(paths, o, s)
            if (changes.isEmpty()) return 0.0
            val tmp = "${plan.branch}-coder-$tag-${System.currentTimeMillis() % 100_000}"
            return try {
                gh.commitFiles(plan.repo, tmp, "coder: aday $tag", changes, source)
                val ev = evaluator?.let { runCatching { it.evaluate(history, ui, plan.copy(branch = tmp)) }.getOrNull() }
                if (ev != null && ev.criteria.isNotEmpty()) ev.criteria.count { it.pass } - 0.5 * ev.consoleErrors.size
                else {
                    val ci = agent.tools.execute(com.suarez.coder.llm.ToolCall("cand_ci", "ci_wait",
                        org.json.JSONObject().put("repo", plan.repo).put("ref", tmp).put("timeout_minutes", 20)), readOnly = false, allowOps = true)
                    when {
                        com.suarez.coder.evolution.ExamRunner.ciMissing(ci) -> null
                        com.suarez.coder.evolution.ExamRunner.ciPassed(ci) -> 1.0
                        else -> 0.0
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            } finally {
                runCatching { gh.deleteBranch(plan.repo, tmp) }
            }
        }
        ui.status("İki aday sınanıyor")
        return score("a", a.first, a.second) to score("b", b.first, b.second)
    }

    /** Runs every ready subtask in waves; returns the plan RUNNING when the queue is empty, otherwise PAUSED. */
    private suspend fun runWaves(
        history: MutableList<ChatMessage>, ui: AgentUi, start: OrchestratorPlan, maxParallel: Int,
        originals: MutableMap<String, String?>, state: MutableMap<String, String?>,
        recovery: AutoRecoveryPolicy = AutoRecoveryPolicy(),
    ): OrchestratorPlan {
        var plan = start
        val serial = SerialUi(ui)
        while (true) {
            val wave = Scheduler.nextWave(plan, maxParallel)
            if (wave.isEmpty()) {
                val stuck = plan.tasks.filter { it.status == TaskStatus.PENDING }
                if (stuck.isEmpty()) return plan
                return save(plan.copy(state = PlanState.PAUSED, staged = HashMap(state),
                    note = "Bağımlılığı bitmeyen görevler: ${stuck.joinToString { it.id }}"), ui)
            }
            stopReason(history)?.let { return save(plan.copy(state = PlanState.PAUSED, note = it, staged = HashMap(state)), ui) }
            for (t in wave) plan = plan.withTask(t.copy(status = TaskStatus.RUNNING, error = null))
            plan = save(plan, ui)
            val ringPlan = agent.wheelController.planConcentricExecution(
                subtaskFileGroups = wave.map { it.ownedFiles },
                requestedMaxParallel = maxParallel.coerceIn(1, 3),
            )
            val useOuterParallel = ringPlan.useParallelOuterRing && wave.size >= 2
            val waveSnap = if (useOuterParallel) {
                runCatching {
                    agent.wheelBus.broadcastContextSnapshot(
                        staticAgentPrefix = agent.staticWheelPromptPrefix(),
                        mmu = agent.memoryMmu,
                        query = plan.request,
                    )
                }.getOrNull()
            } else null
            agent.notifyWheelTelemetry()
            history += ChatMessage.Notice("👷 " + (if (wave.size > 1) "${wave.size} işçi paralel (${ringPlan.ring.shortLabel}): " else "İşçi (${ringPlan.effectiveGear.shortLabel}): ") +
                wave.mapIndexed { i, t -> "#${i + 1} ${t.id} ${t.title}" }.joinToString(" · "))
            ui.update()
            val handoffs = plan.tasks.filter { it.status == TaskStatus.DONE }.mapNotNull { it.handoff }
            val snapshot = plan
            val results = try {
                agent.budgetDeferred = true
                if (!useOuterParallel && wave.size == 1) {
                    val t = wave[0]
                    val local = ArrayList<ChatMessage>()
                    val out = StringBuilder()
                    val extra = handoffs + listOfNotNull(t.error?.let { "Önceki deneme: ${extractActionableCiError(it, 2_500)}" })
                    val workerT0 = System.currentTimeMillis()
                    val o = try {
                        agent.memoryMmu.ledger.withFileLocks("worker-${t.id}", t.ownedFiles) {
                            withContext(WheelWorkDispatchContext(sharedSnapshot = null, isParallelOuterWorker = false)) {
                                work(local, serial, snapshot, t, extra, originals, state, out)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ArchitectEditor.Outcome(false, e.message ?: e.javaClass.simpleName)
                    }
                    listOf(WorkerResult(0, t, o, local, out.toString(), (System.currentTimeMillis() - workerT0).coerceAtLeast(1L)))
                } else {
                    coroutineScope {
                        wave.mapIndexed { slot, t ->
                            async {
                                // Isolated: a fresh history per worker, so nothing of the main chat is sent.
                                val local = ArrayList<ChatMessage>()
                                val out = StringBuilder()
                                val extra = handoffs + listOfNotNull(t.error?.let { "Önceki deneme: ${extractActionableCiError(it, 2_500)}" })
                                val workerT0 = System.currentTimeMillis()
                                val workerSnap = if (waveSnap != null) {
                                    agent.wheelBus.consumeBroadcastSnapshot("worker-${t.id}") ?: waveSnap
                                } else null
                                val o = try {
                                    agent.memoryMmu.ledger.withFileLocks("worker-${t.id}", t.ownedFiles) {
                                        withContext(WheelWorkDispatchContext(sharedSnapshot = workerSnap, isParallelOuterWorker = useOuterParallel)) {
                                            work(local, serial, snapshot, t, extra, originals, state, out)
                                        }
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    ArchitectEditor.Outcome(false, e.message ?: e.javaClass.simpleName)
                                }
                                WorkerResult(slot, t, o, local, out.toString(), (System.currentTimeMillis() - workerT0).coerceAtLeast(1L))
                            }
                        }.awaitAll()
                    }
                }
            } finally {
                agent.budgetDeferred = false
            }
            for (r in results) {
                history.addAll(r.local)
                val cost = r.local.filterIsInstance<ChatMessage.UsageRecord>().sumOf { agent.costOf(it) }
                val (_, summary) = editor.changesFor(r.task.files.map { it.path to (it.action == "delete") }, originals, state)
                val done = if (r.outcome.ok) r.task.copy(status = TaskStatus.DONE, handoff = OrchestratorTools.handoffFor(r.task, summary))
                    else r.task.copy(status = TaskStatus.FAILED, error = extractActionableCiError(r.outcome.text, 2_500))
                if (r.outcome.ok && !r.task.error.isNullOrBlank()) {
                    recovery.onResolved("${r.task.id}: ${r.task.error!!.take(120)}", "Aktif ajan, hata geri beslemesiyle kök nedeni düzeltti", "Alt görev tamamlandı; ek işlem gerekmiyor.")
                }
                plan = plan.withTask(done.copy(costUsd = r.task.costUsd + cost, durationMs = r.task.durationMs + r.durationMs)).addCost("İşçi #${r.slot + 1}", cost)
            }
            plan = save(plan.copy(staged = HashMap(state)), ui)
            val failed = plan.tasks.filter { it.status == TaskStatus.FAILED }
            if (failed.isNotEmpty()) {
                // Otonom kurtarma: engelde durmak yerine hatayı aktif ajana geri besle (işçi 2 tur, sonra Mimar).
                val decision = recovery.onBlocked(failed.joinToString("\n") { "${it.id}: ${it.error.orEmpty()}" })
                when (decision.action) {
                    AutoRecoveryPolicy.Action.FEED_WORKER -> {
                        history += ChatMessage.Notice("🔁 Otomatik kurtarma turu ${decision.round}", decision.feedback)
                        plan = save(plan.copy(tasks = plan.tasks.map { t ->
                            if (t.status == TaskStatus.FAILED) t.copy(status = TaskStatus.PENDING,
                                error = (t.error.orEmpty() + "\n" + decision.feedback).take(1_500)) else t
                        }, staged = HashMap(state)), ui)
                        continue
                    }
                    AutoRecoveryPolicy.Action.ESCALATE_ARCHITECT -> {
                        history += ChatMessage.Notice("🏛 İşçi çözemedi; Mimar'a devredildi", decision.feedback)
                        val advice = HashMap<String, String>()
                        for (t in failed) advice[t.id] = consultLockedArchitect(history, ui, plan, t, t.error.orEmpty())
                        plan = save(plan.copy(tasks = plan.tasks.map { t ->
                            if (t.status == TaskStatus.FAILED) t.copy(status = TaskStatus.PENDING,
                                error = (t.error.orEmpty() + "\nMimar talimatı: " + (advice[t.id]?.ifBlank { null } ?: "kök nedeni kendin bul")).take(1_500)) else t
                        }, staged = HashMap(state)), ui)
                        continue
                    }
                    AutoRecoveryPolicy.Action.STOP_WITH_REPORT -> {
                        history += ChatMessage.Notice("🧾 Otomatik kurtarma raporu", recovery.report(), isError = true)
                        return save(plan.copy(state = PlanState.PAUSED,
                            note = "Başarısız: ${failed.joinToString { it.id }}. Devam Et bunları hatalarıyla yeniden dener; diğer değişiklikler bekliyor."), ui)
                    }
                }
            }
        }
    }
}
