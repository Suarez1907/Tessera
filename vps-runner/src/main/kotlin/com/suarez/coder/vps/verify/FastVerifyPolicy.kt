package com.suarez.coder.vps.verify

data class FastVerifyPlan(
    val innerLoopCommand: String,
    val finalGateCommand: String,
    val skippedFullSuiteReason: String?,
    val estimatedSavingsPct: Int?,
)

object FastVerifyPolicy {
    private val GRADLE_BUILD_FILES = setOf("build.gradle.kts", "settings.gradle.kts")
    private const val GRADLE_FULL_COMMAND = "./gradlew :vps-runner:test"
    private const val CARGO_FULL_COMMAND = "cargo test --workspace"

    fun createPlan(
        changedFiles: List<String>,
        buildSystem: String,
        isFinalGate: Boolean,
    ): FastVerifyPlan {
        val hasBuildConfigChange = hasBuildConfigChanges(changedFiles, buildSystem)

        if (isFinalGate || hasBuildConfigChange) {
            return FastVerifyPlan(
                innerLoopCommand = getFullCommand(buildSystem),
                finalGateCommand = getFullCommand(buildSystem),
                skippedFullSuiteReason = null,
                estimatedSavingsPct = null,
            )
        }

        return when (buildSystem.lowercase()) {
            "gradle" -> createGradleInnerLoopPlan(changedFiles)
            "cargo" -> createCargoInnerLoopPlan(changedFiles)
            else -> FastVerifyPlan(
                innerLoopCommand = getFullCommand(buildSystem),
                finalGateCommand = getFullCommand(buildSystem),
                skippedFullSuiteReason = null,
                estimatedSavingsPct = null,
            )
        }
    }

    private fun createGradleInnerLoopPlan(changedFiles: List<String>): FastVerifyPlan {
        val testClasses = mutableSetOf<String>()
        for (file in changedFiles) {
            val normalized = file.replace('\\', '/')
            if (normalized.contains("build.gradle.kts") || normalized.contains("settings.gradle.kts")) {
                continue
            }
            val fileName = normalized.substringAfterLast('/')
            if (fileName.endsWith(".kt")) {
                val base = fileName.removeSuffix(".kt")
                val testClass = if (base.endsWith("Test")) base else "$base" + "Test"
                testClasses.add(testClass)
            }
        }

        val innerCmd =
            if (testClasses.isEmpty()) {
                GRADLE_FULL_COMMAND
            } else {
                "$GRADLE_FULL_COMMAND --tests \"${testClasses.joinToString(",")}\""
            }

        return FastVerifyPlan(
            innerLoopCommand = innerCmd,
            finalGateCommand = GRADLE_FULL_COMMAND,
            skippedFullSuiteReason = if (testClasses.isNotEmpty()) "targeted unit tests only" else null,
            estimatedSavingsPct = if (testClasses.isNotEmpty()) 70 else null,
        )
    }

    private fun createCargoInnerLoopPlan(changedFiles: List<String>): FastVerifyPlan {
        val crates = mutableSetOf<String>()
        for (file in changedFiles) {
            val normalized = file.replace('\\', '/')
            if (normalized.contains("Cargo.toml")) continue
            if (normalized.endsWith(".rs")) {
                val parts = normalized.split('/')
                if (parts.size >= 2) {
                    crates.add(parts[1])
                }
            }
        }

        val innerCmd =
            if (crates.isEmpty()) {
                CARGO_FULL_COMMAND
            } else {
                "cargo test -p ${crates.joinToString(" -p ")} --lib"
            }

        return FastVerifyPlan(
            innerLoopCommand = innerCmd,
            finalGateCommand = CARGO_FULL_COMMAND,
            skippedFullSuiteReason = if (crates.isNotEmpty()) "targeted crate tests only" else null,
            estimatedSavingsPct = if (crates.isNotEmpty()) 60 else null,
        )
    }

    private fun hasBuildConfigChanges(changedFiles: List<String>, buildSystem: String): Boolean {
        val system = buildSystem.lowercase()
        return changedFiles.any { file ->
            val normalized = file.replace('\\', '/')
            when (system) {
                "gradle" -> GRADLE_BUILD_FILES.any { normalized.contains(it) }
                "cargo" -> normalized.contains("Cargo.toml")
                else -> false
            }
        }
    }

    private fun getFullCommand(buildSystem: String): String =
        when (buildSystem.lowercase()) {
            "cargo" -> CARGO_FULL_COMMAND
            else -> GRADLE_FULL_COMMAND
        }
}