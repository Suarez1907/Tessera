package com.suarez.coder.vps

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Persists only redacted metadata for jobs waiting in or running through the in-memory scheduler. */
internal class VpsPendingJobStore(
    private val file: File,
) {
    data class Entry(
        val jobId: String,
        val repo: String,
        val baseBranch: String,
        val branch: String,
        val status: String,
        val createdAtMs: Long,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()

    init {
        load()
    }

    fun save(job: VpsJobRegistry.Job) {
        val entry =
            Entry(
                jobId = job.id,
                repo = redact(job.spec.repo, job),
                baseBranch = redact(job.spec.baseBranch, job),
                branch = redact(job.spec.newBranch, job),
                status = job.status,
                createdAtMs = job.createdAtMs,
            )
        synchronized(lock) {
            entries[job.id] = entry
            persistLocked()
        }
    }

    fun snapshot(): List<Entry> = synchronized(lock) { entries.values.sortedBy { it.createdAtMs } }

    fun remove(jobId: String) {
        synchronized(lock) {
            if (entries.remove(jobId) != null) persistLocked()
        }
    }

    private fun redact(
        text: String,
        job: VpsJobRegistry.Job,
    ): String {
        val secrets =
            buildList {
                if (job.spec.githubToken.isNotBlank()) add(job.spec.githubToken)
                if (job.spec.apiKey.isNotBlank()) add(job.spec.apiKey)
                job.spec.bindings.mapNotNullTo(this) { it.apiKey.takeIf(String::isNotBlank) }
                job.spec.freeTierPool.mapNotNullTo(this) { it.apiKey.takeIf(String::isNotBlank) }
            }
        return VpsLocalTools.redactShellOutput(text, secrets)
    }

    private fun load() {
        if (!file.isFile) return
        runCatching {
            val array = JSONObject(file.readText()).optJSONArray("jobs") ?: JSONArray()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("jobId").trim()
                if (id.isBlank()) continue
                entries[id] =
                    Entry(
                        jobId = id,
                        repo = obj.optString("repo"),
                        baseBranch = obj.optString("baseBranch"),
                        branch = obj.optString("branch"),
                        status = obj.optString("status", "queued"),
                        createdAtMs = obj.optLong("createdAtMs", 0L),
                    )
            }
        }.onFailure {
            System.err.println("[vps-pending-jobs] load skipped: ${it.javaClass.simpleName}")
        }
    }

    private fun persistLocked() {
        file.parentFile?.mkdirs()
        val array =
            JSONArray().apply {
                entries.values.forEach { entry ->
                    put(
                        JSONObject()
                            .put("jobId", entry.jobId)
                            .put("repo", entry.repo)
                            .put("baseBranch", entry.baseBranch)
                            .put("branch", entry.branch)
                            .put("status", entry.status)
                            .put("createdAtMs", entry.createdAtMs),
                    )
                }
            }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(JSONObject().put("jobs", array).toString())
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
