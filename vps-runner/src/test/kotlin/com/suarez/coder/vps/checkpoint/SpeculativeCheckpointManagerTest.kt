package com.suarez.coder.vps.checkpoint

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SpeculativeCheckpointManagerTest {
    
    @Test
    fun `capture creates snapshot and rollback restores content`() {
        val repoDir = Files.createTempDirectory("test-git-repo").toFile()
        try {
            // Initialize git repo
            runGit(repoDir, "init")
            runGit(repoDir, "config", "user.email", "test@test.com")
            runGit(repoDir, "config", "user.name", "Test")
            
            // Create initial file
            val testFile = File(repoDir, "test.txt")
            testFile.writeText("original content")
            runGit(repoDir, "add", ".")
            runGit(repoDir, "commit", "-m", "initial")
            
            val manager = SpeculativeCheckpointManager(repoDir, "test-job-123")
            
            // Capture snapshot
            val snapshot = manager.capture("before risky edit")
            assertNotNull(snapshot)
            assertEquals("before risky edit", snapshot?.label)
            
            // Mutate file
            testFile.writeText("modified content")
            
            // Rollback
            val success = manager.rollbackTo(snapshot!!.id)
            assertTrue(success)
            assertEquals("original content", testFile.readText())
        } finally {
            repoDir.deleteRecursively()
        }
    }
    
    @Test
    fun `listSnapshots returns captured snapshots`() {
        val repoDir = Files.createTempDirectory("test-git-repo").toFile()
        try {
            runGit(repoDir, "init")
            runGit(repoDir, "config", "user.email", "test@test.com")
            runGit(repoDir, "config", "user.name", "Test")
            
            val testFile = File(repoDir, "test.txt")
            testFile.writeText("content")
            runGit(repoDir, "add", ".")
            runGit(repoDir, "commit", "-m", "initial")
            
            val manager = SpeculativeCheckpointManager(repoDir, "test-job-456")
            
            val snapshot1 = manager.capture("snapshot 1")
            val snapshot2 = manager.capture("snapshot 2")
            
            val snapshots = manager.listSnapshots()
            assertEquals(2, snapshots.size)
            assertTrue(snapshots.any { it.label == "snapshot 1" })
            assertTrue(snapshots.any { it.label == "snapshot 2" })
        } finally {
            repoDir.deleteRecursively()
        }
    }
    
    @Test
    fun `pruneAll removes all refs`() {
        val repoDir = Files.createTempDirectory("test-git-repo").toFile()
        try {
            runGit(repoDir, "init")
            runGit(repoDir, "config", "user.email", "test@test.com")
            runGit(repoDir, "config", "user.name", "Test")
            
            val testFile = File(repoDir, "test.txt")
            testFile.writeText("content")
            runGit(repoDir, "add", ".")
            runGit(repoDir, "commit", "-m", "initial")
            
            val manager = SpeculativeCheckpointManager(repoDir, "test-job-789")
            
            manager.capture("snapshot 1")
            manager.capture("snapshot 2")
            
            val pruned = manager.pruneAll()
            assertEquals(2, pruned)
            
            val remaining = manager.listSnapshots()
            assertEquals(0, remaining.size)
        } finally {
            repoDir.deleteRecursively()
        }
    }
    
    private fun runGit(dir: File, vararg args: String) {
        val process = ProcessBuilder("git", *args)
            .directory(dir)
            .redirectErrorStream(true)
            .start()
        process.waitFor()
    }
}
