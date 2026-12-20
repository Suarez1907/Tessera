package com.suarez.coder.vps

internal data class WorkerCompletionDecision(
    val done: Boolean,
    val canVerify: Boolean,
)

internal fun workerCompletionDecision(
    explicitDone: Boolean,
    textOnly: Boolean,
    hasDiff: Boolean,
    namedTestsPassed: Boolean,
): WorkerCompletionDecision =
    WorkerCompletionDecision(
        done = explicitDone || (textOnly && hasDiff),
        canVerify = hasDiff || namedTestsPassed,
    )

internal class NamedTestEvidence(private val prompt: String) {
    private val namedTests =
        Regex("""(?<![\w.:])(?:[A-Za-z_]\w*\.)*[A-Za-z_]\w*Test(?!\w)|(?<![\w:]):[\w:-]+:(?:test\w*|\w*Test)(?![\w:])""")
            .findAll(prompt)
            .filterNot {
                it.value.startsWith(":") &&
                    prompt.substring(it.range.last + 1).substringBefore('\n').trimStart().startsWith("--tests")
            }
            .map { it.value }
            .toSet()
    private val passed = mutableMapOf<String, String>()

    fun record(command: String, exitCode: Int, output: String, fingerprint: String, filtered: Boolean = false) {
        if (fingerprint.isBlank() || command.contains(Regex("""[;&|<>`$\n]"""))) return
        val tokens = command.split(Regex("""\s+""")).map { it.trim('\'', '"') }
        val matching =
            namedTests.filter { name ->
                !(filtered && name.startsWith(":")) &&
                    tokens.any { token -> token == name || (name.contains('.') && token == name.substringAfterLast('.')) }
            }
        val noTests = Regex("""(?i)\b(?:no tests? (?:found|executed|run)|0 tests?|NO-SOURCE|SKIPPED)\b""").containsMatchIn(output)
        for (name in matching) {
            if (exitCode == 0 && !noTests) passed[name] = fingerprint else passed.remove(name)
        }
    }

    fun passed(fingerprint: String): Boolean =
        fingerprint.isNotBlank() && namedTests.isNotEmpty() && namedTests.all { passed[it] == fingerprint }

    fun recordShell(command: String, exitCode: Int, output: String, fingerprint: String) {
        val trimmed = command.trim()
        val tokens = trimmed.split(Regex("""\s+"""))
        val isTestCommand =
            (tokens.size == 2 || (tokens.size == 4 && tokens[2] == "--tests")) &&
                tokens[0] in setOf("./gradlew", "gradle") &&
                com.suarez.coder.vps.verify.GradleTestTaskPolicy.isTestTask(tokens[1])
        if (isTestCommand && prompt.contains(trimmed)) {
            record(trimmed, exitCode, output, fingerprint, filtered = trimmed.contains("--tests"))
        }
    }
}
