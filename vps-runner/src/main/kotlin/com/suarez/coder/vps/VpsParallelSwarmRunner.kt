package com.suarez.coder.vps

import com.suarez.coder.swarm.SwarmDagPlan
import com.suarez.coder.swarm.SwarmSubtask
import com.suarez.coder.swarm.SwarmValidationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Paralel Swarm DAG koşucusu (Killer-1, Divide & Merge).
 *
 * Akış:
 * 1. **Architect binding** görevi ayrık sahipli 2..3 alt göreve böler (JSON DAG).
 *    `freeTierMode == true` ise yalnızca aktif Free Tier endpoint'i kullanılır; ücretli
 *    fallback **yoktur** (çağıran, `roles.architect`'i zaten free binding ile çözer).
 * 2. [SwarmDagPlan.validate] temiz bölünme veremezse `swarm_fallback` SSE yayınıp
 *    çağıran tek-dal akışına aynen devam eder (kopya kod yolu yok).
 * 3. Her alt görev izole worktree + yerel dalda (`<newBranch>-part-N`, remote'a asla push
 *    edilmez) sınırlı paralellikte (dinamik DAG ready-queue, 2..3) koşar; commit öncesi sahiplik guard'ı
 *    `git diff --name-only` ile denetlenir.
 * 4. Alt dallar topolojik sırada entegrasyon dalına `--no-ff` merge edilir; çatışmada
 *    `git merge --abort` ile temiz geri alınır ve sonuç yapılandırılmış döner.
 *
 * `parallelSwarmEnabled == false` (varsayılan) iken bu sınıf hiç çağrılmaz →
 * tek-dal `VpsWheelJobRunner` davranışı %100 değişmez.
 */
class VpsParallelSwarmRunner(
    private val workspacesRoot: File = File("/opt/workspaces/worktrees"),
    private val toolsFactory: ((VpsJobSpec, File) -> VpsLocalTools)? = null,
    private val subWorker: suspend (SubWorkerContext) -> SubWorkerOutcome,
) {
    /** Tek alt görevin koşum bağlamı (prompt'a sözleşme + talimat + sahiplik enjekte edilir). */
    data class SubWorkerContext(
        val jobId: String,
        val spec: VpsJobSpec,
        val subtask: SwarmSubtask,
        val sharedInterfaceContract: String,
        val subBranch: String,
        val worktreeDir: File,
        val tools: VpsLocalTools,
        val emit: (String, JSONObject) -> Unit,
        val branchIndex: Int = 0,
    ) {
        /** İşçi prompt'u: paylaşımlı sözleşme + alt görev talimatı + sahiplenilen yollar. */
        fun workerPrompt(): String =
            buildString {
                appendLine("Görev: ${spec.prompt.take(3_000)}")
                appendLine()
                appendLine("[PARALEL SWARM ALT GÖREVİ ${subtask.id}] ${subtask.title}")
                appendLine("Modül kapsamı: ${subtask.moduleScope}")
                appendLine("Sahiplendiğin yollar (yalnızca bunları değiştir):")
                subtask.ownedPaths.forEach { appendLine("- $it") }
                if (subtask.dependsOn.isNotEmpty()) {
                    appendLine("Bağımlılıklar (önce bunlar tamamlandı): ${subtask.dependsOn.joinToString(", ")}")
                }
                appendLine()
                appendLine("[PAYLAŞILAN ARAYÜZ SÖZLEŞMESİ]")
                appendLine(sharedInterfaceContract.take(4_000))
                appendLine()
                appendLine("[ALT GÖREV TALİMATI]")
                appendLine(subtask.instructions.take(4_000))
                appendLine()
                appendLine("Doğrulama komutu: ${subtask.verifyCommand}")
                appendLine(
                    "Kırmızı çizgiler: app/coder.keystore, .github/workflows/*, docs/screenshots/* yasak. " +
                        "allowAutoMerge=false; alt dalını remote'a push etme.",
                )
                appendLine(
                    "Git yasağı: git commit, git checkout ve git push KULLANMA. " +
                        "Commit ve merge sorumluluğu yalnızca runner'dadır; değişiklikleri çalışma ağacında bırak.",
                )
            }
    }

    data class SubWorkerOutcome(
        val success: Boolean,
        val summary: String = "",
        val error: String = "",
        val assignedModel: String? = null,
        val assignedProvider: String? = null,
    )

    data class SubtaskRunResult(
        val subtask: SwarmSubtask,
        val subBranch: String,
        val worktreeDir: File,
        val success: Boolean,
        val committed: Boolean = false,
        val commitSha: String = "",
        val changedFiles: List<String> = emptyList(),
        val outOfScopeFiles: List<String> = emptyList(),
        val error: String = "",
        val summary: String = "",
        val assignedModel: String? = null,
        val assignedProvider: String? = null,
    )

    data class SwarmRunResult(
        val attempted: Boolean,
        val fallbackToSingleBranch: Boolean,
        val fallbackReason: String? = null,
        val validation: SwarmValidationResult? = null,
        val plan: SwarmDagPlan? = null,
        val subtaskResults: List<SubtaskRunResult> = emptyList(),
        val mergeResult: VpsLocalTools.SwarmMergeResult? = null,
        val integrationBranch: String? = null,
        /** Partial-rescue ile entegrasyon dalına zaten birleştirilmiş alt dallar. */
        val rescuedBranches: List<String> = emptyList(),
        /** Başarısız / merge edilemeyen / henüz koşulmamış alt görev id'leri. */
        val failedSubtasks: List<String> = emptyList(),
    ) {
        val success: Boolean get() = attempted && !fallbackToSingleBranch && mergeResult?.success == true
    }

    /**
     * DAG planını doğrular ve (temizse) alt görevleri paralel koşup entegrasyon dalına merge eder.
     *
     * @param integrationTools ana (entegrasyon) worktree araçları; alt worktree'ler bunun
     *   mirror kilidini paylaşır. Entegrasyon dalı `<newBranch>` olarak ana worktree'de hazır olmalıdır.
     * @param architectPlanJson Architect'in ürettiği ham DAG JSON'u (fenced markdown toleranslı).
     */
    suspend fun runSwarm(
        ctx: VpsJobContext,
        spec: VpsJobSpec,
        architectPlanJson: String,
        integrationTools: VpsLocalTools,
    ): SwarmRunResult {
        val maxBranches = spec.clampedSwarmMaxBranches()
        val plan = SwarmDagPlan.fromJsonOrNull(architectPlanJson)
        if (plan == null) {
            val reason = "Architect DAG JSON'u ayrıştırılamadı; tek-dal akışına geri dönülüyor."
            emitFallback(ctx, reason, null)
            return SwarmRunResult(attempted = true, fallbackToSingleBranch = true, fallbackReason = reason)
        }
        val validation = plan.validate(maxBranches)
        if (!validation.ok) {
            val reason =
                validation.fallbackReason
                    ?: "Swarm DAG doğrulaması başarısız (${validation.errors.joinToString("; ").take(600)}); " +
                    "tek-dal akışına geri dönülüyor."
            emitFallback(ctx, reason, validation)
            return SwarmRunResult(
                attempted = true,
                fallbackToSingleBranch = true,
                fallbackReason = reason,
                validation = validation,
                plan = plan,
            )
        }

        val ordered = validation.topologicalOrder
        val waves = validation.topologicalWaves.ifEmpty { listOf(ordered) }
        val indexById = ordered.mapIndexed { idx, s -> s.id to idx }.toMap()
        ctx.emit(
            "swarm_plan",
            JSONObject()
                .put("subtasks", ordered.size)
                .put("order", JSONArray(ordered.map { it.id }))
                .put("waves", JSONArray(waves.map { w -> JSONArray(w.map { it.id }) }))
                .put("integrationVerifyCommand", plan.integrationVerifyCommand)
                .put("message", "Paralel Swarm DAG hazır · ${ordered.size} alt görev · sıra: ${ordered.joinToString(" → ") { it.id }}"),
        )

        val results = ConcurrentHashMap<String, SubtaskRunResult>()
        val rescuedBranches = ArrayList<String>()
        val rescuedLock = Any()
        var lastMergeResult: VpsLocalTools.SwarmMergeResult? = null
        var failureReason: String? = null
        val failedIds = LinkedHashSet<String>()
        val failedLock = Any()
        val mergeMutex = Mutex()
        val mergedIds = ConcurrentHashMap.newKeySet<String>()
        val skippedIds = ConcurrentHashMap.newKeySet<String>()
        val byId = ordered.associateBy { it.id }
        val dependentsById: Map<String, List<String>> =
            buildMap {
                for (s in ordered) {
                    for (dep in s.dependsOn) {
                        val cur = get(dep).orEmpty()
                        put(dep, cur + s.id)
                    }
                }
            }

        fun transitiveDependents(rootId: String): List<String> {
            val seen = LinkedHashSet<String>()
            val stack = ArrayDeque<String>()
            stack.addAll(dependentsById[rootId].orEmpty())
            while (stack.isNotEmpty()) {
                val cur = stack.removeFirst()
                if (!seen.add(cur)) continue
                stack.addAll(dependentsById[cur].orEmpty())
            }
            return seen.toList()
        }

        fun markFailedAndSkipDependents(
            failedId: String,
            reason: String,
        ) {
            synchronized(failedLock) {
                failedIds += failedId
                if (failureReason == null) failureReason = reason
            }
            for (depId in transitiveDependents(failedId)) {
                if (depId !in mergedIds && !results.containsKey(depId)) {
                    skippedIds += depId
                    synchronized(failedLock) { failedIds += depId }
                }
            }
        }

        suspend fun mergeCleanResult(result: SubtaskRunResult): Boolean {
            val mergeResult =
                mergeMutex.withLock {
                    withContext(Dispatchers.IO) {
                        integrationTools.mergeSubBranchesIntoIntegration(
                            integrationTools.root,
                            listOf(result.subBranch),
                        )
                    }
                }
            val mergedNow: List<String>
            synchronized(rescuedLock) {
                lastMergeResult = mergeResult
                rescuedBranches += mergeResult.mergedBranches
                mergedNow = mergeResult.mergedBranches.toList()
            }
            val mergeErrorDetail =
                if (!mergeResult.success && mergeResult.conflictFiles.isEmpty()) {
                    mergeResult.errorOutput.trim().take(240)
                } else {
                    ""
                }
            val failedSnapshot =
                synchronized(failedLock) { failedIds.toList() }
            val rescuedSnapshot =
                synchronized(rescuedLock) { rescuedBranches.toList() }
            ctx.emit(
                "swarm_merge",
                JSONObject()
                    .put("success", mergeResult.success)
                    .put("subtaskId", result.subtask.id)
                    .put("mergedBranches", JSONArray(mergeResult.mergedBranches))
                    .put("rescuedBranches", JSONArray(rescuedSnapshot))
                    .put("failedSubtasks", JSONArray(failedSnapshot))
                    .put("conflictFiles", JSONArray(mergeResult.conflictFiles))
                    .put(
                        "message",
                        if (mergeResult.success) {
                            "Swarm merge temiz · ${result.subtask.id} entegrasyon dalına birleştirildi"
                        } else if (mergeResult.conflictFiles.isNotEmpty()) {
                            "Swarm merge çatışması · ${result.subtask.id} · " +
                                "${mergeResult.conflictFiles.joinToString(", ")} (merge --abort uygulandı)"
                        } else if (mergeErrorDetail.isNotBlank()) {
                            "Swarm merge başarısız · ${result.subtask.id} · $mergeErrorDetail (merge --abort uygulandı)"
                        } else {
                            "Swarm merge başarısız · ${result.subtask.id} (merge --abort uygulandı)"
                        },
                    ),
            )
            if (!mergeResult.success) {
                val reason =
                    if (mergeResult.conflictFiles.isNotEmpty()) {
                        "Alt görev ${result.subtask.id} merge'i başarısız " +
                            "(çatışan: ${mergeResult.conflictFiles.joinToString(", ")}); " +
                            "kısmi kurtarma (${rescuedSnapshot.size} dal) entegrasyon dalında, " +
                            "tek-dal akışına geri dönülüyor."
                    } else if (mergeErrorDetail.isNotBlank()) {
                        "Alt görev ${result.subtask.id} merge'i başarısız ($mergeErrorDetail); " +
                            "kısmi kurtarma (${rescuedSnapshot.size} dal) entegrasyon dalında, " +
                            "tek-dal akışına geri dönülüyor."
                    } else {
                        "Alt görev ${result.subtask.id} merge'i başarısız; " +
                            "kısmi kurtarma (${rescuedSnapshot.size} dal) entegrasyon dalında, " +
                            "tek-dal akışına geri dönülüyor."
                    }
                markFailedAndSkipDependents(result.subtask.id, reason)
                return false
            }
            if (result.subBranch in mergedNow) {
                mergedIds += result.subtask.id
            }
            return result.subBranch in mergedNow
        }

        try {
            coroutineScope {
                val pending = LinkedHashSet(ordered.map { it.id })
                val running = HashMap<String, kotlinx.coroutines.Deferred<SubtaskRunResult>>()

                fun readyIds(): List<String> =
                    ordered
                        .filter { subtask ->
                            subtask.id in pending &&
                                subtask.id !in skippedIds &&
                                subtask.dependsOn.all { it in mergedIds }
                        }.map { it.id }

                fun dispatchReady() {
                    while (running.size < maxBranches) {
                        val nextId = readyIds().firstOrNull() ?: break
                        val subtask = byId.getValue(nextId)
                        pending.remove(nextId)
                        val index = indexById[nextId] ?: 0
                        val startRef =
                            runCatching { integrationTools.resolveHeadSha(integrationTools.root) }
                                .getOrDefault("")
                                .takeIf { it.isNotBlank() } ?: spec.newBranch
                        val deferred =
                            async(Dispatchers.IO) {
                                runSubtask(ctx, spec, plan, subtask, index, integrationTools, startRef)
                            }
                        running[nextId] = deferred
                    }
                }

                dispatchReady()
                while (running.isNotEmpty()) {
                    val completedId =
                        select<String> {
                            for ((id, deferred) in running.toMap()) {
                                deferred.onAwait { id }
                            }
                        }
                    val deferred = running.remove(completedId) ?: continue
                    val result = deferred.await()
                    results[completedId] = result
                    val clean =
                        result.success && result.committed &&
                            SwarmDagPlan.ownedPathViolations(result.changedFiles, result.subtask).isEmpty()
                    if (clean) {
                        mergeCleanResult(result)
                        runCatching { cleanupAll(spec, listOf(result), integrationTools) }
                    } else {
                        runCatching { cleanupAll(spec, listOf(result), integrationTools) }
                        val detail =
                            when {
                                !result.success -> {
                                    result.error.take(160)
                                }

                                result.outOfScopeFiles.isNotEmpty() -> {
                                    "sahiplik dışı: ${result.outOfScopeFiles.joinToString(", ")}"
                                }

                                else -> {
                                    "commit yok (boş değişiklik)"
                                }
                            }
                        markFailedAndSkipDependents(
                            completedId,
                            "Alt görev başarısız: $completedId ($detail); " +
                                "başarılı dallar kısmi kurtarma ile birleştirildi, " +
                                "tek-dal akışına geri dönülüyor.",
                        )
                    }
                    dispatchReady()
                }
                // Pending leftovers are only transitive dependents of failures
                // (or otherwise unreachable); they are reported as failed below.
                for (id in pending) {
                    if (id !in mergedIds && !results.containsKey(id)) {
                        skippedIds += id
                        synchronized(failedLock) { failedIds += id }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        }

        val orderedResults = ordered.mapNotNull { results[it.id] }
        val rescuedSnapshot =
            synchronized(rescuedLock) { rescuedBranches.toList() }
        val failedSnapshot =
            synchronized(failedLock) { failedIds.toList() }
        if (failureReason != null) {
            val reason = failureReason!!
            val allFailed =
                (failedSnapshot + ordered.filter { !results.containsKey(it.id) }.map { it.id }).distinct()
            emitFallback(ctx, reason, validation, rescuedSnapshot, allFailed)
            return SwarmRunResult(
                attempted = true,
                fallbackToSingleBranch = true,
                fallbackReason = reason,
                validation = validation,
                plan = plan,
                subtaskResults = orderedResults,
                mergeResult = lastMergeResult,
                integrationBranch = spec.newBranch,
                rescuedBranches = rescuedSnapshot,
                failedSubtasks = allFailed,
            )
        }
        val mergedAll = rescuedSnapshot
        val finalMerge =
            VpsLocalTools.SwarmMergeResult(
                success = true,
                mergedBranches = mergedAll,
                conflictFiles = lastMergeResult?.conflictFiles.orEmpty(),
                errorOutput = lastMergeResult?.errorOutput.orEmpty(),
            )
        return SwarmRunResult(
            attempted = true,
            fallbackToSingleBranch = false,
            validation = validation,
            plan = plan,
            subtaskResults = orderedResults,
            mergeResult = finalMerge,
            integrationBranch = spec.newBranch,
            rescuedBranches = mergedAll,
            failedSubtasks = emptyList(),
        )
    }

    private suspend fun runSubtask(
        ctx: VpsJobContext,
        spec: VpsJobSpec,
        plan: SwarmDagPlan,
        subtask: SwarmSubtask,
        index: Int,
        integrationTools: VpsLocalTools,
        startRef: String = "",
    ): SubtaskRunResult {
        val subBranch = "${spec.newBranch}-part-${index + 1}"
        val worktreeDir = File(workspacesRoot, "${ctx.jobId}-swarm-${index + 1}")
        val tools = toolsFactory?.invoke(spec, worktreeDir) ?: VpsLocalTools(worktreeDir)
        ctx.emit(
            "swarm_subtask",
            JSONObject()
                .put("subtaskId", subtask.id)
                .put("branch", subBranch)
                .put("branchIndex", index)
                .put("ownedPaths", JSONArray(subtask.ownedPaths))
                .put("message", "Swarm alt görevi başladı · ${subtask.id} (${subtask.title})"),
        )
        return try {
            withContext(Dispatchers.IO) {
                integrationTools.prepareSubWorktree(
                    repo = spec.repo,
                    baseBranch = spec.baseBranch,
                    githubToken = spec.githubToken,
                    branchName = subBranch,
                    worktreeDir = worktreeDir,
                    startRef = startRef.ifBlank { spec.newBranch },
                )
            }
            val baseCommitSha =
                withContext(Dispatchers.IO) {
                    runCatching { integrationTools.resolveHeadSha(worktreeDir) }.getOrDefault("")
                }
            val outcome =
                subWorker(
                    SubWorkerContext(
                        jobId = ctx.jobId,
                        spec = spec,
                        subtask = subtask,
                        sharedInterfaceContract = plan.sharedInterfaceContract,
                        subBranch = subBranch,
                        worktreeDir = worktreeDir,
                        tools = tools,
                        emit = { type, payload -> ctx.emit(type, payload) },
                        branchIndex = index,
                    ),
                )
            if (!outcome.success) {
                return SubtaskRunResult(
                    subtask = subtask,
                    subBranch = subBranch,
                    worktreeDir = worktreeDir,
                    success = false,
                    error = outcome.error.ifBlank { outcome.summary }.take(500),
                    summary = outcome.summary.take(2_000),
                    assignedModel = outcome.assignedModel?.takeIf { it.isNotBlank() },
                    assignedProvider = outcome.assignedProvider?.takeIf { it.isNotBlank() },
                )
            }
            // Sahiplik guard'ı: commit öncesi değişen dosyalar ownedPaths içinde olmalı.
            val changed = changedPathsOf(tools, worktreeDir, baseCommitSha)
            val violations = SwarmDagPlan.ownedPathViolations(changed, subtask)
            if (violations.isNotEmpty()) {
                return SubtaskRunResult(
                    subtask = subtask,
                    subBranch = subBranch,
                    worktreeDir = worktreeDir,
                    success = false,
                    changedFiles = changed,
                    outOfScopeFiles = violations,
                    error = "Sahiplik dışı yazım tespit edildi: ${violations.joinToString(", ")}",
                )
            }
            val commit =
                withContext(Dispatchers.IO) {
                    integrationTools.commitSubWorktreeChanges(
                        worktreeDir,
                        "swarm(${subtask.id}): ${subtask.title.take(80)}",
                        baseCommitSha = baseCommitSha,
                    )
                }
            val donePayload =
                JSONObject()
                    .put("subtaskId", subtask.id)
                    .put("branch", subBranch)
                    .put("branchIndex", index)
                    .put("committed", commit.committed)
                    .put("commitSha", commit.commitSha)
                    .put("changedFiles", JSONArray(commit.changedFiles))
                    .put("message", "Swarm alt görevi tamamlandı · ${subtask.id}")
            outcome.assignedModel?.takeIf { it.isNotBlank() }?.let { donePayload.put("assignedModel", it) }
            outcome.assignedProvider?.takeIf { it.isNotBlank() }?.let { donePayload.put("assignedProvider", it) }
            ctx.emit("swarm_subtask_done", donePayload)
            SubtaskRunResult(
                subtask = subtask,
                subBranch = subBranch,
                worktreeDir = worktreeDir,
                success = true,
                committed = commit.committed,
                commitSha = commit.commitSha,
                changedFiles = commit.changedFiles,
                summary = outcome.summary.take(2_000),
                assignedModel = outcome.assignedModel?.takeIf { it.isNotBlank() },
                assignedProvider = outcome.assignedProvider?.takeIf { it.isNotBlank() },
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SubtaskRunResult(
                subtask = subtask,
                subBranch = subBranch,
                worktreeDir = worktreeDir,
                success = false,
                error = integrationTools.redactSensitiveText(t.message ?: t.javaClass.simpleName).take(500),
            )
        }
    }

    private fun changedPathsOf(
        tools: VpsLocalTools,
        worktreeDir: File,
        baseCommitSha: String = "",
    ): List<String> {
        // Working-tree changes via git status --porcelain -uall (tools root = sub worktree).
        val workingTree =
            runCatching { tools.runCommand(listOf("git", "status", "--porcelain", "-uall")) }
                .getOrNull()
                ?.takeIf { it.exitCode == 0 }
                ?.output
                ?.lineSequence()
                ?.mapNotNull { line -> if (line.length < 4) null else VpsLocalTools.normalizeChangedPath(line.substring(3)) }
                ?.filter { it.isNotBlank() && !VpsLocalTools.isExcludedToolOrCachePath(it) }
                ?.toList()
                .orEmpty()
        // Fall back to tools.changedPaths() only when status produced nothing (mock runners
        // may stub changedPaths but not status -uall); union keeps real-git correctness.
        val fromTools =
            if (workingTree.isEmpty()) {
                runCatching { tools.changedPaths() }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
        val committed =
            if (baseCommitSha.isNotBlank()) {
                runCatching { tools.runCommand(listOf("git", "diff", "--name-only", "$baseCommitSha..HEAD")) }
                    .getOrNull()
                    ?.takeIf { it.exitCode == 0 }
                    ?.output
                    ?.lineSequence()
                    ?.map { VpsLocalTools.normalizeChangedPath(it) }
                    ?.filter { it.isNotBlank() && !VpsLocalTools.isExcludedToolOrCachePath(it) }
                    ?.toList()
                    .orEmpty()
            } else {
                emptyList()
            }
        return (workingTree + fromTools + committed)
            .filter { it.isNotBlank() && !VpsLocalTools.isExcludedToolOrCachePath(it) }
            .distinct()
            .sorted()
    }

    private fun cleanupAll(
        spec: VpsJobSpec,
        results: List<SubtaskRunResult>,
        integrationTools: VpsLocalTools? = null,
    ) {
        for (r in results) {
            runCatching {
                // Mirror kilidi prepareSubWorktree ile aynı mirror üzerinden alınır;
                // integrationTools üzerinden temizlik root mirror'ını doğru çözer.
                val probe = integrationTools ?: VpsLocalTools(r.worktreeDir)
                probe.cleanupSubWorktree(spec.repo, r.worktreeDir, r.subBranch)
            }
        }
    }

    private fun emitFallback(
        ctx: VpsJobContext,
        reason: String,
        validation: SwarmValidationResult?,
        rescuedBranches: List<String> = emptyList(),
        failedSubtasks: List<String> = emptyList(),
    ) {
        val payload =
            JSONObject()
                .put("fallbackToSingleBranch", true)
                .put("reason", reason.take(1_000))
                .put("rescuedBranches", JSONArray(rescuedBranches))
                .put("failedSubtasks", JSONArray(failedSubtasks))
                .put("message", "swarm_fallback · $reason")
        if (validation != null) {
            payload.put("errors", JSONArray(validation.errors))
            payload.put("fallbackReason", validation.fallbackReason ?: JSONObject.NULL)
        }
        ctx.emit("swarm_fallback", payload)
    }

    companion object {
        /** Architect'e verilecek DAG üretim protokolü (yalnızca JSON nesnesi istenir). */
        const val ARCHITECT_DAG_PROTOCOL =
            "\n[GÖREV — PARALEL SWARM DAG] Görevi, dosya sahipliği ayrık 2..3 alt göreve böl. " +
                "Yalnızca tek JSON nesnesi yanıtla: {\"sharedInterfaceContract\":\"...\",\"subtasks\":[" +
                "{\"id\":\"a\",\"title\":\"...\",\"ownedPaths\":[\"core/...\"],\"moduleScope\":\"core\"," +
                "\"instructions\":\"...\",\"verifyCommand\":\"...\",\"dependsOn\":[]} ]," +
                "\"integrationVerifyCommand\":\"...\"}. " +
                "ownedPaths hiçbir alt görevde çakışmamalı (ebeveyn/çocuk dizin dahil); " +
                "app/coder.keystore, .github/workflows/*, docs/screenshots/* asla sahiplenilemez. " +
                "Temiz bölünemiyorsa subtasks alanını 1 elemanlı bırak (tek-dal fallback)."

        /** Alt dal adı: `<newBranch>-part-N` (N 1-tabanlı). Remote'a asla push edilmez. */
        fun subBranchName(
            newBranch: String,
            index: Int,
        ): String = "$newBranch-part-${index + 1}"

        /** Alt worktree dizin adı: `<jobId>-swarm-N`. */
        fun subWorktreeName(
            jobId: String,
            index: Int,
        ): String = "$jobId-swarm-${index + 1}"
    }
}
