package com.suarez.coder.vps.verify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JUnitFailureReaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun report(
        module: String,
        name: String,
        body: String,
    ) = tmp.root.resolve("$module/build/test-results/test/TEST-$name.xml").apply {
        parentFile.mkdirs()
        writeText(body)
    }

    @Test
    fun readsFailingTestNameAndFirstMessageLine() {
        // speed-v4b core-3412690193: Gradle said only "5 tests completed, 1 failed".
        report(
            "core",
            "com.suarez.coder.wheel.ProactiveCancellationCoreTest",
            """
            <testsuite name="com.suarez.coder.wheel.ProactiveCancellationCoreTest" tests="2" failures="1">
              <testcase name="failureRootCause_normalKotlinErrorHasNoRedeclarationHint" classname="com.suarez.coder.wheel.ProactiveCancellationCoreTest"/>
              <testcase name="failureRootCause_redeclarationAddsExactFixHint" classname="com.suarez.coder.wheel.ProactiveCancellationCoreTest">
                <failure message="java.lang.AssertionError: expected:&lt;Redeclaration&gt; but was:&lt;Other&gt;&#10;second line" type="java.lang.AssertionError">trace</failure>
              </testcase>
            </testsuite>
            """.trimIndent(),
        )

        val failures = JUnitFailureReader.read(tmp.root, sinceMs = 0)

        assertEquals(1, failures.size)
        assertEquals("com.suarez.coder.wheel.ProactiveCancellationCoreTest", failures[0].testClass)
        assertEquals("failureRootCause_redeclarationAddsExactFixHint", failures[0].test)
        assertEquals("java.lang.AssertionError: expected:<Redeclaration> but was:<Other>", failures[0].message)
        assertEquals(
            "failureRootCause_redeclarationAddsExactFixHint",
            JUnitFailureReader.toJson(failures).getJSONObject(0).getString("test"),
        )
    }

    @Test
    fun usesTheTraceWhenTheMessageIsEmptyAndReadsErrors() {
        report(
            "vps-runner",
            "A",
            """<testsuite><testcase name="t" classname="A"><error type="X">
            java.lang.IllegalStateException: boom
            at A.t(A.kt:1)</error></testcase></testsuite>""",
        )
        val failures = JUnitFailureReader.read(tmp.root, sinceMs = 0)
        assertEquals("java.lang.IllegalStateException: boom", failures.single().message)
    }

    @Test
    fun ignoresStaleBrokenAndOutsideReports() {
        val stale =
            report("core", "Old", """<testsuite><testcase name="old" classname="Old"><failure message="x"/></testcase></testsuite>""")
        stale.setLastModified(1_000)
        report("core", "Broken", "<testsuite><testcase")
        tmp.root.resolve("notes/TEST-Elsewhere.xml").apply {
            parentFile.mkdirs()
            writeText("""<testsuite><testcase name="e" classname="E"><failure message="x"/></testcase></testsuite>""")
        }
        assertTrue(JUnitFailureReader.read(tmp.root, sinceMs = 10_000).isEmpty())
    }

    @Test
    fun capsTheNumberOfFailures() {
        val cases = (1..15).joinToString("") { """<testcase name="t$it" classname="C"><failure message="m$it"/></testcase>""" }
        report("core", "C", "<testsuite>$cases</testsuite>")
        assertEquals(JUnitFailureReader.MAX_FAILURES, JUnitFailureReader.read(tmp.root, sinceMs = 0).size)
    }
}
