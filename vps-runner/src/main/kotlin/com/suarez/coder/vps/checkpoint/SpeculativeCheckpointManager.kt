package com.suarez.coder.vps.checkpoint

import java.io.File
import java.util.UUID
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
    private val refPrefix = "refs/tessera/speculative/$sanitizedJobId"
    
    fun capture(label: String): SpeculativeSnapshot? {
        val id = UUID.randomUUID().toString().substring(0, 8)
        val refName = "$refPrefix/$id"
        
        return try {
            // Use git stash create to snapshot without modifying HEAD/index
            val stashSha = runGit("stash", "create", "speculative-$id")
            val commitSha = if (stashSha.isNotBlank()) {
                stashSha.trim()
            } else {
                // Fallback to HEAD if no changes
                runGit("rev-parse", "HEAD").trim()
            }
            
            if (commitSha.isBlank()) return null
            
            // Create ref
            runGit("update-ref", refName, commitSha)
            
            SpeculativeSnapshot(
                id = id,
                refName = refName,
                commitSha = commitSha,
                label = label,
                createdAtMs = System.currentTimeMillis()
            )
        } catch (e: Exception) {
            null
        }
    }
    
    fun rollbackTo(snapshotId: String): Boolean {
        val refName = "$refPrefix/$snapshotId"
        return try {
            val sha = runGit("rev-parse", refName).trim()
            if (sha.isBlank()) return false
            
            // Restore tracked files
            runGit("checkout", sha, "--", ".")
            // Clean untracked files created after snapshot
            runGit("clean", "-fd")
            true
        } catch (e: Exception) {
            false
        }
    }
    
    fun listSnapshots(): List<SpeculativeSnapshot> {
        return try {
            val output = runGit("for-each-ref", "--format=%(refname) %(objectname) %(creatordate:unix)", refPrefix)
            output.lines().filter { it.isNotBlank() }.map { line ->
                val parts = line.split(" ")
                val ref = parts[0]
                val sha = parts[1]
                val timestamp = parts.getOrNull(2)?.toLongOrNull() ?: 0L
                val id = ref.substringAfterLast("/")
                SpeculativeSnapshot(
                    id = id,
                    refName = ref,
                    commitSha = sha,
                    label = "snapshot-$id",
                    createdAtMs = timestamp * 1000
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }
    
    fun pruneAll(): Int {
        return try {
            val refs = runGit("for-each-ref", "--format=%(refname)", refPrefix)
                .lines().filter { it.isNotBlank() }
            var count = 0
            refs.forEach { ref ->
                runGit("update-ref", "-d", ref)
                count++
            }
            count
        } catch (e: Exception) {
            0
        }
    }
    
    private fun runGit(vararg args: String): String {
        val process = ProcessBuilder("git", *args)
            .directory(worktreeDir)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor(30, TimeUnit.SECONDS)
        return output
    }
}
