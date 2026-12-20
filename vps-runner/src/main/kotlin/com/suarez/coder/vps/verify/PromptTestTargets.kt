package com.suarez.coder.vps.verify

/**
 * Finds the tests a task prompt names: test classes (`FooTest`, `FooCoreTest`), test methods (a backticked Kotlin name
 * or `fun testXxx`) and test file paths (`src/test/.../FooTest.kt`). The hidden evaluation runs these same tests, so the
 * worker is told them and the final local gate runs the classes first.
 */
object PromptTestTargets {
    data class Targets(
        val classes: List<String>,
        val methods: List<String>,
        val files: List<String>,
    ) {
        val isEmpty: Boolean get() = classes.isEmpty() && methods.isEmpty() && files.isEmpty()

        /** Gradle `--tests` tokens for the named classes: `--tests *.FooTest --tests *.FooCoreTest`. */
        fun gradleTestArgs(): List<String> = classes.flatMap { listOf("--tests", "*.$it") }
    }

    private const val MAX_PER_KIND = 12
    private const val MAX_BACKTICK_CHARS = 160

    private val CLASS_NAME = Regex("""\b[A-Z]\w*Tests?\b""")
    private val FILE_PATH = Regex("""(?:[\w.\-]+/)*src/test/[\w./\-]+\.kt\b""")
    private val FUN_TEST = Regex("""\bfun\s+(test\w*)""")
    private val BACKTICKED = Regex("`([^`\\n]{1,$MAX_BACKTICK_CHARS})`")
    private val KOTLIN_NAME_WITH_SPACES = Regex("""[\p{L}\p{N}_ ]+""")

    fun extract(prompt: String): Targets {
        val classes = CLASS_NAME.findAll(prompt).map { it.value }
        val files = FILE_PATH.findAll(prompt).map { it.value }
        val methods =
            FUN_TEST.findAll(prompt).map { it.groupValues[1] } +
                BACKTICKED.findAll(prompt).map { it.groupValues[1].trim() }.filter(::isTestMethodName)
        return Targets(
            classes = classes.distinct().take(MAX_PER_KIND).toList(),
            methods = methods.distinct().take(MAX_PER_KIND).toList(),
            files = files.distinct().take(MAX_PER_KIND).toList(),
        )
    }

    /** A backticked name is a test method when it is a sentence-like Kotlin name or starts with `test`. */
    private fun isTestMethodName(name: String): Boolean =
        KOTLIN_NAME_WITH_SPACES.matches(name) &&
            (name.contains(' ') || name.startsWith("test", ignoreCase = true))
}
