package com.suarez.coder.vps.tools

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RepomixContextToolTest {
    private lateinit var root: File
    private var calls = 0
    private var lastCmd: List<String> = emptyList()

    @Before fun setUp() {
        root = Files.createTempDirectory("repomix-test").toFile()
        File(root, "src").mkdirs()
    }

    @After fun tearDown() { root.deleteRecursively() }

    private fun tool(
        flag: String? = "true",
        runner: RepomixContextTool.ProcessRunner = RepomixContextTool.ProcessRunner { c, _, _ ->
            calls++; lastCmd = c; RepomixContextTool.ProcessResult(0, "packed")
        },
    ) = RepomixContextTool(root, { if (it == "TESSERA_REPOMIX_TOOL") flag else null }, runner)

    @Test fun flagOff_returnsFlagDisabledWithoutRunning() {
        for (f in listOf(null, "false", "")) {
            val r = tool(flag = f).run()
            assertFalse(r.ok)
            assertEquals("flag_disabled", r.fallbackReason)
        }
        assertEquals(0, calls)
    }

    @Test fun pathTraversalAndAbsoluteRejected() {
        for (p in listOf("..", "../x", "src/../../x", File(root, "..").absolutePath, "/etc")) {
            val r = tool().run(p)
            assertFalse(p, r.ok)
            assertEquals(p, "path_outside_workspace", r.fallbackReason)
        }
        assertEquals(0, calls)
    }

    @Test fun insideSubpathAccepted() {
        assertTrue(tool().run("src").ok)
        assertEquals(File(root, "src").canonicalPath, lastCmd.last())
    }

    @Test fun commandIncludesCompressAndPatterns() {
        tool().run("src", compress = true, includePatterns = listOf("**/*.kt", " *.md ", ""), style = "xml")
        assertEquals(
            listOf("repomix", "--stdout", "--style", "xml", "--compress", "--include", "**/*.kt,*.md",
                File(root, "src").canonicalPath),
            lastCmd,
        )
    }

    @Test fun commandOmitsCompressWhenDisabled() {
        tool().run(compress = false)
        assertFalse(lastCmd.contains("--compress"))
        assertFalse(lastCmd.contains("--include"))
    }

    @Test fun invalidStyleRejected() {
        val r = tool().run(style = "bogus; rm")
        assertFalse(r.ok)
        assertEquals("invalid_style", r.fallbackReason)
    }

    @Test fun outputTruncatedAtMax() {
        val t = tool(runner = { _, _, _ -> RepomixContextTool.ProcessResult(0, "a".repeat(100)) })
        val r = t.run(maxOutputChars = 10)
        assertTrue(r.ok)
        assertTrue(r.truncated)
        assertEquals(10, r.output.length)
        val small = t.run(maxOutputChars = 100)
        assertFalse(small.truncated)
        assertEquals(100, small.output.length)
    }

    @Test fun missingCliFailsOpen() {
        val r = tool(runner = { _, _, _ -> throw RepomixContextTool.CliMissingException("nope") }).run()
        assertFalse(r.ok)
        assertEquals("cli_unavailable", r.fallbackReason)
    }

    @Test fun nonZeroExitFailsOpen() {
        val r = tool(runner = { _, _, _ -> RepomixContextTool.ProcessResult(3, "x", "err") }).run()
        assertFalse(r.ok)
        assertEquals("exit_3", r.fallbackReason)
        assertEquals("", r.output)
    }

    @Test fun unexpectedExceptionFailsOpen() {
        val r = tool(runner = { _, _, _ -> throw IllegalStateException("boom") }).run()
        assertFalse(r.ok)
        assertEquals("error_IllegalStateException", r.fallbackReason)
    }

    @Test fun throwingEnvProviderIsTreatedAsDisabled() {
        val r = RepomixContextTool(root, { throw RuntimeException("env") }).run()
        assertFalse(r.ok)
        assertEquals("flag_disabled", r.fallbackReason)
        assertNull(null)
    }
}
