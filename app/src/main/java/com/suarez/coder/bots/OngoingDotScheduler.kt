package com.suarez.coder.bots

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.GitHubActionsBackend
import com.suarez.coder.execution.HotSandboxBackend
import com.suarez.coder.execution.defaultSandboxHttp
import com.suarez.coder.notifications.CoderMissionNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.TimeUnit

data class OngoingDotJob(
    val id: String = "dot-" + UUID.randomUUID().toString().take(8),
    val title: String,
    val prompt: String,
    val targetBotId: String = ResearcherBotProfile.BOT_ID,
    val repo: String = "",
    val hourOfDay: Int = 3,
    val minute: Int = 0,
    val intervalHours: Long = 24L,
    val enabled: Boolean = true,
    val lastRunAt: Long = 0L,
    val lastSummary: String = "",
) {
    fun sanitized(): OngoingDotJob = copy(
        title = title.trim().ifBlank { "Sürekli Görev" },
        prompt = prompt.trim().ifBlank { "Repo sağlık ve güncel teknoloji kontrolü yap." },
        hourOfDay = hourOfDay.coerceIn(0, 23),
        minute = minute.coerceIn(0, 59),
        intervalHours = intervalHours.coerceIn(1L, 168L),
    )

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("prompt", prompt)
        .put("targetBotId", targetBotId)
        .put("repo", repo)
        .put("hourOfDay", hourOfDay)
        .put("minute", minute)
        .put("intervalHours", intervalHours)
        .put("enabled", enabled)
        .put("lastRunAt", lastRunAt)
        .put("lastSummary", lastSummary)

    companion object {
        fun fromJson(obj: JSONObject): OngoingDotJob? {
            val id = obj.optString("id").trim()
            if (id.isBlank()) return null
            return OngoingDotJob(
                id = id,
                title = obj.optString("title", "Sürekli Görev"),
                prompt = obj.optString("prompt", ""),
                targetBotId = obj.optString("targetBotId", ResearcherBotProfile.BOT_ID),
                repo = obj.optString("repo", ""),
                hourOfDay = obj.optInt("hourOfDay", 3),
                minute = obj.optInt("minute", 0),
                intervalHours = obj.optLong("intervalHours", 24L),
                enabled = obj.optBoolean("enabled", true),
                lastRunAt = obj.optLong("lastRunAt", 0L),
                lastSummary = obj.optString("lastSummary", ""),
            ).sanitized()
        }
    }
}

class OngoingDotStore(private val file: File) {
    private val _stream = MutableStateFlow<List<OngoingDotJob>>(emptyList())
    val stream: StateFlow<List<OngoingDotJob>> = _stream.asStateFlow()

    init {
        _stream.value = all()
    }

    @Synchronized
    fun all(): List<OngoingDotJob> {
        if (!file.exists() || file.length() == 0L) {
            val seeded = defaultJobs()
            writeAll(seeded)
            return seeded
        }
        val parsed = runCatching {
            val arr = JSONArray(file.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { OngoingDotJob.fromJson(it) }?.let { add(it) }
                }
            }
        }.getOrElse { emptyList() }
        if (parsed.isEmpty()) {
            val seeded = defaultJobs()
            writeAll(seeded)
            return seeded
        }
        return parsed
    }

    @Synchronized
    fun upsert(job: OngoingDotJob): OngoingDotJob {
        val safe = job.sanitized()
        val list = all().toMutableList()
        val idx = list.indexOfFirst { it.id == safe.id }
        if (idx >= 0) list[idx] = safe else list.add(safe)
        writeAll(list)
        return safe
    }

    @Synchronized
    fun delete(jobId: String): Boolean {
        val current = all()
        val next = current.filterNot { it.id == jobId }
        if (next.size == current.size) return false
        writeAll(next)
        return true
    }

    private fun writeAll(jobs: List<OngoingDotJob>) {
        file.parentFile?.mkdirs()
        val arr = JSONArray()
        jobs.forEach { arr.put(it.sanitized().toJson()) }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(arr.toString(2))
        if (!tmp.renameTo(file)) {
            file.writeText(arr.toString(2))
            tmp.delete()
        }
        _stream.value = jobs
    }

    companion object {
        fun defaultJobs(): List<OngoingDotJob> = listOf(
            OngoingDotJob(
                id = "dot-nightly-research",
                title = "Gece 03:00 Teknoloji & Literatür Taraması",
                prompt = "Son 30 günün Android/Kotlin/AI geliştirici gündemini tara, doğrulanmış URL ve tarihlerle Araştırma Raporu bırak.",
                targetBotId = ResearcherBotProfile.BOT_ID,
                hourOfDay = 3,
                minute = 0,
                intervalHours = 24L,
                enabled = true,
            ),
            OngoingDotJob(
                id = "dot-daily-repo-health",
                title = "Günlük Repo Sağlık Kontrolü",
                prompt = "Aktif repoda son CI durumunu, açık hataları ve bağımlılık sağlığını kontrol et; taslak özet raporu bırak.",
                targetBotId = "template-ci-bug-fixer",
                hourOfDay = 8,
                minute = 30,
                intervalHours = 24L,
                enabled = false,
            ),
        )
    }
}

