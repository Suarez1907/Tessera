package com.suarez.coder.vps.test

import com.suarez.coder.vps.graph.CallGraphImpactAnalyzer
import com.suarez.coder.vps.verify.IncrementalTestSelector
import java.nio.file.Path

/**
 * Combines call-graph impact analysis with incremental test selection to produce
 * the minimal affected Gradle or Cargo test command for a set of modified files.
 */
class SmartAffectedTestPlanner(
    private val callGraph: CallGraphImpactAnalyzer,
    private val testSelector: IncrementalTestSelector,
    private val maxTargetedTests: Int = 12,
) {
    data class TestPlan(
        val command: String,
        val planSummary: String,
        val isFullSuite: Boolean,
    )

    /**
     * Generates a test plan for the given modified files in the worktree.
     */
    fun plan(
        worktree: Path,
        modifiedFiles: List<Path>,
    ): TestPlan {
        val relativePaths = modifiedFiles.map { worktree.relativize(it).toString() }
        val hasSharedConfigChange = relativePaths.any { path ->
            path.endsWith("build.gradle.kts") ||
                path.endsWith("Cargo.toml") ||
                path.endsWith("settings.gradle.kts")
        }
        if (hasSharedConfigChange) {
            return fullSuitePlan(worktree, relativePaths, "shared build/config file modified")
        }

        val blastRadius = callGraph.analyze(worktree, modifiedFiles)
        val affectedFiles = blastRadius.affectedFiles
        if (affectedFiles.size > maxTargetedTests) {
            return fullSuitePlan(worktree, relativePaths, "affected file count (${affectedFiles.size}) exceeds maxTargetedTests ($maxTargetedTests)")
        }

        val selection = testSelector.select(worktree, modifiedFiles)
        return when (selection.mode) {
            IncrementalTestSelector.Mode.FULL -> fullSuitePlan(worktree, relativePaths, selection.reason)
            IncrementalTestSelector.Mode.SKIP -> TestPlan(
                command = "",
                planSummary = "SKIP: ${selection.reason}",
                isFullSuite = false,
            )
            IncrementalTestSelector.Mode.TARGETED -> {
                val command = buildTargetedCommand(worktree, selection.targets)
                TestPlan(
                    command = command,
                    planSummary = "TARGETED: ${selection.targets.size} test(s) — ${selection.reason}",
                    isFullSuite = false,
                )
            }
        }
    }

    private fun fullSuitePlan(
        worktree: Path,
        modifiedFiles: List<String>,
        reason: String,
    ): TestPlan {
        val isRust = modifiedFiles.any { it.endsWith(".rs") } ||
            worktree.resolve("Cargo.toml").toFile().exists()
        val command = if (isRust) {
            "cargo test"
        } else {
            val module = modifiedFiles.firstOrNull { it.contains("/") }
                ?.substringBefore("/")
                ?.let { ":$it" } ?: ""
            "./gradlew ${module}:test"
        }
        return TestPlan(
            command = command,
            planSummary = "FULL: $reason",
            isFullSuite = true,
        )
    }

    private fun buildTargetedCommand(
        worktree: Path,
        targets: List<IncrementalTestSelector.TestTarget>,
    ): String {
        val isRust = targets.any { it.file.endsWith(".rs") }
        return if (isRust) {
            val filters = targets.joinToString(" ") { target ->
                target.testClass?.let { "$it::${target.testMethod ?: ""}".trimEnd(':') }
                    ?: target.file.substringAfterLast('/').removeSuffix(".rs")
            }
            "cargo test $filters"
        } else {
            val module = targets.firstOrNull()?.file?.substringBefore("/")?.let { ":$it" } ?: ""
            val tests = targets.joinToString(" ") { target ->
                val className = target.testClass ?: target.file.substringAfterLast('/').removeSuffix(".kt")
                val method = target.testMethod?.let { ".$it" } ?: ""
                "--tests \"$className$method\""
            }
            "./gradlew ${module}:test $tests"
        }
    }
}
