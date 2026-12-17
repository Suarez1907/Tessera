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
        val repoRoot = worktree.toFile()
        val relativePaths = modifiedFiles.map { repoRoot.toPath().relativize(it).toString() }
        val hasSharedConfigChange = relativePaths.any { path ->
            path.endsWith("build.gradle.kts") ||
                path.endsWith("Cargo.toml") ||
                path.endsWith("settings.gradle.kts")
        }
        if (hasSharedConfigChange) {
            return fullSuitePlan(worktree, relativePaths, "shared build/config file modified")
        }

        val impact = callGraph.analyzeImpact(repoRoot, relativePaths)
        val affectedFiles = (impact.directCallers + impact.transitiveDependents + relativePaths).distinct()
        if (affectedFiles.size > maxTargetedTests) {
            return fullSuitePlan(worktree, relativePaths, "affected file count (${affectedFiles.size}) exceeds maxTargetedTests ($maxTargetedTests)")
        }

        val selection = testSelector.selectPlan(relativePaths, repoRoot)
        return when {
            selection.fallbackToFull -> fullSuitePlan(worktree, relativePaths, "fallback to full suite")
            selection.commands.isEmpty() -> TestPlan(
                command = "",
                planSummary = "SKIP: no test commands generated",
                isFullSuite = false,
            )
            else -> {
                val command = selection.commands.joinToString(" && ")
                TestPlan(
                    command = command,
                    planSummary = "TARGETED: ${selection.commands.size} command(s) for ${selection.affectedModules.size} module(s)",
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
}
