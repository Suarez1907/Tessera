package com.suarez.coder.vps

import com.suarez.coder.vps.llm.Picture
import com.suarez.coder.vps.llm.UserMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bellek içi iş kaydı: SSE olay günlüğü (artan `id`), `Last-Event-ID` tekrar oynatma,
 * `pause` / `resume` / `cancel` durumu ve terminal olay guaranteesi.
 * Olaylar isteğe bağlı olarak [VpsJobEventStore] ile NDJSON olarak diske yazılır;
 * token'lar hiçbir olay gövdesine konmaz.
 */
class VpsJobRegistry(
    private val maxTerminalJobs: Int = MAX_TERMINAL_JOBS,
    private val store: VpsJobStore? = null,
    val eventStore: VpsJobEventStore? = store?.let { VpsJobEventStore.forStoreDir(it.storageDir) },
    /**
     * Called after each lifecycle transition is persisted: create, pause, resume, terminal finish, and any explicit
     * [notifyLifecycleChanged]. A failing listener is logged and never reaches the job.
     */
    private val onLifecycleChanged: ((Job) -> Unit)? = null,
    private val serverSecrets: List<String> = emptyList(),
) {
    /** What the workers looked at. Null without a [store], since nobody could ask for it later. */
    internal val pictures: JobPictures? = store?.let { JobPictures(File(it.storageDir, "pictures")) }

    companion object {
        const val MAX_TERMINAL_JOBS = 50
        internal const val PAUSE_TIMEOUT_NANOS = 30L * 60 * 1_000_000_000

        /** `GET /v2/jobs` varsayılan liste boyutu (P6: kalıcı geçmiş, 3'lük cap YOK). */
        const val MAX_LAST_ERROR_CHARS = 300
        const val DEFAULT_JOBS_LIST_LIMIT = 100

        /**
         * `GET /v2/jobs?limit=N` üst sınırı. P6 ile artık "hard cap" değildir:
         * `limit=0` TÜM kalıcı geçmişi döner; pozitif limitler yalnızca liste boyutunu seçer.
         */
        const val MAX_JOBS_LIST_LIMIT = 1000

        /** `promptPreview` en fazla bu kadar karakter; redaksiyondan SONRA kırpılır. */
        const val MAX_PROMPT_PREVIEW_CHARS = 160
        const val MAX_IN_MEMORY_EVENTS = 2_000

        /** The events with what the model says to the user. */
        private val REPLIES = setOf("assistant", "completed", "done")
        const val MAX_IN_MEMORY_EVENT_CHARS = 2 * 1024 * 1024
    }

    data class StoredEvent(val id: Long, val type: String, val data: String, val terminal: Boolean)

    class Job(
        val id: String,
        val spec: VpsJobSpec,
        private val onEvent: ((StoredEvent) -> Unit)? = null,
        private val serverSecrets: List<String> = emptyList(),
    ) {
        val monitor = Object()
        val events = ArrayList<StoredEvent>()
        private var nextId = 1L
        private var eventChars = 0

        private fun secrets(): List<String> =
            serverSecrets + listOf(spec.githubToken, spec.apiKey) +
                spec.bindings.map { it.apiKey } + spec.freeTierPool.map { it.apiKey }

        val promptPreview: String = VpsOutputRedactor.text(spec.prompt, secrets())
            .replace(Regex("\\s+"), " ").trim().take(MAX_PROMPT_PREVIEW_CHARS)

        /** İşin oluşturulma (kuyruğa giriş) anı; `GET /v2/jobs` listesini newest-first sıralar. */
        val createdAtMs: Long = System.currentTimeMillis()

        /** İş kuyruktan çıkıp çalışmaya başladığı an; başlamadıysa 0. */
        @Volatile
        var startedAtMs: Long = 0L
            private set

        /** Terminal olayın yazıldığı an; iş bitmediyse 0. */
        @Volatile
        var finishedAtMs: Long = 0L
            private set

        @Volatile
        var status: String = "queued"

        @Volatile
        var terminal: Boolean = false

        val paused = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        @Volatile
        internal var pauseStartedNanos = 0L
        internal var scheduler: VpsJobScheduler? = null

        /** Tells which paths of a server the project names. Null hides them all. */
        @Volatile
        internal var projectPaths: ProjectPaths? = null

        /** What the model is writing right now. */
        val live = LiveReply(monitor, { VpsOutputRedactor.text(it, secrets(), projectPaths?.writtenIn(it).orEmpty()) })

        /** Messages the user sent while the job runs; the worker reads them at the start of its next turn. */
        val inbox = java.util.concurrent.ConcurrentLinkedQueue<UserMessage>()

        @Volatile
        var coroutine: kotlinx.coroutines.Job? = null

        /** Terminal olayın zengin payload'ı (rapor/maliyet alanları); iş bitmediyse null. */
        @Volatile
        var terminalPayload: JSONObject? = null

        /** İş kuyruktan çıkıp çalışmaya başladı mı; kuyruktaki iş "resume" ile "running" görünmez. */
        @Volatile
        var started: Boolean = false

        fun initializeNextEventId(id: Long) {
            synchronized(monitor) {
                if (events.isEmpty()) nextId = id.coerceAtLeast(1L)
            }
        }

        /** Kuyruktan çıkan iş: duraklatılmışsa "paused" kalır, değilse "running". */
        fun markStarted() {
            started = true
            if (startedAtMs == 0L) startedAtMs = System.currentTimeMillis()
            status = if (paused.get()) "paused" else "running"
        }

        /** Lets [payload] show the paths that the project names, when it is something the model says to the user. It asks git, so not under [monitor]. */
        internal fun showProjectPaths(
            type: String,
            payload: JSONObject,
        ) {
            if (type !in REPLIES) return
            val said = listOf("answer", "message", "summary").joinToString("\n") { payload.optString(it) }
            val shown = projectPaths?.namedIn(said).orEmpty()
            if (shown.isNotEmpty()) payload.put(VpsOutputRedactor.PROJECT_PATHS, JSONArray(shown))
        }

        /** Olayı günlüğe ekler ve bekleyen SSE istemcilerini uyandırır. Terminal sonrası olay kabul edilmez. */
        fun emit(type: String, payload: JSONObject = JSONObject(), isTerminal: Boolean = false): StoredEvent? {
            if (!isTerminal) showProjectPaths(type, payload)
            synchronized(monitor) {
                if (terminal) return null
                var body = VpsOutputRedactor.json(payload, secrets())
                body.put("type", type)
                if (!body.has("status")) body.put("status", status)
                if (!body.has("ts")) body.put("ts", System.currentTimeMillis())
                if (isTerminal) body.put("terminal", true)
                if (body.optString("message").isBlank()) {
                    val fallback =
                        body.optString("summary").takeIf { it.isNotBlank() }
                            ?: formatFallbackMessage(type, body)
                            ?: type.ifBlank { "event" }
                    body.put("message", fallback)
                }
                if (body.toString().length > MAX_IN_MEMORY_EVENT_CHARS) {
                    body = JSONObject().put("type", type).put("status", status)
                        .put("ts", System.currentTimeMillis()).put("message", "Event payload omitted: too large")
                    if (isTerminal) body.put("terminal", true)
                }
                val evt = StoredEvent(nextId++, type, body.toString(), isTerminal)
                events += evt
                eventChars += evt.data.length
                while (events.size > MAX_IN_MEMORY_EVENTS || eventChars > MAX_IN_MEMORY_EVENT_CHARS) {
                    eventChars -= events.removeAt(0).data.length
                }
                onEvent?.let { persistFn ->
                    runCatching { persistFn(evt) }.onFailure {
                        System.err.println("[vps-job-event-store] emit persist atlandı: ${it.javaClass.simpleName}")
                    }
                }
                if (isTerminal) {
                    terminal = true
                    if (finishedAtMs == 0L) finishedAtMs = System.currentTimeMillis()
                }
                monitor.notifyAll()
                return evt
            }
        }

        fun eventsAfter(lastId: Long): List<StoredEvent> = synchronized(monitor) {
            events.filter { it.id > lastId }
        }

        private fun formatFallbackMessage(type: String, body: JSONObject): String? {
            return when (type.lowercase()) {
                "tool" -> {
                    val tool = body.optString("tool").ifBlank { "tool" }
                    val arg = if (tool.trim() == "run_shell") {
                        body.optString("command").ifBlank { body.optString("path") }
                    } else {
                        body.optString("path")
                    }
                    val step = body.optInt("step", -1)
                    if (step > 0) {
                        VpsWheelJobRunner.formatToolMessage(step, tool, arg)
                    } else {
                        val target = if (tool.trim() == "run_shell") {
                            VpsWheelJobRunner.formatShellPreview(arg)
                        } else {
                            arg.trim().substringAfterLast('/').take(60)
                        }
                        if (target.isNotBlank()) "$tool($target)" else tool
                    }
                }
                "step" -> {
                    val step = body.optInt("step", -1)
                    val label = body.optString("tool").ifBlank { body.optString("stage") }.ifBlank { body.optString("name") }
                    when {
                        step > 0 && label.isNotBlank() -> "Adım $step · $label"
                        step > 0 -> "Adım $step"
                        label.isNotBlank() -> label
                        else -> null
                    }
                }
                "stage" -> {
                    val stage = body.optString("stage").ifBlank { body.optString("gear") }.ifBlank { body.optString("name") }
                    if (stage.isNotBlank()) "$stage · Hazır" else null
                }
                "gear" -> {
                    val gear = body.optString("gear")
                    if (gear.isNotBlank()) "$gear · Hazır" else null
                }
                else -> null
            }
        }
    }

    val jobs = ConcurrentHashMap<String, Job>()
    private val terminalLock = Any()
    private val terminalOrder = ArrayDeque<String>()

    fun create(spec: VpsJobSpec, jobId: String): Job {
        evictOldestTerminalJobs()
        val job =
            Job(
                id = jobId,
                spec = spec,
                onEvent = eventStore?.let { es -> { evt -> es.append(jobId, evt.id, evt.type, evt.data) } },
                serverSecrets = serverSecrets,
            ).apply {
                initializeNextEventId(eventStore?.nextEventId(jobId) ?: 1L)
            }
        jobs[jobId] = job
        persist(job)
        notifyLifecycleChanged(job)
        return job
    }

    /** Reports [job]'s current lifecycle to [onLifecycleChanged]. Listener failures are logged and swallowed. */
    fun notifyLifecycleChanged(job: Job) {
        val listener = onLifecycleChanged ?: return
        runCatching { listener(job) }.onFailure {
            System.err.println("[vps-job-lifecycle] dinleyici atlandı: ${it.javaClass.simpleName}")
        }
    }

    /** True when the stored record says that the job ended by itself, not by a restart. */
    internal fun hasEnded(jobId: String): Boolean = store?.get(jobId)?.let { it.terminal && it.status != "interrupted" } == true

    /** Summary of [job] with the same values `GET /v2/jobs` shows for it. */
    internal fun summaryOf(job: Job): JobSummary = toSummary(job)

    /** PR URL of [job] from the persisted record or the terminal payload; empty when there is none. */
    internal fun prUrlOf(job: Job): String {
        val fromStore = store?.get(job.id)?.prUrl.orEmpty()
        val fromPayload = job.terminalPayload?.optString("prUrl").orEmpty()
        return listOf(fromStore, fromPayload).firstOrNull { it.isNotBlank() && it != "null" }.orEmpty()
    }

    /**
     * Reads SSE events for [jobId] with `id > afterEventId` (up to [limit]), falling back to
     * [eventStore] (and legacy [store] compact timelines) when the job is no longer in RAM
     * (e.g., after runner restart or terminal eviction).
     *
     * Returns `null` when [jobId] is completely unknown so callers can respond with 404.
     */
    fun readPersistedEvents(
        jobId: String,
        afterEventId: Long = 0L,
        limit: Int = VpsJobEventStore.DEFAULT_READ_LIMIT,
    ): List<StoredEvent>? {
        val cappedLimit = limit.coerceAtLeast(0)
        val ramJob = jobs[jobId]
        if (ramJob != null) {
            return ramJob.eventsAfter(afterEventId).take(cappedLimit)
        }
        val persisted = eventStore?.read(jobId, afterEventId = afterEventId, limit = cappedLimit).orEmpty()
        if (persisted.isNotEmpty()) {
            return persisted.map {
                val event = it.toStoredEvent()
                val body = runCatching { JSONObject(event.data) }.getOrNull()
                event.copy(data = body?.let { json -> VpsOutputRedactor.json(json, serverSecrets).toString() }
                    ?: VpsOutputRedactor.text(event.data, serverSecrets))
            }
        }
        if (eventStore?.hasEvents(jobId) == true) {
            return emptyList()
        }
        val record = store?.get(jobId) ?: return null
        val compact = store.eventsOf(jobId).filter { it.id > afterEventId }.take(cappedLimit)
        if (compact.isNotEmpty()) {
            val terminalTypes = setOf("completed", "done", "cancelled", "canceled", "error")
            return compact.map { evt ->
                val isTerm = evt.type.lowercase() in terminalTypes
                val data =
                    JSONObject()
                        .put("type", evt.type)
                        .put("status", record.status)
                        .put("ts", evt.tsMs)
                        .put("message", VpsOutputRedactor.text(evt.message.ifBlank { evt.type }, serverSecrets, record.projectPaths.toSet()))
                        .apply { if (isTerm) put("terminal", true) }
                        .toString()
                StoredEvent(id = evt.id, type = evt.type, data = data, terminal = isTerm)
            }
        }
        return emptyList()
    }

    /**
     * RAM'deki işin anlık kaydını kalıcı depoya yazar. Terminal işlerde zengin rapor alanları
     * [Job.terminalPayload]'dan çıkarılır (summary, PR, maliyet, token, cache, turns).
     */
    private fun persist(job: Job) {
        val s = store ?: return
        runCatching {
            val payload = job.terminalPayload
            val started = job.startedAtMs
            val finished = job.finishedAtMs
            val duration =
                payload?.optLong("durationMs", 0L)?.takeIf { it > 0L }
                    ?: if (started > 0L && finished > started) finished - started else 0L
            val inputTokens = payload?.optLong("inputTokens", 0L) ?: 0L
            val cachedTokens = payload?.optLong("cachedTokens", 0L) ?: 0L
            val cacheHitPct =
                payload?.optInt("cacheHitPct", 0)?.takeIf { it > 0 }
                    ?: if (inputTokens > 0L) (cachedTokens.coerceAtLeast(0L).toDouble() * 100.0 / inputTokens).toInt().coerceIn(0, 100) else 0
            val changedFiles =
                payload?.optJSONArray("changedFiles")?.let { arr ->
                    (0 until arr.length()).mapNotNull { i -> arr.optString(i)?.trim()?.takeIf { it.isNotBlank() } }
                } ?: parseDiffStatFiles(payload?.optString("diffStat").orEmpty())
            val prUrl = payload?.optString("prUrl").orEmpty().takeIf { it.isNotBlank() && it != "null" }.orEmpty()
            s.upsert(
                VpsJobStore.Record(
                    jobId = job.id,
                    repo = job.spec.repo,
                    baseBranch = job.spec.baseBranch,
                    newBranch = job.spec.newBranch,
                    status = job.status,
                    terminal = job.terminal,
                    createdAtMs = job.createdAtMs,
                    startedAtMs = started,
                    finishedAtMs = finished,
                    durationMs = duration,
                    promptPreview = job.promptPreview,
                    summary = payload?.optString("summary").orEmpty(),
                    whatWasDone = payload?.optString("whatWasDone").orEmpty(),
                    changedFiles = changedFiles,
                    prNumber = payload?.optInt("prNumber", 0) ?: 0,
                    prUrl = prUrl,
                    ciStatus = payload?.optString("ciStatus").orEmpty(),
                    localTest = payload?.optString("localTest").orEmpty(),
                    costUsd = payload?.optDouble("estimatedUsd", 0.0) ?: 0.0,
                    model = payload?.optString("model").orEmpty(),
                    modelBreakdown = payload?.opt("modelBreakdown")?.toString().orEmpty(),
                    turns = payload?.optInt("turns", 0) ?: 0,
                    inputTokens = inputTokens,
                    outputTokens = payload?.optLong("outputTokens", 0L) ?: 0L,
                    cachedTokens = cachedTokens,
                    cacheHitPct = cacheHitPct,
                    rateLimits429 = payload?.optInt("rateLimits429", 0) ?: 0,
                    errorsCount = payload?.optInt("failureChords", 0) ?: 0,
                    lastError = extractLastError(job.status, payload),
                    toolLatency = payload?.optJSONObject("toolLatency")?.toString().orEmpty(),
                    projectPaths = payload?.let(VpsOutputRedactor::pathsOf).orEmpty().toList(),
                ),
            )
        }.onFailure {
            System.err.println("[vps-job-store] persist atlandı: ${it.javaClass.simpleName}")
        }
    }

    /** Terminal olayının kompakt zaman çizelgesini depoya yazar. */
    private fun persistEvents(job: Job) {
        val s = store ?: return
        runCatching {
            val events =
                job.eventsAfter(0L).map { evt ->
                    val body = runCatching { JSONObject(evt.data) }.getOrNull()
                    val message =
                        body?.optString("message")?.takeIf { it.isNotBlank() }
                            ?: body?.optString("summary")?.takeIf { it.isNotBlank() }
                            ?: evt.type
                    VpsJobStore.StoredEvent(
                        id = evt.id,
                        type = evt.type,
                        message = message.replace(Regex("\\s+"), " ").trim().take(VpsJobStore.MAX_EVENT_MESSAGE_CHARS),
                        tsMs = body?.optLong("ts", 0L) ?: 0L,
                    )
                }
            s.saveEvents(job.id, events)
        }.onFailure {
            System.err.println("[vps-job-store] events persist atlandı: ${it.javaClass.simpleName}")
        }
    }


    internal fun extractLastError(status: String, payload: JSONObject?): String {
        val explicit =
            listOf("lastError", "error", "reason", "stopReason")
                .firstNotNullOfOrNull { key ->
                    payload?.optString(key)?.trim()?.takeIf { it.isNotBlank() && it != "null" }
                }
        if (!explicit.isNullOrBlank()) return VpsOutputRedactor.text(explicit).take(MAX_LAST_ERROR_CHARS)
        if (status in setOf("error", "cancelled", "canceled", "hard_stop", "stopped", "interrupted")) {
            val msg = payload?.optString("message")?.trim()?.takeIf { it.isNotBlank() && it != "null" }
            if (!msg.isNullOrBlank()) return VpsOutputRedactor.text(msg).take(MAX_LAST_ERROR_CHARS)
            return "job_terminated_$status"
        }
        return ""
    }

    fun activeJobCount(): Int = jobs.values.count { !it.terminal }

    /**
     * `GET /v2/jobs` tel modeli: aktif + yakın zamanda bitmiş işlerin özeti.
     * Sır içermez; [promptPreview] mevcut redaksiyondan geçirilmiş kısa önizlemedir.
     */
    data class JobSummary(
        val jobId: String,
        val repo: String,
        val baseBranch: String,
        val newBranch: String,
        val status: String,
        val terminal: Boolean,
        val createdAtMs: Long,
        val startedAtMs: Long,
        val finishedAtMs: Long,
        val promptPreview: String,
        val durationMs: Long = 0L,
        val costUsd: Double = 0.0,
        val cacheHitPct: Int = 0,
        val model: String = "",
        val lastError: String = "",
    ) {
        fun toJson(): JSONObject =
            JSONObject()
                .put("jobId", jobId)
                .put("repo", repo)
                .put("baseBranch", baseBranch)
                .put("newBranch", newBranch)
                .put("status", status)
                .put("terminal", terminal)
                .put("createdAtMs", createdAtMs)
                .put("startedAtMs", startedAtMs)
                .put("finishedAtMs", finishedAtMs)
                .put("promptPreview", promptPreview)
                .put("durationMs", durationMs)
                .put("costUsd", costUsd)
                .put("cacheHitPct", cacheHitPct)
                .put("model", model)
                .put("lastError", lastError)
    }

    /**
     * İş özetleri newest-first (`createdAtMs` azalan; eşitlikte deterministik `jobId` azalan).
     * P6: RAM'deki canlı işler + kalıcı depodaki TÜM geçmiş birleşir (RAM kaydı aynı jobId için
     * kazanır). [limit] `<= 0` ise TAMAMI döner; pozitif limitte hard cap yoktur.
     */
    fun snapshot(limit: Int): List<JobSummary> {
        val ram = jobs.values.map { job -> toSummary(job) }
        val persisted =
            store
                ?.all()
                ?.filter { rec -> !jobs.containsKey(rec.jobId) }
                ?.map { rec ->
                    JobSummary(
                        jobId = rec.jobId,
                        repo = rec.repo,
                        baseBranch = rec.baseBranch,
                        newBranch = rec.newBranch,
                        status = rec.status,
                        terminal = rec.terminal,
                        createdAtMs = rec.createdAtMs,
                        startedAtMs = rec.startedAtMs,
                        finishedAtMs = rec.finishedAtMs,
                        promptPreview = VpsOutputRedactor.text(rec.promptPreview, serverSecrets),
                        durationMs = rec.effectiveDurationMs,
                        costUsd = rec.costUsd,
                        cacheHitPct = rec.effectiveCacheHitPct,
                        model = rec.model,
                        lastError = VpsOutputRedactor.text(rec.lastError),
                    )
                }.orEmpty()
        val all =
            (ram + persisted).sortedWith(
                compareByDescending<JobSummary> { it.createdAtMs }.thenByDescending { it.jobId },
            )
        return if (limit <= 0) all else all.take(limit)
    }

    private fun toSummary(job: Job): JobSummary {
        val rec = store?.get(job.id)
        val payload = job.terminalPayload
        val duration =
            rec?.effectiveDurationMs?.takeIf { it > 0L }
                ?: if (job.startedAtMs > 0L && job.finishedAtMs > job.startedAtMs) job.finishedAtMs - job.startedAtMs else 0L
        return JobSummary(
            jobId = job.id,
            repo = job.spec.repo,
            baseBranch = job.spec.baseBranch,
            newBranch = job.spec.newBranch,
            status = job.status,
            terminal = job.terminal,
            createdAtMs = job.createdAtMs,
            startedAtMs = job.startedAtMs,
            finishedAtMs = job.finishedAtMs,
            promptPreview = job.promptPreview,
            durationMs = duration,
            costUsd = rec?.costUsd ?: payload?.optDouble("estimatedUsd", 0.0) ?: 0.0,
            cacheHitPct = rec?.effectiveCacheHitPct ?: 0,
            model = rec?.model ?: payload?.optString("model").orEmpty(),
            lastError = rec?.lastError?.takeIf { it.isNotBlank() }?.let { VpsOutputRedactor.text(it) }
                ?: extractLastError(job.status, payload),
        )
    }

    /**
     * `GET /v2/jobs/{id}` zengin detay/rapor payload'ı: kalıcı kayıt (özet, değişen dosyalar, PR,
     * maliyet/performans) + canlı RAM durumu + kompakt olay zaman çizelgesi. İş yoksa null.
     */
    fun detailJson(jobId: String): JSONObject? {
        val rec = store?.get(jobId)
        val job = jobs[jobId]
        if (rec == null && job == null) return null
        val base =
            if (rec != null) {
                rec.toJson()
            } else {
                // Depo yok (eski kurulum): RAM işinden minimal detay üret.
                val summary = job?.let { toSummary(it) } ?: return null
                summary.toJson()
                    .put("durationMs", summary.durationMs)
                    .put("summary", "")
                    .put("whatWasDone", "")
                    .put("changedFiles", JSONArray())
                    .put("prNumber", 0)
                    .put("prUrl", "")
                    .put("ciStatus", "")
                    .put("localTest", "")
                    .put("costUsd", summary.costUsd)
                    .put("model", summary.model)
                    .put("modelBreakdown", "")
                    .put("turns", 0)
                    .put("inputTokens", 0L)
                    .put("outputTokens", 0L)
                    .put("cachedTokens", 0L)
                    .put("cacheHitPct", summary.cacheHitPct)
                    .put("rateLimits429", 0)
                    .put("errorsCount", 0)
            }
        // Canlı RAM işi depo kaydından daha güncel olabilir (örn. iş henüz koşuyor).
        if (job != null) {
            base.put("status", job.status)
            base.put("terminal", job.terminal)
            base.put("startedAtMs", job.startedAtMs)
            if (!job.terminal) base.put("finishedAtMs", 0L)
        }
        val events = JSONArray()
        val stored = store?.eventsOf(jobId).orEmpty()
        if (stored.isNotEmpty()) {
            stored.forEach { events.put(it.toJson()) }
        } else if (job != null) {
            job.eventsAfter(0L).takeLast(VpsJobStore.MAX_STORED_EVENTS).forEach { evt ->
                val body = runCatching { JSONObject(evt.data) }.getOrNull()
                val message =
                    body?.optString("message")?.takeIf { it.isNotBlank() }
                        ?: body?.optString("summary")?.takeIf { it.isNotBlank() }
                        ?: evt.type
                events.put(
                    JSONObject()
                        .put("id", evt.id)
                        .put("type", evt.type)
                        .put("message", message.replace(Regex("\\s+"), " ").trim().take(VpsJobStore.MAX_EVENT_MESSAGE_CHARS))
                        .put("tsMs", body?.optLong("ts", 0L) ?: 0L),
                )
            }
        } else {
            eventStore?.read(jobId)?.takeLast(VpsJobStore.MAX_STORED_EVENTS)?.forEach { evt ->
                val body = runCatching { JSONObject(evt.data) }.getOrNull()
                val message =
                    body?.optString("message")?.takeIf { it.isNotBlank() }
                        ?: body?.optString("summary")?.takeIf { it.isNotBlank() }
                        ?: evt.type
                events.put(
                    JSONObject()
                        .put("id", evt.id)
                        .put("type", evt.type)
                        .put("message", message.replace(Regex("\\s+"), " ").trim().take(VpsJobStore.MAX_EVENT_MESSAGE_CHARS))
                        .put("tsMs", evt.tsMs.takeIf { it > 0L } ?: body?.optLong("ts", 0L) ?: 0L),
                )
            }
        }
        base.put("events", events)
        return VpsOutputRedactor.json(base, serverSecrets)
    }

    /** `diffStat` metninden değişen dosya yollarını çıkarır ("path | +-" satırları). */
    internal fun parseDiffStatFiles(diffStat: String): List<String> {
        if (diffStat.isBlank()) return emptyList()
        val summaryLine = Regex("^\\d+ files? changed")
        return diffStat
            .lines()
            .mapNotNull { line ->
                val cleaned = line.trim()
                if (cleaned.isBlank()) return@mapNotNull null
                if (summaryLine.matches(cleaned)) return@mapNotNull null
                if (cleaned.contains("insertion") || cleaned.contains("deletion")) return@mapNotNull null
                cleaned.substringBefore('|').trim().takeIf { it.isNotBlank() && !it.startsWith(":") }
            }.distinct()
    }

    /** Terminal olayı bir kez yazar; `completed` / `error` / `cancelled` akışı kapatır. */
    fun finish(job: Job, type: String, payload: JSONObject = JSONObject()) {
        var becameTerminal = false
        if (!job.terminal) job.showProjectPaths(type, payload)
        synchronized(job.monitor) {
            if (job.terminal) return
            // What the user wrote too late for this job goes back to the client, which sends it as the next message.
            val unread = generateSequence { job.inbox.poll() }.toList()
            if (unread.isNotEmpty()) payload.put("unreadMessages", JSONArray(unread.map { it.text }))
            job.status = when (type) {
                "completed", "done" -> "completed"
                "cancelled", "canceled" -> "cancelled"
                "interrupted" -> "interrupted"
                else -> "error"
            }
            val terminalEvent = job.emit(type, payload, isTerminal = true)
            becameTerminal = job.terminal
            if (becameTerminal && terminalEvent != null) job.terminalPayload = JSONObject(terminalEvent.data)
        }
        if (becameTerminal) {
            persist(job)
            persistEvents(job)
            notifyLifecycleChanged(job)
            synchronized(terminalLock) {
                terminalOrder.addLast(job.id)
                evictOldestTerminalJobsLocked()
            }
        }
    }

    private fun evictOldestTerminalJobs() {
        synchronized(terminalLock) {
            evictOldestTerminalJobsLocked()
        }
    }

    private fun evictOldestTerminalJobsLocked() {
        val limit = maxTerminalJobs.coerceAtLeast(0)
        // Drop stale/non-terminal entries from order queue
        val iter = terminalOrder.iterator()
        while (iter.hasNext()) {
            val id = iter.next()
            if (jobs[id]?.terminal != true) iter.remove()
        }
        // Account for any jobs marked terminal outside finish()
        val tracked = terminalOrder.toHashSet()
        for ((id, job) in jobs) {
            if (job.terminal && tracked.add(id)) {
                terminalOrder.addLast(id)
            }
        }
        var terminalCount = jobs.values.count { it.terminal }
        while (terminalCount > limit) {
            val oldestId = terminalOrder.removeFirstOrNull() ?: break
            val candidate = jobs[oldestId]
            if (candidate != null && candidate.terminal && jobs.remove(oldestId, candidate)) {
                terminalCount--
            }
        }
    }

    data class ControlOutcome(val ok: Boolean, val status: String, val message: String = "")

    fun control(job: Job, action: String): ControlOutcome {
        if (action.trim().equals("cancel", ignoreCase = true)) job.scheduler?.cancel(job.id)
        val outcome = synchronized(job.monitor) { when (action.trim().lowercase()) {
            "pause" -> {
                if (job.terminal) ControlOutcome(false, job.status, "İş zaten sonlandı.")
                else {
                    if (!job.paused.get()) job.pauseStartedNanos = System.nanoTime()
                    job.paused.set(true)
                    job.status = "paused"
                    job.emit("paused", JSONObject().put("message", "İş duraklatıldı."))
                    persist(job)
                    notifyLifecycleChanged(job)
                    ControlOutcome(true, "paused")
                }
            }
            "resume" -> {
                if (job.terminal) ControlOutcome(false, job.status, "İş zaten sonlandı.")
                else {
                    job.paused.set(false)
                    job.status = if (job.started) "running" else "queued"
                    job.emit("resumed", JSONObject().put("message", "İş sürdürülüyor."))
                    persist(job)
                    notifyLifecycleChanged(job)
                    ControlOutcome(true, job.status)
                }
            }
            "cancel" -> {
                if (job.terminal) ControlOutcome(true, job.status, "İş zaten sonlandı.")
                else {
                    job.cancelled.set(true)
                    job.paused.set(false)
                    job.coroutine?.cancel(CancellationException("Kullanıcı iptali"))
                    finish(job, "cancelled", JSONObject().put("message", "İş kullanıcı tarafından iptal edildi."))
                    ControlOutcome(true, "cancelled")
                }
            }
            else -> ControlOutcome(false, job.status, "Bilinmeyen komut: $action")
        } }
        if (action.trim().equals("resume", ignoreCase = true)) job.scheduler?.wake()
        return outcome
    }

    internal fun releasePausedSlot(job: Job): Boolean = synchronized(job.monitor) {
        if (job.terminal || job.cancelled.get() || !job.paused.get()) return false
        if (System.nanoTime() - job.pauseStartedNanos < PAUSE_TIMEOUT_NANOS) return false
        if (job.scheduler?.releasePaused(job.id) != true) return false
        job.started = false
        job.status = "queued"
        job.emit("slot_released", JSONObject().put("message", "Duraklatma zaman aşımı: çalıştırıcı slotu serbest bırakıldı."))
        persist(job)
        notifyLifecycleChanged(job)
        true
    }

    internal fun reacquiredSlot(job: Job) = synchronized(job.monitor) {
        if (!job.terminal) {
            job.markStarted()
            persist(job)
            notifyLifecycleChanged(job)
        }
    }
}

