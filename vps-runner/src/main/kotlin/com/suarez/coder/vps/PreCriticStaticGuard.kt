package com.suarez.coder.vps

/**
 * Deterministic checks on the change, run before the Critic LLM is called.
 *
 * Each finding has one action:
 * - [Action.RETURN_TO_WORKER]: the problem is clear-cut. The Critic is skipped and the Worker repairs it. This covers an
 *   empty or no-op change, a secret-like value outside test and fixture files that gitleaks would fail the push on, and a
 *   file that must not change.
 * - [Action.HINT_CRITIC]: a regex can misfire (a `println` may be intended), so the finding goes to the Critic as one
 *   advisory line with its location.
 *
 * Findings name a file and line. They never contain the matched text, so a secret does not reach prompts or logs.
 */
object PreCriticStaticGuard {
    const val MAX_CHANGED_LINES = 1_200
    const val MAX_CHANGED_FILES = 40
    private const val MAX_RENDERED_FINDINGS = 12

    enum class Code { EMPTY_DIFF, NO_OP_DIFF, SECRET_LIKE, PROTECTED_PATH, DEBUG_OUTPUT, TODO_MARKER, BLOAT }

    enum class Action { RETURN_TO_WORKER, HINT_CRITIC }

    data class Finding(
        val code: Code,
        val action: Action,
        val path: String?,
        val line: Int?,
        val message: String,
    ) {
        internal fun render(): String = if (path == null) message else "${listOfNotNull(path, line).joinToString(":")}: $message"
    }

    data class Report(
        val findings: List<Finding>,
    ) {
        /** True when at least one finding must go back to the Worker before the Critic runs. */
        val shortCircuit: Boolean get() = findings.any { it.action == Action.RETURN_TO_WORKER }

        /** Message for the Worker when [shortCircuit] is set. Lists the blocking findings only. */
        fun workerMessage(): String =
            buildString {
                appendLine("PRE-CRITIC GUARD: the Critic was not run. Fix these findings, then run the Gradle verification again:")
                findings
                    .filter { it.action == Action.RETURN_TO_WORKER }
                    .take(MAX_RENDERED_FINDINGS)
                    .forEach { appendLine("- [${it.code}] ${it.render()}") }
            }.trimEnd()

        /** Advisory block for the Critic prompt. Empty when the guard found nothing. */
        fun criticHints(): String {
            if (findings.isEmpty()) return ""
            return buildString {
                appendLine(
                    "PRE-CRITIC STATIC HINTS (deterministic regex checks on the diff; advisory, confirm in the code before reporting):",
                )
                findings.take(MAX_RENDERED_FINDINGS).forEach { appendLine("- [${it.code}] ${it.render()}") }
                val hidden = findings.size - MAX_RENDERED_FINDINGS
                if (hidden > 0) appendLine("- ... and $hidden more")
            }.trimEnd()
        }
    }

    /** Inspects a unified git diff. The same input always yields the same report. */
    fun inspect(diff: String): Report {
        val parsed = parse(diff)
        if (parsed.files.isEmpty()) {
            return Report(
                listOf(
                    Finding(
                        Code.EMPTY_DIFF,
                        Action.RETURN_TO_WORKER,
                        null,
                        null,
                        "No file differs from the base, so there is nothing to review. Make the change, then verify it.",
                    ),
                ),
            )
        }
        if (parsed.hunks.isNotEmpty() && parsed.hunks.all { it.removed == it.added }) {
            return Report(
                listOf(
                    Finding(
                        Code.NO_OP_DIFF,
                        Action.RETURN_TO_WORKER,
                        null,
                        null,
                        "Every hunk only rewrites identical text (whitespace-only edits). Revert them or make the intended change.",
                    ),
                ),
            )
        }

        val findings = ArrayList<Finding>()
        for (path in parsed.files) {
            if (GENERATED_OR_PROTECTED_PATH.containsMatchIn(path)) {
                findings +=
                    Finding(
                        Code.PROTECTED_PATH,
                        Action.RETURN_TO_WORKER,
                        path,
                        null,
                        "Generated, local, or signing-key file is part of the change. Revert it.",
                    )
            }
        }
        for (added in parsed.added) inspectAddedLine(added, findings)

        val changedLines = parsed.hunks.sumOf { it.removed.size + it.added.size }
        if (changedLines > MAX_CHANGED_LINES || parsed.files.size > MAX_CHANGED_FILES) {
            findings +=
                Finding(
                    Code.BLOAT,
                    Action.HINT_CRITIC,
                    null,
                    null,
                    "The change touches $changedLines lines in ${parsed.files.size} files " +
                        "(review threshold: $MAX_CHANGED_LINES lines, $MAX_CHANGED_FILES files). " +
                        "Check that every edit is needed for the task.",
                )
        }
        return Report(findings.distinct())
    }

