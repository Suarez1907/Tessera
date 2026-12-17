package com.suarez.coder.vps.checkpoint

import org.json.JSONObject

/**
 * Disk-backed snapshot of a job so a runner restart does not lose execution state.
 * Worktrees are never deleted by recovery.
 */
data class JobCheckpoint(
    val jobId: String,
    val repo: String = "",
    val branch: String = "",
    val status: String = "queued",
    val phase: String = "",
    val updatedAtMs: Long = 0L,
    val worktreePath: String = "",
    val baseBranch: String = "main",
    val headSha: String = "",
    val turn: Int = 0,
    /** Original task text only; credentials and model API keys are never checkpointed. */
    val prompt: String = "",
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("jobId", jobId)
            .put("repo", repo)
            .put("branch", branch)
            .put("status", status)
            .put("phase", phase)
            .put("updatedAtMs", updatedAtMs)
            .put("worktreePath", worktreePath)
            .put("baseBranch", baseBranch)
            .put("headSha", headSha)
            .put("turn", turn)
            .put("prompt", prompt)

    companion object {
        fun fromJson(o: JSONObject): JobCheckpoint? {
            val id = o.optString("jobId").trim()
            if (id.isBlank()) return null
            return JobCheckpoint(
                jobId = id,
                repo = o.optString("repo").trim(),
                branch = o.optString("branch").trim(),
                status = o.optString("status").trim().ifBlank { "queued" },
                phase = o.optString("phase").trim(),
                updatedAtMs = o.optLong("updatedAtMs", 0L),
                worktreePath = o.optString("worktreePath").trim(),
                baseBranch = o.optString("baseBranch").trim().ifBlank { "main" },
                headSha = o.optString("headSha").trim(),
                turn = o.optInt("turn", 0).coerceAtLeast(0),
                prompt = o.optString("prompt"),
            )
        }
    }
}
