package com.suarez.coder.vps.checkpoint

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Atomic JSON persistence for [JobCheckpoint] records.
 *
 * Recovery marks previously `running`/`queued` jobs as `interrupted_restart` without
 * deleting worktrees so operators can resume or inspect them after a process restart.
 */
class JobCheckpointStore(
    private val file: File,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val byId = ConcurrentHashMap<String, JobCheckpoint>()

    init {
        loadFromDisk()
    }

    fun get(jobId: String): JobCheckpoint? = byId[jobId.trim()]

    fun all(): List<JobCheckpoint> = byId.values.sortedBy { it.updatedAtMs }

    fun save(checkpoint: JobCheckpoint) {
        val id = checkpoint.jobId.trim()
        if (id.isBlank()) return
        val stamped = checkpoint.copy(jobId = id, updatedAtMs = if (checkpoint.updatedAtMs > 0L) checkpoint.updatedAtMs else clock())
        synchronized(lock) {
            byId[id] = stamped
            persistLocked()
        }
    }

    fun upsert(
        jobId: String,
        repo: String = "",
        branch: String = "",
        status: String,
        phase: String = "",
        worktreePath: String = "",
    ) {
        val prev = byId[jobId.trim()]
        save(
            JobCheckpoint(
                jobId = jobId,
                repo = repo.ifBlank { prev?.repo.orEmpty() },
                branch = branch.ifBlank { prev?.branch.orEmpty() },
                status = status,
                phase = phase.ifBlank { prev?.phase.orEmpty() },
                updatedAtMs = clock(),
                worktreePath = worktreePath.ifBlank { prev?.worktreePath.orEmpty() },
                baseBranch = prev?.baseBranch ?: "main",
                headSha = prev?.headSha.orEmpty(),
                turn = prev?.turn ?: 0,
                prompt = prev?.prompt.orEmpty(),
            ),
        )
    }

    /**
     * Marks in-flight jobs as recoverable after a runner restart. Worktrees are left intact.
     * @return checkpoints that were rewritten.
     */
    fun recoverInterrupted(): List<JobCheckpoint> {
        val recovered = mutableListOf<JobCheckpoint>()
        synchronized(lock) {
            byId.replaceAll { _, cp ->
                if (cp.status.equals("running", ignoreCase = true) || cp.status.equals("queued", ignoreCase = true)) {
                    val next =
                        cp.copy(
                            status = STATUS_INTERRUPTED_RESTART,
                            phase = if (cp.phase.isBlank()) "interrupted_restart" else cp.phase,
                            updatedAtMs = clock(),
                        )
                    recovered += next
                    next
                } else {
                    cp
                }
            }
            if (recovered.isNotEmpty()) persistLocked()
        }
        return recovered
    }

    private fun loadFromDisk() {
        if (!file.isFile) return
        runCatching {
            val text = file.readText()
            if (text.isBlank()) return
            val arr =
                when {
                    text.trimStart().startsWith("[") -> JSONArray(text)
                    else -> JSONObject(text).optJSONArray("checkpoints") ?: JSONArray()
                }
            for (i in 0 until arr.length()) {
                val cp = JobCheckpoint.fromJson(arr.optJSONObject(i) ?: continue) ?: continue
                byId[cp.jobId] = cp
            }
        }.onFailure {
            System.err.println("[job-checkpoint] load skipped: ${it.javaClass.simpleName}")
        }
    }

    private fun persistLocked() {
        file.parentFile?.mkdirs()
        val arr = JSONArray()
        byId.values.sortedBy { it.jobId }.forEach { arr.put(it.toJson()) }
        val payload = JSONObject().put("checkpoints", arr).toString()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(payload)
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val STATUS_INTERRUPTED_RESTART = "interrupted_restart"
    }
}
