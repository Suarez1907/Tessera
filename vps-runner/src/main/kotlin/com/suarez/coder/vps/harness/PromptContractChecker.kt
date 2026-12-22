package com.suarez.coder.vps.harness

import java.io.File

/**
 * S2: Lightweight, deterministic prompt-contract completion checker for [MinimalCodingLoop].
 *
 * Extracts high-signal deliverables explicitly requested in the user prompt (file paths and
 * test commands / test class names) and verifies them before accepting a `finish` tool call.
 * Zero extra LLM calls, strictly append-only tool feedback (100% KV-cache safe).
 */
internal object PromptContractChecker {
    data class Contract(
        val requiredPaths: List<String>,
        val requiredTestCommands: List<String>,
        val requiredTestClasses: List<String>,
    ) {
        val hasVerificationContract: Boolean
            get() = requiredTestCommands.isNotEmpty() || requiredTestClasses.isNotEmpty()
    }

    data class Evaluation(
        val passed: Boolean,
        val gaps: List<String>,
    )

    private val BACKTICK_PATH_REGEX =
        Regex("""`([A-Za-z0-9_.\-/]+\.(?:kt|java|rs|py|ts|tsx|js|jsx|xml|json|toml|md))`""")

    private val TEST_COMMAND_REGEX =
        Regex("""(?:\./gradlew|cargo\s+test|pytest|npm\s+test|yarn\s+test)[^\n`"]*""")

    private val TEST_CLASS_REGEX =
        Regex("""\b([A-Z][A-Za-z0-9_]*Test)\b""")

    private val TEST_RUNNER_COMMAND_PATTERN =
        Regex("""(?:gradlew|gradle|cargo\s+test|pytest|npm\s+test|yarn\s+test|junit|vitest|jest)""", RegexOption.IGNORE_CASE)

    fun extract(prompt: String): Contract {
        if (prompt.isBlank()) {
            return Contract(emptyList(), emptyList(), emptyList())
        }
        val paths = linkedSetOf<String>()
        for (m in BACKTICK_PATH_REGEX.findAll(prompt)) {
            val raw = m.groupValues[1].trim()
            if (isValidRelativeFilePath(raw)) {
                paths.add(raw.removePrefix("./"))
            }
        }

        val testCommands = linkedSetOf<String>()
        for (m in TEST_COMMAND_REGEX.findAll(prompt)) {
            val cmd = m.value.trim().trimEnd('.', ',', ';', ')')
            if (cmd.contains("test", ignoreCase = true) || cmd.contains("check", ignoreCase = true)) {
                testCommands.add(cmd)
            }
        }

        val testClasses = linkedSetOf<String>()
        for (m in TEST_CLASS_REGEX.findAll(prompt)) {
            val cls = m.groupValues[1]
            if (cls.length > 4) {
                testClasses.add(cls)
            }
        }

        return Contract(
            requiredPaths = paths.take(12),
            requiredTestCommands = testCommands.take(6),
            requiredTestClasses = testClasses.take(8),
        )
    }

    fun evaluate(
        contract: Contract,
        worktreeRoot: File,
        hasFileEdits: Boolean,
        passedShellCommandsAfterLastEdit: List<String>,
        lastShellFailed: Boolean,
        lastShellFailureCommand: String = "",
    ): Evaluation {
        val gaps = mutableListOf<String>()

        // 1. Check explicitly named file paths in prompt exist in worktree.
        val missingFiles =
            contract.requiredPaths.filter { rel ->
                !File(worktreeRoot, rel).exists()
            }
        if (missingFiles.isNotEmpty()) {
            gaps.add("Missing required file(s) mentioned in prompt: ${missingFiles.joinToString(", ")}")
        }

        // 2. If the agent edited files and the last shell command failed, never accept finish.
        if (hasFileEdits && lastShellFailed) {
            val cmdHint = lastShellFailureCommand.take(120).ifBlank { "last run_shell command" }
            gaps.add("Last shell command exited non-zero ($cmdHint). Fix the failure and re-run to exit=0.")
        } else if (hasFileEdits && contract.hasVerificationContract) {
            // 3. Require at least one passing test command after the final edit when prompt names tests.
            val hasPassingTestRun =
                passedShellCommandsAfterLastEdit.any { cmd ->
                    TEST_RUNNER_COMMAND_PATTERN.containsMatchIn(cmd)
                }
            if (!hasPassingTestRun) {
                val hint =
                    when {
                        contract.requiredTestCommands.isNotEmpty() ->
                            contract.requiredTestCommands.first().take(120)
                        contract.requiredTestClasses.isNotEmpty() ->
                            contract.requiredTestClasses.joinToString(", ")
                        else -> "requested tests"
                    }
                gaps.add("No passing test run recorded after your last edit. Run and verify exit=0 for: $hint")
            }
        }

        return Evaluation(passed = gaps.isEmpty(), gaps = gaps)
    }

    private fun isValidRelativeFilePath(path: String): Boolean {
        if (!path.contains('/')) return false
        if (path.startsWith("/") || path.startsWith("http") || path.contains("..")) return false
        if (path.contains('*') || path.contains('<') || path.contains('>')) return false
        return true
    }
}
