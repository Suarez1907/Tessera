package com.suarez.coder.vps.checkpoint

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SpeculativeCheckpointManagerTest {
    private lateinit var repo: File

    @Before
    fun setUp() {
        repo = Files.createTempDirectory("speculative-checkpoint").toFile()
        git("init", "-q")
        git("config", "user.name", "Test User")
        git("config", "user.email", "test@example.com")
        File(repo, "tracked.txt").writeText("before risky edit\n")
        git("add", "tracked.txt")
        git("commit", "-qm", "initial")
    }

    @After
    fun tearDown() {
        repo.deleteRecursively()
    }

    @Test
    fun `rollback restores exact pre-edit content and removes later untracked files`() {
        File(repo, "existing-untracked.txt").writeText("keep me\n")
        val manager = SpeculativeCheckpointManager(repo, "job/ risky:1")
        val headBefore = git("rev-parse", "HEAD")
        val statusBefore = git("status", "--porcelain")

        val snapshot = manager.capture("before multi-file edit")

        assertNotNull(snapshot)
        assertEquals(headBefore, git("rev-parse", "HEAD"))
        assertEquals(statusBefore, git("status", "--porcelain"))
        assertTrue(snapshot!!.refName.startsWith("refs/tessera/speculative/job-risky-1/"))

        File(repo, "tracked.txt").writeText("damaged\n")
        File(repo, "existing-untracked.txt").writeText("also damaged\n")
        File(repo, "created-after.txt").writeText("remove me\n")

        assertTrue(manager.rollbackTo(snapshot.id))
        assertEquals("before risky edit\n", File(repo, "tracked.txt").readText())
        assertEquals("keep me\n", File(repo, "existing-untracked.txt").readText())
        assertFalse(File(repo, "created-after.txt").exists())
        assertEquals(headBefore, git("rev-parse", "HEAD"))
    }

    @Test
    fun `capture includes staged and unstaged changes without using the real index`() {
        File(repo, "tracked.txt").writeText("staged content\n")
        git("add", "tracked.txt")
        File(repo, "unstaged.txt").writeText("unstaged content\n")
        val indexBefore = File(repo, ".git/index").readBytes().toList()
        val manager = SpeculativeCheckpointManager(repo, "job-2")

        val snapshot = manager.capture("mixed state")

        assertNotNull(snapshot)
        assertEquals(indexBefore, File(repo, ".git/index").readBytes().toList())
        assertEquals("staged content\n", git("show", "${snapshot!!.commitSha}:tracked.txt"))
        assertEquals("unstaged content\n", git("show", "${snapshot.commitSha}:unstaged.txt"))
    }

    @Test
    fun `listSnapshots returns metadata and pruneAll removes only this job refs`() {
        val manager = SpeculativeCheckpointManager(repo, "job-3")
        val other = SpeculativeCheckpointManager(repo, "other-job")
        val first = manager.capture("first")!!
        val second = manager.capture("second")!!
        val otherSnapshot = other.capture("other")!!

        val snapshots = manager.listSnapshots()

        assertEquals(setOf(first.id, second.id), snapshots.map { it.id }.toSet())
        assertEquals(setOf("first", "second"), snapshots.map { it.label }.toSet())
        assertTrue(snapshots.all { it.commitSha.matches(Regex("[0-9a-f]{40}")) })
        assertTrue(snapshots.all { it.createdAtMs > 0L })
        assertEquals(2, manager.pruneAll())
        assertTrue(manager.listSnapshots().isEmpty())
        assertEquals(listOf(otherSnapshot.id), other.listSnapshots().map { it.id })
        assertFalse(manager.rollbackTo(first.id))
        assertEquals(1, other.pruneAll())
    }

    @Test
    fun `invalid rollback and capture outside a repository fail safely`() {
        val manager = SpeculativeCheckpointManager(repo, "job-4")
        assertFalse(manager.rollbackTo("../HEAD"))
        assertFalse(manager.rollbackTo("missing"))

        val outside = Files.createTempDirectory("not-a-git-repo").toFile()
        try {
            assertNull(SpeculativeCheckpointManager(outside, "job-4").capture("no repository"))
        } finally {
            outside.deleteRecursively()
        }
    }

    private fun git(vararg arguments: String): String {
        val process =
            ProcessBuilder(listOf("git", "-C", repo.absolutePath) + arguments)
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed: $output" }
        return output
    }
}
