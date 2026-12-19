package com.suarez.coder.vps.tools

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class OptInWorkerToolsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var workspace: File
    private val calls = mutableListOf<List<String>>()

    private val allOn: Map<String, String> =
        mapOf(
            RepomixContextTool.FLAG to "1",
            MarkItDownTool.FLAG to "1",
            DifftasticTool.FLAG to "1",
        )

    private var repomixResult: RepomixContextTool.ProcessResult = RepomixContextTool.ProcessResult(0, "packed")
    private var repomixThrows: Throwable? = null
    private var markItDownOutput = ProcessOutput(exitCode = 0, stdout = "# Converted")
    private var markItDownThrows: Throwable? = null
    private var checkOutput = ProcessOutput(exitCode = 0, stdout = "")
    private var diffOutput = ProcessOutput(exitCode = 0, stdout = "")
    private var difftThrows: Throwable? = null

    private val repomixRunner =
        RepomixContextTool.ProcessRunner { command, _, _ ->
            calls += command
            repomixThrows?.let { throw it }
            repomixResult
        }

    private val markItDownRunner =
        ProcessRunner { command, _, _ ->
            calls += command
            markItDownThrows?.let { throw it }
            markItDownOutput
        }

    private val difftRunner =
        ProcessRunner { command, _, _ ->
            calls += command
            difftThrows?.let { throw it }
            if ("--check-only" in command) checkOutput else diffOutput
        }

    @Before
    fun setUp() {
        workspace = tmp.newFolder("workspace")
        File(workspace, "src").mkdirs()
        File(workspace, "src/App.kt").writeText("fun app() = 1")
        File(workspace, "docs").mkdirs()
        File(workspace, "docs/guide.md").writeText("# Guide\nplain text body")
        File(workspace, "report.pdf").writeText("%PDF-1.4 placeholder")
        File(workspace, "before.kt").writeText("fun a() = 1")
        File(workspace, "after.kt").writeText("fun a()   =   1")
    }

    private fun tools(env: Map<String, String> = allOn) =
        OptInWorkerTools(
            workspaceRoot = workspace,
            envProvider = { env[it] },
            repomixRunner = repomixRunner,
            markItDownRunner = markItDownRunner,
            difftasticRunner = difftRunner,
        )

    private fun args(vararg pairs: Pair<String, Any>): JSONObject {
        val json = JSONObject()
        pairs.forEach { (key, value) -> json.put(key, value) }
        return json
    }

    private fun diffArgs(): JSONObject = args("before_path" to "before.kt", "after_path" to "after.kt")

    private fun repomixOnly(value: String): List<JSONObject> =
        OptInWorkerTools.schemas { if (it == RepomixContextTool.FLAG) value else null }

    private fun names(schemas: List<JSONObject>): Set<String> =
        schemas.map { it.getJSONObject("function").getString("name") }.toSet()

    @Test
    fun `no schema is advertised while every flag is off`() {
        assertTrue(OptInWorkerTools.schemas { null }.isEmpty())
        assertTrue(OptInWorkerTools.schemas { "0" }.isEmpty())
        assertTrue(OptInWorkerTools.schemas { "" }.isEmpty())
        assertTrue(OptInWorkerTools.schemas { "enabled" }.isEmpty())
    }

    @Test
    fun `flag values follow the tools truthy set`() {
        for (value in listOf("1", "true", "TRUE", " yes ", "on")) {
            assertEquals("value=$value", setOf(OptInWorkerTools.REPOMIX_TOOL), names(repomixOnly(value)))
        }
        for (value in listOf("0", "false", "off", "no", "")) {
            assertTrue("value=$value", repomixOnly(value).isEmpty())
        }
    }

    @Test
    fun `disabled tools return a disabled message and never run a CLI`() {
        val off = tools(env = emptyMap())
        val results =
            listOf(
                off.execute(OptInWorkerTools.REPOMIX_TOOL, args("path" to "src")),
                off.execute(OptInWorkerTools.MARKITDOWN_TOOL, args("path" to "docs/guide.md")),
                off.execute(OptInWorkerTools.DIFFTASTIC_TOOL, diffArgs()),
            )
        results.forEach { result ->
            assertNotNull(result)
            assertTrue(result!!, result.contains("disabled"))
        }
        assertTrue("no CLI should run, got $calls", calls.isEmpty())
    }

    @Test
    fun `disabled tools do not throw on empty or malformed arguments`() {
        val off = tools(env = emptyMap())
        for (name in OptInWorkerTools.TOOL_NAMES) {
            val result = off.execute(name, JSONObject().put("path", 42).put("include_patterns", 7))
            assertTrue(name, result!!.contains("disabled"))
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `names outside the opt-in set are not handled`() {
        assertNull(tools().execute("read_file", args("path" to "before.kt")))
        assertNull(tools().execute("", JSONObject()))
    }

    @Test
    fun `all three schemas are advertised with the expected required fields`() {
        val schemas = OptInWorkerTools.schemas { allOn[it] }
        assertEquals(OptInWorkerTools.TOOL_NAMES, names(schemas))
        val byName = schemas.associateBy { it.getJSONObject("function").getString("name") }

        val repomix = byName.getValue(OptInWorkerTools.REPOMIX_TOOL)
        assertEquals("function", repomix.getString("type"))
        assertEquals(listOf("path"), requiredOf(repomix))
        val repomixProps = repomix.getJSONObject("function").getJSONObject("parameters").getJSONObject("properties")
        assertEquals("boolean", repomixProps.getJSONObject("compress").getString("type"))
        assertEquals("array", repomixProps.getJSONObject("include_patterns").getString("type"))
        assertEquals("string", repomixProps.getJSONObject("include_patterns").getJSONObject("items").getString("type"))

        assertEquals(listOf("path"), requiredOf(byName.getValue(OptInWorkerTools.MARKITDOWN_TOOL)))

        val difft = byName.getValue(OptInWorkerTools.DIFFTASTIC_TOOL)
        assertEquals(listOf("before_path", "after_path"), requiredOf(difft))
        val difftProps = difft.getJSONObject("function").getJSONObject("parameters").getJSONObject("properties")
        assertEquals("boolean", difftProps.getJSONObject("check_only").getString("type"))
    }

    @Test
    fun `each schema is advertised only with its own flag`() {
        assertEquals(
            setOf(OptInWorkerTools.REPOMIX_TOOL),
            names(OptInWorkerTools.schemas { if (it == RepomixContextTool.FLAG) "1" else null }),
        )
        assertEquals(
            setOf(OptInWorkerTools.MARKITDOWN_TOOL),
            names(OptInWorkerTools.schemas { if (it == MarkItDownTool.FLAG) "1" else null }),
        )
        assertEquals(
            setOf(OptInWorkerTools.DIFFTASTIC_TOOL),
            names(OptInWorkerTools.schemas { if (it == DifftasticTool.FLAG) "1" else null }),
        )
    }

    @Test
    fun `repomix_pack packs the requested folder with compression and include patterns`() {
        val result =
            tools().execute(
                OptInWorkerTools.REPOMIX_TOOL,
                args("path" to "src", "compress" to true, "include_patterns" to JSONArray(listOf("**/*.kt", " "))),
            )!!

        assertEquals(1, calls.size)
        val command = calls.single()
        assertEquals("repomix", command.first())
        assertTrue(command.contains("--compress"))
        val include = command.indexOf("--include")
        assertEquals("**/*.kt", command[include + 1])
        assertEquals(File(workspace, "src").canonicalPath, command.last())
        assertTrue(result, result.startsWith("repomix_pack output for src:"))
        assertTrue(result, result.endsWith("packed"))
    }

    @Test
    fun `repomix_pack skips compression when compress is false`() {
        tools().execute(OptInWorkerTools.REPOMIX_TOOL, args("path" to "src", "compress" to false))
        assertFalse(calls.single().contains("--compress"))
    }

    @Test
    fun `repomix_pack accepts include_patterns as a comma-separated string`() {
        tools().execute(OptInWorkerTools.REPOMIX_TOOL, args("path" to "src", "include_patterns" to "a/**,b/**"))
        val command = calls.single()
        assertEquals("a/**,b/**", command[command.indexOf("--include") + 1])
    }

    @Test
    fun `repomix_pack rejects a blank path before running repomix`() {
        val result = tools().execute(OptInWorkerTools.REPOMIX_TOOL, args("path" to "  "))!!
        assertTrue(result, result.contains("'path' is required"))
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `repomix_pack rejects a path outside the workspace before running repomix`() {
        val result = tools().execute(OptInWorkerTools.REPOMIX_TOOL, args("path" to "../outside"))!!
        assertTrue(result, result.contains("path_outside_workspace"))
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `repomix_pack reports a missing CLI as a failure`() {
        repomixThrows = RepomixContextTool.CliMissingException("cannot start repomix")
        val result = tools().execute(OptInWorkerTools.REPOMIX_TOOL, args("path" to "src"))!!
        assertTrue(result, result.contains("cli_unavailable"))
    }

    @Test
    fun `repomix_pack marks output that exceeds the limit as truncated`() {
        repomixResult = RepomixContextTool.ProcessResult(0, "x".repeat(60_001))
        val result = tools().execute(OptInWorkerTools.REPOMIX_TOOL, args("path" to "src"))!!
        assertTrue(result.startsWith("repomix_pack output for src (truncated):"))
    }

    @Test
    fun `markitdown_convert runs markitdown on the file and returns its markdown`() {
        val result = tools().execute(OptInWorkerTools.MARKITDOWN_TOOL, args("path" to "report.pdf"))!!

        assertEquals(listOf("markitdown", File(workspace, "report.pdf").canonicalPath), calls.single())
        assertEquals("markitdown_convert output for report.pdf:\n# Converted", result)
    }

    @Test
    fun `markitdown_convert reads plain text directly when the CLI is missing`() {
        markItDownThrows = IOException("Cannot run program \"markitdown\"")
        val result = tools().execute(OptInWorkerTools.MARKITDOWN_TOOL, args("path" to "docs/guide.md"))!!

        assertTrue(result, result.contains("read as plain text"))
        assertTrue(result, result.contains("# Guide\nplain text body"))
    }

    @Test
    fun `markitdown_convert reports a missing CLI for binary formats`() {
        markItDownThrows = IOException("Cannot run program \"markitdown\"")
        val result = tools().execute(OptInWorkerTools.MARKITDOWN_TOOL, args("path" to "report.pdf"))!!
        assertTrue(result, result.contains("markitdown_unavailable"))
    }

    @Test
    fun `markitdown_convert rejects path traversal before running the CLI`() {
        val result = tools().execute(OptInWorkerTools.MARKITDOWN_TOOL, args("path" to "../secret.md"))!!
        assertTrue(result, result.contains("path_traversal"))
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `difftastic_diff check_only reports changed syntax trees`() {
        checkOutput = ProcessOutput(exitCode = 1, stdout = "")
        val result =
            tools().execute(
                OptInWorkerTools.DIFFTASTIC_TOOL,
                args("before_path" to "before.kt", "after_path" to "after.kt", "check_only" to true),
            )!!
        assertEquals("difftastic_diff: syntax trees differ between before.kt and after.kt.", result)
        assertEquals(1, calls.size)
    }

    @Test
    fun `difftastic_diff check_only reports identical syntax trees`() {
        checkOutput = ProcessOutput(exitCode = 0, stdout = "")
        val result =
            tools().execute(
                OptInWorkerTools.DIFFTASTIC_TOOL,
                args("before_path" to "before.kt", "after_path" to "after.kt", "check_only" to true),
            )!!
        assertTrue(result, result.contains("syntax trees are identical"))
    }

    @Test
    fun `difftastic_diff returns the inline diff when the trees differ`() {
        checkOutput = ProcessOutput(exitCode = 1, stdout = "")
        diffOutput = ProcessOutput(exitCode = 0, stdout = "fun a() = 2")
        val result =
            tools().execute(
                OptInWorkerTools.DIFFTASTIC_TOOL,
                diffArgs(),
            )!!

        assertEquals(2, calls.size)
        assertTrue(calls[1].containsAll(listOf("--display", "inline")))
        assertTrue(result, result.startsWith("difftastic_diff diff of before.kt and after.kt:"))
        assertTrue(result, result.endsWith("fun a() = 2"))
    }

    @Test
    fun `difftastic_diff reports identical syntax trees without a full diff`() {
        checkOutput = ProcessOutput(exitCode = 0, stdout = "")
        val result = tools().execute(OptInWorkerTools.DIFFTASTIC_TOOL, diffArgs())!!

        assertEquals(1, calls.size)
        assertTrue(result, result.contains("No structural diff"))
    }

    @Test
    fun `difftastic_diff reports a CLI failure`() {
        checkOutput = ProcessOutput(exitCode = 2, stdout = "")
        val result = tools().execute(OptInWorkerTools.DIFFTASTIC_TOOL, diffArgs())!!
        assertTrue(result, result.contains("difft_exit_2"))
    }

    @Test
    fun `difftastic_diff rejects a missing argument without running difft`() {
        val result = tools().execute(OptInWorkerTools.DIFFTASTIC_TOOL, args("before_path" to "before.kt"))!!
        assertTrue(result, result.contains("invalid_path"))
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `a runner that throws never escapes execute`() {
        repomixThrows = IllegalStateException("boom")
        difftThrows = RuntimeException("boom")
        markItDownThrows = RuntimeException("boom")
        val results =
            listOf(
                tools().execute(OptInWorkerTools.REPOMIX_TOOL, args("path" to "src")),
                tools().execute(OptInWorkerTools.MARKITDOWN_TOOL, args("path" to "report.pdf")),
                tools().execute(OptInWorkerTools.DIFFTASTIC_TOOL, diffArgs()),
            )
        results.forEach { result ->
            assertTrue(result!!, result.contains("failed"))
        }
    }

    private fun requiredOf(schema: JSONObject): List<String> {
        val required = schema.getJSONObject("function").getJSONObject("parameters").getJSONArray("required")
        return (0 until required.length()).map { required.getString(it) }
    }
}
