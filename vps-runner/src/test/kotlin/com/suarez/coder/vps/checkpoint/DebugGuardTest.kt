package com.suarez.coder.vps.checkpoint

import com.suarez.coder.vps.graph.CallGraphImpactAnalyzer
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class DebugGuardTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun debug() {
        val worktree = tempFolder.root.toPath()
        val targetFile = worktree.resolve("src/main/kotlin/com/example/Foo.kt")
        targetFile.parent.toFile().mkdirs()
        targetFile.toFile().writeText("""
            package com.example
            class Foo {
                fun bar() = 1
            }
        """.trimIndent())
        repeat(5) { i ->
            val dependentFile = worktree.resolve("src/main/kotlin/com/example/Dependent$i.kt")
            dependentFile.toFile().writeText("""
                package com.example
                class Dependent$i {
                    fun use() = Foo().bar()
                }
            """.trimIndent())
        }
        
        val checkpointManager = SpeculativeCheckpointManager(worktree.toFile(), "test-job")
        val guard = SpeculativeEditGuard(CallGraphImpactAnalyzer, checkpointManager, riskThresholdScore = 0.1, riskAffectedFileCount = 1)
        
        val changedFiles = listOf(targetFile).map { worktree.relativize(it).toString().replace('\\', '/') }
        println("Changed files: $changedFiles")
        val report = CallGraphImpactAnalyzer.analyzeImpact(worktree.toFile(), changedFiles)
        println("Risk score: ${report.riskScore}")
        println("Direct callers: ${report.directCallers.size}")
        println("Transitive: ${report.transitiveDependents.size}")
        
        guard.beforeRiskyEdits(worktree, "job-1", listOf(targetFile))
        val snapshots = checkpointManager.listSnapshots()
        println("Snapshots: ${snapshots.size}")
    }
}
