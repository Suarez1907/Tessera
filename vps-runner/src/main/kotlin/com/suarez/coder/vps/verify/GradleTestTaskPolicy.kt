package com.suarez.coder.vps.verify

/**
 * Keeps the `--tests <filter>` option on test tasks only.
 *
 * Gradle rejects `--tests` on compile, assemble, and jar tasks with "Unknown command-line option '--tests'".
 * When a filter is requested for a non-test task, the filter moves to the module's test task
 * (`:core:compileKotlin` becomes `:core:test`). When no module can be derived, the filter is dropped.
 */
object GradleTestTaskPolicy {
    private val NON_TEST_PREFIXES = listOf("compile", "assemble", "process", "jar")

    /** True when every task in [task] is a test task. Options such as `--continue` are ignored. */
    fun isTestTask(task: String): Boolean {
        val tasks = taskTokens(task)
        return tasks.isNotEmpty() && tasks.all { isTestTaskName(it.substringAfterLast(':')) }
    }

    /** The test task to run a filter on: [task] itself when it is a test task, `:core:test` for `:core:compileKotlin`, else null. */
    fun testTaskOf(task: String): String? {
        if (isTestTask(task)) return task.trim()
        val module = singleTaskModule(task) ?: return null
        return testTaskFor(module)
    }

    /**
     * Returns the task and test filter to run.
     * A blank [tests] yields the task unchanged with no filter.
     */
    fun sanitize(
        task: String,
        tests: String?,
    ): Pair<String, String?> {
        val filter = tests?.trim().orEmpty()
        if (filter.isBlank()) return task to null
        if (isTestTask(task)) return task to filter
        val module = singleTaskModule(task) ?: return task to null
        return testTaskFor(module) to filter
    }

    private fun isTestTaskName(leaf: String): Boolean {
        if (NON_TEST_PREFIXES.any { leaf.startsWith(it) }) return false
        return leaf.endsWith("test") || leaf.endsWith("Test")
    }

    /** `:core:compileKotlin` gives `:core`. A bare `compileKotlin` or a root task `:compileKotlin` gives null. */
    private fun singleTaskModule(task: String): String? {
        val tasks = taskTokens(task)
        if (tasks.size != 1) return null
        val only = tasks.single()
        val idx = only.lastIndexOf(':')
        return if (idx > 0) only.substring(0, idx) else null
    }

    private fun testTaskFor(module: String): String = if (module == ":app") ":app:testDebugUnitTest" else "$module:test"

    private fun taskTokens(task: String): List<String> =
        task
            .trim()
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() && !it.startsWith("-") }
}
