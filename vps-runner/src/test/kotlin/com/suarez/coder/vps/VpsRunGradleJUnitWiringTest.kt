package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** E9: `runGradle` reads the JUnit XML reports of a failed run and appends the failing test names to its output. */
class VpsRunGradleJUnitWiringTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun failingRunner(output: String) =
        VpsLocalTools.CommandRunner { _, _ -> VpsLocalTools.CommandResult(1, output) }

    private fun writeReport(
        root: File,
        name: String,
        body: String,
        lastModifiedMs: Long = System.currentTimeMillis(),
    ) {
        val report = File(root, "vps-runner/build/test-results/test/TEST-$name.xml")
        report.parentFile.mkdirs()
        report.writeText(body)
        report.setLastModified(lastModifiedMs)
    }

    private val failingSuite =
        """
        <testsuite name="com.suarez.coder.vps.SampleTest" tests="2" failures="1">
          <testcase name="passes" classname="com.suarez.coder.vps.SampleTest"/>
          <testcase name="rejectsEmptyInput" classname="com.suarez.coder.vps.SampleTest">
            <failure message="expected:&lt;1&gt; but was:&lt;2&gt;&#10;stack line">trace</failure>
          </testcase>
        </testsuite>
        """.trimIndent()

    @Test
    fun failingRunAppendsJUnitFailureSummaryFromFreshReports() {
        val root = tmp.newFolder("worktree")
        writeReport(root, "com.suarez.coder.vps.SampleTest", failingSuite)
        val tools = VpsLocalTools(root, commandRunner = failingRunner("BUILD FAILED\n2 tests completed, 1 failed"))

        val result = tools.runGradle("testDebugUnitTest")

        assertEquals(1, result.exitCode)
        assertTrue(result.output, result.output.startsWith("BUILD FAILED\n2 tests completed, 1 failed"))
        assertTrue(result.output, result.output.contains("JUnit failing tests:"))
        assertTrue(
            result.output,
            result.output.contains(
                "- com.suarez.coder.vps.SampleTest.rejectsEmptyInput: expected:<1> but was:<2>",
            ),
        )
        assertFalse("passing test must not be listed", result.output.contains("- com.suarez.coder.vps.SampleTest.passes"))
    }

    @Test
    fun reportsOlderThanTheRunAreNotReported() {
        val root = tmp.newFolder("stale")
        writeReport(root, "com.suarez.coder.vps.SampleTest", failingSuite, lastModifiedMs = 1_000L)
        val tools = VpsLocalTools(root, commandRunner = failingRunner("BUILD FAILED"))

        val result = tools.runGradle("testDebugUnitTest")

        assertEquals("BUILD FAILED", result.output)
    }

    @Test
    fun successfulRunKeepsOutputUnchangedEvenWithFailureReports() {
        val root = tmp.newFolder("green")
        writeReport(root, "com.suarez.coder.vps.SampleTest", failingSuite)
        val tools = VpsLocalTools(root, commandRunner = VpsLocalTools.CommandRunner { _, _ -> VpsLocalTools.CommandResult(0, "BUILD SUCCESSFUL") })

        val result = tools.runGradle("testDebugUnitTest")

        assertEquals(0, result.exitCode)
        assertEquals("BUILD SUCCESSFUL", result.output)
    }

    @Test
    fun failedRunWithoutReportsKeepsGradleOutputOnly() {
        val root = tmp.newFolder("no-reports")
        val tools = VpsLocalTools(root, commandRunner = failingRunner("compilation failed"))

        val result = tools.runGradle("testDebugUnitTest")

        assertEquals("compilation failed", result.output)
    }
}
