package com.suarez.coder.vps.checkpoint

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SpeculativeCheckpointManagerTest {
    
    @Test
    fun `capture before risky edit and rollback restores exact content`() {
        val tempDir = Files.createTempDirectory("checkpoint-test").toFile()
        try {
            // Initialize git repo
            initGitRepo(tempDir)
            
            val testFile = File(tempDir, "test.txt")
            testFile.writeText("original content")
            runGit(tempDir, "add", "test.txt")
            runGit(tempDir, "commit", "-m", "initial")
            
            val manager = SpeculativeCheckpointManager(tempDir, "job-123")
            
            // Capture snapshot
            val snapshot = manager.capture("before risky edit")
            assertNotNull("Snapshot should be created", snapshot)
            assertTrue("Ref name should contain job id", snapshot!!.refName.contains("job-123"))
            
            // Mutate file
            testFile.writeText("modified content")
            
            // Rollback
            val success = manager.rollbackTo(snapshot.id)
            assertTrue("Rollback should succeed", success)
            assertEquals("Content should be restored", "original content", testFile.readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }
    
    @Test
    fun `listSnapshots returns created snapshots`() {
        val tempDir = Files.createTempDirectory("checkpoint-list-test").toFile()
        try {
            initGitRepo(tempDir)
            File(tempDir, "test.txt").writeText("content")
            runGit(tempDir, "add", "test.txt")
            runGit(tempDir, "commit", "-m", "initial")
            
            val manager = SpeculativeCheckpointManager(tempDir, "job-456")
            
            val snapshot1 = manager.capture("first")
            val snapshot2 = manager.capture("second")
            
            val snapshots = manager.listSnapshots()
            assertEquals("Should have 2 snapshots", 2, snapshots.size)
            assertTrue("Should contain first snapshot", snapshots.any { it.id == snapshot1?.id })
            assertTrue("Should contain second snapshot", snapshots.any { it.id == snapshot2?.id })
        } finally {
            tempDir.deleteRecursively()
        }
    }
    
    @Test
    fun `pruneAll removes all refs`() {
        val tempDir = Files.createTempDirectory("checkpoint-prune-test").toFile()
        try {
            initGitRepo(tempDir)
            File(tempDir, "test.txt").writeText("content")
            runGit(tempDir, "add", "test.txt")
            runGit(tempDir, "commit", "-m", "initial")
            
            val manager = SpeculativeCheckpointManager(tempDir, "job-789")
            
            manager.capture("first")
            manager.capture("second")
            
            val pruned = manager.pruneAll()
            assertEquals("Should prune 2 refs", 2, pruned)
            
            val snapshots = manager.listSnapshots()
            assertTrue("Should have no snapshots after prune", snapshots.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }
    
    private fun initGitRepo(dir: File) {
        runGit(dir, "init")
        runGit(dir, "config", "user.email", "test@test.com")
        runGit(dir, "config", "user.name", "Test User")
    }
    
    private fun runGit(dir: File, vararg args: String) {
        val process = ProcessBuilder("git", *args)
            .directory(dir)
            .redirectErrorStream(true)
            .start()
        process.waitFor()
    }
}
