package com.suarez.coder.vps.verify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TestFailureClassifierTest {
    @Test
    fun assertionFailuresAcrossRunners() {
        val samples =
            listOf(
                "org.opentest4j.AssertionFailedError: expected: <1> but was: <2>",
                "java.lang.AssertionError: expected:<1> but was:<2>",
                "thread 'tests::sum' panicked at src/lib.rs:3: assertion `left == right` failed",
                "E       assert 1 == 2",
            )
        samples.forEach { assertEquals(it, listOf(TestFailureCategory.ASSERTION_MISMATCH), TestFailureClassifier.classify(it)) }
    }

    @Test
    fun missingSymbolsAndImports() {
        val samples =
            listOf(
                "e: file:///src/Test.kt:4:5 Unresolved reference: widget",
                "error: cannot find symbol",
                "error[E0432]: unresolved import `example::missing`",
                "ModuleNotFoundError: No module named 'example'",
                "NameError: name 'example' is not defined",
            )
        samples.forEach { assertTrue(it, TestFailureCategory.MISSING_SYMBOL_OR_IMPORT in TestFailureClassifier.classify(it)) }
    }

    @Test
    fun nullAndTypeErrors() {
        val samples =
            listOf(
                "java.lang.NullPointerException: value is null",
                "java.lang.ClassCastException: cannot cast",
                "error[E0308]: mismatched types",
                "E TypeError: unsupported operand type",
                "E AttributeError: 'NoneType' object has no attribute 'name'",
            )
        samples.forEach { assertTrue(it, TestFailureCategory.NULL_OR_TYPE_ERROR in TestFailureClassifier.classify(it)) }
    }

    @Test
    fun timeoutAndFlakyFailures() {
        val samples =
            listOf(
                "org.junit.runners.model.TestTimedOutException: test timed out after 1000 milliseconds",
                "E TimeoutError: timed out",
                "test slow_case has been running for over 60 seconds",
                "flaky test detected",
            )
        samples.forEach { assertEquals(it, listOf(TestFailureCategory.TIMEOUT_OR_FLAKY), TestFailureClassifier.classify(it)) }
    }

    @Test
    fun configurationAndFixtureFailures() {
        val samples =
            listOf(
                "E fixture 'database' not found",
                "org.junit.runners.model.InitializationError",
                "required environment variable DATABASE_URL",
                "configuration file not found",
            )
        samples.forEach { assertEquals(it, listOf(TestFailureCategory.CONFIG_OR_FIXTURE_DRIFT), TestFailureClassifier.classify(it)) }
    }

    @Test
    fun compilerDiagnostics() {
        val samples =
            listOf(
                "Compilation error. See log for more details",
                "error[E0308]: mismatched types",
                "src/Test.java:12: error: incompatible types",
                "E SyntaxError: invalid syntax",
                "error: could not compile `example`",
            )
        samples.forEach { assertTrue(it, TestFailureCategory.COMPILATION_ERROR in TestFailureClassifier.classify(it)) }
    }

    @Test
    fun mixedFailuresAreDeduplicatedAndOrderedIndependentlyOfLogOrder() {
        val assertion = "\u001B[31mAssertionError: expected:<1> but was:<2>\u001B[0m"
        val timeout = "TimeoutError: timed out"
        val expected = listOf(TestFailureCategory.ASSERTION_MISMATCH, TestFailureCategory.TIMEOUT_OR_FLAKY)
        assertEquals(expected, TestFailureClassifier.classify("$timeout\n$assertion\n$timeout"))
        assertEquals(expected, TestFailureClassifier.classify("$assertion\n$timeout"))
        val guidance = TestFailureClassifier.repairGuidance("$timeout\n$assertion\n$timeout")!!
        assertTrue(guidance.startsWith("[TEST FAILURE GUIDANCE]"))
        assertTrue(guidance.indexOf("ASSERTION_MISMATCH") < guidance.indexOf("TIMEOUT_OR_FLAKY"))
        assertEquals(1, Regex("TIMEOUT_OR_FLAKY").findAll(guidance).count())
    }

    @Test
    fun unknownOutputDoesNotInventGuidanceOrEchoLogContent() {
        assertNull(TestFailureClassifier.repairGuidance("BUILD FAILED\nTask :test FAILED"))
        assertNull(TestFailureClassifier.repairGuidance(""))
        assertEquals(
            listOf(TestFailureCategory.MISSING_SYMBOL_OR_IMPORT),
            TestFailureClassifier.classify("    assert missing == 3\nNameError: name 'missing' is not defined"),
        )
        assertNull(TestFailureClassifier.repairGuidance("Could not download dependency: connection timed out"))
        val guidance = TestFailureClassifier.repairGuidance("AssertionError: confidential-log-value")!!
        assertFalse(guidance.contains("confidential-log-value"))
        assertTrue(guidance.contains("ASSERTION_MISMATCH"))
    }
}
