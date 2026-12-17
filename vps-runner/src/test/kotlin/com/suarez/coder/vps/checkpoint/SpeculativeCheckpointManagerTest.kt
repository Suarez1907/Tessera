package com.suarez.coder.vps.checkpoint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SpeculativeCheckpointManagerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var repoDir: File
    private lateinit var manager: SpeculativeCheckpointManager

    @Before
    fun setUp() {
        repoDir = tempFolder.newFolder("repo")
        initGitRepo(repoDir)
        manager = SpeculativeCheckpointManager(repoDir, "test-job-123")
    }

    @Test
    fun `capture creates snapshot and rollback restores content`() {
        val file = File(repoDir, "test.txt")
        file.writeText("original content")
        git(repoDir, "add", "test.txt")
        git(repoDir, "commit", "-m", "initial")

        val snapshot = manager.capture("before risky edit")
        assertNotNull(snapshot)
        assertTrue(snapshot!!.refName.startsWith("refs/tessera/speculative/test-job-123/"))

        file.writeText("modified content")
        val untracked = File(repoDir, "untracked.txt")
        untracked.writeText("untracked")

        val rolledBack = manager.rollbackTo(snapshot.id)
        assertTrue(rolledBack)
        assertEquals("original content", file.readText())
        assertTrue(!untracked.exists())
    }

    @Test
    fun `listSnapshots returns captured snapshots`() {
        val file = File(repoDir, "test.txt")
        file.writeText("content")
        git(repoDir, "add", "test.txt")
        git(repoDir, "commit", "-m", "initial")

        val snapshot = manager.capture("test label")
        assertNotNull(snapshot)

        val snapshots = manager.listSnapshots()
        assertEquals(1, snapshots.size)
        assertEquals(snapshot!!.id, snapshots[0].id)
        assertEquals(snapshot.commitSha, snapshots[0].commitSha)
    }

    @Test
    fun `pruneAll removes all refs`() {
        val file = File(repoDir, "test.txt")
        file.writeText("content")
        git(repoDir, "add", "test.txt")
        git(repoDir, "commit", "-m", "initial")

        manager.capture("snapshot 1")
        manager.capture("snapshot 2")

        val pruned = manager.pruneAll()
        assertEquals(2, pruned)
        assertTrue(manager.listSnapshots().isEmpty())
    }

    private fun initGitRepo(dir: File) {
        git(dir, "init")
        git(dir, "config", "user.email", "test@example.com")
        git(dir, "config", "user.name", "Test User")
    }

    private fun git(dir: File, vararg args: String) {
        val process = ProcessBuilder("git", *args)
            .directory(dir)
            .redirectErrorStream(true)
            .start()
        process.waitFor()
    }
}
