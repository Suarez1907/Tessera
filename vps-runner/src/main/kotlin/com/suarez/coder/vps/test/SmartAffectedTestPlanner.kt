package com.suarez.coder.vps.test

import com.suarez.coder.vps.graph.CallGraphImpactAnalyzer
import com.suarez.coder.vps.verify.IncrementalTestSelector
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.name

class SmartAffectedTestPlanner(
    private val callGraph: CallGraphImpactAnalyzer = CallGraphImpactAnalyzer(),
    private val incrementalSelector: IncrementalTestSelector = IncrementalTestSelector(),
    private val maxTargetedTests: Int = 12,
) {
    data class Plan(
        val fallbackToFull: Boolean,
        val affectedModules: List<String>,
        val targetedTests: List<String>,
        val commands: List<String>,
        val planSummary: String,
    )

    fun plan(
        worktree: Path,
        modifiedFiles: List<Path>,
    ): Plan {
        if (modifiedFiles.isEmpty()) {
            return Plan(
                fallbackToFull = true,
                affectedModules = emptyList(),
                targetedTests = emptyList(),
                commands = listOf("./gradlew test"),
                planSummary = "No modified files; fallback to full test suite",
            )
        }

        val sharedConfigFiles = modifiedFiles.filter { path ->
            val fileName = path.name
            fileName == "build.gradle.kts" ||
                fileName == "Cargo.toml" ||
                fileName == "settings.gradle.kts"
        }
        if (sharedConfigFiles.isNotEmpty()) {
            val isCargo = sharedConfigFiles.any { it.name == "Cargo.toml" }
            return if (isCargo) {
                Plan(
                    fallbackToFull = true,
                    affectedModules = emptyList(),
                    targetedTests = emptyList(),
                    commands = listOf("cargo test"),
                    planSummary = "Full cargo test suite (shared build/config modified)",
                )
            } else {
                Plan(
                    fallbackToFull = true,
                    affectedModules = emptyList(),
                    targetedTests = emptyList(),
                    commands = listOf("./gradlew test"),
                    planSummary = "Full Gradle test suite (shared build/config modified)",
                )
            }
        }

        val blastRadius = callGraph.analyze(worktree, modifiedFiles)
        val affectedFiles = blastRadius.affectedFiles
        if (affectedFiles.isEmpty()) {
            return Plan(
                fallbackToFull = true,
                affectedModules = emptyList(),
                targetedTests = emptyList(),
                commands = listOf("./gradlew test"),
                planSummary = "No affected files detected; fallback to full test suite",
            )
        }

        val selection = incrementalSelector.select(worktree, affectedFiles)
        val targetedTests = selection.testClasses
        val affectedModules = selection.affectedModules

        val hasCargo = worktree.resolve("Cargo.toml").exists()
        if (hasCargo) {
            val commands = buildCargoCommands(affectedModules, targetedTests)
            return Plan(
                fallbackToFull = false,
                affectedModules = affectedModules,
                targetedTests = targetedTests,
                commands = commands,
                planSummary = "Rust test target plan: ${commands.joinToString()}",
            )
        }

        if (targetedTests.size > maxTargetedTests) {
            val moduleCommands = affectedModules.map { ":$it:test" }
                .takeIf { it.isNotEmpty() }
                ?: listOf("test")
            val commands = moduleCommands.map { "./gradlew $it" }
            return Plan(
                fallbackToFull = false,
                affectedModules = affectedModules,
                targetedTests = emptyList(),
                commands = commands,
                planSummary = "Targeted tests ${targetedTests.size} exceed limit $maxTargetedTests; running module tests",
            )
        }

        val commands = if (targetedTests.isNotEmpty() && affectedModules.isNotEmpty()) {
            targetedTests.map { testClass ->
                "./gradlew :${affectedModules.first()}:test --tests $testClass"
            }
        } else if (affectedModules.isNotEmpty()) {
            affectedModules.map { "./gradlew :$it:test" }
        } else {
            listOf("./gradlew test")
        }

        return Plan(
            fallbackToFull = false,
            affectedModules = affectedModules,
            targetedTests = targetedTests,
            commands = commands,
            planSummary = "Targeted ${targetedTests.size} test class(es) across ${affectedModules.size} module(s)",
        )
    }

    private fun buildCargoCommands(
        affectedModules: List<String>,
        targetedTests: List<String>,
    ): List<String> {
        val commands = mutableListOf<String>()
        affectedModules.forEach { module ->
            targetedTests.forEach { test ->
                commands.add("cargo test -p $module --test $test")
            }
            if (targetedTests.isEmpty()) {
                commands.add("cargo test -p $module")
            }
        }
        if (commands.isEmpty()) {
            commands.add("cargo test")
        }
        return commands
    }
}
