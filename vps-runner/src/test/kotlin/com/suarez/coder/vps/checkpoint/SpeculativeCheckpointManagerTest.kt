package com.suarez.coder.vps.checkpoint

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SpeculativeCheckpointManagerTest {
    
    @Test
    fun `test capture and rollback`() {
        val repo = Files.createTempDirectory("test_git").toFile()
        try {
            // Init git repo
            runGit(repo, "init")
            runGit(repo, "config", "user.email", "test@test.com")
            runGit(repo, "config", "user.name", "Test")
            
            val file = File(repo, "test.txt")
            file.writeText("original content")
            runGit(repo, "add", "test.txt")
            runGit(repo, "commit", "-m", "initial")
            
            val manager = SpeculativeCheckpointManager(repo, "job123")
            val snapshot = manager.capture("before risky edit")
            assertNotNull(snapshot)
            assertTrue(snapshot!!.refName.contains("refs/tessera/speculative/job123/"))
            
            // Mutate file
            file.writeText("modified content")
            
            // Rollback
            val success = manager.rollbackTo(snapshot.id)
            assertTrue(success)
            assertEquals("original content", file.readText())
        } finally {
            repo.deleteRecursively()
        }
    }
    
    @Test
    fun `test listSnapshots and pruneAll`() {
        val repo = Files.createTempDirectory("test_git").toFile()
        try {
            runGit(repo, "init")
            runGit(repo, "config", "user.email", "test@test.com")
            runGit(repo, "config", "user.name", "Test")
            
            val file = File(repo, "test.txt")
            file.writeText("content")
            runGit(repo, "add", "test.txt")
            runGit(repo, "commit", "-m", "initial")
            
            val manager = SpeculativeCheckpointManager(repo, "job456")
            val snap1 = manager.capture("snap1")
            val snap2 = manager.capture("snap2")
            
            val snapshots = manager.listSnapshots()
            assertEquals(2, snapshots.size)
            assertTrue(snapshots.any { it.label == "snap1" })
            assertTrue(snapshots.any { it.label == "snap2" })
            
            val pruned = manager.pruneAll()
            assertEquals(2, pruned)
            assertEquals(0, manager.listSnapshots().size)
        } finally {
            repo.deleteRecursively()
        }
    }
    
    private fun runGit(dir: File, vararg args: String) {
        val pb = ProcessBuilder("git", *args)
            .directory(dir)
            .redirectErrorStream(true)
        val proc = pb.start()
        proc.waitFor()
        if (proc.exitValue() != 0) {
            throw RuntimeException("Git command failed: ${args.joinToString(" ")}")
        }
    }
}