    private fun inspectAddedLine(
        added: AddedLine,
        findings: MutableList<Finding>,
    ) {
        val secretKind = secretKindOf(added.text)
        if (secretKind != null) {
            findings +=
                if (isTestOrFixturePath(added.path)) {
                    Finding(
                        Code.SECRET_LIKE,
                        Action.HINT_CRITIC,
                        added.path,
                        added.line,
                        "Possible $secretKind added in a test or fixture file. Confirm the value is a fake for tests. " +
                            "The value is not shown.",
                    )
                } else {
                    Finding(
                        Code.SECRET_LIKE,
                        Action.RETURN_TO_WORKER,
                        added.path,
                        added.line,
                        "Possible $secretKind added. Remove the literal value and read it from the environment or a secret store. " +
                            "gitleaks fails the push on it. The value is not shown.",
                    )
                }
            return
        }
        if (isDocumentation(added.path)) return
        DEBUG_OUTPUT_PATTERNS.firstOrNull { (_, regex) -> regex.containsMatchIn(added.text) }?.let { (kind, _) ->
            findings +=
                Finding(
                    Code.DEBUG_OUTPUT,
                    Action.HINT_CRITIC,
                    added.path,
                    added.line,
                    "$kind added. Remove it unless the output is intentional.",
                )
        }
        TODO_MARKER.find(added.text)?.let { marker ->
            findings +=
                Finding(
                    Code.TODO_MARKER,
                    Action.HINT_CRITIC,
                    added.path,
                    added.line,
                    "${marker.value} marker added. Finish the work, or record the follow-up outside the code.",
                )
        }
    }

    /** Kind of secret-like value in [text], or null. Literal values that look like placeholders are ignored. */
    private fun secretKindOf(text: String): String? {
        SECRET_PATTERNS.firstOrNull { (_, regex) -> regex.containsMatchIn(text) }?.let { return it.first }
        for (match in SECRET_LITERAL_ASSIGNMENT.findAll(text)) {
            val value = match.groupValues[1]
            if (!PLACEHOLDER_HINT.containsMatchIn(value)) return "secret literal assigned to a key-like name"
        }
        return null
    }

    /**
     * True for a test, fixture, or test-data file. Secret findings in these files are advisory, not blocking.
     * Matches on a leading-slash form of the path, so `src/test/...` at the repo root also matches.
     */
    internal fun isTestOrFixturePath(path: String): Boolean {
        val normalized = "/" + path.replace('\\', '/').trimStart('/')
        if (TEST_OR_FIXTURE_DIRECTORIES.any { normalized.contains(it) }) return true
        val fileName = normalized.substringAfterLast('/')
        return TEST_OR_FIXTURE_FILE_SUFFIXES.any { fileName.endsWith(it) }
    }

    private fun isDocumentation(path: String): Boolean {
        val extension = path.substringAfterLast('.', "").lowercase()
        return extension in DOCUMENTATION_EXTENSIONS
    }

    private class AddedLine(
        val path: String,
        val line: Int,
        val text: String,
    )

    /** Hunk body with trailing whitespace removed, so whitespace-only edits compare equal. */
    private class Hunk(
        val removed: List<String>,
        val added: List<String>,
    )

    private class ParsedDiff(
        val files: List<String>,
        val added: List<AddedLine>,
        val hunks: List<Hunk>,
    )

    /**
     * Reads a unified diff. Hunk header counts decide whether a line is content or header, so an added line such as
     * `++x` (shown as `+++x`) is not mistaken for a file header.
     */
    private fun parse(diff: String): ParsedDiff {
        val files = LinkedHashSet<String>()
        val added = ArrayList<AddedLine>()
        val hunks = ArrayList<Hunk>()
        val removed = ArrayList<String>()
        val hunkAdded = ArrayList<String>()
        var path: String? = null
        var oldLeft = 0
        var newLeft = 0
        var newLine = 0
        for (raw in diff.lineSequence()) {
            if (oldLeft > 0 || newLeft > 0) {
                when (raw.firstOrNull()) {
                    '+' -> {
                        if (newLeft > 0) {
                            val text = raw.substring(1)
                            path?.let { added += AddedLine(it, newLine, text) }
                            hunkAdded += text.trimEnd()
                            newLine++
                            newLeft--
                        }
                    }

                    '-' -> {
                        if (oldLeft > 0) {
                            removed += raw.substring(1).trimEnd()
                            oldLeft--
                        }
                    }

                    ' ', null -> {
                        if (oldLeft > 0) oldLeft--
                        if (newLeft > 0) newLeft--
                        newLine++
                    }

                    '\\' -> Unit
                }
                if (oldLeft <= 0 && newLeft <= 0) {
                    hunks += Hunk(removed.toList(), hunkAdded.toList())
                    removed.clear()
                    hunkAdded.clear()
                }
                continue
            }
            when {
                raw.startsWith("diff --git ") -> {
                    path = DIFF_GIT_HEADER.find(raw)?.groupValues?.get(2)
                    path?.let { files += it }
                }

                raw.startsWith("+++ ") -> {
                    val target = raw.removePrefix("+++ ").trim()
                    if (target.startsWith("b/")) {
                        path = target.removePrefix("b/")
                        files += path
                    }
                }

                raw.startsWith("@@") -> {
                    val header = HUNK_HEADER.find(raw) ?: continue
                    val groups = header.groupValues
                    oldLeft = groups[2].ifEmpty { "1" }.toInt()
                    newLine = groups[3].toInt()
                    newLeft = groups[4].ifEmpty { "1" }.toInt()
                }
            }
        }
        return ParsedDiff(files.toList(), added, hunks)
    }

