package com.suarez.coder.vps.queue

import com.suarez.coder.vps.queue.model.Job
import com.suarez.coder.vps.queue.model.JobStatus
import com.suarez.coder.vps.queue.model.TriggerType
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Disk-backed event-driven job queue. State lives in a single JSON file written
 * atomically (temp file + rename).
 */
class PersistentJobQueue(
    private val storeFile: File,
    /** Crash recoveries allowed per job before it is marked FAILED instead of re-queued. */
    private val maxRecoveryAttempts: Int = DEFAULT_MAX_RECOVERY_ATTEMPTS,
) {
    private val jobs = LinkedHashMap<String, Job>()
    private val satisfiedJobIds = HashSet<String>()
    private val mergedPrs = HashSet<Pair<String, Long>>()

    init {
        restart()
    }

    @Synchronized
    fun enqueue(job: Job) {
        jobs[job.id] = job
        persist()
    }

    /**
     * Returns the next QUEUED job whose trigger is satisfied, preferring higher
     * [Job.priority] then older [Job.enqueuedAtMs]. Marks it RUNNING.
     * Returns null when [activeCount] already meets [maxConcurrent] or nothing is ready.
     */
    @Synchronized
    fun dequeueNextReady(
        activeCount: Int,
        maxConcurrent: Int,
    ): Job? {
        if (activeCount >= maxConcurrent) return null
        val ready =
            jobs.values
                .filter { it.status == JobStatus.QUEUED && isTriggerSatisfied(it) }
                .sortedWith(compareByDescending<Job> { it.priority }.thenBy { it.enqueuedAtMs })
        val next = ready.firstOrNull() ?: return null
        val running = next.copy(status = JobStatus.RUNNING)
        jobs[running.id] = running
        persist()
        return running
    }

    @Synchronized
    fun onJobCompleted(jobId: String) {
        val existing = jobs[jobId]
        if (existing != null) {
            jobs[jobId] = existing.copy(status = JobStatus.COMPLETED)
        }
        satisfiedJobIds.add(jobId)
        persist()
    }

    @Synchronized
    fun onPrMerged(
        repo: String,
        prNumber: Long,
    ) {
        mergedPrs.add(repo to prNumber)
        persist()
    }

    /** Reload in-memory state from disk (empty if the file is missing). */
    @Synchronized
    fun restart() {
        jobs.clear()
        satisfiedJobIds.clear()
        mergedPrs.clear()
        if (!storeFile.isFile) return
        val text = storeFile.readText()
        if (text.isBlank()) return
        val root = JSONObject(text)
        val arr = root.optJSONArray("jobs") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val job =
                Job(
                    id = o.getString("id"),
                    repo = o.getString("repo"),
                    branch = o.getString("branch"),
                    priority = o.getInt("priority"),
                    triggerType = TriggerType.valueOf(o.getString("triggerType")),
                    dependsOnJobId = o.optString("dependsOnJobId", "").ifBlank { null },
                    prNumber = if (o.has("prNumber") && !o.isNull("prNumber")) o.getLong("prNumber") else null,
                    enqueuedAtMs = o.getLong("enqueuedAtMs"),
                    status = JobStatus.valueOf(o.getString("status")),
                    recoveryAttempts = o.optInt("recoveryAttempts", 0),
                )
            jobs[job.id] = job
        }
        val done = root.optJSONArray("satisfiedJobIds") ?: JSONArray()
        for (i in 0 until done.length()) {
            satisfiedJobIds.add(done.getString(i))
        }
        val prs = root.optJSONArray("mergedPrs") ?: JSONArray()
        for (i in 0 until prs.length()) {
            val p = prs.getJSONObject(i)
            mergedPrs.add(p.getString("repo") to p.getLong("prNumber"))
        }
    }

    /**
     * Call once at process startup, before any job runs. A RUNNING job on disk then belongs to a previous process that
     * died mid-job. It goes back to QUEUED so it runs again. After [maxRecoveryAttempts] recoveries it goes to FAILED,
     * so a job that crashes the process every time cannot loop forever. Dependents then see a FAILED parent.
     *
     * Do not call this from [restart]: request handlers reload the queue per request, and a live RUNNING job would be
     * requeued by a plain GET.
     */
    @Synchronized
    fun recoverInterruptedJobs() {
        var changed = false
        for (job in jobs.values.toList()) {
            if (job.status != JobStatus.RUNNING) continue
            changed = true
            jobs[job.id] =
                if (job.recoveryAttempts >= maxRecoveryAttempts) {
                    job.copy(status = JobStatus.FAILED)
                } else {
                    job.copy(status = JobStatus.QUEUED, recoveryAttempts = job.recoveryAttempts + 1)
                }
        }
        if (changed) persist()
    }

    @Synchronized
    fun snapshot(): List<Job> = jobs.values.toList()

    private fun isTriggerSatisfied(job: Job): Boolean =
        when (job.triggerType) {
            TriggerType.IMMEDIATE -> {
                true
            }

            TriggerType.ON_JOB_COMPLETED -> {
                val dep = job.dependsOnJobId ?: return false
                val depJob = jobs[dep]
                depJob?.status == JobStatus.COMPLETED || dep in satisfiedJobIds
            }

            TriggerType.ON_PR_MERGED -> {
                val n = job.prNumber ?: return false
                (job.repo to n) in mergedPrs
            }
        }

    companion object {
        const val DEFAULT_MAX_RECOVERY_ATTEMPTS = 3
    }

    private fun persist() {
        storeFile.parentFile?.mkdirs()
        val root = JSONObject()
        val arr = JSONArray()
        jobs.values.forEach { job ->
            arr.put(
                JSONObject()
                    .put("id", job.id)
                    .put("repo", job.repo)
                    .put("branch", job.branch)
                    .put("priority", job.priority)
                    .put("triggerType", job.triggerType.name)
                    .put("dependsOnJobId", job.dependsOnJobId ?: JSONObject.NULL)
                    .put("prNumber", job.prNumber ?: JSONObject.NULL)
                    .put("enqueuedAtMs", job.enqueuedAtMs)
                    .put("status", job.status.name)
                    .put("recoveryAttempts", job.recoveryAttempts),
            )
        }
        root.put("jobs", arr)
        val done = JSONArray()
        satisfiedJobIds.forEach { done.put(it) }
        root.put("satisfiedJobIds", done)
        val prs = JSONArray()
        mergedPrs.forEach { (repo, n) ->
            prs.put(JSONObject().put("repo", repo).put("prNumber", n))
        }
        root.put("mergedPrs", prs)
        val tmp = File(storeFile.parentFile, storeFile.name + ".tmp")
        tmp.writeText(root.toString())
        try {
            Files.move(tmp.toPath(), storeFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), storeFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
