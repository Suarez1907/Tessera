package com.suarez.coder.vps.verify

import java.io.File

data class IncrementalTestPlan(
    val buildSystem: String,
    val commands: List<String>,
    val affectedModules: List<String>,
    val fallbackToFull: Boolean,
)

object IncrementalTestSelector {
    fun selectPlan(
        changedFiles: List<String>,
        repoRoot: File,
    ): IncrementalTestPlan {
        val changes = changedFiles.map { it.replace('\\', '/').removePrefix("./") }.filter { it.isNotBlank() }
        val gradleRoot =
            when {
                File(repoRoot, "gradlew").isFile -> repoRoot
                File(repoRoot, "android/gradlew").isFile -> File(repoRoot, "android")
                else -> null
            }
        if (gradleRoot != null) return gradlePlan(changes, repoRoot, gradleRoot)

        val cargoRoot =
            when {
                File(repoRoot, "Cargo.toml").isFile -> repoRoot
                File(repoRoot, "backend/Cargo.toml").isFile -> File(repoRoot, "backend")
                else -> null
            }
        if (cargoRoot != null) return cargoPlan(changes, repoRoot, cargoRoot)
        return IncrementalTestPlan("unknown", emptyList(), emptyList(), fallbackToFull = true)
    }

    private fun gradlePlan(
        changes: List<String>,
        repoRoot: File,
        gradleRoot: File,
    ): IncrementalTestPlan {
        val wrapper = if (gradleRoot == repoRoot) "./gradlew" else "./android/gradlew"
        val full = IncrementalTestPlan("gradle", listOf("$wrapper test"), emptyList(), fallbackToFull = true)
        if (changes.isEmpty()) return full
        val prefix = if (gradleRoot == repoRoot) "" else "android/"
        val relative = changes.map { it.removePrefix(prefix) }
        if (relative.any { isRootGradleScript(it) }) return full

        val modules = linkedSetOf<String>()
        relative.forEach { path ->
            when {
                path.startsWith("core/") -> modules += ":core"
                path.startsWith("vps-runner/") -> modules += ":vps-runner"
                path.startsWith("app/") -> modules += ":app"
            }
        }
        if (modules.isEmpty()) return full
        val commands =
            modules.map { module ->
                val task = if (module == ":app") ":app:testDebugUnitTest" else "$module:test"
                "$wrapper $task"
            }
        return IncrementalTestPlan("gradle", commands, modules.toList(), fallbackToFull = false)
    }

    private fun cargoPlan(
        changes: List<String>,
        repoRoot: File,
        cargoRoot: File,
    ): IncrementalTestPlan {
        val manifestArgs = if (cargoRoot == repoRoot) "" else " --manifest-path backend/Cargo.toml"
        val full =
            IncrementalTestPlan("cargo", listOf("cargo test$manifestArgs"), emptyList(), fallbackToFull = true)
        if (changes.isEmpty()) return full
        val prefix = if (cargoRoot == repoRoot) "" else "backend/"
        val relative = changes.map { it.removePrefix(prefix) }
        if (relative.any { it == "Cargo.toml" || it == "Cargo.lock" }) return full

        val crates = linkedSetOf<String>()
        relative.forEach { path ->
            val parts = path.split('/')
            val crate =
                when {
                    parts.size >= 3 && parts[0] == "crates" -> parts[1]
                    parts.size >= 2 && parts[0] != "src" -> parts[0]
                    else -> null
                }
            if (crate != null) {
                if (!crate.matches(cargoCrateName)) return full
                crates += crate
            }
        }
        if (crates.isEmpty()) return full
        return IncrementalTestPlan(
            "cargo",
            crates.map { "cargo test$manifestArgs -p $it" },
            crates.toList(),
            fallbackToFull = false,
        )
    }

    private val cargoCrateName = Regex("^[A-Za-z0-9_-]+$")

    private fun isRootGradleScript(path: String): Boolean =
        path == "build.gradle" ||
            path == "build.gradle.kts" ||
            path == "settings.gradle" ||
            path == "settings.gradle.kts" ||
            path == "libs.versions.toml" ||
            path == "gradle/libs.versions.toml"
}
