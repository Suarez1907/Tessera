package com.suarez.coder.orchestrator

import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.ArchitectEditor
import com.suarez.coder.agent.PlanFile
import com.suarez.coder.diff.DiffLines
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.llm.ToolSpec
import com.suarez.coder.tools.Args
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/** What the orchestrators need from the app: saving the plan card and the user's pause button. */
interface OrchestratorHooks {
    fun save(plan: OrchestratorPlan)
    fun pauseRequested(): Boolean
    fun clearPause()
    fun notificationContext(): android.content.Context? = null
    fun notifyOutcome(
        outcome: com.suarez.coder.notifications.TaskNotificationOutcome,
        subtitle: String,
        detail: String,
    ) {}
}

/** Parallel workers must not show two confirm dialogs at once: they queue here. */
class SerialUi(private val ui: AgentUi) : AgentUi {
    private val lock = Mutex()
    override fun update() = ui.update()
    override fun status(text: String?) = ui.status(text)
    override fun streamText(text: String?) = ui.streamText(text)
    override fun step(stepNumber: Int, toolName: String?) = ui.step(stepNumber, toolName)
    override fun meaningfulProgress(atMs: Long) = ui.meaningfulProgress(atMs)
    override suspend fun confirm(title: String, body: String, okText: String, cancelText: String): Boolean =
        lock.withLock { ui.confirm(title, body, okText, cancelText) }
    override suspend fun confirmKind(kind: com.suarez.coder.agent.ConfirmKind, title: String, body: String, okText: String, cancelText: String): Boolean =
        lock.withLock { ui.confirmKind(kind, title, body, okText, cancelText) }
}

data class ReviewIssue(val taskId: String?, val path: String, val problem: String)
data class Review(val approved: Boolean, val issues: List<ReviewIssue>, val summary: String, val readable: Boolean = true)

enum class ReviewAction { COMMIT, FIX, ASK_USER }

object OrchestratorTools {
    private fun s(d: String) = JSONObject().put("type", "string").put("description", d)
    private fun arr(items: JSONObject, d: String) = JSONObject().put("type", "array").put("items", items).put("description", d)

    val submitTaskPlan = ToolSpec(
        "submit_task_plan",
        "Görevi alt görevlere bölünmüş planı gönderir. Her alt görev kendi dosyalarına sahiptir (files); aynı dosyayı " +
            "iki görev paylaşmamalı, paylaşırsa bunlar sırayla çalışır. Bağımlılıkları depends_on ile belirt.",
        JSONObject().put("type", "object").put("properties", JSONObject()
            .put("repo", s("sahip/isim"))
            .put("branch", s("Değişikliklerin gideceği dal, ör. feat/skor-tablosu"))
            .put("base_branch", s("Yeni dal için taban (boş = varsayılan dal)"))
            .put("commit_message", s("Kısa commit mesajı"))
            .put("tasks", arr(JSONObject().put("type", "object").put("properties", JSONObject()
                .put("id", s("t1, t2 …"))
                .put("title", s("Kısa başlık"))
                .put("description", s("Ne yapılacak ve neden; Uygulayıcı yalnızca bunu ve dosyaları görür"))
                .put("files", arr(JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("path", s("Dosya yolu")).put("action", s("modify | create | delete"))
                    .put("instructions", s("Bu dosyada yapılacak değişiklik, adım adım"))), "Bu görevin sahip olduğu dosyalar"))
                .put("acceptance_criteria", arr(s("Ölçüt"), "Bitti sayılması için"))
                .put("depends_on", arr(s("id"), "Önce bitmesi gereken görevler"))
                .put("requires_ci", JSONObject().put("type", "boolean").put("description", "Commit sonrası CI beklensin mi"))),
                "2-6 alt görev"))).put("required", JSONArray(listOf("repo", "branch", "tasks"))),
    )

    val submitReview = ToolSpec(
        "submit_review",
        "İnceleme sonucunu gönderir. Ölçütler karşılanıyorsa approved=true ve issues boş.",
        JSONObject().put("type", "object").put("properties", JSONObject()
            .put("approved", JSONObject().put("type", "boolean"))
            .put("summary", s("Bir iki cümle"))
            .put("issues", arr(JSONObject().put("type", "object").put("properties", JSONObject()
                .put("task_id", s("İlgili alt görev id")).put("path", s("Düzeltilecek dosya")).put("problem", s("Sorun ve beklenen düzeltme"))),
                "Yalnızca gerçek hatalar ve eksik ölçütler"))).put("required", JSONArray(listOf("approved"))),
    )

    fun parseReview(call: ToolCall?, fallbackText: String): Review {
        if (call == null) return Review(false, emptyList(), fallbackText.take(800), readable = false)
        val a = call.args
        val issues = (Args.elements(a, "issues") ?: emptyList()).mapNotNull { e ->
            val o = e as? JSONObject ?: (e as? String)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return@mapNotNull null
            val path = o.optString("path").ifBlank { o.optString("file") }.trim().removePrefix("./").removePrefix("/")
            val problem = o.optString("problem").ifBlank { o.optString("description") }.trim()
            if (!Args.looksLikePath(path) || problem.isBlank()) null
            else ReviewIssue(o.optString("task_id").trim().ifBlank { null }, path, problem)
        }
        val approved = a.optBoolean("approved", issues.isEmpty()) && issues.isEmpty()
        return Review(approved, issues, a.optString("summary").trim())
    }

    /** What follows a review: commit, another fix round, or (cap reached / unclear answer) ask the user. */
    fun afterReview(r: Review, round: Int, maxRounds: Int): ReviewAction = when {
        r.approved -> ReviewAction.COMMIT
        r.readable && r.issues.isNotEmpty() && round < maxRounds -> ReviewAction.FIX
        else -> ReviewAction.ASK_USER
    }

    /** Review findings become fix tickets: one per file, so their owners stay disjoint. */
    fun ticketsFor(review: Review, round: Int, plan: OrchestratorPlan, surgicalCapsule: String? = null): List<SubTask> =
        review.issues.groupBy { it.path }.entries.mapIndexed { i, (path, list) ->
            val owner = list.firstNotNullOfOrNull { it.taskId }?.let { plan.task(it) }
            val capsuleNote = surgicalCapsule?.trim()?.takeIf { it.isNotBlank() }?.let { "\n\n$it" }.orEmpty()
            SubTask(
                id = "r$round-${i + 1}",
                title = "Düzeltme: ${path.substringAfterLast('/')}",
                description = ("İnceleyici şu sorunları buldu; yalnızca bunları düzelt:\n" + list.joinToString("\n") { "- ${it.problem}" } + capsuleNote)
                    .take(com.suarez.coder.wheel.SemanticWheelBus.MAX_RING_PACKET_CHARS),
                files = listOf(TaskFile(path, "modify", list.joinToString("\n") { it.problem })),
                acceptance = owner?.acceptance.orEmpty(),
                requiresCi = owner?.requiresCi ?: false,
                fix = true,
            )
        }

    /** Compact unified-style diff of the staged changes, for the reviewer. */
    fun renderDiff(originals: Map<String, String?>, state: Map<String, String?>, deleted: Set<String>, maxChars: Int = 40_000): String {
        val sb = StringBuilder()
        for (path in (state.keys + deleted).distinct().sorted()) {
            if (sb.length >= maxChars) { sb.append("\n…(diff kısaltıldı)\n"); break }
            if (path in deleted) { sb.append("--- ").append(path).append(" (silindi)\n"); continue }
            val before = originals[path] ?: ""
            val after = state[path] ?: continue
            if (before == after) continue
            sb.append("=== ").append(path).append(if (originals[path] == null) " (yeni)" else "").append('\n')
            val a = before.split("\n"); val b = after.split("\n")
            var pre = 0
            while (pre < a.size && pre < b.size && a[pre] == b[pre]) pre++
            var suf = 0
            while (suf < a.size - pre && suf < b.size - pre && a[a.size - 1 - suf] == b[b.size - 1 - suf]) suf++
            val lines = DiffLines.block(a.subList(pre, a.size - suf).joinToString("\n"), b.subList(pre, b.size - suf).joinToString("\n"))
            val ctx = 2
            val keep = BooleanArray(lines.size)
            lines.forEachIndexed { i, l -> if (l.kind != ' ') for (k in (i - ctx).coerceAtLeast(0)..(i + ctx).coerceAtMost(lines.size - 1)) keep[k] = true }
            if (pre > 0) sb.append("@@ satır ${pre + 1}\n")
            var gap = false
            val fileStart = sb.length
            lines.forEachIndexed { i, l ->
                if (!keep[i]) { if (!gap) { sb.append("…\n"); gap = true }; return@forEachIndexed }
                gap = false
                sb.append(l.kind).append(' ').append(l.text).append('\n')
                if (sb.length - fileStart > 8_000) { sb.append("…(dosya diff'i kısaltıldı)\n"); return@forEachIndexed }
            }
        }
        return sb.toString().take(maxChars + 200)
    }

    /** A failed normal plan as a one-subtask paused card; "Tekrar Dene" re-runs only the executor. */
    fun repairPlan(repo: String, branch: String, base: String?, message: String, planText: String,
                   files: List<com.suarez.coder.agent.PlanFile>, error: String): OrchestratorPlan =
        OrchestratorPlan(
            mode = OrchestratorMode.LIGHT_SEQUENTIAL, request = planText.take(2_000), repo = repo, branch = branch, base = base,
            commitMessage = message,
            tasks = listOf(SubTask("fix", "Planı uygula", planText, files.map { TaskFile(it.path, it.action, it.instructions) },
                status = TaskStatus.FAILED, error = error.take(1_500))),
            state = PlanState.PAUSED, repair = true,
            note = "Uygulayıcı denemelerini bitirdi. Mimar otomatik çağrılmadı.",
        )

    fun handoffFor(task: SubTask, summary: String): String =
        ("${task.title}: " + summary.lines().filter { it.isNotBlank() }.joinToString("; ").ifBlank { "değişiklik yok" }).take(600)
}

