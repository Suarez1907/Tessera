package com.suarez.coder.autopilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutopilotFailureClassifierTest {
    private val compileLog =
        """
        e: file:///home/runner/work/Tessera/app/src/main/java/com/suarez/coder/Foo.kt:42:10 Unresolved reference: bar
        e: file:///home/runner/work/Tessera/app/src/main/java/com/suarez/coder/Foo.kt:43:5 Type mismatch: inferred type is String but Int was expected
        """.trimIndent()

    private val testLog =
        """
        > Task :app:testDebugUnitTest FAILED
        com.suarez.coder.FooTest > addition_isCorrect FAILED
            java.lang.AssertionError: expected:<4> but was:<5>
        """.trimIndent()

    private val lintLog =
        """
        > Task :app:ktlintCheck FAILED
        /home/runner/work/app/src/main/java/com/suarez/coder/Foo.kt:10:1: Lint found errors: WildcardImport
        """.trimIndent()

    private val crashLog =
        """
        FATAL EXCEPTION: main
        java.lang.NullPointerException: Attempt to invoke virtual method
            at com.suarez.coder.Foo.bar(Foo.kt:17)
            at com.suarez.coder.MainActivity.onCreate(MainActivity.kt:88)
        """.trimIndent()

    private val flakyLog =
        """
        HTTP 503 Service Unavailable
        Connection reset by peer, socket timeout after 30000ms
        runner lost communication with the server
        """.trimIndent()

    @Test fun compileErrorClassifiedHealable() {
        val d = AutopilotFailureClassifier.classify(compileLog)
        assertEquals(AutopilotFailureCategory.COMPILE_ERROR, d.category)
        assertTrue(d.healable)
        assertEquals("Foo.kt", d.primaryFile)
        assertEquals(42, d.primaryLine)
        assertEquals("bar", d.failingSymbol)
        assertEquals(16, d.fingerprint.length)
        assertTrue(d.fingerprint.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test fun testFailureClassified() {
        val d = AutopilotFailureClassifier.classify(testLog)
        assertEquals(AutopilotFailureCategory.TEST_FAILURE, d.category)
        assertTrue(d.healable)
        assertEquals("testDebugUnitTest", d.recommendedGradleTask)
    }

    @Test fun lintFailureClassified() {
        val d = AutopilotFailureClassifier.classify(lintLog)
        assertEquals(AutopilotFailureCategory.LINT_FAILURE, d.category)
        assertTrue(d.healable)
    }

    @Test fun crashStacktraceClassifiedWithFrame() {
        val d = AutopilotFailureClassifier.classify(crashLog, AutopilotFailureSource.STACKTRACE)
        assertEquals(AutopilotFailureCategory.CRASH_STACKTRACE, d.category)
        assertTrue(d.healable)
        assertEquals("Foo.kt", d.primaryFile)
        assertEquals(17, d.primaryLine)
    }

    @Test fun flakyInfraNeverHealable() {
        val d = AutopilotFailureClassifier.classify(flakyLog)
        assertEquals(AutopilotFailureCategory.FLAKY_INFRA, d.category)
        assertFalse(d.healable)
        assertEquals(null, d.recommendedGradleTask)
    }

    @Test fun unknownFailsClosed() {
        val d = AutopilotFailureClassifier.classify("something odd happened, no markers here")
        assertEquals(AutopilotFailureCategory.UNKNOWN, d.category)
        assertFalse(d.healable)
        val blank = AutopilotFailureClassifier.classify("")
        assertEquals(AutopilotFailureCategory.UNKNOWN, blank.category)
        assertFalse(blank.healable)
    }

    @Test fun fingerprintStableAcrossNoise() {
        val a = AutopilotFailureClassifier.classify(compileLog)
        val noisy =
            """
            2026-01-02T03:04:05.123Z run 987654 job-12345
            e: file:///tmp/other-abs/path/Foo.kt:999:10 Unresolved reference: bar 0x7fabc123deadbeef
            12:34:56 elapsed 42s
            """.trimIndent()
        val b = AutopilotFailureClassifier.classify(noisy)
        assertEquals(a.fingerprint, b.fingerprint)
        assertEquals(a.category, b.category)
    }

    @Test fun differentFailuresHaveDifferentFingerprints() {
        val a = AutopilotFailureClassifier.classify(compileLog)
        val other = AutopilotFailureClassifier.classify(compileLog.replace("bar", "baz"))
        assertNotEquals(a.fingerprint, other.fingerprint)
    }

    @Test fun secretsRedactedAndExcerptCapped() {
        // Synthetic fake credentials only (split literals avoid secret scanners).
        val fakeSk = "sk-" + "a".repeat(24)
        val fakeGh = "ghp_" + "b".repeat(24)
        val fakeNv = "nvapi-" + "c".repeat(24)
        val log = "Unresolved reference: x $fakeSk $fakeGh $fakeNv Bearer ${"d".repeat(20)}\n" + "x".repeat(5000)
        val d = AutopilotFailureClassifier.classify(log)
        assertFalse(d.redactedExcerpt.contains(fakeSk))
        assertFalse(d.redactedExcerpt.contains(fakeGh))
        assertFalse(d.redactedExcerpt.contains(fakeNv))
        assertFalse(d.redactedExcerpt.contains("Bearer " + "d".repeat(20)))
        assertTrue(d.redactedExcerpt.length <= 2000)
    }

    @Test fun noAndroidDependency() {
        val src = java.io.File("src/main/java/com/suarez/coder/autopilot/AutopilotFailureClassifier.kt")
        if (src.exists()) {
            val text = src.readText()
            assertFalse(text.contains("import android"))
            assertFalse(text.contains("androidx"))
        }
    }
}
