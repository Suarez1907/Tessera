package com.suarez.coder.autopilot

import java.security.MessageDigest

enum class AutopilotFailureCategory { COMPILE_ERROR, TEST_FAILURE, LINT_FAILURE, CRASH_STACKTRACE, FLAKY_INFRA, UNKNOWN }

enum class AutopilotFailureSource { CI_RUN, PR_CHECK, STACKTRACE }

data class AutopilotDiagnosis(
    val category: AutopilotFailureCategory,
    val healable: Boolean,
    val fingerprint: String,
    val summary: String,
    val primaryFile: String?,
    val primaryLine: Int?,
    val failingSymbol: String?,
    val redactedExcerpt: String,
    val recommendedGradleTask: String?,
)

/**
 * Pure JVM, deterministic failure classifier + stable fingerprint engine.
 * No Android, clock, randomness or environment access: same normalized input
 * always yields the same diagnosis/fingerprint. Unknown input fails closed
 * (UNKNOWN, healable=false) so no repair job is ever launched for it.
 */
object AutopilotFailureClassifier {
    const val MAX_EXCERPT_CHARS = 2_000
    const val FINGERPRINT_HEX_CHARS = 16

    private val FLAKY_MARKERS =
        listOf(
            "HTTP 502",
            "HTTP 503",
            "HTTP 429",
            "HTTP 504",
            "Connection reset",
            "connection reset",
            "runner lost communication",
            "No space left on device",
            "socket timeout",
            "SocketTimeoutException",
            "Connection timed out",
            "Read timed out",
            "502 Bad Gateway",
            "503 Service Unavailable",
            "429 Too Many Requests",
            "rate limit exceeded",
            "RateLimitExceeded",
            "The runner has received a shutdown signal",
            "lost communication with the server",
        )

    private val COMPILE_MARKERS =
        listOf(
            "Unresolved reference",
            "Type mismatch",
            "e: file://",
            "error: cannot find symbol",
            "incompatible types",
            "overload resolution ambiguity",
            "cannot infer type",
            "Compilation error",
            "compileDebugKotlin FAILED",
            "compileKotlin FAILED",
            ":compileDebugKotlin",
            ":compileKotlin",
            "UnresolvedReference",
        )

    private val LINT_MARKERS =
        listOf(
            "ktlint",
            "checkstyle",
            "detekt",
            "Lint found",
            "lintVital",
            ":lint ",
            "Violation",
            "MaxLineLength",
            "WildcardImport",
            "UnusedImport",
            "LintFailure",
            "lintDebug FAILED",
            "detekt FAILED",
            "ktlintCheck",
        )

    private val TEST_MARKERS =
        listOf(
            "AssertionError",
            "ComparisonFailure",
            "AssertionFailedError",
            "expected:<",
            "expected: <",
            "org.junit",
            "junit.framework",
            "test FAILED",
            "There were failing tests",
            "tests completed,",
        )

    private val CRASH_MARKERS =
        listOf(
            "FATAL EXCEPTION",
            "NullPointerException",
            "IllegalStateException",
            "IndexOutOfBoundsException",
            "IllegalArgumentException",
            "ClassCastException",
            "ConcurrentModificationException",
            "OutOfMemoryError",
            "StackOverflowError",
            "AndroidRuntime",
            "Caused by:",
        )

    private val FILE_LINE = Regex("""([\w./\\-]+\.(?:kt|java)):(\d+)""")
    private val STACK_FRAME = Regex("""at\s+([\w.$]+)\.([\w$<>]+)\(([\w./\\-]+\.(?:kt|java)):(\d+)\)""")
    private val TEST_TASK = Regex("""Task\s+(:[\w:.-]*test[\w:.-]*)\s+FAILED""", RegexOption.IGNORE_CASE)
    private val ANY_TASK_FAILED = Regex("""Task\s+(:[\w:.-]+)\s+FAILED""")
    private val UNRESOLVED = Regex("""Unresolved reference[:\s]+([\w.]+)""")
    private val EXCEPTION_TYPE = Regex("""\b([\w.$]*(?:Exception|Error|Failure))\b""")

