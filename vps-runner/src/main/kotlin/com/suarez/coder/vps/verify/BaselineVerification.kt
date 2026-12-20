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
}
