package com.suarez.coder.vps.checkpoint

import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit

data class SpeculativeSnapshot(
    val id: String,
    val refName: String,
    val commitSha: String,
    val label: String,
    val createdAtMs: Long,
)

/**
 * Stores disposable, per-job Git commits without moving HEAD or using the caller's index.
 *
 * A temporary index captures staged, unstaged and non-ignored untracked files. The resulting
 * commit is reachable only through refs/tessera/speculative, so normal branch history is untouched.
 */
class SpeculativeCheckpointManager(
    private val worktreeDir: File,
    private val jobId: String,
) {
    private val sanitizedJobId = sanitizeJobId(jobId)
    private val refPrefix = "refs/tessera/speculative/$sanitizedJobId/"

    @Synchronized
    fun capture(label: String): SpeculativeSnapshot? {
        if (!worktreeDir.isDirectory) return null
        val temporaryIndex =
            try {
                Files.createTempFile("tessera-speculative-index-", ".tmp").toFile()
            } catch (_: Exception) {
                return null
            }
        try {
            val environment = mapOf("GIT_INDEX_FILE" to temporaryIndex.absolutePath)
            val headResult = git(listOf("rev-parse", "--verify", "HEAD"), environment)
            val head = headResult.output.trim()
            val hasHead = headResult.success && head.isNotEmpty()
            val readTree = if (hasHead) listOf("read-tree", "HEAD") else listOf("read-tree", "--empty")
            if (!git(readTree, environment).success) return null
            if (!git(listOf("add", "-A", "--", "."), environment).success) return null
            val treeResult = git(listOf("write-tree"), environment)
            if (!treeResult.success) return null
            val tree = treeResult.output.trim()
            if (tree.isEmpty()) return null

            val id = UUID.randomUUID().toString()
            val commitCommand = mutableListOf("commit-tree", tree)
            if (hasHead) {
                commitCommand.add("-p")
                commitCommand.add(head)
            }
            commitCommand.add("-m")
            commitCommand.add(label)
            val commitResult = git(commitCommand, environment)
            if (!commitResult.success) return null
            val commitSha = commitResult.output.trim()
            if (commitSha.isEmpty()) return null

            val refName = refPrefix + id
            if (!git(listOf("update-ref", refName, commitSha), environment).success) return null
            return SpeculativeSnapshot(id, refName, commitSha, label, System.currentTimeMillis())
        } finally {
            temporaryIndex.delete()
        }
    }

    @Synchronized
    fun rollbackTo(snapshotId: String): Boolean {
        if (!snapshotId.matches(Regex("[A-Za-z0-9-]+"))) return false
        val snapshot = listSnapshots().firstOrNull { it.id == snapshotId } ?: return false
        // read-tree resets both index and tracked worktree files to the exact snapshot tree while
        // leaving HEAD unchanged. Files captured as untracked are tracked by the snapshot commit.
        if (!git(listOf("read-tree", "--reset", "-u", snapshot.commitSha)).success) return false
        return git(listOf("clean", "-fd")).success
    }

    @Synchronized
    fun listSnapshots(): List<SpeculativeSnapshot> {
        val format = "%(refname)%00%(objectname)%00%(contents:subject)%00%(committerdate:unix)"
        val result = git(listOf("for-each-ref", "--format=$format", refPrefix))
        if (!result.success) return emptyList()
        return result.output.lineSequence().mapNotNull { line ->
            val fields = line.split('\u0000')
            if (fields.size != 4 || !fields[0].startsWith(refPrefix)) return@mapNotNull null
            val id = fields[0].removePrefix(refPrefix)
            val createdAtMs = fields[3].toLongOrNull()?.times(1_000L) ?: 0L
            SpeculativeSnapshot(id, fields[0], fields[1], fields[2], createdAtMs)
        }.sortedWith(compareBy<SpeculativeSnapshot> { it.createdAtMs }.thenBy { it.id }).toList()
    }

    @Synchronized
    fun pruneAll(): Int {
        var removed = 0
        listSnapshots().forEach { snapshot ->
            if (git(listOf("update-ref", "-d", snapshot.refName)).success) removed++
        }
        return removed
    }

    private fun git(
        arguments: List<String>,
        additionalEnvironment: Map<String, String> = emptyMap(),
    ): GitResult {
        return try {
            val process =
                ProcessBuilder(listOf("git", "-C", worktreeDir.absolutePath) + arguments)
                    .redirectErrorStream(true)
                    .apply {
                        environment().remove("GIT_DIR")
                        environment().remove("GIT_WORKTREE")
                        environment().putAll(additionalEnvironment)
                        // Snapshot commits must not depend on a developer's global Git identity.
                        environment()["GIT_AUTHOR_NAME"] = "Tessera"
                        environment()["GIT_AUTHOR_EMAIL"] = "tessera@localhost"
                        environment()["GIT_COMMITTER_NAME"] = "Tessera"
                        environment()["GIT_COMMITTER_EMAIL"] = "tessera@localhost"
                    }.start()
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return GitResult(false, "")
            }
            GitResult(process.exitValue() == 0, process.inputStream.bufferedReader().use { it.readText() })
        } catch (_: Exception) {
            GitResult(false, "")
        }
    }

    private data class GitResult(
        val success: Boolean,
        val output: String,
    )

    companion object {
        private fun sanitizeJobId(value: String): String =
            value.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '-' }
                .joinToString("")
                .trim('-', '_')
                .ifBlank { "job" }
    }
}
