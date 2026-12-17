package com.suarez.coder.vps.test

import com.suarez.coder.vps.graph.CallGraphImpactAnalyzer
import com.suarez.coder.vps.verify.IncrementalTestSelector
import java.io.File

data class TestPlan(
    val commands: List<String>,
    val planSummary: String,
    val fallbackToFull: Boolean,
)

class SmartAffectedTestPlanner(
    private val callGraph: CallGraphImpactAnalyzer = CallGraphImpactAnalyzer,
    private val maxTargetedTests: Int = 12,
) {
    fun planTests(repoRoot: File, modifiedFiles: List<String>): TestPlan {
        val normalized = modifiedFiles.map { it.replace('\\', '/').removePrefix("./") }
        val report = callGraph.analyzeImpact(repoRoot, normalized)
        val affected = (normalized + report.directCallers + report.transitiveDependents).distinct()

        val hasSharedConfig = normalized.any { path ->
            val name = path.substringAfterLast('/')
            name == "build.gradle.kts" || name == "build.gradle" ||
                name == "settings.gradle.kts" || name == "settings.gradle" ||
                name == "Cargo.toml" || name == "Cargo.lock"
        }

        if (hasSharedConfig || affected.size > maxTargetedTests) {
            val basePlan = IncrementalTestSelector.selectPlan(normalized, repoRoot)
            val fullCommands = when (basePlan.buildSystem) {
                "gradle" -> listOf("./gradlew test")
                "cargo" -> listOf("cargo test")
                else -> basePlan.commands
            }
            return TestPlan(
                commands = fullCommands,
                planSummary = "Full test suite (${if (hasSharedConfig) "shared config changed" else "too many affected files: ${affected.size}"})",
                fallbackToFull = true,
            )
        }

        val basePlan = IncrementalTestSelector.selectPlan(affected, repoRoot)
        if (basePlan.fallbackToFull) {
            return TestPlan(
                commands = basePlan.commands,
                planSummary = "Full test suite (selector fallback)",
                fallbackToFull = true,
            )
        }

        val targetedCommands = when (basePlan.buildSystem) {
            "gradle" -> buildGradleTargetedCommands(basePlan.affectedModules, affected)
            "cargo" -> buildCargoTargetedCommands(basePlan.affectedModules, affected)
            else -> basePlan.commands
        }

        return TestPlan(
            commands = targetedCommands,
            planSummary = "Targeted tests for ${affected.size} affected files in ${basePlan.affectedModules.size} modules",
            fallbackToFull = false,
        )
    }

    private fun buildGradleTargetedCommands(modules: List<String>, affectedFiles: List<String>): List<String> {
        return modules.map { module ->
            val task = if (module == ":app") ":app:testDebugUnitTest" else "$module:test"
            val moduleDir = module.removePrefix(":")
            val testClasses = affectedFiles
                .filter { path ->
                    (path.endsWith(".kt") || path.endsWith(".java")) &&
                        (path.startsWith("$moduleDir/") || path.contains("/$moduleDir/"))
                }
                .mapNotNull { path ->
                    val name = path.substringAfterLast('/').substringBeforeLast('.')
                    if (name.endsWith("Test") || name.endsWith("Tests")) name else null
                }
                .distinct()
            if (testClasses.isEmpty()) {
                "./gradlew $task"
            } else {
                val testsArg = testClasses.joinToString(" ") { "--tests \"$it\"" }
                "./gradlew $task $testsArg"
            }
        }
    }

    private fun buildCargoTargetedCommands(crates: List<String>, affectedFiles: List<String>): List<String> {
        return crates.map { crate ->
            val testNames = affectedFiles
                .filter { path ->
                    path.endsWith(".rs") &&
                        (path.startsWith("crates/$crate/") || path.startsWith("$crate/") || path.contains("/$crate/"))
                }
                .mapNotNull { path ->
                    val name = path.substringAfterLast('/').substringBeforeLast('.')
                    if (name != "lib" && name != "main" && name != "mod") name else null
                }
                .distinct()
            if (testNames.isEmpty()) {
                "cargo test -p $crate"
            } else {
                "cargo test -p $crate ${testNames.joinToString(" ")}"
            }
        }
    }
}
