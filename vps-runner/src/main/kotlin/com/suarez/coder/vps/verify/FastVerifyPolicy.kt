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

        return createFastPlan(changedFiles, buildSystem)
    }

    private fun hasBuildConfigChanges(
        changedFiles: List<String>,
        buildSystem: String,
    ): Boolean =
        when (buildSystem.lowercase()) {
            "gradle" -> {
                changedFiles.any { file ->
                    val fileName = file.substringAfterLast('/')
                    GRADLE_BUILD_FILES.contains(fileName) || file.contains("build.gradle.kts") || file.contains("settings.gradle.kts")
                }
            }

            "cargo" -> {
                changedFiles.any { file ->
                    file.contains("Cargo.toml")
                }
            }

            else -> {
                false
            }
        }

    private fun getFullCommand(buildSystem: String): String =
        when (buildSystem.lowercase()) {
            "cargo" -> CARGO_FULL_COMMAND
            else -> GRADLE_FULL_COMMAND
        }

    private fun createFastPlan(
        changedFiles: List<String>,
        buildSystem: String,
    ): FastVerifyPlan =
        when (buildSystem.lowercase()) {
            "cargo" -> createCargoFastPlan(changedFiles)
            else -> createGradleFastPlan(changedFiles)
        }

    private fun createGradleFastPlan(changedFiles: List<String>): FastVerifyPlan {
        val testClasses = mutableSetOf<String>()
        for (file in changedFiles) {
            val testClass = deriveGradleTestClass(file)
            if (testClass != null) {
                testClasses.add(testClass)
            }
        }

        val innerLoopCommand =
            if (testClasses.isEmpty()) {
                GRADLE_FULL_COMMAND
            } else {
                val testsArg = testClasses.joinToString(",") { "*$it" }
                "$GRADLE_FULL_COMMAND --tests $testsArg"
            }

        return FastVerifyPlan(
            innerLoopCommand = innerLoopCommand,
            finalGateCommand = GRADLE_FULL_COMMAND,
            skippedFullSuiteReason = "isolated source/test changes",
            estimatedSavingsPct = 50,
        )
    }

    private fun deriveGradleTestClass(path: String): String? {
        val fileName = path.substringAfterLast('/')
        if (!fileName.endsWith(".kt")) return null
        val base = fileName.removeSuffix(".kt")
        return if (base.endsWith("Test")) {
            base
        } else {
            base + "Test"
        }
    }

    private fun createCargoFastPlan(changedFiles: List<String>): FastVerifyPlan {
        val crateName = inferCargoCrate(changedFiles)
        val innerLoopCommand =
            if (crateName != null) {
                "cargo test -p $crateName --lib"
            } else {
                CARGO_FULL_COMMAND
            }

        return FastVerifyPlan(
            innerLoopCommand = innerLoopCommand,
            finalGateCommand = CARGO_FULL_COMMAND,
            skippedFullSuiteReason = "isolated source/test changes",
            estimatedSavingsPct = 50,
        )
    }

    private fun inferCargoCrate(changedFiles: List<String>): String? {
        for (file in changedFiles) {
            val parts = file.split('/')
            if (parts.isNotEmpty()) {
                return parts[0]
            }
        }
        return null
    }
}
