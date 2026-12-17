package com.suarez.coder.vps.checkpoint

import com.suarez.coder.vps.graph.CallGraphImpactAnalyzer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Path

class SpeculativeEditGuardTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var worktree: Path
    private lateinit var checkpointManager: SpeculativeCheckpointManager
    private lateinit var callGraph: CallGraphImpactAnalyzer
    private lateinit var guard: SpeculativeEditGuard

    @Before
    fun setUp() {
        worktree = tempFolder.root.toPath()
        initGitRepo(worktree.toFile())
        checkpointManager = SpeculativeCheckpointManager(worktree.toFile(), "test-job")
        callGraph = CallGraphImpactAnalyzer
        guard = SpeculativeEditGuard(callGraph, checkpointManager)
    }

    @Test
    fun `high risk capture when risk score exceeds threshold`() {
        val targetFile = worktree.resolve("src/main/kotlin/com/example/Foo.kt")
        targetFile.parent.toFile().mkdirs()
        targetFile.toFile().writeText(
            """
            package com.example
            class Foo {
                fun bar() = 1
            }
            """.trimIndent(),
        )
        repeat(5) { i ->
            val dependentFile = worktree.resolve("src/main/kotlin/com/example/Dependent$i.kt")
            dependentFile.toFile().writeText(
                """
                package com.example
                class Dependent$i {
                    fun use() = Foo().bar()
                }
                """.trimIndent(),
            )
        }

        val lowThresholdGuard = SpeculativeEditGuard(
            callGraph = callGraph,
            checkpointManager = checkpointManager,
            riskThresholdScore = 0.1,
            riskAffectedFileCount = 1,
        )
        lowThresholdGuard.beforeRiskyEdits(worktree, "job-1", listOf(targetFile))

        val snapshots = checkpointManager.listSnapshots()
        assertTrue("Expected at least one snapshot for high-risk edit", snapshots.isNotEmpty())
        assertTrue(snapshots.first().label.contains("speculative-job-1"))
    }

    @Test
    fun `no capture when risk is low`() {
        val targetFile = worktree.resolve("src/main/kotlin/com/example/Standalone.kt")
        targetFile.parent.toFile().mkdirs()
        targetFile.toFile().writeText(
            """
            package com.example
            class Standalone {
                fun isolated() = 42
            }
            """.trimIndent(),
        )

        guard.beforeRiskyEdits(worktree, "job-2", listOf(targetFile))

        assertTrue("Expected no snapshots for low-risk edit", checkpointManager.listSnapshots().isEmpty())
    }

    @Test
    fun `rollback when failure count regresses`() {
        val targetFile = worktree.resolve("src/main/kotlin/com/example/Foo.kt")
        targetFile.parent.toFile().mkdirs()
        targetFile.toFile().writeText("class Foo { fun bar() = 1 }")
        repeat(5) { i ->
            val dependentFile = worktree.resolve("src/main/kotlin/com/example/Dependent$i.kt")
            dependentFile.toFile().writeText("class Dependent$i { fun use() = Foo().bar() }")
        }

        val lowThresholdGuard = SpeculativeEditGuard(
            callGraph = callGraph,
            checkpointManager = checkpointManager,
            riskThresholdScore = 0.1,
            riskAffectedFileCount = 1,
        )
        lowThresholdGuard.beforeRiskyEdits(worktree, "job-3", listOf(targetFile))
        assertTrue(checkpointManager.listSnapshots().isNotEmpty())

        val outcome = lowThresholdGuard.rollbackLastIfWorse(previousFailureCount = 2, currentFailureCount = 5)

        assertTrue(outcome.rolledBack)
        assertNotNull(outcome.snapshotId)
        assertTrue(outcome.reason.contains("2 -> 5"))
    }

    @Test
    fun `no rollback when failures improve`() {
        val targetFile = worktree.resolve("src/main/kotlin/com/example/Foo.kt")
        targetFile.parent.toFile().mkdirs()
        targetFile.toFile().writeText("class Foo { fun bar() = 1 }")
        repeat(5) { i ->
            val dependentFile = worktree.resolve("src/main/kotlin/com/example/Dependent$i.kt")
            dependentFile.toFile().writeText("class Dependent$i { fun use() = Foo().bar() }")
        }

        val lowThresholdGuard = SpeculativeEditGuard(
            callGraph = callGraph,
            checkpointManager = checkpointManager,
            riskThresholdScore = 0.1,
            riskAffectedFileCount = 1,
        )
        lowThresholdGuard.beforeRiskyEdits(worktree, "job-4", listOf(targetFile))
        assertTrue(checkpointManager.listSnapshots().isNotEmpty())

        val outcome = lowThresholdGuard.rollbackLastIfWorse(previousFailureCount = 5, currentFailureCount = 2)

        assertFalse(outcome.rolledBack)
        assertNull(outcome.snapshotId)
        assertTrue(outcome.reason.contains("5 -> 2"))
    }

    @Test
    fun `pruneAll removes all snapshots`() {
        val targetFile = worktree.resolve("src/main/kotlin/com/example/Foo.kt")
        targetFile.parent.toFile().mkdirs()
        targetFile.toFile().writeText("class Foo { fun bar() = 1 }")
        repeat(5) { i ->
            val dependentFile = worktree.resolve("src/main/kotlin/com/example/Dependent$i.kt")
            dependentFile.toFile().writeText("class Dependent$i { fun use() = Foo().bar() }")
        }

        val lowThresholdGuard = SpeculativeEditGuard(
            callGraph = callGraph,
            checkpointManager = checkpointManager,
            riskThresholdScore = 0.1,
            riskAffectedFileCount = 1,
        )
        lowThresholdGuard.beforeRiskyEdits(worktree, "job-5", listOf(targetFile))
        assertTrue(checkpointManager.listSnapshots().isNotEmpty())

        lowThresholdGuard.pruneAll()

        assertTrue(checkpointManager.listSnapshots().isEmpty())
    }

    private fun initGitRepo(dir: File) {
        git(dir, "init")
        git(dir, "config", "user.email", "test@example.com")
        git(dir, "config", "user.name", "Test")
        git(dir, "commit", "--allow-empty", "-m", "initial")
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