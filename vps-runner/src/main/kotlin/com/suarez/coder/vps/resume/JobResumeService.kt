package com.suarez.coder.vps.resume

import com.suarez.coder.vps.VpsJobSpec
import com.suarez.coder.vps.checkpoint.JobCheckpoint
import com.suarez.coder.vps.checkpoint.JobCheckpointStore
import java.io.File
import java.util.concurrent.TimeUnit

/** Creates resumable local WIP commits and converts their checkpoints into safe job requests. */
class JobResumeService(
    private val store: JobCheckpointStore,
    private val everyMutatingTurns: Int = DEFAULT_CHECKPOINT_TURN_INTERVAL,
    private val committer: Committer = Committer { worktree, _, turn -> GitCommitter.commit(worktree, turn) },
) {
    fun interface Committer {
        /** Returns the new HEAD SHA, or null when there is nothing safe to commit. */
        fun commit(worktree: File, branch: String, turn: Int): String?
    }

    data class ResumeRequest(
        val resumedFromJobId: String,
        val repo: String,
        val baseBranch: String,
        val newBranch: String,
        val headSha: String,
        val prompt: String,
        val allowAutoMerge: Boolean = false,
    ) {
        fun toJobSpec(): VpsJobSpec =
            VpsJobSpec(
                repo = repo,
                baseBranch = baseBranch,
                newBranch = newBranch,
                prompt = prompt,
                allowAutoMerge = false,
                resumedFromJobId = resumedFromJobId,
                resumeHeadSha = headSha,
            )
    }

    /** Commits on every Nth file-mutating turn, or unconditionally with [force]. */
    fun checkpoint(
        jobId: String,
        repo: String,
        branch: String,
        turn: Int,
        worktreePath: File,
        baseBranch: String = "main",
        prompt: String = "",
        fileMutatingTurn: Int = turn,
        force: Boolean = false,
    ): JobCheckpoint? {
        val interval = everyMutatingTurns.coerceAtLeast(1)
        if (!force && (fileMutatingTurn <= 0 || fileMutatingTurn % interval != 0)) return null
        if (!worktreePath.isDirectory || branch.isBlank()) return null
        val headSha = committer.commit(worktreePath, branch, turn.coerceAtLeast(0))?.trim().orEmpty()
        if (headSha.isBlank()) return null
        val checkpoint =
            JobCheckpoint(
                jobId = jobId,
                repo = repo,
                baseBranch = baseBranch,
                branch = branch,
                status = "checkpointed",
                phase = "wip_turn_$turn",
                worktreePath = worktreePath.absolutePath,
                headSha = headSha,
                turn = turn.coerceAtLeast(0),
                prompt = prompt,
            )
        store.save(checkpoint)
        return checkpoint
    }

    fun buildResumeRequest(jobId: String): ResumeRequest? = store.get(jobId)?.let(::buildResumeRequest)

    fun buildResumeRequest(checkpoint: JobCheckpoint): ResumeRequest {
        val originalPrompt = checkpoint.prompt.trim()
        val context =
            "[AUTO_WIP_RESUME]\nResume job ${checkpoint.jobId} at commit ${checkpoint.headSha} " +
                "on branch ${checkpoint.branch} (last checkpoint turn ${checkpoint.turn}).\n" +
                "Worktree retained at ${checkpoint.worktreePath}. Inspect the existing diff/history, continue unfinished work, " +
                "and run verification before delivery. allowAutoMerge=false.\n[/AUTO_WIP_RESUME]"
        return ResumeRequest(
            resumedFromJobId = checkpoint.jobId,
            repo = checkpoint.repo,
            baseBranch = checkpoint.baseBranch.ifBlank { "main" },
            newBranch = checkpoint.branch,
            headSha = checkpoint.headSha,
            prompt = if (originalPrompt.isBlank()) context else "$context\n\nOriginal task:\n$originalPrompt",
            allowAutoMerge = false,
        )
    }

    private object GitCommitter {
        fun commit(worktree: File, turn: Int): String? {
            val status = run(worktree, listOf("git", "status", "--porcelain")) ?: return null
            if (status.first != 0 || status.second.isBlank()) return null
            if (run(worktree, listOf("git", "add", "-A"))?.first != 0) return null
            val commit =
                run(
                    worktree,
                    listOf(
                        "git", "-c", "user.name=Tessera VPS", "-c", "user.email=vps@tessera.local",
                        "commit", "-m", "wip(vps): checkpoint turn $turn",
                    ),
                ) ?: return null
            if (commit.first != 0) return null
            return run(worktree, listOf("git", "rev-parse", "HEAD"))
                ?.takeIf { it.first == 0 }
                ?.second
                ?.trim()
                ?.ifBlank { null }
        }

        private fun run(worktree: File, args: List<String>): Pair<Int, String>? =
            runCatching {
                val process =
                    ProcessBuilder(args)
                        .directory(worktree)
                        .redirectErrorStream(true)
                        .start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                if (!process.waitFor(30, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    return null
                }
                process.exitValue() to output
            }.getOrNull()
    }

    companion object {
        const val DEFAULT_CHECKPOINT_TURN_INTERVAL = 4

        /** Begins the message of every commit that only keeps unfinished work. */
        const val CHECKPOINT_PREFIX = "wip(vps): checkpoint"
        fun commitMessage(turn: Int): String = "$CHECKPOINT_PREFIX turn $turn"
    }
}
