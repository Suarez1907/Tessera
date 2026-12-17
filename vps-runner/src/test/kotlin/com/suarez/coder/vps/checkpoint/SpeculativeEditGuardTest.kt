package com.suarez.coder.vps.checkpoint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SpeculativeEditGuardTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `high risk edit captures snapshot and low risk edit does not`() {
        val repo = gitRepoWithCallGraph()
        val manager = SpeculativeCheckpointManager(repo, "capture-job")
        val guard = SpeculativeEditGuard(checkpointManager = manager)

        val snapshot = guard.beforeRiskyEdits(
            repo.toPath(),
            "capture-job",
            listOf(repo.resolve("A.kt").toPath()),
        )

        assertNotNull(snapshot)
        assertEquals("speculative-capture-job", snapshot!!.label)
        assertEquals(1, manager.listSnapshots().size)

        val lowRiskRepo = tmp.newFolder("low-risk")
        initGitRepo(lowRiskRepo)
        lowRiskRepo.resolve("Lonely.kt").writeText("class Lonely\n")
        git(lowRiskRepo, "add", ".")
        git(lowRiskRepo, "commit", "-m", "initial")
        val lowRiskManager = SpeculativeCheckpointManager(lowRiskRepo, "low-risk")
        val lowRiskGuard = SpeculativeEditGuard(checkpointManager = lowRiskManager)
        assertNull(
            lowRiskGuard.beforeRiskyEdits(
                lowRiskRepo.toPath(),
                "low-risk",
                listOf(lowRiskRepo.resolve("Lonely.kt").toPath()),
            ),
        )
        assertTrue(lowRiskManager.listSnapshots().isEmpty())
    }

    @Test
    fun `failure regression from 2 to 5 rolls back to last known better snapshot`() {
        val repo = gitRepoWithCallGraph()
        val manager = SpeculativeCheckpointManager(repo, "rollback-job")
        val guard = SpeculativeEditGuard(checkpointManager = manager)
        val snapshot = guard.beforeRiskyEdits(
            repo.toPath(),
            "rollback-job",
            listOf(repo.resolve("A.kt").toPath()),
        )
        assertNotNull(snapshot)
        repo.resolve("A.kt").writeText("class A { fun broken() = missing }\n")

        val outcome = guard.rollbackLastIfWorse(previousFailureCount = 2, currentFailureCount = 5)

        assertTrue(outcome.rolledBack)
        assertEquals(snapshot!!.id, outcome.snapshotId)
        assertTrue(outcome.reason.contains("2 -> 5"))
        assertEquals("class A\n", repo.resolve("A.kt").readText())
    }

    @Test
    fun `failure improvement from 5 to 2 keeps repair and snapshot`() {
        val repo = gitRepoWithCallGraph()
        val manager = SpeculativeCheckpointManager(repo, "improve-job")
        val guard = SpeculativeEditGuard(checkpointManager = manager)
        guard.beforeRiskyEdits(
            repo.toPath(),
            "improve-job",
            listOf(repo.resolve("A.kt").toPath()),
        )
        repo.resolve("A.kt").writeText("class A { fun repaired() = 42 }\n")

        val outcome = guard.rollbackLastIfWorse(previousFailureCount = 5, currentFailureCount = 2)

        assertFalse(outcome.rolledBack)
        assertNull(outcome.snapshotId)
        assertTrue(outcome.reason.isNotBlank())
        assertEquals("class A { fun repaired() = 42 }\n", repo.resolve("A.kt").readText())
        assertEquals(1, manager.listSnapshots().size)
    }

    @Test
    fun `pruneAll removes snapshots and clears rollback point`() {
        val repo = gitRepoWithCallGraph()
        val manager = SpeculativeCheckpointManager(repo, "prune-job")
        val guard = SpeculativeEditGuard(checkpointManager = manager)
        guard.beforeRiskyEdits(
            repo.toPath(),
            "prune-job",
            listOf(repo.resolve("A.kt").toPath()),
        )

        assertEquals(1, guard.pruneAll())
        assertTrue(manager.listSnapshots().isEmpty())
        val outcome = guard.rollbackLastIfWorse(2, 5)
        assertFalse(outcome.rolledBack)
        assertNull(outcome.snapshotId)
        assertTrue(outcome.reason.contains("no snapshot"))
    }

    private fun gitRepoWithCallGraph(): File = tmp.newFolder("repo-${System.nanoTime()}").also { repo ->
        initGitRepo(repo)
        repo.resolve("A.kt").writeText("class A\n")
        repo.resolve("B.kt").writeText("class B { fun useA() = A() }\n")
        repo.resolve("C.kt").writeText("class C { fun useA() = A() }\n")
        git(repo, "add", ".")
        git(repo, "commit", "-m", "initial")
    }

    private fun initGitRepo(dir: File) {
        git(dir, "init")
        git(dir, "config", "user.email", "test@example.com")
        git(dir, "config", "user.name", "Test")
    }

    private fun git(dir: File, vararg args: String) {
        val process = ProcessBuilder("git", *args)
            .directory(dir)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        if (exitCode != 0) {
            throw AssertionError("git ${args.joinToString()} failed: $output")
        }
    }
}
