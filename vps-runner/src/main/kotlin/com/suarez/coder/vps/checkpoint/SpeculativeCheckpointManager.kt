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
    private val sanitizedJobId: String = sanitize(jobId)
    
    fun capture(label: String): SpeculativeSnapshot? {
        try {
            val id = UUID.randomUUID().toString().replace("-", "").substring(0, 12)
            val refName = "refs/tessera/speculative/$sanitizedJobId/$id"
            val ts = System.currentTimeMillis()
            
            // Try to create a commit of working tree without modifying HEAD
            // Use git commit-tree approach with temporary index
            val treeSha = createTreeFromWorkingTree() ?: return null
            val parentSha = getHeadCommit() ?: ""
            val commitSha = createCommit(treeSha, parentSha, label) ?: return null
            updateRef(refName, commitSha) ?: return null
            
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
            val refName = "refs/tessera/speculative/$sanitizedJobId/$snapshotId"
            val commitSha = getRef(refName) ?: return false
            val treeSha = getCommitTree(commitSha) ?: return false
            
            // Restore working tree to treeSha
            restoreWorkingTree(treeSha)
            return true
        } catch (e: Exception) {
            return false
        }
    }
    
    fun listSnapshots(): List<SpeculativeSnapshot> {
        try {
            val snapshots = mutableListOf<SpeculativeSnapshot>()
            val output = runGit("for-each-ref", "--format=%(refname) %(objectname) %(subject) %(creatordate:unix)", "refs/tessera/speculative/$sanitizedJobId")
            if (output.isNullOrBlank()) return emptyList()
            output.lines().forEach { line ->
                if (line.isBlank()) return@forEach
                val parts = line.split("\\s+".toRegex(), 4)
                if (parts.size >= 4) {
                    val ref = parts[0]
                    val sha = parts[1]
                    val subject = parts[2]
                    val ts = parts[3].toLongOrNull() ?: System.currentTimeMillis()
                    val id = ref.substringAfterLast('/')
                    snapshots.add(SpeculativeSnapshot(id, ref, sha, subject, ts * 1000))
                }
            }
            return snapshots.sortedByDescending { it.createdAtMs }
        } catch (e: Exception) {
            return emptyList()
        }
    }
    
    fun pruneAll(): Int {
        try {
            val snaps = listSnapshots()
            var count = 0
            snaps.forEach { snap ->
                if (deleteRef(snap.refName)) count++
            }
            return count
        } catch (e: Exception) {
            return 0
        }
    }
    
    private fun sanitize(s: String): String {
        return s.replace("[^a-zA-Z0-9_-]".toRegex(), "_")
    }
    
    private fun runGit(vararg args: String): String? {
        return try {
            val pb = ProcessBuilder("git", *args)
                .directory(worktreeDir)
                .redirectErrorStream(true)
            val proc = pb.start()
            proc.waitFor(30, TimeUnit.SECONDS)
            val out = proc.inputStream.bufferedReader().readText()
            if (proc.exitValue() == 0) out.trim() else null
        } catch (e: Exception) {
            null
        }
    }
    
    private fun createTreeFromWorkingTree(): String? {
        // Add all changes to a temporary index
        val indexFile = File(worktreeDir, ".git/tessera_index_${UUID.randomUUID()}")
        val env = mapOf("GIT_INDEX_FILE" to indexFile.absolutePath)
        val addOut = runGitWithEnv(env, "add", "-A")
        if (addOut == null && !indexFile.exists()) {
            // fallback
        }
        val tree = runGitWithEnv(env, "write-tree")
        // cleanup
        indexFile.delete()
        return tree
    }
    
    private fun getHeadCommit(): String? {
        return runGit("rev-parse", "HEAD")
    }
    
    private fun createCommit(treeSha: String, parentSha: String, label: String): String? {
        val msg = label.replace("\n", " ").replace("\r", " ")
        val env = if (parentSha.isNotEmpty()) {
            mapOf(
                "GIT_AUTHOR_NAME" to "Tessera",
                "GIT_AUTHOR_EMAIL" to "tessera@local",
                "GIT_COMMITTER_NAME" to "Tessera",
                "GIT_COMMITTER_EMAIL" to "tessera@local"
            )
        } else {
            mapOf(
                "GIT_AUTHOR_NAME" to "Tessera",
                "GIT_AUTHOR_EMAIL" to "tessera@local",
                "GIT_COMMITTER_NAME" to "Tessera",
                "GIT_COMMITTER_EMAIL" to "tessera@local"
            )
        }
        val args = if (parentSha.isNotEmpty()) {
            arrayOf("commit-tree", treeSha, "-p", parentSha, "-m", msg)
        } else {
            arrayOf("commit-tree", treeSha, "-m", msg)
        }
        return runGitWithEnv(env, *args)
    }
    
    private fun updateRef(refName: String, commitSha: String): String? {
        return runGit("update-ref", refName, commitSha)
    }
    
    private fun getRef(refName: String): String? {
        return runGit("rev-parse", refName)
    }
    
    private fun getCommitTree(commitSha: String): String? {
        return runGit("rev-parse", "$commitSha^{tree}")
    }
    
    private fun restoreWorkingTree(treeSha: String): String? {
        return runGit("read-tree", "-u", "--reset", treeSha)
    }
    
    private fun deleteRef(refName: String): Boolean {
        val out = runGit("update-ref", "-d", refName)
        return out != null
    }
    
    private fun runGitWithEnv(env: Map<String, String>, vararg args: String): String? {
        return try {
            val pb = ProcessBuilder("git", *args)
                .directory(worktreeDir)
                .redirectErrorStream(true)
            pb.environment().putAll(env)
            val proc = pb.start()
            proc.waitFor(30, TimeUnit.SECONDS)
            val out = proc.inputStream.bufferedReader().readText()
            if (proc.exitValue() == 0) out.trim() else null
        } catch (e: Exception) {
            null
        }
    }
}
