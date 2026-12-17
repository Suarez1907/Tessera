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
    private val sanitizedJobId = sanitize(jobId)
    private val refBase = "refs/tessera/speculative/$sanitizedJobId"
    
    fun capture(label: String): SpeculativeSnapshot? {
        try {
            val id = UUID.randomUUID().toString().replace("-", "").take(12)
            val refName = "$refBase/$id"
            val timestamp = System.currentTimeMillis()
            
            // Try to create a commit of current working tree without modifying HEAD
            // Use git commit-tree approach with temporary index
            val treeSha = createTreeFromWorkingTree() ?: return null
            val parentSha = getHeadCommit() ?: "4b825dc642cb6eb9a060e54bf8d69288fbee4904" // empty tree
            val commitSha = createCommit(treeSha, parentSha, label) ?: return null
            
            // Create ref
            if (!createRef(refName, commitSha)) return null
            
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
            val refName = "$refBase/$snapshotId"
            val commitSha = getRefCommit(refName) ?: return false
            val treeSha = getCommitTree(commitSha) ?: return false
            
            // Restore working tree from tree
            return restoreWorkingTree(treeSha)
        } catch (e: Exception) {
            return false
        }
    }
    
    fun listSnapshots(): List<SpeculativeSnapshot> {
        return try {
            val output = runGit("for-each-ref", "--format=%(refname) %(objectname) %(subject) %(creatordate:unix)", refBase)
            if (output.isNullOrBlank()) return emptyList()
            
            output.lines().filter { it.isNotBlank() }.mapNotNull { line ->
                val parts = line.split("\\s+".toRegex(), limit = 4)
                if (parts.size >= 4) {
                    val refName = parts[0]
                    val commitSha = parts[1]
                    val subject = parts[2]
                    val created = parts[3].toLongOrNull() ?: System.currentTimeMillis()
                    val id = refName.substringAfterLast('/')
                    SpeculativeSnapshot(id, refName, commitSha, subject, created * 1000)
                } else null
            }.sortedByDescending { it.createdAtMs }
        } catch (e: Exception) {
            emptyList()
        }
    }
    
    fun pruneAll(): Int {
        val snapshots = listSnapshots()
        var count = 0
        snapshots.forEach { snap ->
            if (deleteRef(snap.refName)) count++
        }
        return count
    }
    
    private fun sanitize(s: String): String {
        return s.replace(Regex("[^a-zA-Z0-9_-]"), "_")
    }
    
    private fun createTreeFromWorkingTree(): String? {
        val output = runGit("write-tree")
        return output?.trim()
    }
    
    private fun getHeadCommit(): String? {
        val output = runGit("rev-parse", "HEAD")
        return if (output.isNullOrBlank() || output.contains("unknown revision")) null else output.trim()
    }
    
    private fun createCommit(treeSha: String, parentSha: String, message: String): String? {
        val env = mapOf("GIT_AUTHOR_NAME" to "Tessera", "GIT_AUTHOR_EMAIL" to "tessera@local",
                       "GIT_COMMITTER_NAME" to "Tessera", "GIT_COMMITTER_EMAIL" to "tessera@local")
        val output = runGitWithEnv(env, "commit-tree", treeSha, "-p", parentSha, "-m", message)
        return output?.trim()
    }
    
    private fun createRef(refName: String, commitSha: String): Boolean {
        val output = runGit("update-ref", refName, commitSha)
        return output != null // no error
    }
    
    private fun getRefCommit(refName: String): String? {
        val output = runGit("rev-parse", refName)
        return output?.trim()
    }
    
    private fun getCommitTree(commitSha: String): String? {
        val output = runGit("rev-parse", "$commitSha^{tree}")
        return output?.trim()
    }
    
    private fun restoreWorkingTree(treeSha: String): Boolean {
        // Use git read-tree to update index and checkout
        runGit("read-tree", treeSha) ?: return false
        runGit("checkout-index", "-f", "-a") ?: return false
        // Clean untracked files
        runGit("clean", "-fd")
        return true
    }
    
    private fun deleteRef(refName: String): Boolean {
        runGit("update-ref", "-d", refName)
        return true
    }
    
    private fun runGit(vararg args: String): String? {
        return runGitWithEnv(emptyMap(), *args)
    }
    
    private fun runGitWithEnv(env: Map<String, String>, vararg args: String): String? {
        return try {
            val pb = ProcessBuilder("git", *args)
            pb.directory(worktreeDir)
            pb.environment().putAll(env)
            val process = pb.start()
            val output = process.inputStream.bufferedReader().readText()
            val error = process.errorStream.bufferedReader().readText()
            val finished = process.waitFor(30, TimeUnit.SECONDS)
            if (!finished || process.exitValue() != 0) {
                // Return null on error
                null
            } else {
                output
            }
        } catch (e: Exception) {
            null
        }
    }
}