/**
 * ChatGPT Dots: WorkManager tabanlı sürekli / gece görev zamanlayıcısı.
 * NetworkType.CONNECTED + pil/uyku dostu kısıtlarla PeriodicWorkRequest kurar;
 * çalışma anında Sıcak VPS uyuyorsa Cloud Run `wakeUrl` ile uyandırır ve rapor bırakır.
 */
object OngoingDotScheduler {

    const val UNIQUE_PREFIX = "ongoing-dot-"
    const val KEY_JOB_ID = "job_id"

    fun store(context: Context): OngoingDotStore =
        OngoingDotStore(File(context.filesDir, "bots/ongoing_dots.json"))

    fun constraints(): Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .setRequiresBatteryNotLow(true)
        .build()

    fun computeInitialDelayMillis(
        hourOfDay: Int,
        minute: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Long {
        val now = Calendar.getInstance().apply { timeInMillis = nowMs }
        val next = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, hourOfDay.coerceIn(0, 23))
            set(Calendar.MINUTE, minute.coerceIn(0, 59))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now.timeInMillis) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return (next.timeInMillis - now.timeInMillis).coerceAtLeast(60_000L)
    }

    fun buildPeriodicRequest(
        job: OngoingDotJob,
        nowMs: Long = System.currentTimeMillis(),
    ): PeriodicWorkRequest {
        val safe = job.sanitized()
        val delayMs = computeInitialDelayMillis(safe.hourOfDay, safe.minute, nowMs)
        return PeriodicWorkRequestBuilder<OngoingDotWorker>(safe.intervalHours, TimeUnit.HOURS)
            .setConstraints(constraints())
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(KEY_JOB_ID to safe.id))
            .addTag(UNIQUE_PREFIX + safe.id)
            .build()
    }

    fun scheduleJob(context: Context, job: OngoingDotJob) {
        val wm = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return
        val name = UNIQUE_PREFIX + job.id
        if (!job.enabled) {
            runCatching { wm.cancelUniqueWork(name) }
            return
        }
        val req = buildPeriodicRequest(job)
        runCatching {
            wm.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.UPDATE, req)
        }
    }

    fun scheduleAll(context: Context) {
        store(context).all().forEach { job -> scheduleJob(context, job) }
    }

    fun cancelJob(context: Context, jobId: String) {
        val wm = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return
        runCatching { wm.cancelUniqueWork(UNIQUE_PREFIX + jobId) }
    }

    fun runNow(context: Context, jobId: String) {
        val wm = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return
        val req = OneTimeWorkRequestBuilder<OngoingDotWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(workDataOf(KEY_JOB_ID to jobId))
            .build()
        runCatching {
            wm.enqueueUniqueWork("${UNIQUE_PREFIX}now-$jobId", ExistingWorkPolicy.REPLACE, req)
        }
    }
}

class OngoingDotWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val settings = Settings(ctx)
        val dotStore = OngoingDotScheduler.store(ctx)
        val profileStore = BotProfileStore(File(ctx.filesDir, "bot_profiles.json"))
        val queueStore = BotQueueStore(File(ctx.filesDir, "bot_queue.json"))
        val mailbox = DurableMailbox(File(ctx.filesDir, "bots/mailbox.json"))
        val reportStore = ResearchReportStore(File(ctx.filesDir, "bots/research_reports.json"))

        val requestedId = inputData.getString(OngoingDotScheduler.KEY_JOB_ID).orEmpty()
        val jobs = dotStore.all().filter {
            if (requestedId.isNotBlank()) it.id == requestedId else it.enabled
        }
        if (jobs.isEmpty()) return Result.success()

        // Wake Hot VPS via Cloud Run wakeUrl if configured and sleeping.
        var vpsAwake = false
        if (settings.sandboxUrl.isNotBlank()) {
            val hot = HotSandboxBackend(
                baseUrl = settings.sandboxUrl,
                token = settings.sandboxToken,
                http = defaultSandboxHttp(),
                fallback = GitHubActionsBackend(),
                wakeUrl = settings.sandboxWakeUrl,
            )
            vpsAwake = runCatching { hot.wakeIfNeeded() }.getOrDefault(false)
            if (vpsAwake) {
                val syncRes = runCatching { hot.syncResearchSkills() }.getOrNull()
                if (syncRes != null && syncRes.ok && syncRes.skills.isNotEmpty()) {
                    ResearchSkillLoader(File(ctx.filesDir, "bots/research_skills"))
                        .replaceIndex(syncRes.skills)
                }
            }
        }

        val bots = profileStore.all()
        val repo = settings.contextRepo.ifBlank { settings.defaultRepo }
        val executedSummaries = mutableListOf<String>()

        jobs.forEach { job ->
            val targetRepo = job.repo.ifBlank { repo }
            val result = BotEventTrigger.dispatch(
                event = BotEventTrigger.TriggerEvent.ScheduledTick(
                    jobId = job.id,
                    title = job.title,
                    prompt = job.prompt,
                    repo = targetRepo,
                    targetBotId = job.targetBotId,
                ),
                bots = bots,
                queueStore = queueStore,
                mailbox = mailbox,
            )
            val vpsNote = if (settings.sandboxUrl.isNotBlank()) {
                if (vpsAwake) "VPS uyandırıldı" else "VPS uyanmadı (yerel/GH fallback)"
            } else "GitHub modu"
            val summary = "${job.title}: ${result.reason} ($vpsNote)"
            executedSummaries += summary
            dotStore.upsert(
                job.copy(
                    lastRunAt = System.currentTimeMillis(),
                    lastSummary = summary,
                ),
            )
            if (job.targetBotId == ResearcherBotProfile.BOT_ID) {
                val rep = ResearchReport(
                    title = "${job.title} Raporu",
                    query = job.prompt,
                    summary = summary,
                    findingsMarkdown = "Zamanlı görev çalıştırıldı ($vpsNote). Görev ID: ${result.mission?.missionId ?: "-"}",
                    sourceUrls = listOf(ResearchSkillLoader.REPO_LAST30DAYS, ResearchSkillLoader.REPO_SCIENTIFIC),
                    confidence = if (vpsAwake) "YÜKSEK" else "ORTA",
                )
                reportStore.save(rep)
                val bridge = com.suarez.coder.evolution.ResearchToEvolutionBridge(
                    queueFile = com.suarez.coder.evolution.ResearchToEvolutionBridge.defaultFile(File(ctx.filesDir, "evolution")),
                    semanticHub = com.suarez.coder.memory.MemoryRuntime.semanticMemoryHub(ctx),
                )
                runCatching { bridge.enqueueFromReport(rep) }
            }
        }

        // Gece zamanlı görevinde bileşik öz-gelişim döngüsünü izole evo/* dalında ücretsiz/ucuz havuzla koştur
        // (MAP-Elites çaprazlama, Curriculum L1→L2→L3 zorluk artırımı ve Uyku Konsolidasyonu dahil)
        val evoEngine = com.suarez.coder.evolution.EvolutionEngine(ctx, settings)
        val evoSummary = runCatching { evoEngine.runCompoundingCycle() }.getOrDefault("")
        if (evoSummary.isNotBlank()) executedSummaries += "Evrim: $evoSummary"

        // Uyku Konsolidasyonu: Dispatchers.IO üzerinde ders & playbook vektörlerini sıkıştır ve özetle
        val consolidationStats = runCatching {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                evoEngine.memoryConsolidator.stats(com.suarez.coder.memory.MemoryRuntime.multimodal(ctx))
            }
        }.getOrNull()
        val mapOccupancy = runCatching { evoEngine.mapElitesArchive.occupancyStats() }.getOrNull()
        val cacheStats = runCatching { com.suarez.coder.memory.MemoryRuntime.semanticDecisionCache(ctx).stats() }.getOrNull()
        val lineageNodes = runCatching { evoEngine.lineageArchive.allNodesBlocking() }.getOrDefault(emptyList())
        val metaPending = runCatching { evoEngine.metaController.pendingMetaCandidates() }.getOrDefault(emptyList())
        val alphaRecords = runCatching { evoEngine.createAlphaEvolveRunner().allRecordsBlocking().values.toList() }.getOrDefault(emptyList())
        val expCardsCount = runCatching { evoEngine.experienceHub.allCardsBlocking().size }.getOrDefault(0)

        val pendingWinners = runCatching {
            evoEngine.createParetoGate().pendingWinnerCandidates()
        }.getOrDefault(emptyList())

        if (settings.proactiveBriefingEnabled && (executedSummaries.isNotEmpty() || pendingWinners.isNotEmpty() || metaPending.isNotEmpty() || alphaRecords.isNotEmpty())) {
            val hub = com.suarez.coder.memory.MemoryRuntime.semanticMemoryHub(ctx)
            val rawCard = ProactiveBriefingEngine.buildBriefing(
                missions = queueStore.all(),
                researchReports = reportStore.all(),
                roomMessages = mailbox.inbox("user", unackedOnly = true),
                evolutionCandidates = pendingWinners,
                metaEvolutionCandidates = metaPending,
                alphaEvolveRecords = alphaRecords,
                consolidationSummary = consolidationStats?.takeIf { it.activePrinciples > 0 || it.supersededItems > 0 }?.let {
                    "Uyku Konsolidasyonu: ${it.activePrinciples} aktif / ${it.supersededItems} superseded prensip (${it.universalPrinciples} evrensel)"
                },
                mapElitesSummary = mapOccupancy?.takeIf { it.filledCells > 0 }?.let {
                    "MAP-Elites Izgara: ${it.filledCells}/${it.totalCells} (%${it.occupancyPercent} doluluk)"
                },
                velocityHighlight = cacheStats?.takeIf { it.totalLookups > 0 }?.let {
                    "0-Token Önbellek İsabeti: %${it.hitRatePercent} (${it.cacheHits}/${it.totalLookups})"
                },
                lineageSummary = lineageNodes.takeIf { it.isNotEmpty() }?.let {
                    "Darwin Soy Ağacı: ${it.size} düğüm · Meta-Tur #${evoEngine.metaController.currentRoundCount()}"
                },
                crossPollinationCount = expCardsCount,
            )
            val dedupedEvo = runCatching {
                hub.deduplicateEvidenceCards(
                    repoKey = settings.contextRepo.ifBlank { settings.defaultRepo },
                    cards = rawCard.evolutionCards,
                )
            }.getOrDefault(rawCard.evolutionCards)
            val card = rawCard.copy(evolutionCards = dedupedEvo)
            CoderMissionNotification.notifyBriefing(
                ctx,
                card.title,
                card.compactSummary + (executedSummaries.firstOrNull()?.let { "\n$it" } ?: ""),
            )
        }

        return Result.success()
    }
}
