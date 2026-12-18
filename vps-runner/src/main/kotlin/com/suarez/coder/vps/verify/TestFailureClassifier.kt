package com.suarez.coder.vps.verify

enum class TestFailureCategory {
    ASSERTION_MISMATCH,
    MISSING_SYMBOL_OR_IMPORT,
    NULL_OR_TYPE_ERROR,
    TIMEOUT_OR_FLAKY,
    CONFIG_OR_FIXTURE_DRIFT,
    COMPILATION_ERROR,
}

object TestFailureClassifier {
    private data class Rule(
        val category: TestFailureCategory,
        val guidance: String,
        val patterns: List<Regex>,
    )

    private fun patterns(vararg expressions: String): List<Regex> = expressions.map { Regex(it, RegexOption.IGNORE_CASE) }

    private val rules =
        listOf(
            Rule(
                TestFailureCategory.ASSERTION_MISMATCH,
                "Compare expected and actual values and trace the behavior under test; fix the cause, not the assertion blindly.",
                patterns(
                    "\\b(?:AssertionError|AssertionFailedError|ComparisonFailure|assertion failed)\\b",
                    "\\bexpected[:<].*\\b(?:but was|actual|but got)",
                    "^\\s*E\\s+assert\\s+.+",
                    "assertion `.+` failed",
                ),
            ),
            Rule(
                TestFailureCategory.MISSING_SYMBOL_OR_IMPORT,
                "Check the missing name, import, dependency and visibility against the intended API.",
                patterns(
                    "\\bunresolved reference\\b",
                    "\\bcannot find symbol\\b",
                    "\\b(?:ModuleNotFoundError|ImportError|NoClassDefFoundError|ClassNotFoundException)\\b",
                    "\\b(?:unresolved import|unresolved module|cannot find (?:value|type|function|crate))\\b",
                    "\\bNameError: name .+ is not defined",
                ),
            ),
            Rule(
                TestFailureCategory.NULL_OR_TYPE_ERROR,
                "Trace the null or incompatible value to its source and correct the contract or initialization.",
                patterns(
                    "\\b(?:NullPointerException|KotlinNullPointerException|TypeError|ClassCastException)\\b",
                    "\\b(?:NoneType|undefined)\\b.*\\b(?:attribute|property|not callable)",
                    "\\b(?:type mismatch|mismatched types)\\b",
                    "\\bAttributeError:.*has no attribute\\b",
                ),
            ),
            Rule(
                TestFailureCategory.TIMEOUT_OR_FLAKY,
                "Inspect synchronization, timing and shared state; reproduce the failure before changing timeout limits.",
                patterns(
                    "\\b(?:TimeoutException|TimeoutError|TestTimedOutException)\\b",
                    "\\btest\\b.*\\b(?:timed out|timeout exceeded|timeout)\\b",
                    "\\bflaky test\\b",
                    "\\btest\\b.*\\bhas been running for over \\d+ seconds",
                ),
            ),
            Rule(
                TestFailureCategory.CONFIG_OR_FIXTURE_DRIFT,
                "Check test configuration, environment and fixture setup against the requirements of the failing test.",
                patterns(
                    "\\bfixture\\b.*\\bnot found\\b",
                    "\\b(?:FixtureLookupError|initializationError|ImproperlyConfigured)\\b",
                    "\\b(?:missing|required|unknown) (?:environment variable|configuration|fixture)\\b",
                    "\\b(?:environment variable|configuration|fixture)\\b.*\\b(?:missing|not set|not found)\\b",
                ),
            ),
            Rule(
                TestFailureCategory.COMPILATION_ERROR,
                "Fix the reported compiler diagnostics before rerunning the affected tests.",
                patterns(
                    "\\b(?:compilation error|compilation failed|compile error|compilation failure)\\b",
                    "\\berror\\[E\\d+\\]",
                    "^\\s*e:\\s*(?:file:|/)",
                    "^\\s*(?:fatal )?error: (?:could not compile|.*(?:syntax|compil))",
                    "\\b(?:SyntaxError|IndentationError)\\b",
                    "^\\s*\\S+\\.(?:java|kt|rs|c|cpp):\\d+(?::\\d+)?:\\s*error:",
                ),
            ),
        )

    private val ansiEscape = Regex("\\u001B\\[[0-?]*[ -/]*[@-~]")

    fun classify(output: String): List<TestFailureCategory> {
        val found = mutableSetOf<TestFailureCategory>()
        output.lineSequence().forEach { rawLine ->
            val line = ansiEscape.replace(rawLine, "")
            rules.forEach { rule ->
                if (rule.category !in found && rule.patterns.any { it.containsMatchIn(line) }) {
                    found += rule.category
                }
            }
        }
        return rules.mapNotNull { it.category.takeIf(found::contains) }
    }

    fun repairGuidance(output: String): String? {
        val categories = classify(output).toSet()
        if (categories.isEmpty()) return null
        return buildString {
            appendLine("[TEST FAILURE GUIDANCE]")
            rules.filter { it.category in categories }.forEach { rule ->
                appendLine("- ${rule.category.name}: ${rule.guidance}")
            }
        }.trimEnd()
    }
}
