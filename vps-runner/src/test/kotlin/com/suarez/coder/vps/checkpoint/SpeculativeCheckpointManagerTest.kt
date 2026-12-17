package com.suarez.coder.vps.checkpoint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SpeculativeCheckpointManagerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `test capture before risky edit and rollback restores exact content`() {
        val repo = tmp.root
        initGitRepo(repo)
        val file = File(repo, "test.txt")
        file.writeText("original content\n")
        git(repo, "add", "test.txt")
        git(repo, "commit", "-m", "initial")

        val mgr = SpeculativeCheckpointManager(repo, "job-123")
        val snap = mgr.capture("before risky edit")
        assertNotNull(snap)

        // mutate file
        file.writeText("modified content\n")
        // create untracked file
        val untracked = File(repo, "untracked.txt")
        untracked.writeText("untracked\n")

        val ok = mgr.rollbackTo(snap!!.id)
        assertTrue(ok)
        assertEquals("original content\n", file.readText())
        assertTrue(!untracked.exists())
    }

    @Test
    fun `test listSnapshots and pruneAll remove refs`() {
        val repo = tmp.root
        initGitRepo(repo)
        val file = File(repo, "test.txt")
        file.writeText("content\n")
        git(repo, "add", "test.txt")
        git(repo, "commit", "-m", "initial")

        val mgr = SpeculativeCheckpointManager(repo, "job-456")
        val snap1 = mgr.capture("snap1")
        val snap2 = mgr.capture("snap2")
        assertNotNull(snap1)
        assertNotNull(snap2)

        val list = mgr.listSnapshots()
        assertEquals(2, list.size)

        val pruned = mgr.pruneAll()
        assertEquals(2, pruned)
        assertEquals(0, mgr.listSnapshots().size)
    }

    private fun initGitRepo(dir: File) {
        git(dir, "init")
        git(dir, "config", "user.email", "test@example.com")
        git(dir, "config", "user.name", "Test")
    }

    private fun git(dir: File, vararg args: String) {
        val pb = ProcessBuilder("git", *args)
        pb.directory(dir)
        val p = pb.start()
        val code = p.waitFor()
        if (code != 0) {
            val err = p.errorStream.bufferedReader().readText()
            throw RuntimeException("git ${args.joinToString()} failed: $err")
        }
    }
}
