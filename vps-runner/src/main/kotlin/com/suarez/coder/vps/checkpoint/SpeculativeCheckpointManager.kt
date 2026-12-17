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
            val id = UUID.randomUUID().toString().replace("-", "").take(16)
            val refName = "$refBase/$id"
            val ts = System.currentTimeMillis()
            
            // Try to create a commit of the current working tree using a temporary index
            val commitSha = createCommitFromWorkingTree(label, ts) ?: return null
            
            // Create the ref pointing to this commit
            val createRefCmd = arrayOf(
                "git", "update-ref", refName, commitSha
            )
            val refResult = runGit(worktreeDir, *createRefCmd)
            if (refResult.exitCode != 0) {
                return null
            }
            
            return SpeculativeSnapshot(
                id = id,
                refName = refName,
                commitSha = commitSha,
                label = label,
                createdAtMs = ts
            )
        } catch (e: Exception) {
            return null
        }
    }
    
    fun rollbackTo(snapshotId: String): Boolean {
        try {
            val refName = "$refBase/$snapshotId"
            // Verify ref exists
            val showRefCmd = arrayOf("git", "show-ref", "--verify", "--quiet", refName)
            if (runGit(worktreeDir, *showRefCmd).exitCode != 0) {
                return false
            }
            
            // Get commit SHA
            val revParseCmd = arrayOf("git", "rev-parse", refName)
            val revResult = runGit(worktreeDir, *revParseCmd)
            if (revResult.exitCode != 0) {
                return false
            }
            val commitSha = revResult.output.trim()
            
            // Restore working tree to this commit (clean)
            val restoreCmd = arrayOf(
                "git", "restore", "--source=$commitSha", "--staged", "--worktree", "."
            )
            val restoreResult = runGit(worktreeDir, *restoreCmd)
            if (restoreResult.exitCode != 0) {
                return false
            }
            
            // Clean untracked files and directories
            val cleanCmd = arrayOf("git", "clean", "-fd")
            runGit(worktreeDir, *cleanCmd)
            
            return true
        } catch (e: Exception) {
            return false
        }
    }
    
    fun listSnapshots(): List<SpeculativeSnapshot> {
        try {
            val forEachRefCmd = arrayOf(
                "git", "for-each-ref", "--format=%(refname) %(objectname) %(creatordate:unix) %(subject)",
                refBase
            )
            val result = runGit(worktreeDir, *forEachRefCmd)
            if (result.exitCode != 0) {
                return emptyList()
            }
            
            val snapshots = mutableListOf<SpeculativeSnapshot>()
            result.output.lines().forEach { line ->
                if (line.isBlank()) return@forEach
                val parts = line.split("\\s+".toRegex(), limit = 4)
                if (parts.size >= 4) {
                    val refName = parts[0]
                    val commitSha = parts[1]
                    val createdAt = parts[2].toLongOrNull() ?: System.currentTimeMillis()
                    val label = parts[3]
                    val id = refName.substringAfterLast('/')
                    snapshots.add(
                        SpeculativeSnapshot(
                            id = id,
                            refName = refName,
                            commitSha = commitSha,
                            label = label,
                            createdAtMs = createdAt * 1000
                        )
                    )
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
            if (snapshots.isEmpty()) return 0
            var count = 0
            snapshots.forEach { snap ->
                val deleteCmd = arrayOf("git", "update-ref", "-d", snap.refName)
                if (runGit(worktreeDir, *deleteCmd).exitCode == 0) {
                    count++
                }
            }
            return count
        } catch (e: Exception) {
            return 0
        }
    }
    
    private fun createCommitFromWorkingTree(label: String, ts: Long): String? {
        // Use git stash create to get a commit of working tree, then use it
        val stashCreateCmd = arrayOf("git", "stash", "create")
        val stashResult = runGit(worktreeDir, *stashCreateCmd)
        if (stashResult.exitCode == 0 && stashResult.output.isNotBlank()) {
            val commit = stashResult.output.trim()
            // Create a proper commit with message
            val commitTreeCmd = arrayOf("git", "commit-tree", commit + "^{tree}", "-m", label)
            val treeResult = runGit(worktreeDir, *commitTreeCmd)
            if (treeResult.exitCode == 0 && treeResult.output.isNotBlank()) {
                return treeResult.output.trim()
            }
            return commit
        }
        
        // Fallback: use git commit-tree from index if nothing to stash
        val writeTreeCmd = arrayOf("git", "write-tree")
        val writeTreeResult = runGit(worktreeDir, *writeTreeCmd)
        if (writeTreeResult.exitCode != 0) {
            return null
        }
        val tree = writeTreeResult.output.trim()
        val commitTreeCmd = arrayOf("git", "commit-tree", tree, "-m", label)
        val commitResult = runGit(worktreeDir, *commitTreeCmd)
        if (commitResult.exitCode != 0) {
            return null
        }
        return commitResult.output.trim()
    }
    
    private fun sanitize(s: String): String {
        return s.replace(Regex("[^A-Za-z0-9_.-]"), "_")
    }
    
    private data class GitResult(val exitCode: Int, val output: String)
    
    private fun runGit(dir: File, vararg args: String): GitResult {
        val pb = ProcessBuilder(*args)
        pb.directory(dir)
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val output = proc.inputStream.bufferedReader().readText()
        proc.waitFor(30, TimeUnit.SECONDS)
        return GitResult(proc.exitValue(), output)
    }
}