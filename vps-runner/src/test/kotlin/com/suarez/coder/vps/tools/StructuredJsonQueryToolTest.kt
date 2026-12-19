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

class StructuredJsonQueryToolTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var workspace: File
    private val calls = mutableListOf<List<String>>()
    private var cliOutput = StructuredJsonQueryTool.ProcessResult(exitCode = 0, stdout = "\"value\"\n")
    private var cliUnavailable = false

    private val fakeRunner =
        StructuredJsonQueryTool.ProcessRunner { command, _, _ ->
            calls += command
            if (cliUnavailable) throw IOException("Cannot run program \"jq\"")
            cliOutput
        }

    @Before
    fun setUp() {
        workspace = tmp.newFolder("workspace")
    }

    private fun tool(
        env: Map<String, String> = mapOf(StructuredJsonQueryTool.FLAG to "1"),
        runner: StructuredJsonQueryTool.ProcessRunner = fakeRunner,
        maxOutputChars: Int = StructuredJsonQueryTool.DEFAULT_MAX_OUTPUT_CHARS,
    ) = StructuredJsonQueryTool(
        workspaceRoot = workspace,
        processRunner = runner,
        envProvider = { env[it] },
        maxOutputChars = maxOutputChars,
    )

    private fun writeWorkspaceFile(name: String, content: String = "{\"a\": 1}"): File =
        File(workspace, name).apply {
            parentFile.mkdirs()
            writeText(content, Charsets.UTF_8)
        }

    @Test
    fun `flag off by default and the CLI is never run`() {
        writeWorkspaceFile("data.json")

        for (env in listOf(emptyMap(), mapOf(StructuredJsonQueryTool.FLAG to "0"), mapOf(StructuredJsonQueryTool.FLAG to "maybe"))) {
            val result = tool(env = env).query("data.json", ".a")

            assertFalse(result.ok)
            assertEquals("", result.output)
            assertFalse(result.truncated)
            assertNull(result.engine)
            assertEquals(StructuredJsonQueryTool.REASON_DISABLED, result.failureReason)
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `truthy flag values enable the query`() {
        writeWorkspaceFile("data.json")

        for (value in listOf("1", "true", " YES ", "On")) {
            val result = tool(env = mapOf(StructuredJsonQueryTool.FLAG to value)).query("data.json", ".a")

            assertTrue("flag value '$value' should enable the tool", result.ok)
        }
    }

    @Test
    fun `path traversal and outside-workspace paths are rejected before the CLI runs`() {
        File(tmp.root, "secret.json").writeText("{\"token\": \"x\"}")

        val traversal = listOf("../secret.json", "sub/../../secret.json", "..\\secret.json")
        for (path in traversal) {
            val result = tool().query(path, ".token")
            assertFalse("'$path' should be rejected", result.ok)
            assertEquals(StructuredJsonQueryTool.REASON_PATH_TRAVERSAL, result.failureReason)
        }

        val absoluteOutside = File(tmp.root, "secret.json").absolutePath
        val result = tool().query(absoluteOutside, ".token")
        assertFalse(result.ok)
        assertEquals(StructuredJsonQueryTool.REASON_OUTSIDE_WORKSPACE, result.failureReason)

        assertTrue(calls.isEmpty())
    }

    @Test
    fun `symlink that points outside the workspace is rejected`() {
        val outside = File(tmp.root, "outside.json").apply { writeText("{\"token\": \"x\"}") }
        val link = File(workspace, "link.json")
        try {
            Files.createSymbolicLink(link.toPath(), outside.toPath())
        } catch (e: UnsupportedOperationException) {
            assumeNoException(e)
        } catch (e: IOException) {
            assumeNoException(e)
        }

        val result = tool().query("link.json", ".token")

        assertFalse(result.ok)
        assertEquals(StructuredJsonQueryTool.REASON_OUTSIDE_WORKSPACE, result.failureReason)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `missing files and unsupported extensions are rejected before the CLI runs`() {
        writeWorkspaceFile("notes.txt", "{\"a\": 1}")

        assertEquals(StructuredJsonQueryTool.REASON_NOT_FOUND, tool().query("missing.json", ".a").failureReason)
        assertEquals(
            StructuredJsonQueryTool.REASON_UNSUPPORTED_FORMAT,
            tool().query("notes.txt", ".a").failureReason,
        )
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `empty, oversized, and option-like expressions are rejected before the CLI runs`() {
        writeWorkspaceFile("data.json")

        assertEquals(StructuredJsonQueryTool.REASON_EMPTY_EXPRESSION, tool().query("data.json", "").failureReason)
        assertEquals(StructuredJsonQueryTool.REASON_EMPTY_EXPRESSION, tool().query("data.json", "   ").failureReason)

        val tooLong = "." + "a".repeat(StructuredJsonQueryTool.MAX_EXPRESSION_CHARS)
        assertEquals(
            StructuredJsonQueryTool.REASON_EXPRESSION_TOO_LONG,
            tool().query("data.json", tooLong).failureReason,
        )

        assertEquals(
            StructuredJsonQueryTool.REASON_INVALID_EXPRESSION,
            tool().query("data.yaml", "-i").failureReason,
        )
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `expression at the 512 char limit is accepted`() {
        writeWorkspaceFile("data.json")
        val atLimit = "." + "a".repeat(StructuredJsonQueryTool.MAX_EXPRESSION_CHARS - 1)

        val result = tool().query("data.json", atLimit)

        assertTrue(result.ok)
        assertEquals(atLimit, calls.single()[3])
    }

    @Test
    fun `json files dispatch to jq with the end-of-options marker`() {
        val file = writeWorkspaceFile("data.json")

        val result = tool().query("data.json", ".a")

        assertTrue(result.ok)
        assertEquals(StructuredJsonQueryTool.QueryEngine.JQ, result.engine)
        assertEquals(
            listOf("jq", "-r", "--", ".a", file.canonicalPath),
            calls.single(),
        )
    }

    @Test
    fun `yaml and yml files dispatch to yq without the end-of-options marker`() {
        val yaml = writeWorkspaceFile("config.yaml", "a: 1")
        val yml = writeWorkspaceFile("config.yml", "a: 1")

        val fromYaml = tool().query("config.yaml", ".a")
        val fromYml = tool().query("config.yml", ".a")

        assertTrue(fromYaml.ok)
        assertEquals(StructuredJsonQueryTool.QueryEngine.YQ, fromYaml.engine)
        assertEquals(listOf("yq", "-r", ".a", yaml.canonicalPath), calls[0])

        assertTrue(fromYml.ok)
        assertEquals(StructuredJsonQueryTool.QueryEngine.YQ, fromYml.engine)
        assertEquals(listOf("yq", "-r", ".a", yml.canonicalPath), calls[1])
    }

    @Test
    fun `expression is passed as a single argument and never shell-interpolated`() {
        writeWorkspaceFile("data.json")
        val hostile = ".a; rm -rf / && echo \$(whoami) | `id`"

        tool().query("data.json", hostile)

        assertEquals(hostile, calls.single()[3])
        assertEquals(5, calls.single().size)
    }

    @Test
    fun `custom executable names are used for dispatch`() {
        writeWorkspaceFile("data.json")
        val tool =
            StructuredJsonQueryTool(
                workspaceRoot = workspace,
                processRunner = fakeRunner,
                envProvider = { "1" },
                jqExecutable = "/opt/bin/jq",
            )

        tool.query("data.json", ".a")

        assertEquals("/opt/bin/jq", calls.single().first())
    }

    @Test
    fun `output longer than maxOutputChars is truncated and flagged`() {
        writeWorkspaceFile("data.json")
        cliOutput = StructuredJsonQueryTool.ProcessResult(exitCode = 0, stdout = "x".repeat(50_000))

        val result = tool(maxOutputChars = 100).query("data.json", ".a")

        assertTrue(result.ok)
        assertTrue(result.truncated)
        assertEquals(100, result.output.length)
    }

    @Test
    fun `output within maxOutputChars is returned whole`() {
        writeWorkspaceFile("data.json")
        cliOutput = StructuredJsonQueryTool.ProcessResult(exitCode = 0, stdout = "x".repeat(100))

        val result = tool(maxOutputChars = 100).query("data.json", ".a")

        assertTrue(result.ok)
        assertFalse(result.truncated)
        assertEquals(100, result.output.length)
    }

    @Test
    fun `runner is asked for one char past the limit so truncation is detectable`() {
        writeWorkspaceFile("data.json")
        var requestedLimit = -1
        val runner =
            StructuredJsonQueryTool.ProcessRunner { _, _, maxChars ->
                requestedLimit = maxChars
                StructuredJsonQueryTool.ProcessResult(exitCode = 0, stdout = "ok")
            }

        tool(runner = runner, maxOutputChars = 100).query("data.json", ".a")

        assertEquals(101, requestedLimit)
    }

    @Test
    fun `default output limit is 20000 chars`() {
        writeWorkspaceFile("data.json")
        cliOutput = StructuredJsonQueryTool.ProcessResult(exitCode = 0, stdout = "x".repeat(30_000))

        val result = StructuredJsonQueryTool(
            workspaceRoot = workspace,
            processRunner = fakeRunner,
            envProvider = { "1" },
        ).query("data.json", ".a")

        assertEquals(20_000, result.output.length)
        assertTrue(result.truncated)
    }

    @Test
    fun `CLI unavailable fails open without throwing`() {
        writeWorkspaceFile("data.json")
        cliUnavailable = true

        val result = tool().query("data.json", ".a")

        assertFalse(result.ok)
        assertEquals("", result.output)
        assertEquals(StructuredJsonQueryTool.QueryEngine.JQ, result.engine)
        assertEquals(StructuredJsonQueryTool.REASON_CLI_UNAVAILABLE, result.failureReason)
    }

    @Test
    fun `runner throwing an unexpected exception still fails open`() {
        writeWorkspaceFile("config.yaml", "a: 1")
        val runner = StructuredJsonQueryTool.ProcessRunner { _, _, _ -> throw IllegalStateException("boom") }

        val result = tool(runner = runner).query("config.yaml", ".a")

        assertFalse(result.ok)
        assertEquals(StructuredJsonQueryTool.QueryEngine.YQ, result.engine)
        assertEquals(StructuredJsonQueryTool.REASON_CLI_UNAVAILABLE, result.failureReason)
    }

    @Test
    fun `non-zero exit and timeout are reported as failures`() {
        writeWorkspaceFile("data.json")

        cliOutput = StructuredJsonQueryTool.ProcessResult(exitCode = 5, stdout = "")
        val exited = tool().query("data.json", ".a")
        assertFalse(exited.ok)
        assertEquals("${StructuredJsonQueryTool.REASON_CLI_EXIT_PREFIX}5", exited.failureReason)

        cliOutput = StructuredJsonQueryTool.ProcessResult(exitCode = -1, stdout = "", timedOut = true)
        val timedOut = tool().query("data.json", ".a")
        assertFalse(timedOut.ok)
        assertEquals(StructuredJsonQueryTool.REASON_CLI_TIMEOUT, timedOut.failureReason)
    }

    @Test
    fun `file under a missing workspace root is reported as not found`() {
        writeWorkspaceFile("data.json")
        val missingRoot = File(tmp.root, "does-not-exist-${System.nanoTime()}")
        val result =
            StructuredJsonQueryTool(
                workspaceRoot = missingRoot,
                processRunner = fakeRunner,
                envProvider = { "1" },
            ).query("data.json", ".a")

        assertFalse(result.ok)
        assertEquals(StructuredJsonQueryTool.REASON_NOT_FOUND, result.failureReason)
        assertTrue(calls.isEmpty())
    }
}
