package com.suarez.coder.vps

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bellek içi iş kaydı: SSE olay günlüğü (artan `id`), `Last-Event-ID` tekrar oynatma,
 * `pause` / `resume` / `cancel` durumu ve terminal olay guaranteesi.
 * Olaylar diske yazılmaz; token'lar hiçbir olay gövdesine konmaz.
 */
class VpsJobRegistry(
    private val maxTerminalJobs: Int = MAX_TERMINAL_JOBS,
) {
    companion object {
        const val MAX_TERMINAL_JOBS = 50

        /** `GET /v2/jobs` varsayılan liste boyutu. */
        const val DEFAULT_JOBS_LIST_LIMIT = 20

        /** `GET /v2/jobs?limit=N` üst sınırı. */
        const val MAX_JOBS_LIST_LIMIT = 50

        /** `promptPreview` en fazla bu kadar karakter; redaksiyondan SONRA kırpılır. */
        const val MAX_PROMPT_PREVIEW_CHARS = 160
    }

    data class StoredEvent(val id: Long, val type: String, val data: String, val terminal: Boolean)

    class Job(val id: String, val spec: VpsJobSpec) {
        val monitor = Object()
        val events = ArrayList<StoredEvent>()
        private var nextId = 1L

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

        /** Messages the user sent while the job runs; the worker reads them at the start of its next turn. */
        val inbox = java.util.concurrent.ConcurrentLinkedQueue<String>()

        @Volatile
        var coroutine: kotlinx.coroutines.Job? = null

        /** İş kuyruktan çıkıp çalışmaya başladı mı; kuyruktaki iş "resume" ile "running" görünmez. */
        @Volatile
        var started: Boolean = false

        /** Kuyruktan çıkan iş: duraklatılmışsa "paused" kalır, değilse "running". */
        fun markStarted() {
            started = true
            if (startedAtMs == 0L) startedAtMs = System.currentTimeMillis()
            status = if (paused.get()) "paused" else "running"
        }

        /** Olayı günlüğe ekler ve bekleyen SSE istemcilerini uyandırır. Terminal sonrası olay kabul edilmez. */
        fun emit(type: String, payload: JSONObject = JSONObject(), isTerminal: Boolean = false): StoredEvent? {
            synchronized(monitor) {
                if (terminal) return null
                val body = JSONObject(payload.toString())
                if (!body.has("type")) body.put("type", type)
                if (!body.has("status")) body.put("status", status)
                if (!body.has("ts")) body.put("ts", System.currentTimeMillis())
                if (isTerminal) body.put("terminal", true)
                if (body.optString("message").isBlank() && body.optString("summary").isBlank()) {
                    formatFallbackMessage(type, body)?.let { body.put("message", it) }
                }
                val evt = StoredEvent(nextId++, type, body.toString(), isTerminal)
                events += evt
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
        val job = Job(jobId, spec)
        jobs[jobId] = job
        return job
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
    }

    /**
     * İş özetleri newest-first (`createdAtMs` azalan; eşitlikte deterministik `jobId` azalan).
     * [limit] her zaman `1..MAX_JOBS_LIST_LIMIT` aralığına clamp'lenir.
     */
    fun snapshot(limit: Int): List<JobSummary> {
        val capped = limit.coerceIn(1, MAX_JOBS_LIST_LIMIT)
        return jobs.values
            .sortedWith(compareByDescending<Job> { it.createdAtMs }.thenByDescending { it.id })
            .take(capped)
            .map { job ->
                JobSummary(
                    jobId = job.id,
                    repo = job.spec.repo,
                    baseBranch = job.spec.baseBranch,
                    newBranch = job.spec.newBranch,
                    status = job.status,
                    terminal = job.terminal,
                    createdAtMs = job.createdAtMs,
                    startedAtMs = job.startedAtMs,
                    finishedAtMs = job.finishedAtMs,
                    promptPreview = promptPreview(job.spec),
                )
            }
    }

    /**
     * Prompt'un tek satıra indirgenmiş, mevcut sır redaksiyonundan (`VpsLocalTools.redactShellOutput` +
     * spec'teki canlı token'lar) geçirilmiş en fazla [MAX_PROMPT_PREVIEW_CHARS] karakterlik önizlemesi.
     * Önce redakte edilir, sonra kırpılır: kırpma bir token'ı asla yarım bırakıp sızdıramaz.
     */
    private fun promptPreview(spec: VpsJobSpec): String {
        val secrets =
            ArrayList<String>().apply {
                if (spec.githubToken.isNotBlank()) add(spec.githubToken)
                if (spec.apiKey.isNotBlank()) add(spec.apiKey)
                spec.bindings.forEach { b -> if (b.apiKey.isNotBlank()) add(b.apiKey) }
                spec.freeTierPool.forEach { ep -> if (ep.apiKey.isNotBlank()) add(ep.apiKey) }
            }
        return VpsLocalTools
            .redactShellOutput(spec.prompt, secrets)
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(MAX_PROMPT_PREVIEW_CHARS)
    }

    /** Terminal olayı bir kez yazar; `completed` / `error` / `cancelled` akışı kapatır. */
    fun finish(job: Job, type: String, payload: JSONObject = JSONObject()) {
        var becameTerminal = false
        synchronized(job.monitor) {
            if (job.terminal) return
            job.status = when (type) {
                "completed", "done" -> "completed"
                "cancelled", "canceled" -> "cancelled"
                else -> "error"
            }
            job.emit(type, payload, isTerminal = true)
            becameTerminal = job.terminal
        }
        if (becameTerminal) {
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
        return when (action.trim().lowercase()) {
            "pause" -> {
                if (job.terminal) ControlOutcome(false, job.status, "İş zaten sonlandı.")
                else {
                    job.paused.set(true)
                    job.status = "paused"
                    job.emit("paused", JSONObject().put("message", "İş duraklatıldı."))
                    ControlOutcome(true, "paused")
                }
            }
            "resume" -> {
                if (job.terminal) ControlOutcome(false, job.status, "İş zaten sonlandı.")
                else {
                    job.paused.set(false)
                    job.status = if (job.started) "running" else "queued"
                    job.emit("resumed", JSONObject().put("message", "İş sürdürülüyor."))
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
        }
    }
}

/** Motorun iş boyunca kullandığı bağlam: olay yayını, iptal/pause kontrol noktası. */
class VpsJobContext(
    private val job: VpsJobRegistry.Job,
    private val registry: VpsJobRegistry,
) {
    val jobId: String get() = job.id
    val spec: VpsJobSpec get() = job.spec
    val isCancelled: Boolean get() = job.cancelled.get()

    fun emit(type: String, payload: JSONObject = JSONObject()) {
        job.emit(type, payload)
    }

    /** Takes the user's messages that arrived since the last call (oldest first). */
    fun drainUserMessages(): List<String> {
        val out = ArrayList<String>()
        while (true) out += job.inbox.poll() ?: break
        return out
    }

    fun complete(type: String, payload: JSONObject = JSONObject()) {
        registry.finish(job, type, payload)
    }

    /** Her tur başında çağrılır: iptalde fırlatır, pause'da bekler. */
    suspend fun checkpoint() {
        while (true) {
            if (job.cancelled.get()) throw CancellationException("İş iptal edildi ($jobId)")
            if (!job.paused.get()) return
            delay(50L)
        }
    }
}
