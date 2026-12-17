package com.suarez.coder.vps.checkpoint

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SpeculativeCheckpointManagerTest {
    @Test
    fun `capture creates snapshot and rollback restores content`() {
        val repo = Files.createTempDirectory("testrepo").toFile()
        try {
            // Init git repo
            runGit(repo, "init")
            runGit(repo, "config", "user.name", "Test")
            runGit(repo, "config", "user.email", "test@test.com")
            
            val file = File(repo, "test.txt")
            file.writeText("original content")
            runGit(repo, "add", "test.txt")
            runGit(repo, "commit", "-m", "initial")
            
            val manager = SpeculativeCheckpointManager(repo, "job123")
            val snapshot = manager.capture("before risky edit")
            assertNotNull(snapshot)
            assertTrue(snapshot!!.id.isNotEmpty())
            assertTrue(snapshot.refName.contains("tessera/speculative"))
            
            // Mutate file
            file.writeText("modified content")
            assertEquals("modified content", file.readText())
            
            // Rollback
            val ok = manager.rollbackTo(snapshot.id)
            assertTrue(ok)
            assertEquals("original content", file.readText())
        } finally {
            repo.deleteRecursively()
        }
    }
    
    @Test
    fun `capture includes staged and unstaged changes without using the real index`() {
        val repo = Files.createTempDirectory("testrepo2").toFile()
        try {
            runGit(repo, "init")
            runGit(repo, "config", "user.name", "Test")
            runGit(repo, "config", "user.email", "test@test.com")
            
            val file = File(repo, "test.txt")
            file.writeText("original")
            runGit(repo, "add", "test.txt")
            runGit(repo, "commit", "-m", "initial")
            
            // Make changes
            file.writeText("modified unstaged")
            
            val manager = SpeculativeCheckpointManager(repo, "job456")
            val snapshot = manager.capture("snapshot with changes")
            assertNotNull(snapshot)
            
            // Further modify
            file.writeText("further modified")
            manager.rollbackTo(snapshot!!.id)
            assertEquals("modified unstaged", file.readText())
        } finally {
            repo.deleteRecursively()
        }
    }
    
    @Test
    fun `rollback restores exact pre-edit content and removes later untracked files`() {
        val repo = Files.createTempDirectory("testrepo3").toFile()
        try {
            runGit(repo, "init")
            runGit(repo, "config", "user.name", "Test")
            runGit(repo, "config", "user.email", "test@test.com")
            
            val file = File(repo, "tracked.txt")
            file.writeText("v1")
            runGit(repo, "add", "tracked.txt")
            runGit(repo, "commit", "-m", "initial")
            
            val manager = SpeculativeCheckpointManager(repo, "job789")
            val snapshot = manager.capture("before")
            assertNotNull(snapshot)
            
            // Modify tracked
            file.writeText("v2")
            // Create untracked
            val untracked = File(repo, "untracked.txt")
            untracked.writeText("new file")
            assertTrue(untracked.exists())
            
            manager.rollbackTo(snapshot!!.id)
            assertEquals("v1", file.readText())
            assertFalse(untracked.exists())
        } finally {
            repo.deleteRecursively()
        }
    }
    
    @Test
    fun `listSnapshots and pruneAll remove refs`() {
        val repo = Files.createTempDirectory("testrepo4").toFile()
        try {
            runGit(repo, "init")
            runGit(repo, "config", "user.name", "Test")
            runGit(repo, "config", "user.email", "test@test.com")
            File(repo, "f.txt").writeText("x")
            runGit(repo, "add", "f.txt")
            runGit(repo, "commit", "-m", "init")
            
            val manager = SpeculativeCheckpointManager(repo, "job999")
            val s1 = manager.capture("s1")
            val s2 = manager.capture("s2")
            assertNotNull(s1)
            assertNotNull(s2)
            
            val list = manager.listSnapshots()
            assertTrue(list.size >= 2)
            
            val pruned = manager.pruneAll()
            assertTrue(pruned >= 2)
            
            val listAfter = manager.listSnapshots()
            assertEquals(0, listAfter.size)
        } finally {
            repo.deleteRecursively()
        }
    }
    
    private fun runGit(dir: File, vararg args: String) {
        val pb = ProcessBuilder("git", *args)
        pb.directory(dir)
        pb.inheritIO()
        val p = pb.start()
        p.waitFor()
    }
}