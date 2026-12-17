package com.suarez.coder.vps.verify

enum class VerifierFailureCategory { LINT_CLIPPY, COMPILE_ERROR, TEST_FAILURE, UNKNOWN }

data class VerifierFailureDigest(
    val command: String,
    val exitCode: Int,
    val category: VerifierFailureCategory,
    val diagnostics: List<String>,
    val summary: String,
)

object VerifierRepairLoopPolicy {
    private val diagnosticPatterns =
        listOf(
            Regex("clippy::", RegexOption.IGNORE_CASE),
            Regex("error\\[E\\d+\\]"),
            Regex("^\\s*-->\\s+\\S+:\\d+:\\d+"),
            Regex("assertions_on_constants", RegexOption.IGNORE_CASE),
            Regex("^e:\\s*file://", RegexOption.IGNORE_CASE),
            Regex("Unresolved reference", RegexOption.IGNORE_CASE),
            Regex("Compilation error", RegexOption.IGNORE_CASE),
            Regex("\\bFAILED\\b"),
            Regex("AssertionError"),
        )

    fun classifyAndExtract(
        command: String,
        exitCode: Int,
        output: String,
        maxDiagnostics: Int = 12,
    ): VerifierFailureDigest {
        val category =
            when {
                isTestFailure(command, output) -> {
                    VerifierFailureCategory.TEST_FAILURE
                }

                output.contains("clippy::", ignoreCase = true) ||
                    output.contains("assertions_on_constants", ignoreCase = true) ||
                    (command.contains("clippy", ignoreCase = true) && output.contains("-->")) -> {
                    VerifierFailureCategory.LINT_CLIPPY
                }

                output.contains(Regex("error\\[E\\d+\\]")) ||
                    output.contains("e: file://", ignoreCase = true) ||
                    output.contains("Unresolved reference", ignoreCase = true) ||
                    output.contains("Compilation error", ignoreCase = true) -> {
                    VerifierFailureCategory.COMPILE_ERROR
                }

                else -> {
                    VerifierFailureCategory.UNKNOWN
                }
            }
        val limit = maxDiagnostics.coerceAtLeast(0)
        val lines =
            output
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toList()
        val matched = lines.filter { line -> diagnosticPatterns.any { it.containsMatchIn(line) } }.distinct()
        val diagnostics = (if (matched.isNotEmpty()) matched else lines).take(limit).map { it.take(300) }
        val summary = "${category.name}: ${diagnostics.size} diagnostic(s), exit=$exitCode"
        return VerifierFailureDigest(command, exitCode, category, diagnostics, summary)
    }

    fun shouldAttemptMicroRepair(
        digest: VerifierFailureDigest,
        attemptsUsed: Int,
        maxAttempts: Int = 2,
    ): Boolean = digest.exitCode != 0 && attemptsUsed < maxAttempts

    fun buildRepairPrompt(
        digest: VerifierFailureDigest,
        attemptNumber: Int,
        maxAttempts: Int = 2,
    ): String =
        buildString {
            appendLine("Verifier micro-repair $attemptNumber/$maxAttempts (${digest.category.name}).")
            appendLine("The exact failing command was: ${digest.command}")
            appendLine("Fix ONLY the reported errors; do not refactor unrelated code.")
            appendLine("Diagnostics:")
            digest.diagnostics.forEach { appendLine("- $it") }
            append("After the focused fix, re-verify with: ${digest.command}")
        }

    private fun isTestFailure(
        command: String,
        output: String,
    ): Boolean =
        output.contains("AssertionError") ||
            output.contains(Regex("(^|\\n)\\s*test\\s+.*\\bFAILED\\b")) ||
            output.contains(Regex(">.*\\bFAILED\\b")) ||
            (command.contains("test", ignoreCase = true) && output.contains(Regex("\\bFAILED\\b")))
}
