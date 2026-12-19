package com.suarez.coder.vps.tools

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GitleaksSecretScanToolTest {
    private lateinit var root: File
    private lateinit var outside: File

    @Before fun setUp() {
        root = Files.createTempDirectory("gl-ws").toFile()
        File(root, "src").mkdirs()
        outside = Files.createTempDirectory("gl-outside").toFile()
    }

    @After fun tearDown() {
        root.deleteRecursively()
        outside.deleteRecursively()
    }

    private class FakeRunner(private val respond: (List<String>) -> ProcessOutput) : ProcessRunner {
        val calls = mutableListOf<List<String>>()

        override fun run(command: List<String>, timeoutMillis: Long, maxStdoutChars: Int): ProcessOutput {
            calls += command
            return respond(command)
        }
    }

    private fun tool(
        flag: String? = "true",
        runner: FakeRunner = FakeRunner { ProcessOutput(0, "[]") },
        maxFindings: Int = 50,
    ) = GitleaksSecretScanTool(
        workspaceRoot = root,
        processRunner = runner,
        envProvider = { if (it == GitleaksSecretScanTool.FLAG) flag else null },
        maxFindings = maxFindings,
    )

    @Test fun flagOff_returnsDisabledWithoutRunningCli() {
        val runner = FakeRunner { ProcessOutput(1, leakReport()) }
        for (f in listOf(null, "false", "", "0", "off")) {
            val s = tool(flag = f, runner = runner).scan()
            assertFalse(f.toString(), s.ok)
            assertEquals(GitleaksSecretScanTool.REASON_DISABLED, s.fallbackReason)
            assertEquals(0, s.findingCount)
        }
        assertTrue(runner.calls.isEmpty())
    }

    @Test fun pathTraversalRejected() {
        val runner = FakeRunner { ProcessOutput(0, "[]") }
        for (p in listOf("..", "../x", "src/../../x", "src\\..\\..\\x")) {
            val s = tool(runner = runner).scan(p)
            assertFalse(p, s.ok)
            assertEquals(p, GitleaksSecretScanTool.REASON_PATH_TRAVERSAL, s.fallbackReason)
        }
        assertTrue(runner.calls.isEmpty())
    }

    @Test fun absolutePathOutsideWorkspaceRejected() {
        val runner = FakeRunner { ProcessOutput(0, "[]") }
        for (p in listOf(outside.absolutePath, "/etc")) {
            val s = tool(runner = runner).scan(p)
            assertFalse(p, s.ok)
            assertEquals(p, GitleaksSecretScanTool.REASON_OUTSIDE_WORKSPACE, s.fallbackReason)
        }
        assertTrue(runner.calls.isEmpty())
    }

    @Test fun cleanScan_exitZero() {
        val runner = FakeRunner { ProcessOutput(0, "[]") }
        val s = tool(runner = runner).scan("src")
        assertTrue(s.ok)
        assertEquals(0, s.findingCount)
        assertTrue(s.findings.isEmpty())
        assertFalse(s.truncated)
        val cmd = runner.calls.single()
        assertEquals(listOf("gitleaks", "detect", "--no-git", "--source"), cmd.take(4))
        assertEquals(File(root, "src").canonicalPath, cmd[4])
        assertTrue(cmd.containsAll(listOf("--report-format", "json", "--report-path", "-")))
    }

    @Test fun leakDetected_isRedacted() {
        val s = tool(runner = FakeRunner { ProcessOutput(1, leakReport()) }).scan()
        assertTrue(s.ok)
        assertEquals(2, s.findingCount)
        assertEquals(GitleaksSecretScanTool.RedactedFinding("aws-access-token", "src/Config.kt", 12), s.findings[0])
        assertEquals("generic-api-key", s.findings[1].ruleId)
        assertEquals("config/app.env", s.findings[1].file)
        val rendered = s.toString()
        assertFalse(rendered.contains(SECRET))
        assertFalse(rendered.contains("SECRET_MATCH"))
    }

    @Test fun findingsCappedAndTruncated() {
        val s = tool(runner = FakeRunner { ProcessOutput(1, leakReport()) }, maxFindings = 1).scan()
        assertEquals(2, s.findingCount)
        assertEquals(1, s.findings.size)
        assertTrue(s.truncated)
    }

    @Test fun cliUnavailable_failsOpen() {
        val s = tool(runner = FakeRunner { throw IOException("No such file") }).scan()
        assertFalse(s.ok)
        assertEquals(GitleaksSecretScanTool.REASON_CLI_UNAVAILABLE, s.fallbackReason)
    }

    @Test fun otherFailuresFailOpen() {
        val exit = tool(runner = FakeRunner { ProcessOutput(2, "") }).scan()
        assertEquals("gitleaks_exit_2", exit.fallbackReason)
        val timeout = tool(runner = FakeRunner { ProcessOutput(-1, "", timedOut = true) }).scan()
        assertEquals(GitleaksSecretScanTool.REASON_CLI_TIMEOUT, timeout.fallbackReason)
        val bad = tool(runner = FakeRunner { ProcessOutput(1, "not json") }).scan()
        assertEquals(GitleaksSecretScanTool.REASON_MALFORMED_JSON, bad.fallbackReason)
        val boom = tool(runner = FakeRunner { throw IllegalStateException("x") }).scan()
        assertFalse(boom.ok)
    }

    private fun leakReport(): String {
        val abs = File(root, "src/Config.kt").canonicalPath
        return """
            [
              {"RuleID":"aws-access-token","File":"$abs","StartLine":12,"Secret":"$SECRET","Match":"SECRET_MATCH=$SECRET"},
              {"RuleID":"generic-api-key","File":"config/app.env","StartLine":3,"Secret":"$SECRET","Match":"SECRET_MATCH=$SECRET"}
            ]
        """.trimIndent()
    }

    private companion object {
        const val SECRET = "fixture-value-not-a-real-secret-0000"
    }
}
