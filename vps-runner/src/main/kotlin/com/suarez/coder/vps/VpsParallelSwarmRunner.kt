package com.suarez.coder.vps

import com.suarez.coder.swarm.SwarmDagPlan
import com.suarez.coder.swarm.SwarmSubtask
import com.suarez.coder.swarm.SwarmValidationResult
import com.suarez.coder.vps.swarm.SwarmBranchTask
import com.suarez.coder.vps.swarm.SwarmDagAuditor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
        /** Planlayıcının planı + repo dosya listesi; alt işçi repoyu baştan keşfetmesin diye. */
        val sharedContext: String = "",
        /** Sahiplenilen dosyaların başlangıç içeriği (sınırlı); ilk turlarda read_file gerekmez. */
        val ownedFileContents: String = "",
        /**
         * Sahiplik dışı bir yola yazma isteği: yol hiçbir kardeş alt görevin (henüz birleşmemiş)
         * sahipliğinde değilse bu alt göreve devredilir ve true döner. Varsayılan: devretme yok.
         */
        val claimPath: (String) -> Boolean = { false },
    ) {
        /** İşçi prompt'u: paylaşımlı sözleşme + alt görev talimatı + sahiplenilen yollar. */
        fun workerPrompt(): String =
            buildString {
                appendLine("Görev: ${spec.prompt.take(3_000)}")
                appendLine()
                if (sharedContext.isNotBlank()) {
                    appendLine(sharedContext.trim())
                    appendLine()
                }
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
                if (ownedFileContents.isNotBlank()) {
                    appendLine("[SAHİPLENDİĞİN DOSYALARIN GÜNCEL İÇERİĞİ]")
                    appendLine(ownedFileContents.trim())
                    appendLine()
                }
                appendLine(
                    "Hız kuralları: Repo listesi ve dosya içerikleri yukarıda; list_files ile repoyu baştan gezme, " +
                        "yalnızca gerçekten gereken ek dosyaları oku. Ortam kurmaya (paket yükleme, SDK, araç " +
                        "indirme) çalışma; derleme ortamı yoksa doğrulamayı atla ve bunu özetinde söyle. " +
                        "Görevin bir dosyası sahipliğinde yoksa yine de düzenleyebilirsin; başka bir alt görevin " +
                        "dosyasıysa araç seni durdurur.",
                )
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
        /** Okunan / düzenlenen dosyalar; başarısızlıkta devralan tek-dal işçisine aktarılır. */
        val notes: String = "",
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
        /** Alt görev bitmedi ama sahiplik içindeki yarım işi commit'lendi (kurtarılabilir). */
        val partial: Boolean = false,
        val notes: String = "",
    )

    /**
     * Alt görevler arası dosya sahipliği. Planın ownedPaths'i sabit; planlayıcının unuttuğu
     * yollar (ör. görevin kendi DAO dosyası) ilk isteyen alt göreve devredilir. Birleştirilmiş
     * bir alt görevin yolları, ondan sonra başlayan alt görevlerce devralınabilir.
     */
    internal class SwarmOwnership(
        private val subtasks: List<SwarmSubtask>,
    ) {
        private val merged = ConcurrentHashMap.newKeySet<String>()
        private val claims = ConcurrentHashMap<String, String>()
        private val clock = java.util.concurrent.atomic.AtomicLong()
        private val startedAt = ConcurrentHashMap<String, Long>()
        private val mergedAt = ConcurrentHashMap<String, Long>()

        /** The subtask's worktree was cut from the integration branch now. */
        fun markStarted(subtaskId: String) {
            startedAt[subtaskId] = clock.incrementAndGet()
        }

        fun markMerged(subtaskId: String) {
            merged += subtaskId
            mergedAt[subtaskId] = clock.incrementAndGet()
        }

        /**
         * A merged sibling's file may be taken over only by a subtask that started after that merge: one that was
         * already running edits the old version, and its merge then conflicts (field report: two subtasks changed
         * `WebViewFetchBridge.kt` and the swarm fell back after all three had finished).
         */
        private fun sawMergeOf(selfId: String, siblingId: String): Boolean {
            val started = startedAt[selfId] ?: return true
            val mergedSeq = mergedAt[siblingId] ?: return false
            return started > mergedSeq
        }

        fun claim(
            subtaskId: String,
            rawPath: String,
        ): Boolean {
            val self = subtasks.firstOrNull { it.id == subtaskId } ?: return false
            val path = SwarmDagPlan.normalizePath(rawPath)
            if (path.isBlank()) return false
            if (SwarmDagPlan.ownedPathViolations(listOf(path), self).isEmpty()) return true
            if (SwarmDagPlan.isRedLinePath(path)) return false
            val siblingOwner =
                subtasks.firstOrNull { other ->
                    other.id != subtaskId && SwarmDagPlan.ownedPathViolations(listOf(path), other).isEmpty()
                }
            if (siblingOwner != null && (siblingOwner.id !in merged || !sawMergeOf(subtaskId, siblingOwner.id))) return false
            val prev = claims.putIfAbsent(path, subtaskId)
            return prev == null || prev == subtaskId
        }

        /** Sahiplik + devralma sonrası hâlâ izinsiz kalan yollar. */
        fun violations(
            subtask: SwarmSubtask,
            changed: List<String>,
        ): List<String> = SwarmDagPlan.ownedPathViolations(changed, subtask).filterNot { claim(subtask.id, it) }

        fun claimedBy(subtaskId: String): List<String> =
            claims.entries
                .filter { it.value == subtaskId }
                .map { it.key }
                .sorted()
    }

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
        planContext: String = "",
    ): SwarmRunResult {
        val maxBranches = spec.clampedSwarmMaxBranches()
        val parsed = SwarmDagPlan.fromJsonOrNull(architectPlanJson)
        if (parsed == null) {
            val reason = "Architect DAG JSON'u ayrıştırılamadı; tek-dal akışına geri dönülüyor."
            emitFallback(ctx, reason, null)
            return SwarmRunResult(attempted = true, fallbackToSingleBranch = true, fallbackReason = reason)
        }
        val (plan, pathless) = parsed.withoutPathlessSubtasks()
        if (pathless.isNotEmpty()) {
            ctx.emit(
                "status",
                JSONObject().put(
                    "message",
                    "Swarm: dosyasız alt görev(ler) ${pathless.joinToString()} paralel daldan çıkarıldı; " +
                        "entegrasyon sonrası tek işçi bunları yapacak.",
                ),
            )
        }
        val validation = plan.validate(maxBranches)
        val audit =
            SwarmDagAuditor.audit(
                plan.subtasks.mapIndexed { index, subtask ->
                    SwarmBranchTask(
                        id = subtask.id,
                        branch = subBranchName(spec.newBranch, index),
                        dependsOn = subtask.dependsOn,
                        ownedFiles = subtask.ownedPaths,
                    )
                },
                maxBranches = maxBranches,
            )
        if (!audit.ok) {
            val reason =
                "Swarm DAG ön denetimi başarısız (${audit.violations.joinToString("; ").take(600)}); " +
                    "tek-dal akışına geri dönülüyor."
            ctx.emit(
                "swarm_dag_audit",
                audit.toJson()
                    .put("fallbackToSingleBranch", true)
                    .put("reason", reason),
            )
            emitFallback(ctx, reason, validation)
            return SwarmRunResult(
                attempted = true,
                fallbackToSingleBranch = true,
                fallbackReason = reason,
                validation = validation,
                plan = plan,
            )
        }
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

        val ownership = SwarmOwnership(ordered)
        val sharedContext = buildSharedContext(planContext, integrationTools)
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
        // P33c: hazır olma ve atlama kararları açık dependsOn + örtük modül bağımlılıklarına (swarm_plan
        // dalgalarıyla aynı kaynak) dayanır; yalnızca dependsOn'a bakmak dalgaları yok sayıyordu.
        val effectiveDeps: Map<String, List<String>> =
            SwarmDagPlan(plan.sharedInterfaceContract, ordered, plan.integrationVerifyCommand).effectiveDependencies()
        val waveIndexById: Map<String, Int> =
            waves.flatMapIndexed { wi, w -> w.map { it.id to wi } }.toMap()
        val dependentsById: Map<String, List<String>> =
            buildMap {
                for (s in ordered) {
                    for (dep in effectiveDeps[s.id].orEmpty()) {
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
                            commitShas = mapOf(result.subBranch to result.commitSha),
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
            if (result.subBranch in mergedNow && !result.partial) {
                mergedIds += result.subtask.id
                ownership.markMerged(result.subtask.id)
            }
            return result.subBranch in mergedNow
        }

        // Oluşturulan (ya da oluşturulmak üzere olan) alt worktree'ler; iptal/hata halinde finally'de temizlenir.
        val trackedWorktrees = ConcurrentHashMap<String, File>()

        fun untrack(subBranch: String) {
            trackedWorktrees.remove(subBranch)
        }

        try {
            coroutineScope {
                val pending = LinkedHashSet(ordered.map { it.id })
                val running = HashMap<String, kotlinx.coroutines.Deferred<SubtaskRunResult>>()

                // Dalga bariyeri: N. dalga alt görevleri, önceki dalgaların tümü sonuçlanıp (birleştirildi,
                // başarısız ya da atlandı) entegrasyon dalına işlenmeden başlamaz. Böylece N+1. dalga
                // worktree'leri (startRef = entegrasyon HEAD) N. dalganın dosyalarını görür.
                fun waveSettled(wave: Int): Boolean =
                    ordered.none { s ->
                        (waveIndexById[s.id] ?: Int.MAX_VALUE) < wave &&
                            (s.id in running || (s.id in pending && s.id !in skippedIds))
                    }

                fun readyIds(): List<String> =
                    ordered
                        .filter { subtask ->
                            subtask.id in pending &&
                                subtask.id !in skippedIds &&
                                effectiveDeps[subtask.id].orEmpty().all { it in mergedIds } &&
                                waveSettled(waveIndexById[subtask.id] ?: 0)
                        }.map { it.id }

                fun dispatchReady() {
                    while (running.size < maxBranches) {
                        val nextId = readyIds().firstOrNull() ?: break
                        val subtask = byId.getValue(nextId)
                        pending.remove(nextId)
                        ownership.markStarted(nextId)
                        val index = indexById[nextId] ?: 0
                        trackedWorktrees["${spec.newBranch}-part-${index + 1}"] =
                            File(workspacesRoot, "${ctx.jobId}-swarm-${index + 1}")
                        val startRef =
                            runCatching { integrationTools.resolveHeadSha(integrationTools.root) }
                                .getOrDefault("")
                                .takeIf { it.isNotBlank() } ?: spec.newBranch
                        val deferred =
                            async(Dispatchers.IO) {
                                runSubtask(
                                    ctx,
                                    spec,
                                    plan,
                                    subtask,
                                    index,
                                    integrationTools,
                                    startRef,
                                    ownership,
                                    sharedContext,
                                )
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
                            ownership.violations(result.subtask, result.changedFiles).isEmpty()
                    if (clean) {
                        mergeCleanResult(result)
                        runCatching { cleanupAll(spec, listOf(result), integrationTools) }
                        untrack(result.subBranch)
                    } else {
                        // Yarım kalan ama sahiplik içindeki iş atılmaz: entegrasyon dalına alınır,
                        // tek-dal işçisi sıfırdan başlamak yerine kalanını bitirir.
                        // Sahiplik dışı düzenleme içeren kısmi iş asla birleştirilmez.
                        if (result.partial && result.committed &&
                            ownership.violations(result.subtask, result.changedFiles).isEmpty()
                        ) {
                            runCatching { mergeCleanResult(result) }
                        }
                        runCatching { cleanupAll(spec, listOf(result), integrationTools) }
                        untrack(result.subBranch)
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
        } finally {
            // İptal (CancellationException/StopException) dahil hiçbir yolda git worktree sızmasın.
            if (trackedWorktrees.isNotEmpty()) {
                withContext(NonCancellable) {
                    for ((branch, dir) in trackedWorktrees.entries.toList()) {
                        runCatching { integrationTools.cleanupSubWorktree(spec.repo, dir, branch) }
                        trackedWorktrees.remove(branch)
                    }
                }
            }
        }

        val orderedResults = ordered.mapNotNull { results[it.id] }
        // rescuedBranches paralel merge sırasına göre eklenir; sonuçta DAG sırasına göre
        // deterministik sıralanır (testler ve SSE tüketicileri kararlı sıra bekler).
        val rescuedSnapshot =
            synchronized(rescuedLock) {
                // Dal adı "<newBranch>-part-<index+1>"; index, ordered (topolojik) sıradaki konumdur.
                fun branchOrder(branch: String): Int = branch.substringAfterLast("-part-", "").toIntOrNull()?.minus(1) ?: Int.MAX_VALUE
                rescuedBranches.distinct().sortedBy { branchOrder(it) }
            }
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
        ownership: SwarmOwnership = SwarmOwnership(listOf(subtask)),
        sharedContext: String = "",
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
            val ownedContents = withContext(Dispatchers.IO) { ownedFileContents(worktreeDir, subtask) }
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
                        sharedContext = sharedContext,
                        ownedFileContents = ownedContents,
                        claimPath = { path -> ownership.claim(subtask.id, path) },
                    ),
                )
            if (!outcome.success) {
                salvagePartial(ctx, integrationTools, tools, worktreeDir, baseCommitSha, subtask, subBranch, index, ownership, outcome)
                    ?.let { return it }
                return SubtaskRunResult(
                    subtask = subtask,
                    subBranch = subBranch,
                    worktreeDir = worktreeDir,
                    success = false,
                    error = outcome.error.ifBlank { outcome.summary }.take(500),
                    summary = outcome.summary.take(2_000),
                    assignedModel = outcome.assignedModel?.takeIf { it.isNotBlank() },
                    assignedProvider = outcome.assignedProvider?.takeIf { it.isNotBlank() },
                    notes = outcome.notes.take(1_500),
                )
            }
            // Sahiplik guard'ı: commit öncesi değişen dosyalar ownedPaths (veya devralınan yollar) içinde olmalı.
            val changed = changedPathsOf(tools, worktreeDir, baseCommitSha)
            val violations = ownership.violations(subtask, changed)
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

    /**
     * Başarısız alt işçinin sahiplik içindeki değişikliklerini alt dala commit'ler.
     * Sahiplik dışı değişiklik varsa ya da değişiklik yoksa null döner (eski davranış).
     */
    private suspend fun salvagePartial(
        ctx: VpsJobContext,
        integrationTools: VpsLocalTools,
        tools: VpsLocalTools,
        worktreeDir: File,
        baseCommitSha: String,
        subtask: SwarmSubtask,
        subBranch: String,
        index: Int,
        ownership: SwarmOwnership,
        outcome: SubWorkerOutcome,
    ): SubtaskRunResult? {
        val changed = runCatching { changedPathsOf(tools, worktreeDir, baseCommitSha) }.getOrDefault(emptyList())
        if (changed.isEmpty() || ownership.violations(subtask, changed).isNotEmpty()) return null
        val commit =
            runCatching {
                withContext(Dispatchers.IO) {
                    integrationTools.commitSubWorktreeChanges(
                        worktreeDir,
                        "swarm(${subtask.id}, yarım): ${subtask.title.take(70)}",
                        baseCommitSha = baseCommitSha,
                    )
                }
            }.getOrNull() ?: return null
        if (!commit.committed) return null
        ctx.emit(
            "swarm_subtask_partial",
            JSONObject()
                .put("subtaskId", subtask.id)
                .put("branch", subBranch)
                .put("branchIndex", index)
                .put("changedFiles", JSONArray(commit.changedFiles))
                .put("message", "Swarm alt görevi yarım kaldı · ${subtask.id} · yarım iş kurtarıldı (${commit.changedFiles.size} dosya)"),
        )
        return SubtaskRunResult(
            subtask = subtask,
            subBranch = subBranch,
            worktreeDir = worktreeDir,
            success = false,
            committed = true,
            commitSha = commit.commitSha,
            changedFiles = commit.changedFiles,
            error = outcome.error.ifBlank { outcome.summary }.take(500),
            summary = outcome.summary.take(2_000),
            assignedModel = outcome.assignedModel?.takeIf { it.isNotBlank() },
            assignedProvider = outcome.assignedProvider?.takeIf { it.isNotBlank() },
            partial = true,
            notes = outcome.notes.take(1_500),
        )
    }

    private fun buildSharedContext(
        planContext: String,
        integrationTools: VpsLocalTools,
    ): String {
        val listing =
            runCatching { integrationTools.listFiles(".", maxResults = SHARED_LIST_MAX_FILES) }
                .getOrDefault("")
                .take(SHARED_LIST_MAX_CHARS)
        return buildString {
            if (planContext.isNotBlank()) {
                appendLine("[PLANLAYICININ PLANI]")
                appendLine(planContext.trim().take(SHARED_PLAN_MAX_CHARS))
                appendLine()
            }
            if (listing.isNotBlank() && !listing.startsWith("Dosya yok") && !listing.startsWith("Dizin bulunamadı")) {
                appendLine("[REPO DOSYALARI]")
                appendLine(listing.trim())
            }
        }.trim()
    }

    /** Sahiplenilen yolların başlangıç içeriği: dosya → içerik, dizin → içindeki dosyalar. */
    internal fun ownedFileContents(
        worktreeDir: File,
        subtask: SwarmSubtask,
    ): String {
        val root = runCatching { worktreeDir.canonicalFile }.getOrNull() ?: return ""
        val out = StringBuilder()
        for (raw in subtask.ownedPaths) {
            if (out.length >= OWNED_CONTENT_MAX_TOTAL) break
            val rel = SwarmDagPlan.normalizePath(raw)
            if (rel.isBlank() || SwarmDagPlan.isRedLinePath(rel)) continue
            val f = runCatching { File(root, rel).canonicalFile }.getOrNull() ?: continue
            if (!f.path.startsWith(root.path + File.separator)) continue
            if (f.isFile) {
                if (f.length() > OWNED_FILE_MAX_BYTES) {
                    out.append("--- $rel (").append(f.length()).append(" bayt; büyük, read_file ile oku)\n")
                    continue
                }
                val text = runCatching { f.readText() }.getOrNull() ?: continue
                if (text.indexOf('\u0000') >= 0) continue
                val budget = (OWNED_CONTENT_MAX_TOTAL - out.length).coerceAtMost(OWNED_FILE_MAX_CHARS)
                if (budget <= 200) break
                out.append("--- ").append(rel).append('\n')
                out.append(text.take(budget))
                if (text.length > budget) out.append("\n… (kısaltıldı; devamı için read_file)")
                out.append('\n')
            } else if (f.isDirectory) {
                val files =
                    f
                        .walkTopDown()
                        .onEnter { it.name !in setOf(".git", "build", ".gradle", "node_modules", ".kotlin") }
                        .filter { it.isFile }
                        .take(40)
                        .map { it.relativeTo(root).invariantSeparatorsPath }
                        .toList()
                out
                    .append("--- ")
                    .append(rel)
                    .append("/ (dizin): ")
                    .append(files.joinToString(", "))
                    .append('\n')
            } else {
                out.append("--- ").append(rel).append(" (henüz yok; oluşturulacak)\n")
            }
        }
        return out.toString().take(OWNED_CONTENT_MAX_TOTAL)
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
        internal const val SHARED_LIST_MAX_FILES = 400
        internal const val SHARED_LIST_MAX_CHARS = 10_000
        internal const val SHARED_PLAN_MAX_CHARS = 5_000
        internal const val OWNED_FILE_MAX_BYTES = 200_000L
        internal const val OWNED_FILE_MAX_CHARS = 12_000
        internal const val OWNED_CONTENT_MAX_TOTAL = 30_000

        /** Architect'e verilecek DAG üretim protokolü (yalnızca JSON nesnesi istenir). */
        const val ARCHITECT_DAG_PROTOCOL =
            "\n[GÖREV — PARALEL SWARM DAG] Görevi, dosya sahipliği ayrık 2..3 alt göreve böl. " +
                "Yalnızca tek JSON nesnesi yanıtla: {\"sharedInterfaceContract\":\"...\",\"subtasks\":[" +
                "{\"id\":\"a\",\"title\":\"...\",\"ownedPaths\":[\"core/...\"],\"moduleScope\":\"core\"," +
                "\"instructions\":\"...\",\"verifyCommand\":\"...\",\"dependsOn\":[]} ]," +
                "\"integrationVerifyCommand\":\"...\"}. " +
                "ownedPaths hiçbir alt görevde çakışmamalı (ebeveyn/çocuk dizin dahil); " +
                "ownedPaths yalnızca verilen repo listesindeki gerçek yollar ya da yeni oluşturulacak dosyalar olsun ve " +
                "alt görevin dokunacağı HER dosyayı kapsasın (DAO, model, test, kaynak dosyaları dahil); " +
                "alt görevleri birbirine bağımlı zincir yapma, mümkün olduğunca aynı anda koşabilsinler; " +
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