    fun classify(
        log: String,
        source: AutopilotFailureSource = AutopilotFailureSource.CI_RUN,
    ): AutopilotDiagnosis {
        val text = log.orEmpty()
        val redacted = redact(text)
        if (text.isBlank()) return unknown(redacted, source)

        val category = detectCategory(text)
        val (file, line) = extractPrimaryLocation(text)
        val symbol = extractSymbol(text, category)
        val signature = signatureLine(text, category)
        val fingerprint = fingerprint(category, file, symbol, signature)
        val healable =
            category == AutopilotFailureCategory.COMPILE_ERROR ||
                category == AutopilotFailureCategory.TEST_FAILURE ||
                category == AutopilotFailureCategory.LINT_FAILURE ||
                category == AutopilotFailureCategory.CRASH_STACKTRACE
        return AutopilotDiagnosis(
            category = category,
            healable = healable,
            fingerprint = fingerprint,
            summary = summaryFor(category, symbol, file, line),
            primaryFile = file,
            primaryLine = line,
            failingSymbol = symbol,
            redactedExcerpt = excerpt(redacted, signature),
            recommendedGradleTask = gradleTaskFor(category),
        )
    }

    /** Alias kept for callers that use diagnose() naming. */
    fun diagnose(
        log: String,
        source: AutopilotFailureSource = AutopilotFailureSource.CI_RUN,
    ): AutopilotDiagnosis = classify(log, source)

    fun detectCategory(text: String): AutopilotFailureCategory {
        if (text.isBlank()) return AutopilotFailureCategory.UNKNOWN
        // Flaky infra first: never waste repair tokens on transient runner/network failures.
        // Only when no strong code signal (compile/test/lint/crash frame) is present alongside,
        // except explicit infra phrases which are unambiguous on their own.
        val hasFlaky = FLAKY_MARKERS.any { text.contains(it, ignoreCase = true) }
        val hasCompile = COMPILE_MARKERS.any { text.contains(it) } || text.contains("e: file://")
        val hasLint = LINT_MARKERS.any { text.contains(it, ignoreCase = true) }
        val hasTest = TEST_MARKERS.any { text.contains(it) } || TEST_TASK.containsMatchIn(text)
        val hasCrash = CRASH_MARKERS.any { text.contains(it) } && STACK_FRAME.containsMatchIn(text)
        val hasCrashStrong = text.contains("FATAL EXCEPTION") || text.contains("AndroidRuntime")
        if (hasFlaky && !hasCompile && !hasLint && !hasTest && !hasCrash && !hasCrashStrong) {
            return AutopilotFailureCategory.FLAKY_INFRA
        }

        if (hasCompile) return AutopilotFailureCategory.COMPILE_ERROR
        if (hasLint && !hasTest && !hasCrashStrong) return AutopilotFailureCategory.LINT_FAILURE
        if (hasTest) return AutopilotFailureCategory.TEST_FAILURE
        if (hasLint) return AutopilotFailureCategory.LINT_FAILURE
        if (hasCrash || hasCrashStrong) return AutopilotFailureCategory.CRASH_STACKTRACE
        if (hasFlaky) return AutopilotFailureCategory.FLAKY_INFRA
        return AutopilotFailureCategory.UNKNOWN
    }

    fun extractPrimaryLocation(text: String): Pair<String?, Int?> {
        STACK_FRAME.find(text)?.let { m ->
            return basename(m.groupValues[3]) to m.groupValues[4].toIntOrNull()
        }
        FILE_LINE.find(text)?.let { m ->
            return basename(m.groupValues[1]) to m.groupValues[2].toIntOrNull()
        }
        return null to null
    }

