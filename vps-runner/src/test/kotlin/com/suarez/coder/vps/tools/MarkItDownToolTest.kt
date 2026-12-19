package com.suarez.coder.vps.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class MarkItDownToolTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var workspace: File
    private val calls = mutableListOf<List<String>>()
    private var cliOutput = ProcessOutput(exitCode = 0, stdout = "# Converted")
    private var cliUnavailable = false

    private val fakeRunner =
        ProcessRunner { command, _, _ ->
            calls += command
            if (cliUnavailable) throw IOException("Cannot run program \"markitdown\"")
            cliOutput
        }

    @Before
    fun setUp() {
        workspace = tmp.newFolder("workspace")
    }

    private fun tool(
        env: Map<String, String> = mapOf(MarkItDownTool.FLAG to "1"),
        runner: ProcessRunner = fakeRunner,
        maxOutputChars: Int = MarkItDownTool.DEFAULT_MAX_OUTPUT_CHARS,
        executable: String = MarkItDownTool.DEFAULT_EXECUTABLE,
    ) = MarkItDownTool(
        workspaceRoot = workspace,
        processRunner = runner,
        envProvider = { env[it] },
        maxOutputChars = maxOutputChars,
        executable = executable,
    )

    private fun writeWorkspaceFile(name: String, content: String): File =
        File(workspace, name).apply {
            parentFile.mkdirs()
            writeText(content, Charsets.UTF_8)
        }

    @Test
    fun `flag off by default and the CLI is never run`() {
        writeWorkspaceFile("report.pdf", "%PDF")

        for (env in listOf(emptyMap(), mapOf(MarkItDownTool.FLAG to "0"), mapOf(MarkItDownTool.FLAG to "maybe"))) {
            val result = tool(env = env).convert("report.pdf")

            assertFalse(result.ok)
            assertEquals("", result.markdown)
            assertFalse(result.truncated)
            assertFalse(result.usedFallback)
            assertEquals(MarkItDownTool.REASON_DISABLED, result.fallbackReason)
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `truthy flag values enable conversion`() {
        writeWorkspaceFile("report.pdf", "%PDF")

        for (value in listOf("1", "true", " YES ", "On")) {
            val result = tool(env = mapOf(MarkItDownTool.FLAG to value)).convert("report.pdf")

            assertTrue("flag value '$value' should enable the tool", result.ok)
        }
    }

    @Test
    fun `path traversal is rejected before the CLI runs`() {
        // Sits outside the workspace folder, so any read through "../" would escape it.
        tmp.newFile("secret.md").writeText("top secret")

        val relative = tool().convert("../secret.md")
        val nested = tool().convert("docs/../../secret.md")
        val backslash = tool().convert("..\\secret.md")

        for (result in listOf(relative, nested, backslash)) {
            assertFalse(result.ok)
            assertEquals("", result.markdown)
            assertEquals(MarkItDownTool.REASON_PATH_TRAVERSAL, result.fallbackReason)
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `absolute path outside the workspace is rejected`() {
        val secret = tmp.newFile("secret.pdf")

        val result = tool().convert(secret.absolutePath)

        assertFalse(result.ok)
        assertEquals(MarkItDownTool.REASON_OUTSIDE_WORKSPACE, result.fallbackReason)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `symlink that escapes the workspace is rejected`() {
        val secret = tmp.newFile("secret.md")
        secret.writeText("top secret")
        val link = File(workspace, "link.md").toPath()
        try {
            Files.createSymbolicLink(link, secret.toPath())
        } catch (e: UnsupportedOperationException) {
            assumeNoException(e)
        }

        val result = tool().convert("link.md")

        assertFalse(result.ok)
        assertEquals("", result.markdown)
        assertEquals(MarkItDownTool.REASON_OUTSIDE_WORKSPACE, result.fallbackReason)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `missing file is reported without running the CLI`() {
        val result = tool().convert("missing.pdf")

        assertFalse(result.ok)
        assertEquals(MarkItDownTool.REASON_NOT_FOUND, result.fallbackReason)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `successful CLI conversion returns its markdown`() {
        val pdf = writeWorkspaceFile("report.pdf", "%PDF")
        cliOutput = ProcessOutput(exitCode = 0, stdout = "# Title\n\nBody text")

        val result = tool().convert("report.pdf")

        assertTrue(result.ok)
        assertEquals("# Title\n\nBody text", result.markdown)
        assertFalse(result.truncated)
        assertFalse(result.usedFallback)
        assertNull(result.fallbackReason)
        assertEquals(listOf(listOf("markitdown", pdf.canonicalPath)), calls)
    }

    @Test
    fun `CLI output is truncated at maxOutputChars`() {
        writeWorkspaceFile("big.docx", "docx")
        cliOutput = ProcessOutput(exitCode = 0, stdout = "a".repeat(50_000))

        val result = tool(maxOutputChars = 40_000).convert("big.docx")

        assertTrue(result.ok)
        assertTrue(result.truncated)
        assertEquals(40_000, result.markdown.length)
        assertEquals("a".repeat(40_000), result.markdown)
    }

    @Test
    fun `truncation never splits a surrogate pair`() {
        writeWorkspaceFile("emoji.xlsx", "xlsx")
        // "ab" then one emoji. The emoji is two chars, so a cut at 3 would split it.
        cliOutput = ProcessOutput(exitCode = 0, stdout = "ab\uD83D\uDE00")

        val result = tool(maxOutputChars = 3).convert("emoji.xlsx")

        assertTrue(result.ok)
        assertTrue(result.truncated)
        assertEquals("ab", result.markdown)
    }

    @Test
    fun `CLI non-zero exit fails without falling back`() {
        writeWorkspaceFile("notes.txt", "plain text")
        cliOutput = ProcessOutput(exitCode = 2, stdout = "")

        val result = tool().convert("notes.txt")

        assertFalse(result.ok)
        assertFalse(result.usedFallback)
        assertEquals("${MarkItDownTool.REASON_CLI_EXIT_PREFIX}2", result.fallbackReason)
    }

    @Test
    fun `CLI timeout fails`() {
        writeWorkspaceFile("slow.pdf", "%PDF")
        cliOutput = ProcessOutput(exitCode = -1, stdout = "", timedOut = true)

        val result = tool().convert("slow.pdf")

        assertFalse(result.ok)
        assertEquals(MarkItDownTool.REASON_CLI_TIMEOUT, result.fallbackReason)
    }

    @Test
    fun `unavailable CLI falls back to UTF-8 text for plain-text formats`() {
        val content = "# Notes\nçok ✓ çalışıyor"
        writeWorkspaceFile("notes.md", content)
        cliUnavailable = true

        val result = tool().convert("notes.md")

        assertTrue(result.ok)
        assertTrue(result.usedFallback)
        assertEquals(MarkItDownTool.REASON_CLI_UNAVAILABLE, result.fallbackReason)
        assertEquals(content, result.markdown)
        assertFalse(result.truncated)
    }

    @Test
    fun `fallback text is truncated at maxOutputChars`() {
        writeWorkspaceFile("long.txt", "x".repeat(50_000))
        cliUnavailable = true

        val result = tool(maxOutputChars = 40_000).convert("long.txt")

        assertTrue(result.ok)
        assertTrue(result.usedFallback)
        assertTrue(result.truncated)
        assertEquals(40_000, result.markdown.length)
    }

    @Test
    fun `plain-text extension match ignores case`() {
        writeWorkspaceFile("DATA.JSON", "{\"a\":1}")
        cliUnavailable = true

        val result = tool().convert("DATA.JSON")

        assertTrue(result.ok)
        assertTrue(result.usedFallback)
        assertEquals("{\"a\":1}", result.markdown)
    }

    @Test
    fun `unavailable CLI fails for binary formats`() {
        writeWorkspaceFile("deck.pptx", "PK")
        cliUnavailable = true

        val result = tool().convert("deck.pptx")

        assertFalse(result.ok)
        assertFalse(result.usedFallback)
        assertEquals("", result.markdown)
        assertEquals(MarkItDownTool.REASON_CLI_UNAVAILABLE, result.fallbackReason)
    }

    @Test
    fun `runner exception never escapes convert`() {
        writeWorkspaceFile("report.pdf", "%PDF")
        val crashing = ProcessRunner { _, _, _ -> throw IllegalStateException("boom") }

        val result = tool(runner = crashing).convert("report.pdf")

        assertFalse(result.ok)
        assertEquals(MarkItDownTool.REASON_CLI_UNAVAILABLE, result.fallbackReason)
    }

    @Test
    fun `real process runner reports a missing executable and falls back`() {
        writeWorkspaceFile("notes.md", "fallback body")

        val result =
            tool(runner = SystemProcessRunner, executable = "markitdown-not-installed-xyz")
                .convert("notes.md")

        assertTrue(result.ok)
        assertTrue(result.usedFallback)
        assertEquals("fallback body", result.markdown)
    }

    @Test
    fun `real process runner captures stdout from the executable`() {
        assumeTrue(File("/bin/sh").exists())
        writeWorkspaceFile("report.pdf", "%PDF")
        val script = File(tmp.root, "fake-markitdown.sh")
        script.writeText("#!/bin/sh\nprintf '# Converted %s' \"\$1\"\n")
        assumeTrue(script.setExecutable(true))

        val result = tool(runner = SystemProcessRunner, executable = script.absolutePath).convert("report.pdf")

        assertTrue(result.ok)
        assertFalse(result.usedFallback)
        assertTrue(result.markdown.startsWith("# Converted "))
        assertTrue(result.markdown.endsWith("report.pdf"))
    }
}