/** Motorun iş boyunca kullandığı bağlam: olay yayını, iptal/pause kontrol noktası. */
class VpsJobContext(
    private val job: VpsJobRegistry.Job,
    private val registry: VpsJobRegistry,
) {
    internal var lessons: List<com.suarez.coder.vps.evolution.JobLesson> = emptyList()
    val jobId: String get() = job.id
    val spec: VpsJobSpec get() = job.spec
    val isCancelled: Boolean get() = job.cancelled.get()
    internal val live: LiveReply get() = job.live

    fun emit(type: String, payload: JSONObject = JSONObject()) {
        job.emit(type, payload)
    }

    /** Keeps what the worker looked at, so that the chat can show it. Returns the number to ask for it. */
    internal fun keepPicture(picture: Picture): Int? =
        runCatching { registry.pictures?.keep(jobId, picture) }
            .onFailure { System.err.println("[vps-job-pictures] not kept: ${it.javaClass.simpleName}") }
            .getOrNull()

    /** From now on what the model says may name the paths that the project names. */
    internal fun showPathsOf(project: ProjectPaths) {
        job.projectPaths = project
    }

    internal val hasUserMessages: Boolean get() = job.inbox.isNotEmpty()

    /** Takes the user's messages that arrived since the last call (oldest first). */
    fun drainUserMessages(): List<UserMessage> {
        val out = ArrayList<UserMessage>()
        while (true) out += job.inbox.poll() ?: break
        return out
    }

    fun complete(type: String, payload: JSONObject = JSONObject()) {
        registry.finish(job, type, payload)
    }

    /** A chat message starts without a slot of the server, because talk needs none. Before it changes or builds something it takes one, and may have to wait. */
    internal suspend fun takeSlot() {
        if (takeFreeSlot()) return
        job.scheduler?.takeSlot(jobId)
        registry.reacquiredSlot(job)
    }

    internal fun takeFreeSlot(): Boolean = job.scheduler?.takeFreeSlot(jobId) ?: true

    /** Her tur başında çağrılır: iptalde fırlatır, pause'da bekler. */
    suspend fun checkpoint() {
        var released = false
        while (true) {
            if (job.cancelled.get()) throw CancellationException("İş iptal edildi ($jobId)")
            if (!job.paused.get()) {
                if (!released) return
                job.scheduler?.reacquire(jobId) { !job.paused.get() && !job.cancelled.get() }
                registry.reacquiredSlot(job)
                released = false
                continue
            }
            if (!released && System.nanoTime() - job.pauseStartedNanos >= VpsJobRegistry.PAUSE_TIMEOUT_NANOS) {
                released = registry.releasePausedSlot(job)
                if (released) job.scheduler?.notifyPositions()
            }
            delay(50L)
        }
    }
}
