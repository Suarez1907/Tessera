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
    private val sanitizedJobId = sanitizeJobId(jobId)
    private val refPrefix = "refs/tessera/speculative/$sanitizedJobId"
    
    fun capture(label: String): SpeculativeSnapshot? {
        try {
            val id = UUID.randomUUID().toString().substring(0, 8)
            val refName = "$refPrefix/$id"
            val timestamp = System.currentTimeMillis()
            
            // Create a commit of the current working tree using a temporary index
            val commitSha = createSnapshotCommit(label, timestamp) ?: return null
            
            // Store as a ref
            runGit("update-ref", refName, commitSha)
            
            return SpeculativeSnapshot(
                id = id,
                refName = refName,
                commitSha = commitSha,
                label = label,
                createdAtMs = timestamp
            )
        } catch (e: Exception) {
            return null
        }
    }
    
    fun rollbackTo(snapshotId: String): Boolean {
        try {
            val refName = "$refPrefix/$snapshotId"
            val commitSha = getRefCommitSha(refName) ?: return false
            
            // Restore working tree to the snapshot commit
            runGit("checkout", commitSha, "--", ".")
            // Also clean untracked files
            runGit("clean", "-fd")
            return true
        } catch (e: Exception) {
            return false
        }
    }
    
    fun listSnapshots(): List<SpeculativeSnapshot> {
        try {
            val output = runGitCapture("for-each-ref", "--format=%(refname)|%(objectname)|%(subject)|%(creatordate:unix)", refPrefix)
            if (output.isBlank()) return emptyList()
            
            return output.lines()
                .filter { it.isNotBlank() }
                .mapNotNull { line ->
                    val parts = line.split('|', limit = 4)
                    if (parts.size >= 4) {
                        val refName = parts[0]
                        val commitSha = parts[1]
                        val subject = parts[2]
                        val createdAt = parts[3].toLongOrNull() ?: System.currentTimeMillis()
                        val id = refName.substringAfterLast('/')
                        SpeculativeSnapshot(
                            id = id,
                            refName = refName,
                            commitSha = commitSha,
                            label = subject,
                            createdAtMs = createdAt * 1000
                        )
                    } else null
                }
                .sortedByDescending { it.createdAtMs }
        } catch (e: Exception) {
            return emptyList()
        }
    }
    
    fun pruneAll(): Int {
        val snapshots = listSnapshots()
        snapshots.forEach { snapshot ->
            try {
                runGit("update-ref", "-d", snapshot.refName)
            } catch (e: Exception) {
                // Ignore individual failures
            }
        }
        return snapshots.size
    }
    
    private fun createSnapshotCommit(label: String, timestamp: Long): String? {
        try {
            // Use git stash create to create a commit without touching stash list
            val stashCommit = runGitCapture("stash", "create")
            if (stashCommit.isNotBlank()) {
                // If stash create succeeded, that's our snapshot
                val commitSha = stashCommit.trim()
                // Create a proper commit with message
                runGit("commit-tree", commitSha, "-m", label)
                // Get the new commit
                return runGitCapture("rev-parse", "HEAD").trim().takeIf { it.isNotBlank() }
                    ?: commitSha
            }
            // Fallback: add all and commit
            runGit("add", "-A")
            runGit("commit", "-m", label, "--allow-empty")
            return runGitCapture("rev-parse", "HEAD").trim()
        } catch (e: Exception) {
            // Fallback: try using a different approach
            try {
                runGit("add", "-A")
                runGit("commit", "-m", label, "--allow-empty")
                return runGitCapture("rev-parse", "HEAD").trim()
            } catch (e2: Exception) {
                return null
            }
        }
    }
    
    private fun getRefCommitSha(refName: String): String? {
        return try {
            runGitCapture("rev-parse", refName).trim().takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
    }
    
    private fun runGit(vararg args: String) {
        val process = ProcessBuilder("git", *args)
            .directory(worktreeDir)
            .redirectErrorStream(true)
            .start()
        process.waitFor(30, TimeUnit.SECONDS)
    }
    
    private fun runGitCapture(vararg args: String): String {
        val process = ProcessBuilder("git", *args)
            .directory(worktreeDir)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor(30, TimeUnit.SECONDS)
        return output
    }
    
    private fun sanitizeJobId(jobId: String): String {
        return jobId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
    }
}
