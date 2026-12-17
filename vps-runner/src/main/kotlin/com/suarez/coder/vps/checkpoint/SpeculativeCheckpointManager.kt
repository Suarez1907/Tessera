package com.suarez.coder.vps.checkpoint

import java.io.File
import java.util.UUID

data class SpeculativeSnapshot(
    val id: String,
    val refName: String,
    val commitSha: String,
    val label: String,
    val createdAtMs: Long,
)

class SpeculativeCheckpointManager(
    private val worktreeDir: File,
    private val jobId: String,
) {
    private val sanitizedJobId = sanitize(jobId)
    private val refPrefix = "refs/tessera/speculative/$sanitizedJobId"

    fun capture(label: String): SpeculativeSnapshot? {
        val id = UUID.randomUUID().toString()
        val refName = "$refPrefix/$id"
        val createdAtMs = System.currentTimeMillis()

        val commitSha = createSnapshotCommit() ?: return null

        val updateRef = runGit("update-ref", refName, commitSha)
        if (updateRef != 0) return null

        return SpeculativeSnapshot(
            id = id,
            refName = refName,
            commitSha = commitSha,
            label = label,
            createdAtMs = createdAtMs,
        )
    }

    fun rollbackTo(snapshotId: String): Boolean {
        val refName = "$refPrefix/$snapshotId"
        val sha = runGitOutput("rev-parse", refName) ?: return false

        val checkout = runGit("checkout", sha, "--", ".")
        if (checkout != 0) return false

        val clean = runGit("clean", "-fd")
        return clean == 0
    }

    fun listSnapshots(): List<SpeculativeSnapshot> {
        val output = runGitOutput("for-each-ref", "--format=%(refname) %(objectname) %(creatordate:unix)", refPrefix)
            ?: return emptyList()
        return output.lines()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                val parts = line.split(" ")
                if (parts.size < 3) return@mapNotNull null
                val refName = parts[0]
                val sha = parts[1]
                val createdAtMs = parts[2].toLongOrNull()?.times(1000) ?: 0L
                val id = refName.substringAfterLast('/')
                SpeculativeSnapshot(
                    id = id,
                    refName = refName,
                    commitSha = sha,
                    label = "",
                    createdAtMs = createdAtMs,
                )
            }
            .sortedBy { it.createdAtMs }
    }

    fun pruneAll(): Int {
        val refs = runGitOutput("for-each-ref", "--format=%(refname)", refPrefix)
            ?.lines()
            ?.filter { it.isNotBlank() }
            ?: return 0
        var count = 0
        for (ref in refs) {
            if (runGit("update-ref", "-d", ref) == 0) {
                count++
            }
        }
        return count
    }

    private fun createSnapshotCommit(): String? {
        // Try git stash create first (non-destructive)
        val stashSha = runGitOutput("stash", "create", "speculative-checkpoint")
        if (!stashSha.isNullOrBlank()) {
            return stashSha.trim()
        }

        // Fallback: create a temporary index and commit
        val tempIndex = File(worktreeDir, ".git/tessera-temp-index-${UUID.randomUUID()}")
        return try {
            val env = mapOf("GIT_INDEX_FILE" to tempIndex.absolutePath)
            runGitWithEnv(env, "add", "-A")
            val tree = runGitOutputWithEnv(env, "write-tree") ?: return null
            val parent = runGitOutput("rev-parse", "HEAD") ?: return null
            val commit = runGitOutputWithEnv(env, "commit-tree", tree.trim(), "-p", parent.trim(), "-m", "speculative-checkpoint")
            commit?.trim()
        } finally {
            tempIndex.delete()
        }
    }

    private fun runGit(vararg args: String): Int {
        return try {
            val process = ProcessBuilder("git", *args)
                .directory(worktreeDir)
                .redirectErrorStream(true)
                .start()
            process.waitFor()
        } catch (_: Exception) {
            -1
        }
    }

    private fun runGitOutput(vararg args: String): String? {
        return try {
            val process = ProcessBuilder("git", *args)
                .directory(worktreeDir)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            val exit = process.waitFor()
            if (exit == 0) output else null
        } catch (_: Exception) {
            null
        }
    }

    private fun runGitWithEnv(env: Map<String, String>, vararg args: String): Int {
        return try {
            val pb = ProcessBuilder("git", *args)
                .directory(worktreeDir)
                .redirectErrorStream(true)
            pb.environment().putAll(env)
            val process = pb.start()
            process.waitFor()
        } catch (_: Exception) {
            -1
        }
    }

    private fun runGitOutputWithEnv(env: Map<String, String>, vararg args: String): String? {
        return try {
            val pb = ProcessBuilder("git", *args)
                .directory(worktreeDir)
                .redirectErrorStream(true)
            pb.environment().putAll(env)
            val process = pb.start()
            val output = process.inputStream.bufferedReader().readText()
            val exit = process.waitFor()
            if (exit == 0) output else null
        } catch (_: Exception) {
            null
        }
    }

    private fun sanitize(input: String): String =
        input.replace(Regex("[^A-Za-z0-9_-]"), "_")
}