    fun extractSymbol(
        text: String,
        category: AutopilotFailureCategory = detectCategory(text),
    ): String? {
        UNRESOLVED.find(text)?.let { return it.groupValues[1].trim().take(120) }
        // Failing test method: "com.foo.BarTest > testName FAILED" or "BarTest.testName"
        Regex("""([\w.$]+Test)\s*>\s*([\w$]+)""").find(text)?.let { m ->
            return "${m.groupValues[1]}.${m.groupValues[2]}".take(160)
        }
        Regex("""([\w.$]+)\s+FAILED""").find(text)?.let { m ->
            val s = m.groupValues[1]
            if (s.contains("Test") || category == AutopilotFailureCategory.TEST_FAILURE) return s.take(160)
        }
        STACK_FRAME.find(text)?.let { m ->
            return "${m.groupValues[1]}.${m.groupValues[2]}".take(160)
        }
        EXCEPTION_TYPE.find(text)?.let { return it.groupValues[1].take(120) }
        return null
    }

    /** First line that carries the failure signature; falls back to first non-blank line. */
    fun signatureLine(
        text: String,
        category: AutopilotFailureCategory,
    ): String {
        val lines =
            text
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .toList()
        if (lines.isEmpty()) return ""
        val markers =
            when (category) {
                AutopilotFailureCategory.COMPILE_ERROR -> COMPILE_MARKERS
                AutopilotFailureCategory.TEST_FAILURE -> TEST_MARKERS
                AutopilotFailureCategory.LINT_FAILURE -> LINT_MARKERS
                AutopilotFailureCategory.CRASH_STACKTRACE -> CRASH_MARKERS
                AutopilotFailureCategory.FLAKY_INFRA -> FLAKY_MARKERS
                AutopilotFailureCategory.UNKNOWN -> emptyList()
            }
        lines.firstOrNull { line -> markers.any { line.contains(it, ignoreCase = true) } }?.let { return it }
        STACK_FRAME.find(text)?.let { return it.value.trim() }
        return lines.first()
    }

    /**
     * Stable fingerprint: SHA-256 over category + primary file + failing symbol +
     * normalized signature, truncated to first 16 hex chars. Normalization strips
     * timestamps, hex addresses, absolute paths, line numbers, UUIDs, durations
     * and CI run ids so the same underlying failure fingerprints identically.
     */
    fun fingerprint(
        category: AutopilotFailureCategory,
        primaryFile: String?,
        failingSymbol: String?,
        signature: String,
    ): String {
        val material =
            listOf(category.name, primaryFile.orEmpty(), failingSymbol.orEmpty(), normalize(signature))
                .joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(FINGERPRINT_HEX_CHARS)
    }

    fun normalize(raw: String): String {
        var s = redact(raw)
        // ISO / common timestamps and clock times
        s = Regex("""\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}:\d{2}(\.\d+)?(Z|[+-]\d{2}:?\d{2})?""").replace(s, "<ts>")
        s = Regex("""\d{2}:\d{2}:\d{2}(\.\d+)?""").replace(s, "<ts>")
        s = Regex("""\b\d{4}/\d{2}/\d{2}\s+\d{2}:\d{2}:\d{2}\b""").replace(s, "<ts>")
        // UUIDs and long hex ids / addresses
        s = Regex("""\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b""").replace(s, "<id>")
        s = Regex("""0x[0-9a-fA-F]+""").replace(s, "")
        s = Regex("""\b[0-9a-fA-F]{16,}\b""").replace(s, "")
        // Line+column after source files FIRST: Foo.kt:123:45 -> Foo.kt
        s = Regex("""(\.(?:kt|java))(?::\d+)+""").replace(s, "$1")
        // Absolute paths -> basename (also file:// URIs)
        s = Regex("""file://[^\s:]+""").replace(s, "file://")
        s = Regex("""(?:/[\w.\-]+)+/([\w.\-]+\.(?:kt|java))""").replace(s, "$1")
        s = Regex("""[A-Za-z]:\\(?:[\w.\-]+\\)+([\w.\-]+\.(?:kt|java))""").replace(s, "$1")
        // Column numbers after file:line:col remnants
        s = Regex("""(\.(?:kt|java))(?::\d+)+""").replace(s, "$1")
        // Durations / elapsed noise
        s = Regex("""\b\d+(\.\d+)?\s*(ms|s|sec|seconds?|minutes?)\b""", RegexOption.IGNORE_CASE).replace(s, "<dur>")
        // CI run / build ids and ports
        s = Regex("""\b(run|build|job|attempt)[-/ ]?\d+\b""", RegexOption.IGNORE_CASE).replace(s, "$1 <id>")
        s = Regex("""\b\d{5}\b""").replace(s, "<n>")
        // Collapse whitespace
        s = s.replace(Regex("""\s+"""), " ").trim()
        return s.take(500)
    }

