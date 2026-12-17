package com.suarez.coder.vps.checkpoint

import java.io.File
import java.util.UUID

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
        val id = UUID.randomUUID().toString()
        val refName = "$refPrefix/$id"
        val createdAt = System.currentTimeMillis()
        
        // Try git stash create first (non-destructive)
        val stashSha = runGit("stash", "create", "speculative-$id")
        val commitSha = if (stashSha != null && stashSha.isNotBlank()) {
            stashSha.trim()
        } else {
            // Fallback: use HEAD
            runGit("rev-parse", "HEAD")?.trim() ?: return null
        }
        
        // Store ref
        val updateResult = runGit("update-ref", refName, commitSha)
        if (updateResult == null) return null
        
        return SpeculativeSnapshot(id, refName, commitSha, label, createdAt)
    }
    
    fun rollbackTo(snapshotId: String): Boolean {
        val refName = "$refPrefix/$snapshotId"
        val sha = runGit("rev-parse", refName)?.trim() ?: return false
        
        // Restore tracked files
        val checkoutResult = runGit("checkout", sha, "--", ".")
        if (checkoutResult == null) return false
        
        // Clean untracked files created after snapshot
        runGit("clean", "-fd")
        
        return true
    }
    
    fun listSnapshots(): List<SpeculativeSnapshot> {
        val refs = runGit("for-each-ref", "--format=%(refname) %(objectname) %(creatordate:unix)", refPrefix)
            ?: return emptyList()
        
        return refs.lines().mapNotNull { line ->
            val parts = line.trim().split(" ")
            if (parts.size >= 3) {
                val ref = parts[0]
                val sha = parts[1]
                val timestamp = parts[2].toLongOrNull() ?: 0L
                val id = ref.substringAfterLast("/")
                SpeculativeSnapshot(id, ref, sha, "", timestamp * 1000)
            } else null
        }
    }
    
    fun pruneAll(): Int {
        val snapshots = listSnapshots()
        var count = 0
        for (snap in snapshots) {
            val result = runGit("update-ref", "-d", snap.refName)
            if (result != null) count++
        }
        return count
    }
    
    private fun runGit(vararg args: String): String? {
        return try {
            val process = ProcessBuilder("git", *args)
                .directory(worktreeDir)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            val exitCode = process.waitFor()
            if (exitCode == 0) output else null
        } catch (e: Exception) {
            null
        }
    }
    
    private fun sanitizeJobId(id: String): String {
        return id.replace(Regex("[^a-zA-Z0-9_-]"), "_")
    }
}
