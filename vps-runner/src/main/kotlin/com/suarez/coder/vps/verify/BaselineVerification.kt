package com.suarez.coder.vps.verify

/** A test is identified by its Gradle task as well as its JUnit class and method. */
data class TestId(val task: String, val testClass: String, val test: String) {
    val filter: String get() = "$testClass.$test"
}

object BaselineVerification {
    data class Decision(val alreadyRed: Set<TestId>, val remaining: Set<TestId>) {
        val passed: Boolean get() = alreadyRed.isNotEmpty() && remaining.isEmpty()
    }

    fun decide(failures: Set<TestId>, baselineFailures: Set<TestId>): Decision =
        Decision(failures intersect baselineFailures, failures - baselineFailures)

    /**
     * Tests the job is about: a class the prompt names, or a test whose source file the job changed. A failure in one
     * of these is never excused as "already red on base", because making it pass may be the very task.
     */
    fun protectedTests(failures: Set<TestId>, promptClasses: Collection<String>, changedPaths: Collection<String>): Set<TestId> {
        val named = promptClasses.map { it.substringAfterLast('.') }.filter { it.isNotBlank() }.toSet()
        val changed =
            changedPaths.map { it.substringAfterLast('/').substringBeforeLast('.') }.filter { it.isNotBlank() }.toSet()
        return failures.filter {
            val simple = it.testClass.substringAfterLast('.').substringBefore('$')
            simple in named || simple in changed
        }.toSet()
    }
}