    fun redact(raw: String): String {
        var s = com.suarez.coder.security.SecretDetector.mask(raw).replace("***REDACTED***", "<redacted>")
        s = Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-+/=]+""").replace(s, "Bearer <redacted>")
        s = Regex("""\bsk-[A-Za-z0-9_\-]{8,}""").replace(s, "<redacted>")
        s = Regex("""\bghp_[A-Za-z0-9]{8,}""").replace(s, "<redacted>")
        s = Regex("""\bgho_[A-Za-z0-9]{8,}""").replace(s, "<redacted>")
        s = Regex("""\bgithub_pat_[A-Za-z0-9_]{8,}""").replace(s, "<redacted>")
        s = Regex("""\bnvapi-[A-Za-z0-9_\-]{8,}""").replace(s, "<redacted>")
        s = Regex("""\bAKIA[0-9A-Z]{16}\b""").replace(s, "<redacted>")
        s = Regex("""(?i)\b(api[_-]?key|access[_-]?token|auth[_-]?token|password|secret)\s*[:=]\s*\S+""").replace(s, "$1=<redacted>")
        s = Regex("""(?i)\b(token|authorization)\s*[:=]\s*\S+""").replace(s, "$1=<redacted>")
        return s
    }

    private fun unknown(
        redacted: String,
        @Suppress("UNUSED_PARAMETER") source: AutopilotFailureSource,
    ): AutopilotDiagnosis {
        val fp = fingerprint(AutopilotFailureCategory.UNKNOWN, null, null, "")
        return AutopilotDiagnosis(
            category = AutopilotFailureCategory.UNKNOWN,
            healable = false,
            fingerprint = fp,
            summary = "UNKNOWN: sınıflandırılamayan hata (fail-closed, repair başlatılmaz)",
            primaryFile = null,
            primaryLine = null,
            failingSymbol = null,
            redactedExcerpt = redacted.take(MAX_EXCERPT_CHARS),
            recommendedGradleTask = null,
        )
    }

    private fun excerpt(
        redacted: String,
        signature: String,
    ): String {
        val base =
            if (signature.isNotBlank() && redacted.contains(signature)) {
                val idx = redacted.indexOf(signature)
                val start = maxOf(0, idx - 200)
                redacted.substring(start, minOf(redacted.length, idx + 1_200))
            } else {
                redacted
            }
        return base.take(MAX_EXCERPT_CHARS)
    }

    private fun basename(path: String): String = path.replace('\\', '/').substringAfterLast('/')

    private fun gradleTaskFor(category: AutopilotFailureCategory): String? =
        when (category) {
            AutopilotFailureCategory.COMPILE_ERROR -> "compileKotlin"
            AutopilotFailureCategory.TEST_FAILURE -> "testDebugUnitTest"
            AutopilotFailureCategory.LINT_FAILURE -> "lint"
            AutopilotFailureCategory.CRASH_STACKTRACE -> "testDebugUnitTest"
            AutopilotFailureCategory.FLAKY_INFRA, AutopilotFailureCategory.UNKNOWN -> null
        }

    private fun summaryFor(
        category: AutopilotFailureCategory,
        symbol: String?,
        file: String?,
        line: Int?,
    ): String {
        val where = listOfNotNull(file, line?.toString()).joinToString(":")
        val sym = symbol.orEmpty()
        return buildString {
            append(category.name)
            if (sym.isNotBlank()) append(": ").append(sym)
            if (where.isNotBlank()) append(" @ ").append(where)
            if (category == AutopilotFailureCategory.FLAKY_INFRA) append(" (geçici altyapı, healable=false)")
            if (category == AutopilotFailureCategory.UNKNOWN) append(" (fail-closed)")
        }.take(300)
    }
}
