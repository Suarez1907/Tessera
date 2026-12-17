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
            runGit(tempDir, "init")
            runGit(tempDir, "config", "user.email", "test@test.com")
            runGit(tempDir, "config", "user.name", "Test")
            
            val testFile = File(tempDir, "test.txt")
            testFile.writeText("original content")
            runGit(tempDir, "add", "test.txt")
            runGit(tempDir, "commit", "-m", "initial")
            
            val manager = SpeculativeCheckpointManager(tempDir, "job-123")
            
            // Capture snapshot
            val snapshot = manager.capture("before risky edit")
            assertNotNull(snapshot)
            assertTrue(snapshot!!.refName.contains("refs/tessera/speculative/job-123"))
            
            // Mutate file
            testFile.writeText("modified content")
            
            // Rollback
            val rollbackResult = manager.rollbackTo(snapshot.id)
            assertTrue(rollbackResult)
            assertEquals("original content", testFile.readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }
    
    @Test
    fun `listSnapshots returns captured snapshots`() {
        val tempDir = Files.createTempDirectory("checkpoint-list-test").toFile()
        try {
            runGit(tempDir, "init")
            runGit(tempDir, "config", "user.email", "test@test.com")
            runGit(tempDir, "config", "user.name", "Test")
            
            val testFile = File(tempDir, "test.txt")
            testFile.writeText("content")
            runGit(tempDir, "add", "test.txt")
            runGit(tempDir, "commit", "-m", "initial")
            
            val manager = SpeculativeCheckpointManager(tempDir, "job-456")
            
            val snap1 = manager.capture("snapshot 1")
            val snap2 = manager.capture("snapshot 2")
            
            val snapshots = manager.listSnapshots()
            assertEquals(2, snapshots.size)
            assertTrue(snapshots.any { it.id == snap1!!.id })
            assertTrue(snapshots.any { it.id == snap2!!.id })
        } finally {
            tempDir.deleteRecursively()
        }
    }
    
    @Test
    fun `pruneAll removes all refs`() {
        val tempDir = Files.createTempDirectory("checkpoint-prune-test").toFile()
        try {
            runGit(tempDir, "init")
            runGit(tempDir, "config", "user.email", "test@test.com")
            runGit(tempDir, "config", "user.name", "Test")
            
            val testFile = File(tempDir, "test.txt")
            testFile.writeText("content")
            runGit(tempDir, "add", "test.txt")
            runGit(tempDir, "commit", "-m", "initial")
            
            val manager = SpeculativeCheckpointManager(tempDir, "job-789")
            
            manager.capture("snapshot 1")
            manager.capture("snapshot 2")
            
            val pruned = manager.pruneAll()
            assertEquals(2, pruned)
            
            val remaining = manager.listSnapshots()
            assertTrue(remaining.isEmpty())
        } finally {
            tempDir.deleteRecursively()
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