/** Shared pieces of both orchestrators. */
abstract class OrchestratorBase(protected val agent: Agent, protected val hooks: OrchestratorHooks) {
    protected val editor = ArchitectEditor(agent)
    protected val settings get() = agent.settings
    private var ciWatchdogRepairCyclesUsed = 0
    private val npuImpactAtStart = agent.npuImpactRunStartSnapshot ?: agent.npuImpact.liveSnapshot()
    protected var lastHybridCiGreen: Boolean? = null
        private set
    protected var lastHybridSecurityGatePassed: Boolean? = null
        private set

    /** Son Kör Denetçi arıza çözümlemesi (`LOCAL_DEFECT` vs `ARCHITECTURAL_DEFECT` Hata Kirişi). */
    var lastFailureResolution: com.suarez.coder.wheel.SemanticWheelBus.VerifierFailureResolution? = null
        protected set

    /** Coroutine-local Wheel v2 dispatch metadata so subclasses overriding [work] are always invoked directly. */
    class WheelWorkDispatchContext(
        val sharedSnapshot: com.suarez.coder.wheel.SemanticWheelBus.WheelContextSnapshot? = null,
        val isParallelOuterWorker: Boolean = false,
        val workerWatchdog: com.suarez.coder.agent.ExecutionWatchdog? = null,
    ) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<WheelWorkDispatchContext>
    }

    protected fun costSince(list: List<ChatMessage>, from: Int) =
        list.drop(from).filterIsInstance<ChatMessage.UsageRecord>().sumOf { agent.costOf(it) }

    /** Last saved plan, so an interrupted run can still be stored as paused. */
    var current: OrchestratorPlan? = null
        private set

    protected fun save(p: OrchestratorPlan, ui: AgentUi): OrchestratorPlan { current = p; hooks.save(p); ui.update(); return p }

    /** Stops at a step boundary: the pause button or the budget (no dialog in the middle of a subtask). */
    protected fun stopReason(history: List<ChatMessage>): String? = when {
        hooks.pauseRequested() -> "Kullanıcı duraklattı."
        agent.budgetExceeded(history) && !agent.isZeroMarginalCostEndpoint(agent.editorRef()) ->
            "Bütçe eşiği aşıldı (${agent.money(agent.sessionCost(history))}). Devam Et eşiği bir kez daha genişletir."
        else -> null
    }

    protected fun planFiles(t: SubTask) = t.files.map { PlanFile(it.path, it.action, it.instructions.ifBlank { t.description }) }

    protected fun notesFor(t: SubTask, handoffs: List<String>) = buildString {
        if (t.description.isNotBlank()) append(t.description).append('\n')
        if (t.acceptance.isNotEmpty()) append("Kabul ölçütleri:\n").append(t.acceptance.joinToString("\n") { "- $it" }).append('\n')
        if (handoffs.isNotEmpty()) append("Önceki alt görevler (özet):\n").append(handoffs.joinToString("\n") { "- $it" })
    }.trim()

    /** Runs the editor ladder for one subtask on an isolated history; nothing from the chat is sent. */
    protected open suspend fun work(
        local: MutableList<ChatMessage>, ui: AgentUi, plan: OrchestratorPlan, t: SubTask, handoffs: List<String>,
        originals: MutableMap<String, String?>, state: MutableMap<String, String?>, outputs: StringBuilder,
    ): ArchitectEditor.Outcome {
        val dispatch = kotlin.coroutines.coroutineContext[WheelWorkDispatchContext]
        val isParallelOuterWorker = dispatch?.isParallelOuterWorker == true
        val sharedSnapshot = dispatch?.sharedSnapshot
        val fromNode = if (plan.mode == OrchestratorMode.CONTRACT_DAG) com.suarez.coder.wheel.WheelNode.DAG else com.suarez.coder.wheel.WheelNode.PLANNER
        val ringIn = agent.wheelBus.sendRingHandoff(
            com.suarez.coder.wheel.SemanticWheelBus.WheelHandoffPacket(
                fromNode = fromNode,
                toNode = com.suarez.coder.wheel.WheelNode.WORKER,
                taskSummary = "${t.title}: ${t.description}",
                changedFiles = t.ownedFiles,
                acceptanceCriteria = t.acceptance,
                gear = agent.wheelController.currentGear,
            ),
        )
        agent.notifyWheelTelemetry()
        val snap = sharedSnapshot ?: if (isParallelOuterWorker) {
            agent.wheelBus.consumeBroadcastSnapshot("worker-${t.id}")
        } else null
        val outerWorkerRef = if (isParallelOuterWorker) agent.resolveOuterRingWorkerRef() else null
        val files = planFiles(t)
        val noteWithRing = listOf(notesFor(t, handoffs), ringIn.renderCompact(1_800))
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
        val text = editor.planTextFor("${plan.commitMessage} — ${t.title}", noteWithRing, files)
        val dagPrefix = agent.dagSharedPrefixSnapshot?.takeIf { it.isNotBlank() }
        val outcome = editor.editFiles(
            history = local,
            ui = ui,
            planText = text,
            files = files,
            repo = plan.repo,
            branch = plan.branch,
            base = plan.base,
            originals = originals,
            state = state,
            outputs = outputs,
            sharedPrefixSnapshot = dagPrefix ?: snap?.renderedSharedPrefix,
            workerRefOverride = outerWorkerRef,
            isOuterParallelWorker = isParallelOuterWorker,
        )
        if (outcome.ok) {
            agent.memoryMmu.ledger.recordModifiedFiles(t.ownedFiles)
            runCatching {
                agent.wheelBus.publishToHub(
                    node = com.suarez.coder.wheel.WheelNode.WORKER,
                    kind = com.suarez.coder.wheel.SemanticWheelBus.HubArtifactKind.PATCH,
                    title = "Alt görev ${t.id}: ${t.title}",
                    content = outcome.text.ifBlank { "Düzenleme tamamlandı" },
                    files = t.ownedFiles,
                )
            }
            agent.wheelBus.sendRingHandoff(
                com.suarez.coder.wheel.SemanticWheelBus.WheelHandoffPacket(
                    fromNode = com.suarez.coder.wheel.WheelNode.WORKER,
                    toNode = com.suarez.coder.wheel.WheelNode.VERIFIER,
                    taskSummary = "${t.title} tamamlandı",
                    changedFiles = t.ownedFiles,
                    buildTestEvidence = outcome.text,
                    acceptanceCriteria = t.acceptance,
                    gear = agent.wheelController.currentGear,
                ),
            )
            agent.notifyWheelTelemetry()
        }
        return outcome
    }

    /** Consults the locked architect model (never changing architectModel) for a concise fix when a subtask fails twice. */
    protected open suspend fun consultLockedArchitect(
        history: MutableList<ChatMessage>,
        ui: AgentUi,
        plan: OrchestratorPlan,
        t: SubTask,
        errorLog: String,
    ): String {
        val archRef = agent.architectRef()
        val prompt = buildString {
            append("Alt görev ").append(t.id).append(" (").append(t.title).append(") iki kez başarısız oldu.\n")
            if (t.description.isNotBlank()) append("Görev: ").append(t.description.take(1_000)).append('\n')
            append("Dosyalar: ").append(t.ownedFiles.joinToString()).append('\n')
            append("Hata çıktısı:\n").append(errorLog.take(3_000)).append("\n\n")
            append("Uygulayıcıya bu hatayı kesin olarak çözecek kısa ve doğrudan düzeltme talimatı ver.")
        }
        return runCatching {
            val reply = agent.callModel(
                history = history,
                messages = listOf(ChatMessage.User(prompt)),
                ref = archRef,
                role = "architect_retry",
                system = "You are the locked architect advising the editor on a failed subtask. Give short, exact, actionable fix steps.",
                toolSpecs = emptyList(),
                ui = ui,
                useCache = false,
                maxOut = settings.maxOutArchitect,
                thinking = "low",
            )
            reply.text.trim()
        }.getOrDefault("")
    }

    /**
     * The branch a plan's work merges into: the plan's own base when set, else the repository's real GitHub
     * default branch (repos whose default is `master`, `develop` or `trunk`), `main` only when both are unknown.
     */
    protected suspend fun baseBranchFor(plan: OrchestratorPlan): String {
        com.suarez.coder.ui.VpsBaseBranchResolver.sanitize(plan.baseBranch)?.let { return it }
        val remote =
            try {
                agent.tools.github.defaultBranch(plan.repo)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        return com.suarez.coder.ui.VpsBaseBranchResolver.resolve("", "", remote)
    }

    /**
     * Opens a draft pull request for [plan.branch] when none is already open.
     * Skips `main` and [OrchestratorPlan.baseBranch]. `allowAutoMerge` stays false: the merge API is never called.
     * Returns the PR URL, or null when a PR must not be opened or the API call failed.
     */
    protected suspend fun ensureDraftPrOpened(plan: OrchestratorPlan, summary: String): String? {
        val head = plan.branch.trim()
        val requestedBase = plan.baseBranch?.trim().orEmpty()
        if (head.isBlank() || head.equals("main", true) || head.equals("master", true) ||
            (requestedBase.isNotBlank() && head.equals(requestedBase, true))) return null
        if (ALLOW_AUTO_MERGE) return null
        return try {
            val base = baseBranchFor(plan)
            if (head.equals(base, true)) return null
            val existing = agent.tools.github.openPullRequests(plan.repo).firstOrNull {
                it.head == head && it.baseBranch.equals(base, ignoreCase = true)
            }
            if (existing != null) {
                if (!existing.draft) return null
                if (existing.url.isNotBlank()) return existing.url
            }
            val title = plan.commitMessage.ifBlank { head }.take(120)
            val body = summary.trim().ifBlank { plan.request }.take(8_000)
            val created = agent.tools.github.createPullRequest(
                repo = plan.repo,
                title = title,
                head = head,
                base = base,
                body = body,
                draft = true,
            )
            Regex("""https://github\.com/\S+""").find(created)?.value?.trimEnd('.', ')', ',') ?: created
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Up to [MAX_CI_REPAIR_ROUNDS] surgical commits on the same feature branch.
     * Returns (stillFailed, latestReport). A green CI short-circuits with stillFailed = false.
     */
    protected suspend fun runCiRepairRounds(
        history: MutableList<ChatMessage>,
        ui: AgentUi,
        plan: OrchestratorPlan,
        report: String,
        files: List<PlanFile>,
        sharedPrefixSnapshot: String? = agent.dagSharedPrefixSnapshot,
        maxRounds: Int = MAX_CI_REPAIR_ROUNDS,
    ): Pair<Boolean, String> {
        var failed = true
        var latest = report
        if (files.isEmpty()) return true to latest
        val watchdog = actionsCiWatchdogEnabled(plan)
        val zeroVps = zeroVpsCiWatchdogEnabled(plan)
        val requestedLimit = if (zeroVps) zeroVpsRepairCycleLimit(maxRounds) else maxRounds.coerceAtLeast(0)
        val cycleCap = if (zeroVps) MAX_ZERO_VPS_CI_REPAIR_CYCLES else MAX_HYBRID_CI_REPAIR_CYCLES
        val roundLimit = if (watchdog) minOf(requestedLimit, (cycleCap - ciWatchdogRepairCyclesUsed).coerceAtLeast(0)) else requestedLimit
        for (round in 1..roundLimit) {
            if (watchdog && isHybridWatchdogTerminal(latest)) break
            if (watchdog) ciWatchdogRepairCyclesUsed++
            val actionable = extractActionableCiError(latest)
            val fixSignature = com.suarez.coder.ci.AutoHealer.signature(actionable).ifBlank { actionable.take(300) }
            val fixHint = agent.fixMemory?.let { it.hint(it.lookup(plan.repo, fixSignature)) }.orEmpty()
            val repairContext = listOf(actionable, fixHint).filter { it.isNotBlank() }.joinToString("\n\n")
            history += ChatMessage.Notice("🔧 CI cerrahi onarım $round/$roundLimit", repairContext, isError = true)
            ui.update()
            val known = files.map { it.path }
            val failing = ArchitectEditor.failingFilesFromReport(repairContext.ifBlank { latest }, known)
            val targets = files.filter { failing.isEmpty() || it.path in failing.keys }.ifEmpty { files }
            val originals = HashMap<String, String?>()
            val state = HashMap<String, String?>()
            for (f in targets) {
                if (f.action == "delete") continue
                val text = runCatching { agent.tools.readForEdit(plan.repo, plan.branch, plan.base, f.path) }.getOrNull()
                originals[f.path] = text
                state[f.path] = text
            }
            val surgical = if (failing.isNotEmpty()) ArchitectEditor.surgicalRepairPrompt(repairContext, failing, state) else null
            val planText = editor.planTextFor(
                "${plan.commitMessage} — CI onarım $round",
                "CI hatalarını düzelt; aşağıdaki kök neden satırlarını aynen değerlendir:\n$repairContext",
                targets,
            )
            val local = ArrayList<ChatMessage>()
            val outcome = try {
                editor.editFiles(
                    history = local,
                    ui = ui,
                    planText = planText,
                    files = targets,
                    repo = plan.repo,
                    branch = plan.branch,
                    base = plan.base,
                    originals = originals,
                    state = state,
                    outputs = StringBuilder(),
                    sharedPrefixSnapshot = sharedPrefixSnapshot?.takeIf { it.isNotBlank() },
                    surgicalPrompt = surgical,
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                history.addAll(local)
                history += ChatMessage.Notice("CI onarım turu $round uygulanamadı", e.message?.let { extractActionableCiError(it, 2_500) }, isError = true)
                break
            }
            history.addAll(local)
            if (!outcome.ok) {
                history += ChatMessage.Notice(
                    "CI onarım turu $round değişiklik üretemedi",
                    extractActionableCiError(outcome.text, 2_500),
                    isError = true,
                )
                break
            }
            val (changes, changeSummary) = editor.changesFor(targets.map { it.path to (it.action == "delete") }, originals, state)
            if (changes.isEmpty()) {
                history += ChatMessage.Notice("CI onarım turu $round dosya değiştirmedi", isError = true)
                break
            }
            try {
                val staged = changes.map { Triple(it.path, originals[it.path], if (it.delete) null else it.content) }
                agent.tools.preCommit?.invoke(plan.repo, plan.branch, staged)
                agent.tools.beforeWrite?.invoke(plan.repo, plan.branch)
                val res = agent.tools.github.commitFiles(
                    plan.repo,
                    plan.branch,
                    "${plan.commitMessage} — CI onarım $round",
                    changes,
                    plan.base,
                )
                agent.tools.afterCommit?.invoke(plan.repo, res, changes.map { it.path }, changes.count { !it.delete && originals[it.path] == null })
                agent.tools.onCommittedDiffs?.invoke(plan.repo, plan.branch, staged)
                agent.tools.onRepoChanged()
                history += ChatMessage.Notice("CI onarım $round commit edildi", "$res\n$changeSummary")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                history += ChatMessage.Notice("CI onarım commit başarısız", e.message?.let { extractActionableCiError(it, 2_500) }, isError = true)
                break
            }
            agent.tools.antiLoop.resetConsecutiveToolCalls()
            val again = waitCi(plan)
            val unreadable = again.second.contains("CI okunamadı") || again.second.contains("Döngü kesicisi")
            if (unreadable) {
                failed = true
                latest = latest + "\n\n" + again.second
            } else {
                failed = again.first
                latest = again.second
            }
            history += ChatMessage.Notice(
                if (failed) "❌ CI onarım $round sonrası hâlâ başarısız" else "🟢 CI onarım $round sonrası yeşil",
                latest,
                isError = failed,
            )
            ui.update()
            if (!failed) {
                if (fixSignature.isNotBlank() && changeSummary.isNotBlank()) {
                    agent.fixMemory?.record(com.suarez.coder.agent.FixMemory.Fix(
                        repo = plan.repo,
                        signature = fixSignature,
                        fix = changeSummary.take(800),
                        at = System.currentTimeMillis(),
                    ))
                }
                return false to latest
            }
        }
        return failed to latest
    }

    /** Success summary plus the draft PR URL when one was opened or already existed. */
    protected suspend fun draftPrSummary(
        plan: OrchestratorPlan,
        summary: String,
        history: MutableList<ChatMessage>? = null,
        ui: AgentUi? = null,
    ): Pair<String, String?> {
        lastHybridCiGreen = null
        lastHybridSecurityGatePassed = null
        val hybrid = hybridCiWatchdogEnabled(plan)
        val ciWatchdog = actionsCiWatchdogEnabled(plan)
        var gateReport = ""
        if (hybrid) {
            val runHistory = history ?: ArrayList()
            val runUi = ui ?: SILENT_UI
            runUi.status("Hybrid VPS güvenlik kapısı çalışıyor")
            gateReport = try {
                agent.tools.execute(
                    ToolCall("hybrid_security_gate", "vps_security_gate", JSONObject()
                        .put("repo", plan.repo)
                        .put("branch", plan.branch)
                        .put("baseBranch", baseBranchFor(plan))),
                    readOnly = false,
                    allowOps = true,
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                "VPS security gate unavailable: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                runUi.status(null)
            }
            val gateJson = runCatching { JSONObject(gateReport) }.getOrNull()
            val findings = gateJson?.optJSONArray("findings")
            val expectedGateTools = setOf("gitleaks", "actionlint", "ktlint")
            val gateStatuses = findings?.let { array ->
                (0 until array.length()).mapNotNull { i ->
                    array.optJSONObject(i)?.let { it.optString("tool") to it.optString("status") }
                }.toMap()
            }.orEmpty()
            val structuredGate = gateJson != null && gateJson.has("ok") && gateJson.has("blocked") &&
                gateJson.optString("checklist").isNotBlank() && findings?.length() == expectedGateTools.size &&
                expectedGateTools.all { it in gateStatuses }
            val gateChecksPassed = structuredGate && expectedGateTools.all { tool ->
                gateStatuses[tool] in setOf("pass", "skipped")
            }
            val gateBlocked = !structuredGate || !gateChecksPassed ||
                (gateJson?.optBoolean("blocked") ?: true) || !(gateJson?.optBoolean("ok") ?: false)
            lastHybridSecurityGatePassed = !gateBlocked
            runHistory += ChatMessage.Notice(
                when {
                    !structuredGate -> "Hybrid pre-PR security gate UNAVAILABLE — Draft PR BLOCKED"
                    gateBlocked -> "Hybrid pre-PR security gate BLOCKED"
                    else -> "Hybrid pre-PR security gate completed"
                },
                gateReport,
                isError = gateBlocked,
            )
            runUi.update()
            if (gateBlocked) {
                val gateStatus = if (structuredGate) "BLOCKED" else "UNAVAILABLE — fail-closed"
                return "$summary\n\nPre-PR VPS security gate: $gateStatus — Taslak PR açılmadı.\n${gateReport.take(2_500)}" to null
            }
        }
        val url = try {
            ensureDraftPrOpened(plan, summary)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }?.takeIf { it.isNotBlank() }
        var text = if (url == null) summary else "$summary\n\nTaslak PR: $url"
        lastHybridCiGreen = null
        if (ciWatchdog && url == null) {
            lastHybridCiGreen = false
            val note = "Draft PR açılamadı; GitHub Actions CI watchdog başlatılmadı."
            (history ?: ArrayList()) += ChatMessage.Notice(note, isError = true)
            return "$text\n\n$note" to null
        }
        if (ciWatchdog) {
            val runHistory = history ?: ArrayList()
            val runUi = ui ?: SILENT_UI
            runUi.status(if (hybrid) "Hybrid GitHub Actions CI izleniyor" else "Sıfır VPS · GitHub Actions CI izleniyor")
            var (failed, report) = if (zeroVpsCiWatchdogEnabled(plan)) {
                waitZeroVpsActions(plan, runUi)
            } else {
                waitHybridActions(plan, runUi)
            }
            if (failed && !isHybridWatchdogTerminal(report)) {
                val (stillFailed, after) = runCiRepairRounds(
                    history = runHistory,
                    ui = runUi,
                    plan = plan,
                    report = report,
                    files = plan.tasks.flatMap(::planFiles).distinctBy { it.path },
                    maxRounds = if (zeroVpsCiWatchdogEnabled(plan)) MAX_ZERO_VPS_CI_REPAIR_CYCLES else MAX_HYBRID_CI_REPAIR_CYCLES,
                )
                failed = stillFailed
                report = after
            }
            lastHybridCiGreen = !failed
            val prNumber = url?.substringAfterLast("/pull/")?.toIntOrNull()
            val changedFiles = prNumber?.let { runCatching { agent.tools.github.pullRequestFiles(plan.repo, it) }.getOrNull() }
                .orEmpty().ifEmpty { plan.tasks.flatMap { it.ownedFiles }.distinct().sorted() }
            val npu = agent.npuImpact.liveSnapshot()
            val npuTokensSaved = (npu.liveInputTokensSaved - npuImpactAtStart.liveInputTokensSaved).coerceAtLeast(0L)
            val npuTurnsSaved = (npu.liveCloudSearchTurnsSaved - npuImpactAtStart.liveCloudSearchTurnsSaved).coerceAtLeast(0L)
            val npuLine = "NPU tasarrufu (tahmini, bu görev): ~${npuTokensSaved} token, ${npuTurnsSaved} bulut arama turu."
            text += buildString {
                if (hybrid) {
                    append("\nPre-PR VPS security gate: ")
                        .append(if (lastHybridSecurityGatePassed == true) "COMPLETED" else "UNAVAILABLE — skipped")
                    if (gateReport.isNotBlank()) append(" — ").append(gateReport.take(500))
                }
                append("\nCI: ").append(if (failed) "NOT GREEN" else "GREEN")
                if (report.isNotBlank()) append(" — ").append(report.lineSequence().firstOrNull().orEmpty().take(220))
                append("\nDosyalar: ").append(changedFiles.ifEmpty { listOf("değişiklik yok") }.joinToString(", "))
                append("\n").append(npuLine)
                if (failed) {
                    val details = extractActionableCiError(report, 1_200)
                    if (details.isNotBlank()) append("\nCI ayrıntısı: ").append(details)
                }
            }
            if (ciWatchdog && failed) {
                val headline = text.substringBefore('\n')
                val notComplete = "⏸ GitHub Actions CI kırmızı; çalışma tamamlanmış sayılmadı."
                text = if (headline.contains("tamamlandı", ignoreCase = true) || headline.contains("completed", ignoreCase = true)) {
                    text.replaceFirst(headline, notComplete)
                } else {
                    "$notComplete\n\n$text"
                }
            }
            val modeLabel = if (zeroVpsCiWatchdogEnabled(plan)) "Sıfır VPS" else "Hybrid"
            runHistory += ChatMessage.Notice("$modeLabel PR CI ${if (failed) "yeşil değil" else "GREEN"}", report, isError = failed)
            runUi.update()
        }
        return text to url
    }

    /** Waits for CI on the branch; returns (failed, report). */
    protected suspend fun waitCi(plan: OrchestratorPlan): Pair<Boolean, String> {
        if (actionsCiWatchdogEnabled(plan)) {
            return if (zeroVpsCiWatchdogEnabled(plan)) waitZeroVpsActions(plan, SILENT_UI) else waitHybridActions(plan, SILENT_UI)
        }
        val r = runCatching {
            agent.tools.execute(ToolCall("orch_ci", "ci_wait", JSONObject().put("repo", plan.repo).put("ref", plan.branch)),
                readOnly = false, allowOps = true)
        }.getOrElse { "CI okunamadı: ${it.message}" }
        val failed = r.contains("\nHatalar (") || r.contains("CI okunamadı") || r.contains("Döngü kesicisi")
        return failed to r
    }

    /** Hybrid post-PR Actions watchdog. GitHub run/check status is refreshed politely; errors include ci_errors annotations. */
    private suspend fun waitHybridActions(plan: OrchestratorPlan, ui: AgentUi): Pair<Boolean, String> {
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + HYBRID_CI_WATCHDOG_TIMEOUT_MS
        var lastSha = ""
        var lastReport = ""
        try {
            while (System.currentTimeMillis() < deadline) {
                val sha = agent.tools.github.headSha(plan.repo, plan.branch)
                lastSha = sha
                ui.status("GitHub Actions bekleniyor · ${plan.repo} · ${sha.take(7)}")
                ui.meaningfulProgress(System.currentTimeMillis())
                val checksResponse = com.suarez.coder.llm.Http.execute(
                    agent.tools.github.request("GET", "/repos/${plan.repo}/commits/$sha/check-runs?per_page=100"),
                )
                if (checksResponse.code in 200..299) {
                    val checkArray = JSONObject(checksResponse.body).optJSONArray("check_runs") ?: JSONArray()
                    if (checkArray.length() > 0) {
                        val checks = (0 until checkArray.length()).map { checkArray.getJSONObject(it) }
                        if (checks.all { it.optString("status") == "completed" }) {
                            val failedChecks = checks.filter {
                                it.optString("conclusion") !in setOf("success", "skipped", "neutral")
                            }
                            if (failedChecks.isEmpty()) {
                                return false to "CI GREEN · ${checks.joinToString { "${it.optString("name")}: ${it.optString("conclusion")}" }}"
                            }
                            val detailParts = ArrayList<String>()
                            for (check in failedChecks) {
                                val checkId = check.optLong("id")
                                val output = check.optJSONObject("output")
                                val summary = output?.optString("summary").orEmpty()
                                val annotations = if (checkId > 0) {
                                    try {
                                        val response = com.suarez.coder.llm.Http.execute(
                                            agent.tools.github.request("GET", "/repos/${plan.repo}/check-runs/$checkId/annotations?per_page=100"),
                                        )
                                        if (response.code !in 200..299) "Annotations unavailable (HTTP ${response.code})."
                                        else {
                                            val arr = JSONArray(response.body)
                                            (0 until arr.length()).joinToString("\n") { i ->
                                                val a = arr.getJSONObject(i)
                                                val where = listOf(a.optString("path"), a.optString("start_line").takeIf { it != "0" })
                                                    .filterNotNull().filter { it.isNotBlank() }.joinToString(":")
                                                "${a.optString("annotation_level")} ${where}: ${a.optString("message")}"
                                            }
                                        }
                                    } catch (e: kotlinx.coroutines.CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        "Annotations unreadable: ${e.message}"
                                    }
                                } else ""
                                detailParts += listOf(check.optString("name"), "conclusion=${check.optString("conclusion")}", summary, annotations)
                                    .filter { it.isNotBlank() }.joinToString("\n").take(5_000)
                            }
                            val details = detailParts.joinToString("\n\n")
                            return true to "Hybrid CI failed for ${sha.take(7)}:\n$details"
                        }
                        lastReport = checks.joinToString { "${it.optString("name")}: ${it.optString("status")}" }
                        ui.update()
                        delay(HYBRID_CI_POLL_INTERVAL_MS)
                        continue
                    }
                } else if (checksResponse.code !in setOf(404, 410)) {
                    return true to "CI okunamadı: GitHub check-runs HTTP ${checksResponse.code}: ${checksResponse.body.take(300)}"
                }

                // Some enterprise/proxy configurations hide the Checks API; Actions is the compatible fallback.
                val runs = agent.tools.github.runsForSha(plan.repo, sha)
                if (runs.isNotEmpty() && runs.all { it.status == "completed" }) {
                    val failedRuns = runs.filter { it.conclusion !in setOf("success", "skipped", "cancelled") }
                    if (failedRuns.isEmpty() && runs.any { it.conclusion != "cancelled" }) {
                        return false to "CI GREEN · ${runs.joinToString { "${it.name}: ${it.conclusion}" }}"
                    }
                    if (failedRuns.isNotEmpty()) {
                        val detailParts = ArrayList<String>()
                        for (run in failedRuns) {
                            val errors = try {
                                agent.tools.execute(
                                    ToolCall("hybrid_ci_errors_${run.id}", "ci_errors", JSONObject()
                                        .put("repo", plan.repo).put("run_id", run.id)),
                                    readOnly = true,
                                    allowOps = true,
                                )
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                "CI annotations/logs unreadable: ${e.message}"
                            }
                            detailParts += "${run.name} (${run.conclusion}, ${run.url})\n${errors.take(5_000)}"
                        }
                        val details = detailParts.joinToString("\n\n")
                        return true to "Hybrid CI failed for ${sha.take(7)}:\n$details"
                    }
                }
                lastReport = if (runs.isEmpty()) "No Actions/check run is visible yet for ${sha.take(7)}."
                    else runs.joinToString { "${it.name}: ${it.status}${it.conclusion?.let { c -> " ($c)" }.orEmpty()}" }
                ui.update()
                delay(HYBRID_CI_POLL_INTERVAL_MS)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return true to "CI okunamadı: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            ui.status(null)
        }
        return true to "Hybrid CI timeout after 10 minutes for ${lastSha.take(7)}. $lastReport"
    }

    /** Zero-VPS workflow_dispatch + repository-CI fallback. The Draft PR must exist before this starts. */
    private suspend fun waitZeroVpsActions(plan: OrchestratorPlan, ui: AgentUi): Pair<Boolean, String> {
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + ZERO_VPS_CI_WATCHDOG_TIMEOUT_MS
        var lastReport = ""
        var syncNote = ""
        var dispatchNote = ""
        var pullNumber: Int? = null
        try {
            val prBase = baseBranchFor(plan)
            val pr = runCatching {
                agent.tools.github.openPullRequests(plan.repo).firstOrNull {
                    it.head == plan.branch && it.baseBranch.equals(prBase, ignoreCase = true) && it.draft
                }
            }.getOrNull()
            pullNumber = pr?.number
            var lastSha = agent.tools.github.headSha(plan.repo, plan.branch)
            var syncAwaitingSha: String? = null
            if (pullNumber != null) {
                try {
                    if (agent.tools.github.updatePullRequestBranchIfBehind(plan.repo, pullNumber!!)) {
                        syncNote = "PR #$pullNumber için GitHub update-branch isteği gönderildi; yeni head bekleniyor."
                        syncAwaitingSha = lastSha
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    syncNote = "PR branch sync kontrolü tamamlanamadı: ${e.message.orEmpty().take(180)}"
                }
            }

            var dispatchSince = System.currentTimeMillis()
            suspend fun dispatchVerifier(): Boolean? {
                dispatchSince = System.currentTimeMillis()
                val result = try {
                    agent.tools.github.triggerWorkflowDispatch(plan.repo, ZERO_VPS_VERIFY_WORKFLOW, plan.branch)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    dispatchNote = "Reusable workflow dispatch kullanılamadı; mevcut repo CI izlenecek (${e.message.orEmpty().take(160)})."
                    null
                }
                if (result == false) dispatchNote = "tessera-verify.yml bulunamadı; mevcut repo CI izlenecek."
                if (result == true) dispatchNote = "tessera-verify.yml workflow_dispatch başlatıldı."
                return result
            }
            suspend fun headChangedSince(sha: String): Boolean {
                val current = agent.tools.github.headSha(plan.repo, plan.branch)
                if (current == sha) return false
                lastReport = "Branch head ${current.take(7)} oldu; yeni commit için CI bekleniyor."
                ui.update()
                delay(ZERO_VPS_CI_POLL_INTERVAL_MS)
                return true
            }
            var dispatched = if (syncAwaitingSha == null) dispatchVerifier() else null

            while (System.currentTimeMillis() < deadline) {
                val sha = agent.tools.github.headSha(plan.repo, plan.branch)
                if (syncAwaitingSha != null && sha == syncAwaitingSha) {
                    lastReport = "GitHub branch update bekleniyor (${sha.take(7)})."
                    val elapsedMinutes = ((System.currentTimeMillis() - startedAt) / 60_000L).coerceAtLeast(0L)
                    ui.status("Sıfır VPS · GitHub PR dalı güncelleniyor · ${sha.take(7)} · ${elapsedMinutes} dk")
                    ui.meaningfulProgress(System.currentTimeMillis())
                    ui.update()
                    delay(ZERO_VPS_CI_POLL_INTERVAL_MS)
                    continue
                }
                if (syncAwaitingSha != null) {
                    syncAwaitingSha = null
                    lastSha = sha
                    syncNote = "PR #$pullNumber branch update tamamlandı (${sha.take(7)})."
                    dispatched = dispatchVerifier()
                } else if (sha != lastSha) {
                    lastSha = sha
                    if (dispatched == true) {
                        dispatched = dispatchVerifier()
                        if (dispatched == true) dispatchNote = "Yeni branch commiti için doğrulama yeniden başlatıldı."
                    }
                }
                val elapsedMinutes = ((System.currentTimeMillis() - startedAt) / 60_000L).coerceAtLeast(0L)
                ui.status("Sıfır VPS · GitHub Actions bekleniyor · ${sha.take(7)} · ${elapsedMinutes} dk")
                ui.meaningfulProgress(System.currentTimeMillis())

                if (dispatched == true) {
                    val dispatchRun = agent.tools.github.dispatchedRun(
                        plan.repo,
                        ZERO_VPS_VERIFY_WORKFLOW,
                        plan.branch,
                        dispatchSince,
                        sha,
                    )
                    if (dispatchRun?.status == "completed") {
                        if (headChangedSince(sha)) continue
                        val conclusion = dispatchRun.conclusion.orEmpty().lowercase()
                        if (conclusion in setOf("success", "neutral", "skipped")) {
                            return false to listOf(syncNote, dispatchNote, "CI GREEN · ${dispatchRun.name}: $conclusion (${dispatchRun.url})")
                                .filter { it.isNotBlank() }.joinToString("\n")
                        }
                        val details = runCatching { agent.tools.github.getFailingCheckLogsSummary(plan.repo, sha) }.getOrNull().orEmpty()
                        return true to listOf(syncNote, dispatchNote,
                            "Sıfır VPS CI failed for ${sha.take(7)} · ${dispatchRun.name} ($conclusion).",
                            details.ifBlank { "GitHub Actions run: ${dispatchRun.url}" },
                        ).filter { it.isNotBlank() }.joinToString("\n")
                    }
                }

                val checksResponse = com.suarez.coder.llm.Http.execute(
                    agent.tools.github.request("GET", "/repos/${plan.repo}/commits/$sha/check-runs?per_page=100"),
                )
                if (checksResponse.code in 200..299) {
                    val checkArray = JSONObject(checksResponse.body).optJSONArray("check_runs") ?: JSONArray()
                    if (checkArray.length() > 0) {
                        val checks = (0 until checkArray.length()).map { checkArray.getJSONObject(it) }
                        if (checks.all { it.optString("status") == "completed" }) {
                            if (headChangedSince(sha)) continue
                            val failed = checks.filter { it.optString("conclusion").lowercase() !in setOf("success", "neutral", "skipped") }
                            if (failed.isNotEmpty()) {
                                val details = runCatching { agent.tools.github.getFailingCheckLogsSummary(plan.repo, sha) }.getOrNull().orEmpty()
                                return true to listOf(syncNote, dispatchNote,
                                    "Sıfır VPS CI failed for ${sha.take(7)}: ${failed.joinToString { it.optString("name") }}",
                                    details,
                                ).filter { it.isNotBlank() }.joinToString("\n")
                            }
                            if (dispatched != true) {
                                return false to listOf(syncNote, dispatchNote,
                                    "CI GREEN · ${checks.joinToString { "${it.optString("name")}: ${it.optString("conclusion")}" }}",
                                ).filter { it.isNotBlank() }.joinToString("\n")
                            }
                        } else {
                            lastReport = checks.joinToString { "${it.optString("name")}: ${it.optString("status")}" }
                        }
                    }
                } else if (checksResponse.code !in setOf(404, 410)) {
                    lastReport = "GitHub check-runs HTTP ${checksResponse.code}: ${checksResponse.body.take(220)}"
                }

                if (dispatched != true) {
                    val runs = agent.tools.github.runsForSha(plan.repo, sha)
                    if (runs.isNotEmpty() && runs.all { it.status == "completed" }) {
                        if (headChangedSince(sha)) continue
                        val failed = runs.filter { it.conclusion?.lowercase() !in setOf("success", "neutral", "skipped") }
                        if (failed.isNotEmpty()) {
                            val details = runCatching { agent.tools.github.getFailingCheckLogsSummary(plan.repo, sha) }.getOrNull().orEmpty()
                            return true to listOf(syncNote, dispatchNote,
                                "Sıfır VPS repo CI failed for ${sha.take(7)}: ${failed.joinToString { it.name }}",
                                details,
                            ).filter { it.isNotBlank() }.joinToString("\n")
                        }
                        if (runs.isNotEmpty()) return false to listOf(syncNote, dispatchNote,
                            "CI GREEN · ${runs.joinToString { "${it.name}: ${it.conclusion}" }}",
                        ).filter { it.isNotBlank() }.joinToString("\n")
                    }
                    lastReport = if (runs.isEmpty()) "Repo CI henüz görünmüyor (${sha.take(7)})."
                        else runs.joinToString { "${it.name}: ${it.status}${it.conclusion?.let { c -> " ($c)" }.orEmpty()}" }
                }
                ui.update()
                delay(ZERO_VPS_CI_POLL_INTERVAL_MS)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return true to "CI okunamadı: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            ui.status(null)
        }
        val sha = runCatching { agent.tools.github.headSha(plan.repo, plan.branch) }.getOrDefault("")
        return true to listOf(syncNote, dispatchNote,
            "Sıfır VPS CI timeout after 12 minutes for ${sha.take(7)}.", lastReport,
        ).filter { it.isNotBlank() }.joinToString("\n")
    }

    protected fun hybridCiWatchdogEnabled(plan: OrchestratorPlan): Boolean =
        isHybridCiWatchdogBranch(
            settings.executionMode,
            settings.sandboxUrl.isNotBlank(),
            plan.branch,
        )

    protected fun zeroVpsCiWatchdogEnabled(plan: OrchestratorPlan): Boolean =
        isZeroVpsCiWatchdogBranch(settings.executionMode, settings.sandboxUrl.isNotBlank(), plan.branch)

    protected fun actionsCiWatchdogEnabled(plan: OrchestratorPlan): Boolean =
        hybridCiWatchdogEnabled(plan) || zeroVpsCiWatchdogEnabled(plan)

    protected fun isHybridWatchdogTerminal(report: String): Boolean =
        report.contains("timeout", ignoreCase = true) || report.contains("CI okunamadı", ignoreCase = true)

    protected suspend fun review(history: MutableList<ChatMessage>, ui: AgentUi, plan: OrchestratorPlan, diff: String, ci: String?): Review {
        val spokeRecall = runCatching {
            agent.wheelBus.recallFromHub(
                query = plan.request,
                topK = 3,
                allowedNodes = setOf(
                    com.suarez.coder.wheel.WheelNode.ROUTER,
                    com.suarez.coder.wheel.WheelNode.PLANNER,
                ),
            )
        }.getOrNull()
        val prompt = buildString {
            append("KULLANICI İSTEĞİ:\n").append(plan.request.take(3_000)).append("\n\nALT GÖREVLER VE KABUL ÖLÇÜTLERİ:\n")
            plan.tasks.filter { !it.fix }.forEach { t ->
                append("- ").append(t.id).append(": ").append(t.title).append(" [").append(t.ownedFiles.joinToString()).append("]\n")
                t.acceptance.forEach { append("    • ").append(it).append('\n') }
            }
            if (spokeRecall != null && spokeRecall.renderedContext.isNotBlank()) {
                append("\n").append(spokeRecall.renderedContext).append('\n')
            }
            append("\nBİRLEŞİK DIFF:\n").append(diff)
            if (ci != null) append("\n\nCI SONUCU:\n").append(ci.take(8_000))
        }
        // Inner Strategy Ring (HIGH thinking on plan/audit turns) + Hyper-Wheel shared prefix snapshot
        val prevPlanOrAudit = agent.wheelPlanOrAuditTurn
        agent.wheelController.enterInnerStrategyRing(com.suarez.coder.wheel.WheelNode.VERIFIER)
        agent.wheelPlanOrAuditTurn = true
        val dagPrefix = agent.dagSharedPrefixSnapshot?.takeIf { it.isNotBlank() }
        val verifierSnap = if (dagPrefix == null) agent.wheelBus.consumeBroadcastSnapshot("verifier-r${plan.reviewRound}") else null
        val stablePrefix = dagPrefix ?: verifierSnap?.renderedSharedPrefix
        val reply = try {
            agent.callModel(
                history = history,
                messages = listOf(ChatMessage.User(prompt)),
                ref = agent.verifierRef(),
                role = "reviewer",
                system = REVIEWER_SYSTEM,
                toolSpecs = listOf(OrchestratorTools.submitReview),
                ui = ui,
                useCache = stablePrefix != null,
                maxOut = settings.maxOutArchitect,
                thinking = "auto",
                stable = stablePrefix,
            )
        } finally {
            agent.wheelPlanOrAuditTurn = prevPlanOrAudit
        }
        val parsed = OrchestratorTools.parseReview(reply.toolCalls.firstOrNull { it.name == "submit_review" }, reply.text)
        if (!parsed.approved && parsed.issues.isNotEmpty()) {
            val resolution = runCatching {
                agent.wheelBus.routeVerifierFailure(
                    findings = parsed.issues.map { "${it.path}: ${it.problem}" },
                    affectedFiles = parsed.issues.map { it.path }.distinct(),
                    diffSummary = diff.take(1_800),
                    fullErrorOrStacktrace = ci?.takeLast(2_400).orEmpty(),
                    consecutiveLocalFailures = plan.reviewRound,
                    round = plan.reviewRound + 1,
                    queryForIntent = plan.request,
                )
            }.getOrNull()
            lastFailureResolution = resolution
            agent.wheelBackpressureActive =
                resolution is com.suarez.coder.wheel.SemanticWheelBus.VerifierFailureResolution.LocalBackEdge
        } else if (parsed.approved) {
            lastFailureResolution = null
            agent.wheelBackpressureActive = false
            agent.wheelBus.markVerifierPassed()
        }
        agent.notifyWheelTelemetry()
        return parsed
    }

    companion object {
        const val MAX_CI_REPAIR_ROUNDS = 2
        const val MAX_HYBRID_CI_REPAIR_CYCLES = 3
        const val MAX_ZERO_VPS_CI_REPAIR_CYCLES = 3
        const val HYBRID_CI_WATCHDOG_TIMEOUT_MS = 10 * 60_000L
        const val HYBRID_CI_POLL_INTERVAL_MS = 25_000L
        const val ZERO_VPS_CI_WATCHDOG_TIMEOUT_MS = 12 * 60_000L
        const val ZERO_VPS_CI_POLL_INTERVAL_MS = 25_000L
        const val ZERO_VPS_VERIFY_WORKFLOW = "tessera-verify.yml"

        fun isHybridCiWatchdogBranch(
            mode: com.suarez.coder.execution.ExecutionMode,
            vpsAvailable: Boolean,
            branch: String,
        ): Boolean = mode == com.suarez.coder.execution.ExecutionMode.HYBRID_PHONE_VPS && vpsAvailable &&
            Regex("^(feat|evo|fix)/.+$").matches(branch.trim())

        fun isZeroVpsCiWatchdogBranch(
            mode: com.suarez.coder.execution.ExecutionMode,
            vpsAvailable: Boolean,
            branch: String,
        ): Boolean {
            val clean = branch.trim()
            val zeroVps = mode == com.suarez.coder.execution.ExecutionMode.ZERO_VPS_ACTIONS || !vpsAvailable
            return zeroVps && clean.isNotBlank() && !clean.equals("main", true) && !clean.equals("master", true)
        }

        fun zeroVpsRepairCycleLimit(requested: Int): Int =
            requested.coerceAtLeast(0).coerceAtMost(MAX_ZERO_VPS_CI_REPAIR_CYCLES)

        /** Draft PRs opened here never auto-merge. */
        const val ALLOW_AUTO_MERGE = false

        private val ACTIONABLE_CI = Regex("""(?i)(AssertionError|\bFAILED\b|Exception|e:\s*file://|\.kt\s*:)""")

        private val SILENT_UI = object : AgentUi {
            override fun update() = Unit
            override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
        }

        /**
         * Keeps AssertionError / FAILED / Exception / `e: file://` / `.kt:` lines (±2 context)
         * instead of [String.takeLast] of the raw log, so trailing `Post job cleanup` cannot hide the failure.
         */
        fun extractActionableCiError(report: String, maxChars: Int = 4_000): String {
            val cap = maxChars.coerceAtLeast(1)
            if (report.isBlank()) return ""
            val lines = report.replace("\r\n", "\n").lines().filterNot { line ->
                val t = line.trim()
                t.contains("Post job cleanup", ignoreCase = true) ||
                    t.equals("Cleaning up orphan processes", ignoreCase = true)
            }
            val hits = lines.indices.filter { ACTIONABLE_CI.containsMatchIn(lines[it]) }
            if (hits.isEmpty()) {
                val text = lines.joinToString("\n").trim()
                if (text.isEmpty()) return ""
                return if (text.length <= cap) text else text.takeLast(cap)
            }
            val keep = BooleanArray(lines.size)
            for (i in hits) {
                val from = (i - 2).coerceAtLeast(0)
                val to = (i + 2).coerceAtMost(lines.lastIndex)
                for (j in from..to) keep[j] = true
            }
            val sb = StringBuilder()
            var prev = -2
            for (i in lines.indices) {
                if (!keep[i]) continue
                if (prev >= 0 && i != prev + 1) sb.append("…\n")
                sb.append(lines[i]).append('\n')
                prev = i
                if (sb.length >= cap) break
            }
            val text = sb.toString().trim()
            return if (text.length <= cap) text else text.take(cap)
        }

        /** One frozen prefix: project context, repo map, locked contract. No timestamps. */
        fun buildDagSharedPrefixSnapshot(projectContext: String, repoMap: String, lockedContractSummary: String): String =
            buildString {
                append("DAG SHARED PREFIX v1\n")
                append("=== PROJECT CONTEXT ===\n")
                append(projectContext.trim())
                append("\n=== REPO MAP ===\n")
                append(repoMap.trim())
                append("\n=== LOCKED CONTRACT ===\n")
                append(lockedContractSummary.trim())
                append('\n')
            }

        /** Deterministic contract block so every DAG node hashes the same prefix bytes. */
        fun renderLockedContractSummary(contract: TaskContract): String = buildString {
            append("architect=").append(contract.architectModelId).append('\n')
            append("signatures:\n")
            contract.signatures.sorted().forEach { append("- ").append(it).append('\n') }
            append("models:\n")
            contract.models.sorted().forEach { append("- ").append(it).append('\n') }
            append("ownership:\n")
            contract.ownership.toSortedMap().forEach { (id, files) ->
                append(id).append(": ").append(files.sorted().joinToString(",")).append('\n')
            }
            append("acceptance:\n")
            contract.acceptance.forEach { append("- ").append(it).append('\n') }
            append("tests:\n")
            contract.testExpectations.sorted().forEach { append("- ").append(it).append('\n') }
        }

        const val REVIEWER_SYSTEM = "You are a strict code REVIEWER. Check the combined diff (and CI result, if given) against the user's " +
            "request and each subtask's acceptance criteria. Report only real bugs, compile errors, missing criteria or broken behaviour, " +
            "each tied to one file path. Do not ask for style changes. Always answer by calling submit_review."
    }
}

/** Planning step shared by both modes: the architect splits the request into subtasks. */
class OrchestratorPlanner(
    private val agent: Agent,
    private val plannerTimeoutMs: Long = com.suarez.coder.wheel.SemanticWheelBus.DEFAULT_PLANNER_BYPASS_TIMEOUT_MS,
) {
    companion object {
        fun system(base: String, mode: OrchestratorMode) = base + "\n\nORCHESTRATOR MODE (" + mode.label + "): do NOT call submit_plan. " +
            "Split the request into 2-6 small subtasks and call submit_task_plan once. Each subtask owns its files; never give the " +
            "same file to two subtasks unless one depends_on the other. Give every file precise step-by-step instructions, because " +
            "a cheaper editor implements each subtask seeing only its description, its files and short hand-offs. " +
            "Add acceptance_criteria a reviewer can check from the diff. Set requires_ci only when CI must pass before continuing." +
            if (mode == OrchestratorMode.CONTRACT_DAG) " CONTRACT DAG: owned files must not overlap. Put shared signatures and data models in the task text. Use depends_on when one task needs another's result." else ""
    }

    /** Bounded like the normal architect: at most two calls, read-only, same prefix; may delegate or bypass on stall. */
    suspend fun plan(history: MutableList<ChatMessage>, ui: AgentUi, mode: OrchestratorMode): OrchestratorPlan? {
        val request = (history.lastOrNull { it is ChatMessage.User } as? ChatMessage.User)?.text.orEmpty()
        val start = history.size
        val specs = agent.tools.singleShotSpecs.filter { it.name != "submit_plan" } + OrchestratorTools.submitTaskPlan
        val bypass = agent.wheelBus.executeNodeWithBypass(
            node = com.suarez.coder.wheel.WheelNode.PLANNER,
            timeoutMs = plannerTimeoutMs,
            currentGear = agent.wheelController.currentGear,
        ) {
            agent.architectTurns(history, ui, "planner", system(agent.architectSystem(agent.architectHasMap), mode), specs,
                "submit_task_plan") { call -> PlanJson.parse(call.args, agent.settings.defaultRepo, mode, request).second }
        }
        val outcome = bypass.value
        if (bypass.bypassed || outcome == null) {
            agent.wheelController.stepDownGear(bypass.reason)
            val recalled = runCatching {
                agent.wheelBus.recallFromHub(
                    query = request,
                    topK = 3,
                    allowedNodes = setOf(com.suarez.coder.wheel.WheelNode.ROUTER),
                ).renderedContext
            }.getOrDefault("")
            agent.notifyWheelTelemetry()
            history += ChatMessage.Notice(
                "⚡ Kısa Devre Bypass: Planlayıcı atlandı (${bypass.previousGear.shortLabel} → ${bypass.effectiveGear.shortLabel})",
                bypass.reason,
            )
            val fallbackPrompt = if (recalled.isNotBlank()) "$request\n\n$recalled" else request
            agent.runDelegated(history, ui, ToolCall("planner-bypass", "delegate_to_executor", JSONObject()), fallbackPrompt)
            return null
        }
        return when (outcome) {
            is com.suarez.coder.agent.ArchOutcome.Submitted -> {
                val plan = PlanJson.parse(outcome.call.args, agent.settings.defaultRepo, mode, request).first!!
                history += ChatMessage.ToolResult(outcome.call.id, outcome.call.name, "Plan alındı: ${plan.tasks.size} alt görev.")
                val cost = history.drop(start).filterIsInstance<ChatMessage.UsageRecord>().sumOf { agent.costOf(it) }
                val criteria = plan.tasks.flatMap { it.acceptance }.distinct()
                val allFiles = plan.tasks.flatMap { it.ownedFiles }.distinct()
                agent.memoryMmu.ledger.registerContractsFromSignatures(criteria)
                runCatching {
                    agent.wheelBus.publishToHub(
                        node = com.suarez.coder.wheel.WheelNode.PLANNER,
                        kind = com.suarez.coder.wheel.SemanticWheelBus.HubArtifactKind.PLAN,
                        title = "Plan (${plan.tasks.size} alt görev)",
                        content = buildString {
                            append(plan.tasks.joinToString("\n") { "${it.id}: ${it.title} [${it.ownedFiles.joinToString()}]" })
                            if (criteria.isNotEmpty()) append("\nÖlçütler: ").append(criteria.joinToString("; "))
                        },
                        files = allFiles,
                    )
                }
                val nextGear = agent.wheelController.selectGear(
                    com.suarez.coder.wheel.WheelGearAndThinkingController.GearSelectionInput(
                        estimatedFileCount = allFiles.size,
                        complexityScore = agent.lastComplexity,
                        riskScore = agent.runRiskScore,
                        requestText = request,
                        orchestratorMode = mode,
                    ),
                )
                val targetNode = if (nextGear == com.suarez.coder.wheel.WheelGear.GEAR_3_ARCHITECT) {
                    com.suarez.coder.wheel.WheelNode.DAG
                } else {
                    com.suarez.coder.wheel.WheelNode.WORKER
                }
                agent.wheelBus.sendRingHandoff(
                    com.suarez.coder.wheel.SemanticWheelBus.WheelHandoffPacket(
                        fromNode = com.suarez.coder.wheel.WheelNode.PLANNER,
                        toNode = targetNode,
                        taskSummary = plan.commitMessage.ifBlank { request.take(240) },
                        changedFiles = allFiles,
                        acceptanceCriteria = criteria,
                        gear = nextGear,
                    ),
                )
                agent.notifyWheelTelemetry()
                plan.addCost("Planlayıcı", cost)
            }
            is com.suarez.coder.agent.ArchOutcome.Delegated -> { agent.runDelegated(history, ui, outcome.call, outcome.instructions); null }
            is com.suarez.coder.agent.ArchOutcome.Answered -> null
            is com.suarez.coder.agent.ArchOutcome.Unusable -> {
                val prevGear = agent.wheelController.currentGear
                val nextGear = agent.wheelController.stepDownGear("PLANNER unusable")
                runCatching {
                    agent.wheelBus.recordShortCircuitBypass(
                        node = com.suarez.coder.wheel.WheelNode.PLANNER,
                        currentGear = prevGear,
                        reason = outcome.why,
                    )
                }
                agent.notifyWheelTelemetry()
                history += ChatMessage.Assistant("⚠️ Planlayıcı ${Agent.MAX_ARCHITECT_CALLS} denemede görev listesi veremedi; ${nextGear.shortLabel} ile devam ediyorum.", model = "coder")
                agent.runDelegated(history, ui, ToolCall("planner-fallback", "delegate_to_executor", JSONObject()), request)
                null
            }
        }
    }

    /**
     * Geri Dönüş Hata Kirişi (`VERIFIER ⇢ PLANNER`):
     * Mimari/sözleşme hatasında `ROUTER` atlanarak doğrudan Planlayıcı'ya yeni revizyon turu açar.
     */
    suspend fun replanFromFailureChord(
        history: MutableList<ChatMessage>,
        ui: AgentUi,
        currentPlan: OrchestratorPlan,
        chord: com.suarez.coder.wheel.SemanticWheelBus.FailureChordPacket,
    ): OrchestratorPlan? {
        agent.wheelController.enterInnerStrategyRing(com.suarez.coder.wheel.WheelNode.PLANNER)
        val specs = agent.tools.singleShotSpecs.filter { it.name != "submit_plan" } + OrchestratorTools.submitTaskPlan
        val replanHistory = mutableListOf<ChatMessage>(
            ChatMessage.User(
                buildString {
                    appendLine("[HATA KİRİŞİ — KÖR DENETÇİ ⇢ PLANLAYICI (YÖNLENDİRİCİ ATLANDI)]")
                    appendLine("Asıl İstek: ${currentPlan.request.take(1_200)}")
                    appendLine("Repo: ${currentPlan.repo} | Dal: ${currentPlan.branch}")
                    appendLine(chord.renderCompact())
                    appendLine()
                    appendLine("Yukarıdaki mimari/sözleşme hatasını gideren revize görev planını submit_task_plan ile gönder.")
                },
                isHarnessInternal = true,
            ),
        )
        val outcome = runCatching {
            agent.architectTurns(
                history = replanHistory,
                ui = ui,
                role = "planner",
                system = system(agent.architectSystem(agent.architectHasMap), currentPlan.mode),
                tools = specs,
                submitName = "submit_task_plan",
            ) { call -> PlanJson.parse(call.args, currentPlan.repo, currentPlan.mode, currentPlan.request).second }
        }.getOrNull() ?: return null

        val usage = replanHistory.filterIsInstance<ChatMessage.UsageRecord>()
        history.addAll(usage)
        val cost = usage.sumOf { agent.costOf(it) }

        if (outcome !is com.suarez.coder.agent.ArchOutcome.Submitted) return null
        val revised = PlanJson.parse(outcome.call.args, currentPlan.repo, currentPlan.mode, currentPlan.request).first
            ?: return null
        val revisedCriteria = revised.tasks.flatMap { it.acceptance }.distinct()
        agent.memoryMmu.ledger.registerContractsFromSignatures(revisedCriteria)
        agent.notifyWheelTelemetry()
        return revised.copy(
            id = currentPlan.id,
            reviewRound = currentPlan.reviewRound + 1,
            roleCosts = currentPlan.roleCosts,
            staged = currentPlan.staged,
        ).addCost("Planlayıcı (Hata Kirişi)", cost)
    }
}
