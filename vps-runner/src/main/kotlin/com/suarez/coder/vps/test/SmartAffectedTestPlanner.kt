package com.suarez.coder.vps.test

import com.suarez.coder.vps.graph.CallGraphImpactAnalyzer
import com.suarez.coder.vps.verify.IncrementalTestPlan
import com.suarez.coder.vps.verify.IncrementalTestSelector
import java.io.File
import java.nio.file.Path

data class SmartAffectedTestPlan(
    val buildSystem: String,
    val commands: List<String>,
    val affectedModules: List<String>,
    val targetedTests: List<String>,
    val fallbackToFull: Boolean,
    val planSummary: String,
)

/** Turns transitive source impact into the smallest safe Gradle or Cargo test invocation. */
class SmartAffectedTestPlanner(
    private val callGraph: CallGraphImpactAnalyzer = CallGraphImpactAnalyzer,
    private val selector: IncrementalTestSelector = IncrementalTestSelector,
    private val maxTargetedTests: Int = 12,
) {
    init {
        require(maxTargetedTests >= 1) { "maxTargetedTests must be positive" }
    }

    fun plan(worktree: Path, modifiedFiles: List<Path>): SmartAffectedTestPlan {
        val root = worktree.toAbsolutePath().normalize()
        val changed = modifiedFiles.map { it.relativeToRoot(root) }.distinct()
        val impact = callGraph.analyzeImpact(root.toFile(), changed)
        val impacted = buildSet {
            addAll(changed)
            addAll(impact.directCallers)
            addAll(impact.transitiveDependents)
        }.sorted()
        val base = selector.selectPlan(impacted, root.toFile())
        if (base.fallbackToFull || base.commands.isEmpty()) {
            return base.smart(
                targetedTests = emptyList(),
                summary = fallbackSummary(base, "shared build/config change or unsupported change set"),
            )
        }

        return when (base.buildSystem) {
            "gradle" -> gradlePlan(base, impacted)
            "cargo" -> cargoPlan(base, changed, impacted)
            else -> base.smart(emptyList(), fallbackSummary(base, "unsupported build system"))
        }
    }

    private fun gradlePlan(base: IncrementalTestPlan, impacted: List<String>): SmartAffectedTestPlan {
        val targetsByModule = linkedMapOf<String, MutableList<String>>()
        impacted.forEach { path ->
            val target = gradleTestTarget(path) ?: return@forEach
            targetsByModule.getOrPut(target.first) { mutableListOf() }.add(target.second)
        }
        val targets = targetsByModule.values.flatten().distinct().sorted()
        if (targets.isEmpty()) {
            return base.smart(emptyList(), "Full module tests: no affected test classes found (${base.affectedModules.joinToString()})")
        }
        if (targets.size > maxTargetedTests) {
            return base.smart(
                emptyList(),
                "Full module tests: ${targets.size} affected tests exceed limit $maxTargetedTests",
            )
        }

        val commands = base.commands.map { command ->
            val module = base.affectedModules.getOrElse(base.commands.indexOf(command)) { "" }
            val moduleTargets = targetsByModule[module].orEmpty().distinct().sorted()
            if (moduleTargets.isEmpty()) {
                command
            } else {
                command + moduleTargets.joinToString("") { " --tests $it" }
            }
        }
        return base.smart(
            targets,
            "Targeted ${targets.size} test class(es) across ${base.affectedModules.size} module(s): ${targets.joinToString()}",
        )
    }

    private fun cargoPlan(
        base: IncrementalTestPlan,
        changed: List<String>,
        impacted: List<String>,
    ): SmartAffectedTestPlan {
        val filtersByCrate = linkedMapOf<String, MutableList<String>>()
        val candidates = (changed + impacted.filter { "/tests/" in it }).distinct()
        candidates.forEach { path ->
            val filter = cargoTestFilter(path) ?: return@forEach
            filtersByCrate.getOrPut(filter.crate) { mutableListOf() }.add(filter.argument)
        }
        val filters = filtersByCrate.values.flatten().distinct().sorted()
        if (filters.isEmpty()) {
            return base.smart(emptyList(), "Full crate tests: no targetable Rust test modules found")
        }
        if (filters.size > maxTargetedTests) {
            return base.smart(
                emptyList(),
                "Full crate tests: ${filters.size} affected targets exceed limit $maxTargetedTests",
            )
        }

        val commands = base.affectedModules.flatMapIndexed { index, crate ->
            val command = base.commands[index]
            val crateFilters = filtersByCrate[crate].orEmpty().distinct().sorted()
            if (crateFilters.isEmpty()) listOf(command) else crateFilters.map { "$command $it" }
        }
        return base.smart(filters, "Targeted ${filters.size} Rust test target(s): ${filters.joinToString()}")
    }

    private fun gradleTestTarget(path: String): Pair<String, String>? {
        val match = GRADLE_TEST_FILE.matchEntire(path) ?: return null
        val module = when (match.groupValues[1]) {
            "app" -> ":app"
            "core" -> ":core"
            "vps-runner" -> ":vps-runner"
            else -> return null
        }
        val sourcePath = match.groupValues[3]
        val className = sourcePath.substringAfterLast('/').removeSuffix(".kt")
        val packageName = sourcePath.substringBeforeLast('/', "").replace('/', '.')
        val qualified = if (packageName.isBlank()) className else "$packageName.$className"
        if (!qualified.matches(GRADLE_TEST_NAME)) return null
        return module to qualified
    }

    private fun cargoTestFilter(path: String): CargoFilter? {
        val match = CARGO_SOURCE_FILE.matchEntire(path) ?: return null
        val crate = match.groupValues[1]
        if (!crate.matches(CRATE_NAME)) return null
        val sourcePath = match.groupValues[2]
        if (sourcePath.startsWith("tests/")) {
            val name = sourcePath.substringAfter("tests/").removeSuffix(".rs")
            if (!name.matches(RUST_PATH)) return null
            val testTarget = name.substringAfterLast('/')
            return CargoFilter(crate, "--test $testTarget")
        }
        if (!sourcePath.startsWith("src/")) return null
        val modulePath = sourcePath.removePrefix("src/").removeSuffix(".rs")
            .split('/')
            .filter { it != "mod" && it != "lib" && it != "main" }
            .filter { it.isNotBlank() }
        if (modulePath.isEmpty() || modulePath.any { !it.matches(RUST_IDENTIFIER) }) return null
        return CargoFilter(crate, modulePath.joinToString("::", postfix = "::tests"))
    }

    private fun IncrementalTestPlan.smart(
        targetedTests: List<String>,
        summary: String,
    ) = SmartAffectedTestPlan(
        buildSystem = buildSystem,
        commands = commands,
        affectedModules = affectedModules,
        targetedTests = targetedTests,
        fallbackToFull = fallbackToFull,
        planSummary = summary,
    )

    private fun fallbackSummary(base: IncrementalTestPlan, reason: String): String =
        "Full ${base.buildSystem} test suite: $reason; ${base.commands.joinToString(" && ")}"

    private fun Path.relativeToRoot(root: Path): String {
        val normalized = normalize()
        val relative = if (isAbsolute) root.relativize(normalized) else normalized
        return relative.joinToString("/") { it.toString() }
    }

    private data class CargoFilter(val crate: String, val argument: String)

    private companion object {
        val GRADLE_TEST_FILE = Regex("^(app|core|vps-runner)/src/(test|testDebug)/(.+\\.kt)$")
        val GRADLE_TEST_NAME = Regex("^[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*$")
        val CARGO_SOURCE_FILE = Regex("^(?:backend/)?crates/([^/]+)/(.+\\.rs)$")
        val CRATE_NAME = Regex("^[A-Za-z0-9_-]+$")
        val RUST_IDENTIFIER = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
        val RUST_PATH = Regex("^[A-Za-z_][A-Za-z0-9_]*(?:/[A-Za-z_][A-Za-z0-9_]*)*$")
    }
}
