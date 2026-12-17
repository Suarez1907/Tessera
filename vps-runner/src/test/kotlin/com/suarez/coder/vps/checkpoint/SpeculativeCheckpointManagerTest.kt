package com.suarez.coder.vps.checkpoint

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SpeculativeCheckpointManagerTest {
    
    @TempDir
    lateinit var tempDir: File
    
    @Test
    fun `test capture before risky edit and rollback restores exact content`() {
        // Initialize git repo
        initGitRepo(tempDir)
        
        // Create initial file
        val testFile = File(tempDir, "test.txt")
        testFile.writeText("original content")
        
        // Commit initial state
        runGit(tempDir, "add", ".")
        runGit(tempDir, "commit", "-m", "Initial commit")
        
        val manager = SpeculativeCheckpointManager(tempDir, "test-job-123")
        
        // Capture snapshot before risky edit
        val snapshot = manager.capture("before risky edit")
        assertNotNull(snapshot)
        assertEquals("before risky edit", snapshot.label)
        
        // Mutate file
        testFile.writeText("modified content")
        
        // Rollback to snapshot
        val rollbackSuccess = manager.rollbackTo(snapshot.id)
        assertTrue(rollbackSuccess)
        
        // Verify content restored
        assertEquals("original content", testFile.readText())
    }
    
    @Test
    fun `test listSnapshots returns captured snapshots`() {
        initGitRepo(tempDir)
        
        val testFile = File(tempDir, "test.txt")
        testFile.writeText("content")
        runGit(tempDir, "add", ".")
        runGit(tempDir, "commit", "-m", "Initial")
        
        val manager = SpeculativeCheckpointManager(tempDir, "test-job-456")
        
        val snapshot1 = manager.capture("snapshot 1")
        val snapshot2 = manager.capture("snapshot 2")
        
        assertNotNull(snapshot1)
        assertNotNull(snapshot2)
        
        val snapshots = manager.listSnapshots()
        assertEquals(2, snapshots.size)
        assertTrue(snapshots.any { it.id == snapshot1.id })
        assertTrue(snapshots.any { it.id == snapshot2.id })
    }
    
    @Test
    fun `test pruneAll removes all refs`() {
        initGitRepo(tempDir)
        
        val testFile = File(tempDir, "test.txt")
        testFile.writeText("content")
        runGit(tempDir, "add", ".")
        runGit(tempDir, "commit", "-m", "Initial")
        
        val manager = SpeculativeCheckpointManager(tempDir, "test-job-789")
        
        manager.capture("snapshot 1")
        manager.capture("snapshot 2")
        manager.capture("snapshot 3")
        
        val snapshotsBefore = manager.listSnapshots()
        assertEquals(3, snapshotsBefore.size)
        
        val prunedCount = manager.pruneAll()
        assertEquals(3, prunedCount)
        
        val snapshotsAfter = manager.listSnapshots()
        assertEquals(0, snapshotsAfter.size)
    }
    
    @Test
    fun `test rollback cleans untracked files created after snapshot`() {
        initGitRepo(tempDir)
        
        val testFile = File(tempDir, "test.txt")
        testFile.writeText("original")
        runGit(tempDir, "add", ".")
        runGit(tempDir, "commit", "-m", "Initial")
        
        val manager = SpeculativeCheckpointManager(tempDir, "test-job-cleanup")
        
        val snapshot = manager.capture("before creating untracked")
        assertNotNull(snapshot)
        
        // Create untracked file
        val untrackedFile = File(tempDir, "untracked.txt")
        untrackedFile.writeText("untracked content")
        
        // Rollback
        val rollbackSuccess = manager.rollbackTo(snapshot.id)
        assertTrue(rollbackSuccess)
        
        // Untracked file should be removed
        assertTrue(!untrackedFile.exists())
    }
    
    private fun initGitRepo(dir: File) {
        runGit(dir, "init")
        runGit(dir, "config", "user.email", "test@example.com")
        runGit(dir, "config", "user.name", "Test User")
    }
    
    private fun runGit(dir: File, vararg args: String): Int {
        val process = ProcessBuilder("git", *args)
            .directory(dir)
            .redirectErrorStream(true)
            .start()
        process.waitFor()
        return process.exitValue()
    }
}
