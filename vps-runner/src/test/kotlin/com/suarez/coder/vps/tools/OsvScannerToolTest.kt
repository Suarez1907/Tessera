package com.suarez.coder.vps.tools

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OsvScannerToolTest {
    private lateinit var root: File
    private lateinit var outside: File

    @Before fun setUp() {
        root = Files.createTempDirectory("osv-ws").toFile()
        File(root, "src").mkdirs()
        outside = Files.createTempDirectory("osv-outside").toFile()
    }

    @After fun tearDown() {
        root.deleteRecursively()
        outside.deleteRecursively()
    }

    /** Records every command and answers with [respond]. No real process starts. */
    private class FakeRunner(private val respond: (List<String>) -> ProcessOutput) : ProcessRunner {
        val calls = mutableListOf<List<String>>()
        var lastMaxStdoutChars = -1

        override fun run(command: List<String>, timeoutMillis: Long, maxStdoutChars: Int): ProcessOutput {
            calls += command
            lastMaxStdoutChars = maxStdoutChars
            return respond(command)
        }
    }

    private fun tool(
        flag: String? = "true",
        runner: FakeRunner = FakeRunner { ProcessOutput(exitCode = 0, stdout = CLEAN_REPORT) },
        maxFindings: Int = 20,
    ) = OsvScannerTool(
        workspaceRoot = root,
        processRunner = runner,
        envProvider = { if (it == OsvScannerTool.FLAG) flag else null },
        maxFindings = maxFindings,
    )

    @Test fun flagOff_returnsDisabledWithoutRunningCli() {
        val runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = VULNERABLE_REPORT) }
        for (f in listOf(null, "false", "", "0", "off")) {
            val s = tool(flag = f, runner = runner).scan()
            assertFalse(f.toString(), s.ok)
            assertEquals(f.toString(), OsvScannerTool.REASON_DISABLED, s.fallbackReason)
            assertEquals(0, s.vulnerabilityCount)
            assertTrue(s.findings.isEmpty())
        }
        assertTrue(runner.calls.isEmpty())
    }

    @Test fun pathTraversalRejected() {
        val runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = CLEAN_REPORT) }
        for (p in listOf("..", "../x", "src/../../x", "src\\..\\..\\x")) {
            val s = tool(runner = runner).scan(p)
            assertFalse(p, s.ok)
            assertEquals(p, OsvScannerTool.REASON_PATH_TRAVERSAL, s.fallbackReason)
        }
        assertTrue(runner.calls.isEmpty())
    }

    @Test fun absolutePathOutsideWorkspaceRejected() {
        val runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = CLEAN_REPORT) }
        for (p in listOf(outside.absolutePath, "/etc")) {
            val s = tool(runner = runner).scan(p)
            assertFalse(p, s.ok)
            assertEquals(p, OsvScannerTool.REASON_OUTSIDE_WORKSPACE, s.fallbackReason)
        }
        assertTrue(runner.calls.isEmpty())
    }

    @Test fun symlinkPointingOutsideWorkspaceRejected() {
        Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())
        val runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = CLEAN_REPORT) }
        val s = tool(runner = runner).scan("escape")
        assertFalse(s.ok)
        assertEquals(OsvScannerTool.REASON_OUTSIDE_WORKSPACE, s.fallbackReason)
        assertTrue(runner.calls.isEmpty())
    }

    @Test fun missingTargetDirectoryRejected() {
        val s = tool().scan("does-not-exist")
        assertFalse(s.ok)
        assertEquals(OsvScannerTool.REASON_NOT_FOUND, s.fallbackReason)
    }

    @Test fun commandUsesJsonFormatAndCanonicalTarget() {
        val runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = CLEAN_REPORT) }
        assertTrue(tool(runner = runner).scan("src").ok)
        assertEquals(
            listOf("osv-scanner", "scan", "--format", "json", "-r", File(root, "src").canonicalPath),
            runner.calls.single(),
        )
        assertEquals(OsvScannerTool.MAX_OUTPUT_CHARS + 1, runner.lastMaxStdoutChars)
    }

    @Test fun defaultTargetIsWorkspaceRoot() {
        val runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = CLEAN_REPORT) }
        assertTrue(tool(runner = runner).scan().ok)
        assertEquals(root.canonicalPath, runner.calls.single().last())
    }

    @Test fun parsesVulnerabilitiesAndCountsHighSeverity() {
        val s = tool(runner = FakeRunner { ProcessOutput(exitCode = 1, stdout = VULNERABLE_REPORT) }).scan()
        assertTrue(s.ok)
        assertNull(s.fallbackReason)
        // okhttp GHSA-aaaa appears twice in the report but is counted once. Three distinct vulns in total.
        assertEquals(3, s.vulnerabilityCount)
        // GHSA-aaaa is HIGH by label, CVE-9 is 9.8 by CVSS group score, and GHSA-bbbb is LOW.
        assertEquals(2, s.highSeverityCount)
        assertFalse(s.truncated)
        assertEquals(
            listOf(
                OsvScannerTool.Finding("GHSA-aaaa", "okhttp", "Request smuggling in okhttp"),
                OsvScannerTool.Finding("GHSA-bbbb", "okhttp", "Low-impact header leak"),
                OsvScannerTool.Finding("CVE-9", "jackson", "x".repeat(200).take(197) + "..."),
            ),
            s.findings,
        )
    }

    @Test fun findingsCappedAndTruncatedFlagSet() {
        val s = tool(runner = FakeRunner { ProcessOutput(exitCode = 1, stdout = VULNERABLE_REPORT) }, maxFindings = 2).scan()
        assertTrue(s.ok)
        assertEquals(3, s.vulnerabilityCount)
        assertEquals(2, s.findings.size)
        assertTrue(s.truncated)
    }

    @Test fun cleanReportYieldsZeroVulnerabilities() {
        val s = tool(runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = CLEAN_REPORT) }).scan()
        assertTrue(s.ok)
        assertNull(s.fallbackReason)
        assertEquals(0, s.vulnerabilityCount)
        assertEquals(0, s.highSeverityCount)
        assertTrue(s.findings.isEmpty())
        assertFalse(s.truncated)
    }

    @Test fun emptyJsonObjectIsCleanNotMalformed() {
        val s = tool(runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = "{}") }).scan()
        assertTrue(s.ok)
        assertEquals(0, s.vulnerabilityCount)
    }

    @Test fun malformedJsonFailsOpen() {
        for (bad in listOf("not json at all", "{\"results\": [", "[]", "")) {
            val s = tool(runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = bad) }).scan()
            assertFalse(bad, s.ok)
            assertEquals(bad, OsvScannerTool.REASON_MALFORMED_JSON, s.fallbackReason)
            assertEquals(0, s.vulnerabilityCount)
            assertTrue(s.findings.isEmpty())
        }
    }

    @Test fun cliUnavailableFailsOpen() {
        val runner = FakeRunner { throw IOException("Cannot run program \"osv-scanner\"") }
        val s = tool(runner = runner).scan()
        assertFalse(s.ok)
        assertEquals(OsvScannerTool.REASON_CLI_UNAVAILABLE, s.fallbackReason)
    }

    @Test fun anyRunnerExceptionMapsToUnavailable() {
        val s = tool(runner = FakeRunner { throw IllegalStateException("boom") }).scan()
        assertFalse(s.ok)
        assertEquals(OsvScannerTool.REASON_CLI_UNAVAILABLE, s.fallbackReason)
    }

    @Test fun timeoutFailsOpen() {
        val s = tool(runner = FakeRunner { ProcessOutput(exitCode = -1, stdout = "", timedOut = true) }).scan()
        assertFalse(s.ok)
        assertEquals(OsvScannerTool.REASON_CLI_TIMEOUT, s.fallbackReason)
    }

    @Test fun unexpectedExitCodeFailsOpen() {
        // 128 means osv-scanner found no package sources. Output at any other exit code is not trusted.
        for (code in listOf(2, 128, 127)) {
            val s = tool(runner = FakeRunner { ProcessOutput(exitCode = code, stdout = VULNERABLE_REPORT) }).scan()
            assertFalse(s.ok)
            assertEquals("osv_scanner_exit_$code", s.fallbackReason)
            assertEquals(0, s.vulnerabilityCount)
        }
    }

    @Test fun oversizedReportFailsOpen() {
        val huge = "{\"results\":[],\"pad\":\"" + "a".repeat(OsvScannerTool.MAX_OUTPUT_CHARS) + "\"}"
        val s = tool(runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = huge) }).scan()
        assertFalse(s.ok)
        assertEquals(OsvScannerTool.REASON_OUTPUT_TOO_LARGE, s.fallbackReason)
    }

    @Test fun throwingEnvProviderFailsOpen() {
        val runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = CLEAN_REPORT) }
        val s = OsvScannerTool(workspaceRoot = root, processRunner = runner, envProvider = { throw RuntimeException("env") }).scan()
        assertFalse(s.ok)
        assertEquals(OsvScannerTool.REASON_INTERNAL_ERROR, s.fallbackReason)
        assertTrue(runner.calls.isEmpty())
    }

    companion object {
        private const val CLEAN_REPORT = """{"results":[]}"""

        private val VULNERABLE_REPORT = """
{"results":[
  {"source":{"path":"/ws/src/gradle.lockfile","type":"lockfile"},"packages":[
    {"package":{"name":"okhttp","version":"3.12.0","ecosystem":"Maven"},
     "vulnerabilities":[
       {"id":"GHSA-aaaa","summary":"  Request smuggling\n in okhttp ","database_specific":{"severity":"HIGH"}},
       {"id":"GHSA-bbbb","summary":"Low-impact header leak","database_specific":{"severity":"LOW"}}
     ],
     "groups":[{"ids":["GHSA-aaaa","CVE-1"],"max_severity":"7.5"}]},
    {"package":{"name":"jackson","version":"2.9.0","ecosystem":"Maven"},
     "vulnerabilities":[{"id":"CVE-9","summary":"${"x".repeat(250)}"}],
     "groups":[{"ids":["CVE-9"],"max_severity":"9.8"}]}
  ]},
  {"source":{"path":"/ws/other/gradle.lockfile","type":"lockfile"},"packages":[
    {"package":{"name":"okhttp","version":"3.12.0","ecosystem":"Maven"},
     "vulnerabilities":[{"id":"GHSA-aaaa","summary":"duplicate","database_specific":{"severity":"HIGH"}}]}
  ]}
]}
"""
    }
}
