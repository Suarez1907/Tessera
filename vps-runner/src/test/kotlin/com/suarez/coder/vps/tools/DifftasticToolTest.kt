package com.suarez.coder.vps.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class DifftasticToolTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var workspace: File
    private val calls = mutableListOf<List<String>>()
    private val stdoutLimits = mutableListOf<Int>()
    private var checkOutput = ProcessOutput(exitCode = 0, stdout = "")
    private var diffOutput = ProcessOutput(exitCode = 0, stdout = "")
    private var cliUnavailable = false

    private val fakeRunner =
        ProcessRunner { command, _, maxStdoutChars ->
            calls += command
            stdoutLimits += maxStdoutChars
            if (cliUnavailable) throw IOException("Cannot run program \"difft\"")
            if ("--check-only" in command) checkOutput else diffOutput
        }

    @Before
    fun setUp() {
        workspace = tmp.newFolder("workspace")
    }

    private fun tool(
        env: Map<String, String> = mapOf(DifftasticTool.FLAG to "1"),
        runner: ProcessRunner = fakeRunner,
        executable: String = DifftasticTool.DEFAULT_EXECUTABLE,
    ) = DifftasticTool(
        workspaceRoot = workspace,
        processRunner = runner,
        envProvider = { env[it] },
        executable = executable,
    )

    private fun writeWorkspaceFile(name: String, content: String): File =
        File(workspace, name).apply {
            parentFile.mkdirs()
            writeText(content, Charsets.UTF_8)
        }

    @Test
    fun `flag off by default and the CLI is never run`() {
        writeWorkspaceFile("before.kt", "fun a() = 1")
        writeWorkspaceFile("after.kt", "fun a()   =   1")

        for (env in listOf(emptyMap(), mapOf(DifftasticTool.FLAG to "0"), mapOf(DifftasticTool.FLAG to "maybe"))) {
            val check = tool(env = env).hasAstChanges("before.kt", "after.kt")
            val diff = tool(env = env).structuralDiff("before.kt", "after.kt")

            assertFalse(check.ok)
            assertTrue("a disabled tool must not report the files as identical", check.hasAstChanges)
            assertEquals(DifftasticTool.REASON_DISABLED, check.fallbackReason)
            assertFalse(diff.ok)
            assertEquals("", diff.diff)
            assertFalse(diff.astIdentical)
            assertEquals(DifftasticTool.REASON_DISABLED, diff.fallbackReason)
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `truthy flag values enable the tool`() {
        writeWorkspaceFile("before.kt", "a")
        writeWorkspaceFile("after.kt", "b")

        for (value in listOf("1", "true", " YES ", "On")) {
            val check = tool(env = mapOf(DifftasticTool.FLAG to value)).hasAstChanges("before.kt", "after.kt")

            assertTrue("flag value '$value' should enable the tool", check.ok)
        }
    }

    @Test
    fun `path traversal is rejected on both arguments before the CLI runs`() {
        // Sits outside the workspace folder, so any read through "../" would escape it.
        tmp.newFile("secret.kt").writeText("secret")
        writeWorkspaceFile("ok.kt", "ok")
        val traversalPaths = listOf("../secret.kt", "docs/../../secret.kt", "..\\secret.kt")

        for (path in traversalPaths) {
            val beforeRejected = tool().hasAstChanges(path, "ok.kt")
            val afterRejected = tool().structuralDiff("ok.kt", path)

            assertFalse(beforeRejected.ok)
            assertEquals(DifftasticTool.REASON_PATH_TRAVERSAL, beforeRejected.fallbackReason)
            assertFalse(afterRejected.ok)
            assertEquals("", afterRejected.diff)
            assertEquals(DifftasticTool.REASON_PATH_TRAVERSAL, afterRejected.fallbackReason)
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `absolute path outside the workspace is rejected`() {
        writeWorkspaceFile("ok.kt", "ok")
        val secret = tmp.newFile("secret.kt")

        val result = tool().structuralDiff("ok.kt", secret.absolutePath)

        assertFalse(result.ok)
        assertEquals(DifftasticTool.REASON_OUTSIDE_WORKSPACE, result.fallbackReason)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `symlink that escapes the workspace is rejected`() {
        val secret = tmp.newFile("secret.kt")
        secret.writeText("secret")
        writeWorkspaceFile("ok.kt", "ok")
        val link = File(workspace, "link.kt").toPath()
        try {
            Files.createSymbolicLink(link, secret.toPath())
        } catch (e: UnsupportedOperationException) {
            assumeNoException(e)
        }

        val result = tool().hasAstChanges("ok.kt", "link.kt")

        assertFalse(result.ok)
        assertEquals(DifftasticTool.REASON_OUTSIDE_WORKSPACE, result.fallbackReason)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `missing file is reported without running the CLI`() {
        writeWorkspaceFile("before.kt", "a")

        val result = tool().structuralDiff("before.kt", "missing.kt")

        assertFalse(result.ok)
        assertEquals(DifftasticTool.REASON_NOT_FOUND, result.fallbackReason)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `check runs difft --check-only --exit-code on canonical paths`() {
        val before = writeWorkspaceFile("before.kt", "a")
        val after = writeWorkspaceFile("after.kt", "b")
        checkOutput = ProcessOutput(exitCode = 1, stdout = "")

        val result = tool().hasAstChanges("before.kt", "after.kt")

        assertTrue(result.ok)
        assertTrue(result.hasAstChanges)
        assertNull(result.fallbackReason)
        assertEquals(
            listOf(listOf("difft", "--check-only", "--exit-code", before.canonicalPath, after.canonicalPath)),
            calls,
        )
    }

    @Test
    fun `AST-identical files skip the full diff`() {
        writeWorkspaceFile("before.kt", "fun a() = 1")
        writeWorkspaceFile("after.kt", "fun a()   =   1")
        checkOutput = ProcessOutput(exitCode = 0, stdout = "")
        diffOutput = ProcessOutput(exitCode = 0, stdout = "should never be read")

        val result = tool().structuralDiff("before.kt", "after.kt")

        assertTrue(result.ok)
        assertTrue(result.astIdentical)
        assertEquals("", result.diff)
        assertFalse(result.truncated)
        assertNull(result.fallbackReason)
        assertEquals(1, calls.size)
        assertTrue("--check-only" in calls.single())
    }

    @Test
    fun `hasAstChanges reports identical syntax trees as no change`() {
        writeWorkspaceFile("before.kt", "a")
        writeWorkspaceFile("after.kt", "a")
        checkOutput = ProcessOutput(exitCode = 0, stdout = "")

        val result = tool().hasAstChanges("before.kt", "after.kt")

        assertTrue(result.ok)
        assertFalse(result.hasAstChanges)
        assertNull(result.fallbackReason)
    }

    @Test
    fun `changed files return the inline diff with color off`() {
        writeWorkspaceFile("before.kt", "fun a() = 1")
        writeWorkspaceFile("after.kt", "fun a() = 2")
        checkOutput = ProcessOutput(exitCode = 1, stdout = "")
        diffOutput = ProcessOutput(exitCode = 0, stdout = "fun a() = 1 -> 2\n")

        val result = tool().structuralDiff("before.kt", "after.kt")

        assertTrue(result.ok)
        assertFalse(result.astIdentical)
        assertFalse(result.truncated)
        assertEquals("fun a() = 1 -> 2\n", result.diff)
        assertEquals(2, calls.size)
        val diffCall = calls[1]
        assertEquals(listOf("--display", "inline", "--color", "never"), diffCall.subList(1, 5))
    }

    @Test
    fun `structural diff is truncated at maxOutputChars`() {
        writeWorkspaceFile("before.kt", "a")
        writeWorkspaceFile("after.kt", "b")
        checkOutput = ProcessOutput(exitCode = 1, stdout = "")
        diffOutput = ProcessOutput(exitCode = 0, stdout = "x".repeat(50_000))

        val result = tool().structuralDiff("before.kt", "after.kt", maxOutputChars = 40_000)

        assertTrue(result.ok)
        assertTrue(result.truncated)
        assertEquals(40_000, result.diff.length)
        assertEquals("x".repeat(40_000), result.diff)
        // The runner reads one char past the limit so the truncation flag is exact.
        assertEquals(40_001, stdoutLimits.last())
    }

    @Test
    fun `default maxOutputChars is 40000`() {
        writeWorkspaceFile("before.kt", "a")
        writeWorkspaceFile("after.kt", "b")
        checkOutput = ProcessOutput(exitCode = 1, stdout = "")
        diffOutput = ProcessOutput(exitCode = 0, stdout = "y".repeat(45_000))

        val result = tool().structuralDiff("before.kt", "after.kt")

        assertTrue(result.truncated)
        assertEquals(DifftasticTool.DEFAULT_MAX_OUTPUT_CHARS, result.diff.length)
    }

    @Test
    fun `truncation never splits a surrogate pair`() {
        writeWorkspaceFile("before.kt", "a")
        writeWorkspaceFile("after.kt", "b")
        checkOutput = ProcessOutput(exitCode = 1, stdout = "")
        // "ab" then one emoji. The emoji is two chars, so a cut at 3 would split it.
        diffOutput = ProcessOutput(exitCode = 0, stdout = "ab\uD83D\uDE00")

        val result = tool().structuralDiff("before.kt", "after.kt", maxOutputChars = 3)

        assertTrue(result.ok)
        assertTrue(result.truncated)
        assertEquals("ab", result.diff)
    }

    @Test
    fun `unavailable CLI fails open on hasAstChanges without throwing`() {
        writeWorkspaceFile("before.kt", "a")
        writeWorkspaceFile("after.kt", "b")
        cliUnavailable = true

        val result = tool().hasAstChanges("before.kt", "after.kt")

        assertFalse(result.ok)
        assertTrue("unknown result must not allow skipping the review", result.hasAstChanges)
        assertEquals(DifftasticTool.REASON_CLI_UNAVAILABLE, result.fallbackReason)
    }

    @Test
    fun `unavailable CLI fails open on structuralDiff and does not run the diff`() {
        writeWorkspaceFile("before.kt", "a")
        writeWorkspaceFile("after.kt", "b")
        cliUnavailable = true

        val result = tool().structuralDiff("before.kt", "after.kt")

        assertFalse(result.ok)
        assertEquals("", result.diff)
        assertFalse(result.truncated)
        assertFalse(result.astIdentical)
        assertEquals(DifftasticTool.REASON_CLI_UNAVAILABLE, result.fallbackReason)
        // Only the check ran. The failed check stops the call before the diff.
        assertEquals(1, calls.size)
    }

    @Test
    fun `real process runner reports a missing executable as unavailable`() {
        writeWorkspaceFile("before.kt", "a")
        writeWorkspaceFile("after.kt", "b")

        val result =
            tool(runner = SystemProcessRunner, executable = "difft-not-installed-xyz")
                .structuralDiff("before.kt", "after.kt")

        assertFalse(result.ok)
        assertEquals("", result.diff)
        assertEquals(DifftasticTool.REASON_CLI_UNAVAILABLE, result.fallbackReason)
    }

    @Test
    fun `runner exception never escapes the public methods`() {
        writeWorkspaceFile("before.kt", "a")
        writeWorkspaceFile("after.kt", "b")
        val crashing = ProcessRunner { _, _, _ -> throw IllegalStateException("boom") }

        val check = tool(runner = crashing).hasAstChanges("before.kt", "after.kt")
        val diff = tool(runner = crashing).structuralDiff("before.kt", "after.kt")

        assertFalse(check.ok)
        assertEquals(DifftasticTool.REASON_CLI_UNAVAILABLE, check.fallbackReason)
        assertFalse(diff.ok)
        assertEquals(DifftasticTool.REASON_CLI_UNAVAILABLE, diff.fallbackReason)
    }

    @Test
    fun `CLI exit code 2 fails open with its exit reason`() {
        writeWorkspaceFile("before.kt", "a")
        writeWorkspaceFile("after.kt", "b")
        checkOutput = ProcessOutput(exitCode = 2, stdout = "")

        val result = tool().hasAstChanges("before.kt", "after.kt")

        assertFalse(result.ok)
        assertTrue(result.hasAstChanges)
        assertEquals("${DifftasticTool.REASON_CLI_EXIT_PREFIX}2", result.fallbackReason)
    }

    @Test
    fun `diff run with a non-zero exit fails without returning partial output`() {
        writeWorkspaceFile("before.kt", "a")
        writeWorkspaceFile("after.kt", "b")
        checkOutput = ProcessOutput(exitCode = 1, stdout = "")
        diffOutput = ProcessOutput(exitCode = 2, stdout = "partial")

        val result = tool().structuralDiff("before.kt", "after.kt")

        assertFalse(result.ok)
        assertEquals("", result.diff)
        assertEquals("${DifftasticTool.REASON_CLI_EXIT_PREFIX}2", result.fallbackReason)
    }

    @Test
    fun `CLI timeout fails open`() {
        writeWorkspaceFile("before.kt", "a")
        writeWorkspaceFile("after.kt", "b")
        checkOutput = ProcessOutput(exitCode = -1, stdout = "", timedOut = true)

        val result = tool().hasAstChanges("before.kt", "after.kt")

        assertFalse(result.ok)
        assertTrue(result.hasAstChanges)
        assertEquals(DifftasticTool.REASON_CLI_TIMEOUT, result.fallbackReason)
    }
}