    private val DIFF_GIT_HEADER = Regex("""^diff --git a/(.+) b/(.+)$""")
    private val HUNK_HEADER = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@""")

    private val GENERATED_OR_PROTECTED_PATH =
        Regex(
            """(?:^|/)(?:build|\.gradle|\.idea|\.kotlin|node_modules)/""" +
                """|(?:^|/)(?:local\.properties|\.env|\.DS_Store)$""" +
                """|\.(?:keystore|jks|iml|apk|aab|class)$""",
        )

    private val DOCUMENTATION_EXTENSIONS = setOf("md", "markdown", "txt", "rst", "adoc")

    private val TEST_OR_FIXTURE_DIRECTORIES =
        listOf("/src/test/", "/src/androidTest/", "/test/", "/tests/", "/fixtures/", "/testdata/")

    private val TEST_OR_FIXTURE_FILE_SUFFIXES =
        listOf("Test.kt", "Tests.kt", "Test.java", "Spec.kt", "_test.go", "_test.py", ".test.ts", ".spec.ts")

    private val TODO_MARKER = Regex("""\b(?:TODO|FIXME|XXX|HACK)\b""")

    private val DEBUG_OUTPUT_PATTERNS: List<Pair<String, Regex>> =
        listOf(
            "System.out/err print call" to Regex("""\bSystem\.(?:out|err)\.print(?:ln)?\("""),
            "printStackTrace() call" to Regex("""\.printStackTrace\("""),
            "print/println call" to Regex("""(?<![\w.])print(?:ln)?\("""),
            "Log.d/Log.v call" to Regex("""\bLog\.[dv]\("""),
            "console.log/console.debug call" to Regex("""\bconsole\.(?:log|debug)\("""),
            "debugger statement" to Regex("""^\s*debugger;?\s*$"""),
            "Python breakpoint" to Regex("""\bpdb\.set_trace\(|(?<![\w.])breakpoint\(\)"""),
            "Rust dbg! macro" to Regex("""\bdbg!\("""),
        )

    /** Shapes of credentials that gitleaks and this repo's push gate also flag. Matched text is never reported. */
    private val SECRET_PATTERNS: List<Pair<String, Regex>> =
        listOf(
            "private key block" to Regex("""-----BEGIN (?:[A-Z]+ )*PRIVATE KEY(?: BLOCK)?-----"""),
            "AWS access key id" to Regex("""\b(?:AKIA|ASIA)[0-9A-Z]{16}\b"""),
            "GitHub token" to Regex("""\b(?:gh[pousr]_[A-Za-z0-9]{36,}|github_pat_[A-Za-z0-9_]{22,})"""),
            "Google API key" to Regex("""\bAIza[0-9A-Za-z_\-]{35}"""),
            "Slack token" to Regex("""\bxox[abprs]-[A-Za-z0-9-]{10,}"""),
            "vendor-prefixed API key" to Regex("""\b(?:sk|nvapi|xai)[-_][A-Za-z0-9_\-]{20,}"""),
            "password inside a URL" to Regex("""\b[a-z][a-z0-9+.\-]*://[^/\s:@]+:[^/\s:@\x24{}]{6,}@"""),
            "x-access-token inside a URL" to Regex("""x-access-token:[^@\s]{8,}@"""),
            "bearer token" to Regex("""(?i)\bbearer\s+[A-Za-z0-9._\-]{20,}"""),
        )

    /** A quoted literal of 12+ characters assigned to a name such as `apiKey` or `token`. */
    private val SECRET_LITERAL_ASSIGNMENT =
        Regex(
            """(?i)\b\w*(?:api[_-]?key|secret|token|passw(?:or)?d|auth[_-]?key)\w*\s*(?:=>|:=|=|:)\s*["']([^"'\s\x24{}*<>]{12,})["']""",
        )

    private val PLACEHOLDER_HINT = Regex("""(?i)example|placeholder|changeme|dummy|fake|redacted|xxxx""")
}
