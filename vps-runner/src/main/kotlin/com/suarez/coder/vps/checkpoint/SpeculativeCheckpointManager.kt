package com.suarez.coder.vps.checkpoint

import java.io.File
import java.util.*
import java.util.concurrent.TimeUnit

data class SpeculativeSnapshot(
    val id: String,
    val refName: String,
    val commitSha: String,
    val label: String,
    val createdAtMs: Long
)

class SpeculativeCheckpointManager(
    private val worktreeDir: File,
    private val jobId: String
) {
    private val sanitizedJobId = jobId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
    
    fun capture(label: String): SpeculativeSnapshot? {
        try {
            val id = UUID.randomUUID().toString().substring(0, 8)
            val refName = "refs/tessera/speculative/$sanitizedJobId/$id"
            val timestamp = System.currentTimeMillis()
            
            // Try to create a commit using git commit-tree approach with index
            // First, add all changes to a temporary commit
            val addResult = runGit("add", "-A")
            if (addResult != 0) {
                // Fallback: try stash create
                val stashResult = runGit("stash", "create")
                if (stashResult.stdout.isEmpty()) return null
                val commitSha = stashResult.stdout.trim()
                // Create ref
                runGit("update-ref", refName, commitSha)
                return SpeculativeSnapshot(id, refName, commitSha, label, timestamp)
            }
            
            // Create commit
            val commitResult = runGit("commit", "-m", "Speculative checkpoint: $label", "--no-verify")
            if (commitResult != 0) {
                // Get HEAD as fallback
                val headResult = runGit("rev-parse", "HEAD")
                if (headResult != 0) return null
                val commitSha = headResult.stdout.trim()
                runGit("update-ref", refName, commitSha)
                return SpeculativeSnapshot(id, refName, commitSha, label, timestamp)
            }
            
            // Get the commit SHA
            val revParseResult = runGit("rev-parse", "HEAD")
            if (revParseResult != 0) return null
            val commitSha = revParseResult.stdout.trim()
            
            // Store as ref
            runGit("update-ref", refName, commitSha)
            
            return SpeculativeSnapshot(id, refName, commitSha, label, timestamp)
        } catch (e: Exception) {
            return null
        }
    }
    
    fun rollbackTo(snapshotId: String): Boolean {
        try {
            val snapshots = listSnapshots()
            val snapshot = snapshots.find { it.id == snapshotId } ?: return false
            
            // Reset to the snapshot commit
            val resetResult = runGit("reset", "--hard", snapshot.commitSha)
            if (resetResult != 0) return false
            
            // Clean untracked files
            runGit("clean", "-fd")
            
            return true
        } catch (e: Exception) {
            return false
        }
    }
    
    fun listSnapshots(): List<SpeculativeSnapshot> {
        try {
            val refPath = "refs/tessera/speculative/$sanitizedJobId"
            val result = runGit("for-each-ref", refPath, "--format=%(refname) %(objectname) %(creatordate:unix)")
            if (result != 0) return emptyList()
            
            val snapshots = mutableListOf<SpeculativeSnapshot>()
            result.stdout.lines().forEach { line ->
                if (line.isNotBlank()) {
                    val parts = line.split("\\s+".toRegex(), 3)
                    if (parts.size >= 3) {
                        val refName = parts[0]
                        val commitSha = parts[1]
                        val timestamp = parts[2].toLongOrNull() ?: System.currentTimeMillis()
                        val id = refName.substringAfterLast("/")
                        snapshots.add(
                            SpeculativeSnapshot(
                                id = id,
                                refName = refName,
                                commitSha = commitSha,
                                label = "snapshot-$id",
                                createdAtMs = timestamp * 1000
                            )
                        )
                    }
                }
            }
            return snapshots.sortedByDescending { it.createdAtMs }
        } catch (e: Exception) {
            return emptyList()
        }
    }
    
    fun pruneAll(): Int {
        try {
            val snapshots = listSnapshots()
            var count = 0
            for (snapshot in snapshots) {
                val result = runGit("update-ref", "-d", snapshot.refName)
                if (result == 0) count++
            }
            return count
        } catch (e: Exception) {
            return 0
        }
    }
    
    private data class GitResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String
    )
    
    private fun runGit(vararg args: String): GitResult {
        val process = ProcessBuilder("git", *args)
            .directory(worktreeDir)
            .redirectErrorStream(false)
            .start()
        val stdout = process.inputStream.bufferedReader().readText()
        val stderr = process.errorStream.bufferedReader().readText()
        val exitCode = if (process.waitFor(30, TimeUnit.SECONDS)) {
            process.exitValue()
        } else {
            process.destroyForcibly()
            -1
        }
        return GitResult(exitCode, stdout, stderr)
    }
}
